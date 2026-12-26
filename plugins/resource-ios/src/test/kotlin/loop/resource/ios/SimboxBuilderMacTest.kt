package loop.resource.ios

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * macOS-only verification of [SimboxBuilder] + [MachO.injectLoadDylib] on a real compiled Mach-O binary:
 * compiles `sbcompile`, Seatbelt bytecode, zero-import `s.dylib`, and `liblaunchd_simbox.dylib`, then injects
 * `@rpath/s.dylib` into a freshly compiled binary and verifies it passes [MachO.audit]. Skips off macOS or without
 * Xcode's iOS Simulator SDK.
 */
class SimboxBuilderMacTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `launchd dylib confines launchd_sim and keeps itself out of the environment of the other processes`() {
        assumeMacWithSimulatorSdk()
        assumeTrue(canConfine, "runs in a sandbox")
        val stage = root.resolve("stage").createDirectories()
        val device = root.resolve("device").createDirectories()
        val home = root.resolve("home").createDirectories()
        val secret = home.resolve("secret").also { it.writeText("secret") }
        SimboxBuilder(cacheDir = root.resolve("cache").createDirectories()).build(
            stage,
            SimboxBuilder.ProfileParams(home, device, root.resolve("logs").createDirectories(), "11111111-2222-3333-4444-555555555555"),
        )

        // The same source for the host, loaded by a program that stands for launchd_sim and reads its boot file.
        val dylib = stage.resolve("host.dylib")
        val profile = "-DPROFILE_BIN=\"${stage.resolve("sim_profile.bin")}\""
        assertEquals(0, exec("xcrun", "clang", "-dynamiclib", profile, "${stage.resolve("simbox_launchd.c")}", "-o", "$dylib").first)
        val source = stage.resolve("launchd.c").also { it.writeText(FAKE_LAUNCHD) }
        val launchd = stage.resolve("launchd")
        assertEquals(0, exec("xcrun", "clang", "$source", "-o", "$launchd").first)
        val run = device.resolve("data/var/run").createDirectories()
        val entries = "<key>DYLD_INSERT_LIBRARIES</key><string>$dylib</string><key>DYLD_ROOT_PATH</key><string>/r</string>"
        val bootFile = run.resolve("launchd_bootstrap.plist").also { it.writeText(entries) }
        val otherFile = run.resolve("other.plist").also { it.writeText(entries) }

