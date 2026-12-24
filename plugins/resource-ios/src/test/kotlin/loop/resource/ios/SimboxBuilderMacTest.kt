package loop.resource.ios

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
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
    fun `builds zero-import s dylib and launchd dylib and injects into a real Mach-O binary`() {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        assumeTrue("mac" in os, "macOS only")
        val sdkCheck =
            runCatching {
                ProcessBuilder(
                    "xcrun",
                    "--sdk",
                    "iphonesimulator",
                    "--show-sdk-path",
                ).start().waitFor()
            }.getOrDefault(-1)
        assumeTrue(sdkCheck == 0, "Xcode iphonesimulator SDK not available")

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
                    productsDir = products,
                    udid = "11111111-2222-3333-4444-555555555555",
                    allowLocalhost = false,
                ),
            )

        assertTrue(artifacts.appDylib.exists())
        assertTrue(artifacts.launchdDylib.exists())
        assertTrue(MachO.audit(artifacts.appDylib).isSuccess)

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
}
