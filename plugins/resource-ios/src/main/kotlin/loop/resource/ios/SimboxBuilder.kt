package loop.resource.ios

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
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
        appSb.writeText(renderProfile(readResource("app_confined.sb"), params.allowLocalhost))
        simSb.writeText(renderProfile(readResource("sim_device.sb"), params.allowLocalhost))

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
        val pb = ProcessBuilder(argv).directory(cwd.toFile())
        pb.environment().apply {
            clear()
            putAll(environment)
        }
        val process = pb.start()
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val outThread = Thread { runCatching { process.inputStream.use { it.copyTo(out) } } }.apply { isDaemon = true }
        val errThread = Thread { runCatching { process.errorStream.use { it.copyTo(err) } } }.apply { isDaemon = true }
        outThread.start()
        errThread.start()
        if (!process.waitFor(CMD_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
            throw IOException("${argv.first()} timed out after ${CMD_TIMEOUT_SECONDS}s")
        }
        outThread.join(1_000L)
        errThread.join(1_000L)
        if (process.exitValue() != 0) {
            val detail = err.toString(Charsets.UTF_8).trim().ifEmpty { out.toString(Charsets.UTF_8).trim() }
            throw IOException("${argv.joinToString(" ")} failed (exit ${process.exitValue()}): $detail")
        }
        return out.toString(Charsets.UTF_8)
    }

    public companion object {
        private const val RESOURCE_PREFIX = "/loop/resource/ios/simbox/"
        private const val LOCALHOST_MARKER = ";__LOOP_LOCALHOST_RULE__"
        private const val LOCALHOST_RULE = "(allow network* (remote ip \"localhost:*\") (local ip \"localhost:*\"))"
        private const val MIN_SIM_IOS = "16.0"
        private const val CMD_TIMEOUT_SECONDS = 60L
        private val BUILD_LOCK = ReentrantLock()

        public fun detectHostArch(): String {
            val arch = System.getProperty("os.arch").orEmpty().lowercase()
            return if (arch == "aarch64" || arch == "arm64") "arm64" else "x86_64"
        }

        internal fun renderProfile(
            template: String,
            allowLocalhost: Boolean,
        ): String =
            if (allowLocalhost) {
                template.replace(LOCALHOST_MARKER, LOCALHOST_RULE)
            } else {
                template.replace(LOCALHOST_MARKER, "")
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
