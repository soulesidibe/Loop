package loop.resource.ios

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The run of the tests ends with the `launchd_sim` Loop confined: a simulator booted again has no profile. */
class SimulatorWatchTest {
    @TempDir
    lateinit var root: Path

    private val started = mutableListOf<Process>()
    private val fake by lazy { FakeXcrun(root.resolve("fake").createDirectories()) }

    /** Stands for the `launchd_sim` of the simulator. */
    private val launchd by lazy { ProcessBuilder("sleep", "60").start().also { started += it } }

    @AfterEach
    fun stop() = started.forEach { it.destroyForcibly() }

    private fun test(
        script: String,
        confined: Boolean = true,
        extra: Map<String, String> = emptyMap(),
        launchdSims: (String) -> List<ProcessHandle> = { listOf(launchd.toHandle()).filter { it.isAlive } },
    ): IosBuildOutcome {
        val env = fake.environment(extra)
        val runner = ConfinedIosTestRunner(hostHome = root, hostEnv = env, launchdSims = launchdSims)
        val argv = listOf("sh", "-c", script)
        return runBlocking {
            withTimeout(30.seconds) { runner.bootAndTest(fake.seed("loop-ios-test-1"), Xcrun(env), confined, argv, root) { 20_000L } }
        }
    }

    private fun assertStopped(outcome: IosBuildOutcome) {
        assertTrue("the simulator stopped" in outcome.startError.orEmpty(), outcome.toString())
        // An exit code of 0 would pass the check, whatever the start error says.
        assertNull(outcome.exitCode)
        assertFalse(outcome.timedOut)
    }

    @Test
    fun `a run whose simulator keeps its launchd_sim gives the result of the tests`() {
        val outcome = test("echo ran; exit 65")
        assertEquals(IosBuildOutcome(65, "ran\n"), outcome)
        assertEquals("Booted", fake.simulators().single().state)
    }

    @Test
    fun `the end of launchd_sim stops the tests and deletes the simulator`() {
        val outcome = test("echo ran; kill -9 ${launchd.pid()}; sleep 25; touch $root/late")
        assertStopped(outcome)
        assertTrue("ran" in outcome.output, outcome.toString())
        assertFalse(root.resolve("late").exists())
        assertEquals(emptyList(), fake.simulators())
    }

    @Test
    fun `tests that pass after the end of launchd_sim do not count`() {
        val outcome = test("kill -9 ${launchd.pid()}; exit 0")
        assertStopped(outcome)
        assertEquals(emptyList(), fake.simulators())
    }

    @Test
    fun `no test runs unless the simulator has exactly one launchd_sim`() {
        val two = { _: String -> listOf(launchd.toHandle(), ProcessHandle.current()) }
        for (found in listOf({ _: String -> emptyList() }, two)) {
            // The runner gives any failure before the tests as the start error of the check.
            val failure = assertFailsWith<IOException> { test("touch $root/ran", launchdSims = found) }
            assertTrue("launchd_sim" in failure.message.orEmpty(), failure.toString())
            assertFalse(root.resolve("ran").exists())
        }
    }

    @Test
    fun `a launchd_sim that ends while the simulator boots starts no test`() {
        val outcome =
            test("touch $root/ran") {
                launchd.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
                listOf(launchd.toHandle())
            }
        assertStopped(outcome)
        assertFalse(root.resolve("ran").exists())
    }

    @Test
    fun `a simulator that boots again before it is deleted loses its new launchd_sim`() {
        val again = ProcessBuilder("sleep", "60").start().also { started += it }
        val outcome =
            test("kill -9 ${launchd.pid()}; sleep 25") {
                (if (launchd.isAlive) listOf(launchd.toHandle()) else listOf(again.toHandle())).filter { it.isAlive }
            }
        assertStopped(outcome)
        assertTrue(again.waitFor(5, TimeUnit.SECONDS))
    }

    @Test
    fun `a stopped simulator Loop cannot delete is named`() {
        val outcome = test("kill -9 ${launchd.pid()}; sleep 25", extra = mapOf("FAKE_XCRUN_FAIL" to "delete"))
        assertStopped(outcome)
        assertTrue("xcrun simctl delete ${fake.simulators().single().udid}" in outcome.startError.orEmpty(), outcome.toString())
    }

    @Test
    fun `an unconfined run looks for no launchd_sim`() {
        val outcome = test("exit 0", confined = false) { error("looked for launchd_sim") }
        assertEquals(IosBuildOutcome(0, ""), outcome)
    }

    @Test
    fun `only the launchd_sim lines of the simulator count`() {
        val mine = "7ADCD727-B0AC-45FD-8234-698582A24514"
        val file = "data/var/run/launchd_bootstrap.plist"
        val ps =
            """
            |  101 launchd_sim /Users/a/Library/Developer/CoreSimulator/Devices/$mine/$file
            |  102 launchd_sim /Users/a/Library/Developer/CoreSimulator/Devices/11111111-B0AC-45FD-8234-698582A24514/$file
            |  103 grep launchd_sim /Users/a/Library/Developer/CoreSimulator/Devices/$mine/$file
            |  104 /Users/a/Devices/$mine/data/Containers/App.app/App
            |12345 /runtime root/launchd
            """.trimMargin()
        assertEquals(listOf(101L), LaunchdSim.pids(ps, mine))
    }
}
