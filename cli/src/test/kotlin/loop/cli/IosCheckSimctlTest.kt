package loop.cli

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import java.util.concurrent.TimeUnit
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * m5-26, story 154: the real `simctl` of Xcode as an iOS check under a real `sandbox-exec` ([IosCheckProbe]). It reaches
 * CoreSimulator, which can hang on the Intel CI runner (#216), so it is not a `*SeatbeltTest` and the per push seatbelt
 * job, which runs only those, never picks it up: it runs in the nightly simulator workflow, named by its class. It boots
 * no simulator. Skips on a machine with no Xcode, off macOS and inside an outer sandbox, and fails instead of the last
 * two when `LOOP_SEATBELT_REQUIRED` is set.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(FailuresOnConsole::class)
class IosCheckSimctlTest {
    private lateinit var probe: IosCheckProbe

    @BeforeAll
    fun setUp() {
        probe = IosCheckProbe.start(IosCheckSimctlTest::class.java)
    }

    @AfterAll
    fun tearDown() {
        if (::probe.isInitialized) probe.close()
    }

    @Test
    fun `simctl of the real Xcode lists the simulators under the iOS check profile, and is denied CoreSimulator without the resource`() {
        val simctl = ProcessBuilder("/usr/bin/xcrun", "--find", "simctl").redirectErrorStream(true).start()
        assumeTrue(simctl.waitFor(30, TimeUnit.SECONDS) && simctl.exitValue() == 0, "no Xcode with simctl on this machine")

        val held = probe.check("xcrun simctl list devices -j > real-devices.json")
        val plain = probe.check("xcrun simctl list devices -j", resource = null)

        held.assertPassed()
        assertTrue("\"devices\"" in probe.workspace.resolve("real-devices.json").readText(), held.describe())
        plain.assertDenied(
            "simctl in a check holding no resource",
            { it.operation == "mach-lookup" && it.target.startsWith("com.apple.CoreSimulator.CoreSimulatorService") },
        )
    }
}
