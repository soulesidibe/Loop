package loop.resource.ios

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.writeText

/**
 * Compiles Loop's per-run Seatbelt bytecode and self-confining simulator dylibs on macOS:
 * - Layer 1 (`s.dylib`, zero external symbol imports): injected into every non-system Mach-O of the staged app and
 *   test runner bundles via [MachO.injectLoadDylib]. macOS applies one profile per process and children inherit it, so
 *   under Layer 2 the kernel refuses this one: it confines only a process that Layer 2 did not reach, and ends one that
 *   neither confines.
 * - Layer 2 (`liblaunchd_simbox.dylib`): loaded into the ephemeral simulator's `launchd_sim` via
 *   `SIMCTL_CHILD_DYLD_INSERT_LIBRARIES` so simulator helper daemons (including `com.apple.WebKit.Networking`) cannot
 *   read the host home folder, write outside the simulator device folder, or reach the network.
 */
public class SimboxBuilder(
    private val cacheDir: Path,
    private val environment: Map<String, String> = System.getenv(),
    private val hostArch: String = detectHostArch(),
) {
    /** Built confinement artifacts inside a run's staging folder. */
    public data class Artifacts(
        val appDylib: Path,
        val launchdDylib: Path,
    )

    /** Parameters tailoring the compiled Seatbelt profiles to one ephemeral simulator and staging folder. */
    public data class ProfileParams(
        val home: Path,
        val deviceDir: Path,
        val logsDir: Path,
        val udid: String,
        val allowLocalhost: Boolean = false,
        /** Files and folders outside [home] that no process of the simulator reads, such as Loop's own. */
        val hidden: List<Path> = emptyList(),
    )

    /** Builds tailored Layer 1 (`s.dylib`) and Layer 2 (`liblaunchd_simbox.dylib`) inside [stageDir]. */
    public fun build(
        stageDir: Path,
        params: ProfileParams,
    ): Artifacts {
        val sbcompile = ensureSbcompile()
        val sdkPath = runCmd(listOf("xcrun", "--sdk", "iphonesimulator", "--show-sdk-path"), stageDir).trim()
        if (sdkPath.isEmpty()) throw IOException("xcrun --sdk iphonesimulator --show-sdk-path returned empty path")

        val appSb = stageDir.resolve("app_confined.sb")
        val simSb = stageDir.resolve("sim_device.sb")
        val hidden = params.hidden.map(::realPath)
        val terminals = hostTerminals()
        appSb.writeText(renderProfile(readResource("app_confined.sb"), params.allowLocalhost, hidden, terminals))
        simSb.writeText(renderProfile(readResource("sim_device.sb"), params.allowLocalhost, hidden, terminals))

        val appBin = stageDir.resolve("app_profile.bin")
        val simBin = stageDir.resolve("sim_profile.bin")

        val realHome = realPath(params.home).toString()
        val realDevice = realPath(params.deviceDir).toString()
        val realLogs = realPath(params.logsDir).toString()
        val realStage = realPath(stageDir).toString()

        runCmd(
            listOf(
                sbcompile.toString(),
                appSb.toString(),
                appBin.toString(),
                "HOME",
                realHome,
                "DEVICE",
                realDevice,
                "LOGS",
                realLogs,
                "STAGE",
                realStage,
                "UDID",
                params.udid,
            ),
            stageDir,
        )
        runCmd(
            listOf(
                sbcompile.toString(),
                simSb.toString(),
                simBin.toString(),
                "HOME",
                realHome,
                "DEVICE",
                realDevice,
                "LOGS",
                realLogs,
                "STAGE",
                realStage,
                "UDID",
                params.udid,
            ),
            stageDir,
        )

        val rawC = stageDir.resolve("simbox_raw.c").also { it.writeText(readResource("simbox_raw.c")) }
        val launchdC = stageDir.resolve("simbox_launchd.c").also { it.writeText(readResource("simbox_launchd.c")) }
        val appDylib = stageDir.resolve("s.dylib")
        val launchdDylib = stageDir.resolve("liblaunchd_simbox.dylib")
        val targetTriple = "$hostArch-apple-ios$MIN_SIM_IOS-simulator"

        runCmd(
            listOf(
                "xcrun",
                "clang",
                "-target",
                targetTriple,
                "-isysroot",
                sdkPath,
                "-dynamiclib",
                "-O2",
                "-DPROFILE_BIN=\"${appBin.toAbsolutePath()}\"",
                "-Wl,-install_name,${MachO.SIMBOX_INSTALL_NAME}",
                rawC.toString(),
                "-o",
                appDylib.toString(),
            ),
            stageDir,
        )

        // Fail closed if s.dylib has any external symbol imports (must use raw syscalls only).
        val imports = runCmd(listOf("xcrun", "nm", "-u", appDylib.toString()), stageDir).trim()
        if (imports.isNotEmpty()) {
            throw IOException("s.dylib must have zero external symbol imports, found: $imports")
        }
        runCmd(listOf("codesign", "-f", "-s", "-", appDylib.toString()), stageDir)

        runCmd(
            listOf(
                "xcrun",
                "clang",
                "-target",
                targetTriple,
                "-isysroot",
                sdkPath,
                "-dynamiclib",
                "-O2",
                "-DPROFILE_BIN=\"${simBin.toAbsolutePath()}\"",
                launchdC.toString(),
                "-o",
                launchdDylib.toString(),
            ),
            stageDir,
        )
        runCmd(listOf("codesign", "-f", "-s", "-", launchdDylib.toString()), stageDir)

        return Artifacts(appDylib = appDylib, launchdDylib = launchdDylib)
    }

    private fun ensureSbcompile(): Path {
        val source = readResource("sbcompile.c")
        val hash = sha256(source).take(12)
        val binary = cacheDir.resolve("sbcompile-$hostArch-$hash")
        if (Files.isExecutable(binary)) return binary
        BUILD_LOCK.withLock {
            if (Files.isExecutable(binary)) return binary
            cacheDir.createDirectories()
            val srcFile = cacheDir.resolve("sbcompile-${UUID.randomUUID()}.c")
            val tmpBin = cacheDir.resolve("sbcompile-${UUID.randomUUID()}.tmp")
            try {
                srcFile.writeText(source)
                runCmd(listOf("xcrun", "clang", "-O2", srcFile.toString(), "-o", tmpBin.toString()), cacheDir)
                Files.move(tmpBin, binary, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                runCatching { Files.deleteIfExists(srcFile) }
                runCatching { Files.deleteIfExists(tmpBin) }
            }
            return binary
        }
    }

    private fun runCmd(
        argv: List<String>,
        cwd: Path,
    ): String {
        val ended = HostCommand.run(argv, cwd, environment)
        if (ended.exitCode != 0) throw IOException("${argv.joinToString(" ")} failed (exit ${ended.exitCode}): ${ended.reason}")
        return ended.out
    }

    public companion object {
        private const val RESOURCE_PREFIX = "/loop/resource/ios/simbox/"
        private const val LOCALHOST_MARKER = ";__LOOP_LOCALHOST_RULE__"
        private const val HIDDEN_MARKER = ";__LOOP_HIDDEN_PATHS__"
        private const val TERMINALS_MARKER = ";__LOOP_HOST_TERMINALS__"
        private const val LOCALHOST_RULE = "(allow network* (remote ip \"localhost:*\") (local ip \"localhost:*\"))"
        private const val MIN_SIM_IOS = "16.0"
        private val BUILD_LOCK = ReentrantLock()

        public fun detectHostArch(): String {
            val arch = System.getProperty("os.arch").orEmpty().lowercase()
            return if (arch == "aarch64" || arch == "arm64") "arm64" else "x86_64"
        }

        internal fun renderProfile(
            template: String,
            allowLocalhost: Boolean,
            hidden: List<Path> = emptyList(),
            terminals: List<Path> = emptyList(),
        ): String {
            val paths = hidden.joinToString(" ") { "(subpath ${string("$it")})" }
            val devices = terminals.joinToString(" ") { "(literal ${string("$it")})" }
            return template
                .replace(LOCALHOST_MARKER, if (allowLocalhost) LOCALHOST_RULE else "")
                .replace(HIDDEN_MARKER, if (hidden.isEmpty()) "" else "(deny file-read* $paths)")
                .replace(TERMINALS_MARKER, if (terminals.isEmpty()) "" else "(deny file-read* file-write* $devices)")
        }

        /** The terminals open on this Mac now. */
        private fun hostTerminals(): List<Path> = Path.of("/dev").listDirectoryEntries("ttys[0-9][0-9][0-9]*").sorted()

        /** [text] as a string of a Seatbelt profile. */
        private fun string(text: String): String {
            if (text.any { it.isISOControl() }) throw IOException("a path of the simulator sandbox holds a control character")
            return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        }

        internal fun readResource(name: String): String {
            val stream =
                SimboxBuilder::class.java.getResourceAsStream("$RESOURCE_PREFIX$name")
                    ?: throw IOException("missing simbox resource $RESOURCE_PREFIX$name")
            return stream.use { it.bufferedReader(Charsets.UTF_8).readText() }
        }

        private fun sha256(text: String): String =
            MessageDigest
                .getInstance("SHA-256")
                .digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        private fun realPath(path: Path): Path {
            val abs = path.toAbsolutePath().normalize()
            var existing: Path? = abs
            while (existing != null && !existing.exists()) existing = existing.parent
            if (existing == null) return abs
            return runCatching { existing.toRealPath().resolve(existing.relativize(abs)) }.getOrDefault(abs)
        }
    }
}
