package loop.cli

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * m5-26, story 154: an iOS check under a real `sandbox-exec`, in the check profile of a check holding an
 * `ios-simulator` resource ([IosCheckProbe]). The fake `xcrun` writes the DerivedData folder and SwiftPM's cache, and a
 * write anywhere else, another workspace's DerivedData folder or a folder of the home, fails with a denial. No case
 * reaches CoreSimulator, so the class runs per push; the case with the real `simctl` is [IosCheckSimctlTest], which
 * runs in the nightly simulator workflow. Skips with a reason off macOS and inside an outer sandbox, and fails instead
 * when `LOOP_SEATBELT_REQUIRED` is set, as in the macOS CI job.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.CONCURRENT)
@ExtendWith(FailuresOnConsole::class)
class IosCheckSeatbeltTest {
    private lateinit var probe: IosCheckProbe

    @BeforeAll
    fun setUp() {
        probe = IosCheckProbe.start(IosCheckSeatbeltTest::class.java)
    }

    @AfterAll
    fun tearDown() {
        if (::probe.isInitialized) probe.close()
    }

    @Test
    fun `an iOS check builds into its DerivedData path, writes SwiftPM's cache and drives the simulator through simctl`() {
        val xcrun = probe.xcrun
        val derivedData = probe.derivedData
        val run =
            probe.check(
                "'$xcrun' simctl list devices -j > devices.json && " +
                    "'$xcrun' xcodebuild -scheme Probe -destination id=\$LOOP_RESOURCE_UDID -derivedDataPath '$derivedData' " +
                    "-IDEPackageSupportDisableManifestSandbox=YES -IDEPackageSupportDisablePluginExecutionSandbox=YES build test && " +
                    "'$xcrun' simctl install \$LOOP_RESOURCE_UDID '$derivedData/Build/Products/Debug-iphonesimulator/Probe.app' && " +
                    "'$xcrun' simctl launch \$LOOP_RESOURCE_UDID dev.loop.Probe && " +
                    "'$xcrun' simctl io \$LOOP_RESOURCE_UDID screenshot '$derivedData/Logs/Test/screen.png'",
            )

        run.assertPassed()
        assertTrue(probe.udid in probe.workspace.resolve("devices.json").readText(), run.describe())
        assertEquals("Probe\n", derivedData.resolve("Build/Products/Debug-iphonesimulator/Probe.app/Info.plist").readText())
        assertTrue(derivedData.resolve("Logs/Test/screen.png").exists(), "simctl wrote no screenshot in the DerivedData path")
        assertTrue(probe.swiftpmCache.resolve("manifests/Probe.json").exists(), "xcodebuild wrote no manifest in SwiftPM's cache")
        assertEquals(
            listOf("simctl list", "xcodebuild", "simctl install", "simctl launch", "simctl io"),
            run.state
                .resolve("calls")
                .readLines()
                .map { it.split('\t').take(if (it.startsWith("simctl")) 2 else 1).joinToString(" ") },
        )
    }

    @Test
    fun `an iOS check that writes another workspace's DerivedData folder or a folder of the home fails`() {
        val otherDerivedData = probe.otherDerivedData
        val documents = probe.documents
        val run =
            probe.check(
                "'${probe.xcrun}' xcodebuild -scheme Probe -derivedDataPath '$otherDerivedData' build; " +
                    "echo planted > '$documents/planted.txt'",
            )

        run.assertDenied(
            "the writes outside the listed paths",
            // Its stat already: the profile reads no DerivedData folder but the granted one, where Xcode kept tokens.
            { it.operation.startsWith("file-") && it.target.startsWith(otherDerivedData.toString()) },
            { it.operation.startsWith("file-write") && it.target.startsWith(documents.toString()) },
        )
        assertFalse(otherDerivedData.resolve("Build").exists(), "the check built into another workspace's DerivedData folder")
        assertFalse(documents.resolve("planted.txt").exists(), "the check wrote a folder of the home")
    }
}