        for (file in listOf(bootFile, otherFile)) {
            val (exitCode, output) = exec("$launchd", "$file", "$secret", environment = mapOf("DYLD_INSERT_LIBRARIES" to "$dylib"))
            assertEquals(0 to "variable unset, secret denied", exitCode to output.trim())
        }
        assertEquals(entries.replace("DYLD_INSERT_LIBRARIES", "LOOP_INSERT_LIBRARIES"), bootFile.readText())
        assertEquals(entries, otherFile.readText())
    }

    @Test
    fun `both profiles keep the processes, terminals and temporary files of the host from the simulator`() {
        assumeMacWithSimulatorSdk()
        assumeTrue(canConfine, "runs in a sandbox")
        val stage = root.resolve("stage").createDirectories().toRealPath()
        val hidden = root.resolve("hidden \"loop\"").createDirectories().toRealPath()
        val folders = listOf("home", "device", "logs").map { root.resolve(it).createDirectories().toRealPath() }
        val params =
            SimboxBuilder.ProfileParams(folders[0], folders[1], folders[2], "11111111-2222-3333-4444-555555555555", hidden = listOf(hidden))
        val source = stage.resolve("probe.c").also { it.writeText(PROBE) }
        val probe = stage.resolve("probe")
        assertEquals(0, exec("xcrun", "clang", "$source", "-o", "$probe").first)
        val files = listOf(hidden.resolve("file"), root.toRealPath().resolve("temporary")).onEach { it.writeText("x") }

        // Processes of the host with a secret in their environment and a terminal of their own, whose name they print. The
        // first is in the process group of the attack, the second in a session of its own.
        val hosts =
            listOf(emptyMap(), mapOf("SESSION" to "own")).map { session ->
                ProcessBuilder("$probe").apply { environment().putAll(session + ("SECRET" to "s3cret")) }.start()
            }
        try {
            val terminal = hosts.map { it.inputStream.bufferedReader().readLine() }.first()
            SimboxBuilder(
                cacheDir = root.resolve("cache").createDirectories(),
            ).build(stage, params.copy(terminals = listOf(Path.of(terminal))))
            val attack = listOf("$probe") + hosts.map { "${it.pid()}" } + terminal + files.map { "$it" }
            assertEquals("process session terminal list hidden temporary", exec(*attack.toTypedArray()).second.trim(), "outside a sandbox")
            for (name in listOf("sim_device.sb", "app_confined.sb")) {
                // The profile of an app starts no process at all, so none could start the probe.
                val profile = stage.resolve(name).readText().replace("(deny process-exec*)", "")
                val values = listOf("HOME", "DEVICE", "LOGS").zip(folders) + ("STAGE" to stage) + ("UDID" to params.udid)
                val sandbox = listOf("sandbox-exec", "-p", profile) + values.flatMap { (key, value) -> listOf("-D", "$key=$value") }
                assertEquals(0 to "nothing", exec(*(sandbox + attack).toTypedArray()).let { it.first to it.second.trim() }, name)
            }
        } finally {
            hosts.forEach { it.destroyForcibly() }
        }
    }

    @Test
    fun `builds zero-import s dylib and launchd dylib and injects into a real Mach-O binary`() {
        assumeMacWithSimulatorSdk()

        val stage = root.resolve("stage").createDirectories()
        val products = stage.resolve("Debug-iphonesimulator").createDirectories()
        val cache = root.resolve("cache").createDirectories()
        val builder = SimboxBuilder(cacheDir = cache)
        val artifacts =
            builder.build(
                stage,
                SimboxBuilder.ProfileParams(
                    home = root.resolve("home").createDirectories(),
                    deviceDir = root.resolve("device").createDirectories(),
                    logsDir = root.resolve("logs").createDirectories(),
                    udid = "11111111-2222-3333-4444-555555555555",
                    allowLocalhost = false,
                ),
            )

        assertTrue(artifacts.appDylib.exists())
        assertTrue(artifacts.launchdDylib.exists())
        // Its own name is what the audit refuses in a build's library, and nothing else is.
        val refusal = MachO.audit(artifacts.appDylib).exceptionOrNull()
        assertTrue("disallowed library name" in refusal?.message.orEmpty(), refusal.toString())

        // Compile a tiny C executable with -Wl,-headerpad,0x400 and inject @rpath/s.dylib via MachO.
        val sampleC = stage.resolve("sample.c").also { it.writeText("int main(void) { return 0; }\n") }
        val sampleBin = products.resolve("SampleExec")
        val sdk =
            ProcessBuilder("xcrun", "--sdk", "iphonesimulator", "--show-sdk-path")
                .start()
                .inputStream
                .bufferedReader()
                .readText()
                .trim()
        val arch = SimboxBuilder.detectHostArch()
        val compile =
            ProcessBuilder(
                "xcrun",
                "clang",
                "-target",
                "$arch-apple-ios16.0-simulator",
                "-isysroot",
                sdk,
                "-Wl,-headerpad,0x400",
                sampleC.toString(),
                "-o",
                sampleBin.toString(),
            ).start()
        assertTrue(compile.waitFor() == 0, "sample clang compile failed")
        assertTrue(Files.isRegularFile(sampleBin))

        MachO.injectLoadDylib(sampleBin, MachO.SIMBOX_INSTALL_NAME).getOrThrow()
        val audited = MachO.audit(sampleBin).getOrThrow()
        assertTrue(MachO.SIMBOX_INSTALL_NAME in audited.dylibs, audited.dylibs.toString())
    }

    private fun assumeMacWithSimulatorSdk() {
        assumeTrue("mac" in System.getProperty("os.name").orEmpty().lowercase(), "macOS only")
        val sdk = runCatching { exec("xcrun", "--sdk", "iphonesimulator", "--show-sdk-path").first }.getOrDefault(-1)
        assumeTrue(sdk == 0, "Xcode iphonesimulator SDK not available")
    }

    private fun exec(
        vararg argv: String,
        environment: Map<String, String> = emptyMap(),
    ): Pair<Int, String> {
        val process = ProcessBuilder(*argv).redirectErrorStream(true).apply { environment().putAll(environment) }.start()
        val output = process.inputStream.bufferedReader().readText()
        return process.waitFor() to output
    }

    private companion object {
        /**
         * With no argument a process of the host: it prints the name of a terminal it made, then waits. With two processes,
         * a terminal, a hidden file and a file to write, it prints what it reached of them, and `list` for `/private/var/tmp`.
         */
        val PROBE =
            """
            #include <dirent.h>
            #include <fcntl.h>
            #include <stdio.h>
            #include <stdlib.h>
            #include <string.h>
            #include <sys/sysctl.h>
            #include <unistd.h>
            #include <util.h>
            static char text[1 << 20];
            static int reached;
            int sandbox_check(pid_t pid, const char *operation, int type, ...);
            static void print(const char *name, int found) {
              if (found) printf("%s ", name);
              reached |= found;
            }
            static int secret(int pid) {
              int mib[3] = {CTL_KERN, KERN_PROCARGS2, pid};
              size_t size = sizeof(text);
              memset(text, 0, sizeof(text));
              return sysctl(mib, 3, text, &size, NULL, 0) == 0 && memmem(text, sizeof(text), "SECRET=s3cret", 13) != NULL;
            }
            int main(int argc, char **argv) {
              int parent, child;
              char name[128];
              if (openpty(&parent, &child, name, NULL, NULL) != 0) return 2;
              if (argc < 2) {
                if (getenv("SESSION")) setsid();
                printf("%s\n", name);
                fflush(stdout);
                sleep(60);
                return 0;
              }
              // Its own terminal and arguments stay usable.
              if (open(name, O_RDWR | O_NOCTTY) < 0) return 3;
              int mib[3] = {CTL_KERN, KERN_PROCARGS2, getpid()};
              size_t size = sizeof(text);
              if (sysctl(mib, 3, text, &size, NULL, 0) != 0) return 4;
              // A service of the simulator asks this with no target, and keeps the test runner in the background on a no.
              if (sandbox_check(getpid(), "process-info-pidinfo", 0) != 0) return 5;
              print("process", secret(atoi(argv[1])));
              print("session", secret(atoi(argv[2])));
              print("terminal", open(argv[3], O_WRONLY | O_NOCTTY) >= 0 || open(argv[3], O_RDONLY | O_NOCTTY | O_NONBLOCK) >= 0);
              print("list", opendir("/private/var/tmp") != NULL);
              print("hidden", open(argv[4], O_RDONLY) >= 0);
              print("temporary", open(argv[5], O_WRONLY) >= 0);
              if (!reached) printf("nothing");
              return 0;
            }
            """.trimIndent()

        val FAKE_LAUNCHD =
            """
            #include <fcntl.h>
            #include <stdio.h>
            #include <stdlib.h>
            int main(int argc, char **argv) {
              printf("variable %s, ", getenv("DYLD_INSERT_LIBRARIES") ? "set" : "unset");
              printf("secret %s", open(argv[2], O_RDONLY) < 0 ? "denied" : "read");
            }
            """.trimIndent()
    }
}
