package loop.resource.ios

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assumptions.abort
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.function.ThrowingSupplier
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path
import java.time.Duration.ofSeconds
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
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
        deleteTimeout: Duration = 1.minutes,
        launchdSims: (String) -> List<ProcessHandle> = { listOf(launchd.toHandle()).filter { it.isAlive } },
    ): IosBuildOutcome {
        val env = fake.environment(extra)
        val runner = runner(env, deleteTimeout, launchdSims)
        val argv = listOf("sh", "-c", script)
        return runBlocking {
            withTimeout(2.minutes) { runner.bootAndTest(fake.seed("loop-ios-test-1"), Xcrun(env), confined, argv, root) { 60_000L } }
        }
    }

    /** A runner whose folders exist on every host, as those of a Mac do not. */
    private fun runner(
        env: Map<String, String>,
        deleteTimeout: Duration,
        launchdSims: (String) -> List<ProcessHandle>,
    ) = ConfinedIosTestRunner(hostHome = root, hostEnv = env, stageRoot = root, launchdSims = launchdSims, deleteTimeout = deleteTimeout)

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
        val outcome = test("echo ran; kill -9 ${launchd.pid()}; sleep 90; touch $root/late")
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
        val found = ArrayDeque(listOf(launchd.toHandle()))
        val outcome =
            test("touch $root/ran") {
                launchd.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
                listOfNotNull(found.removeFirstOrNull())
            }
        assertStopped(outcome)
        assertFalse(root.resolve("ran").exists())
        assertEquals(emptyList(), fake.simulators())
    }

    @Test
    fun `a simulator that boots again before it is deleted loses its new launchd_sim`() {
        val again = ProcessBuilder("sleep", "60").start().also { started += it }
        val outcome =
            test("kill -9 ${launchd.pid()}; sleep 90") {
                (if (launchd.isAlive) listOf(launchd.toHandle()) else listOf(again.toHandle())).filter { it.isAlive }
            }
        assertStopped(outcome)
        assertTrue(again.waitFor(5, TimeUnit.SECONDS))
    }

    @Test
    fun `a stopped simulator Loop cannot delete in time is named`() {
        val outcome = test("kill -9 ${launchd.pid()}; sleep 90", extra = mapOf("FAKE_XCRUN_HANG" to "delete"), deleteTimeout = 5.seconds)
        assertStopped(outcome)
        assertTrue("xcrun simctl delete ${fake.simulators().single().udid}" in outcome.startError.orEmpty(), outcome.toString())
        // The hanging delete took all the time there is, so no other call follows it.
        assertEquals("delete", fake.calls().last()[1])
    }

    @Test
    fun `a cancelled run does not go on with the delete`() {
        val env = fake.environment(mapOf("FAKE_XCRUN_HANG" to "delete"))
        val udid = fake.seed("loop-ios-test-1")
        val runner = runner(env, 1.minutes) { listOf(launchd.toHandle()).filter { it.isAlive } }
        val argv = listOf("sh", "-c", "kill -9 ${launchd.pid()}; sleep 90")
        val deleting = { fake.calls().any { it.take(2) == listOf("simctl", "delete") } }
        runBlocking {
            val run = launch(Dispatchers.Default) { runner.bootAndTest(udid, Xcrun(env), true, argv, root) { 60_000L } }
            withTimeout(1.minutes) { while (!deleting()) delay(50.milliseconds) }
            run.cancelAndJoin()
        }
        // No call follows the hanging delete: the cleanup of the whole run, which this test does not start, does the rest.
        assertEquals("delete", fake.calls().last()[1])
    }

    @Test
    fun `no simulator runs a launchd_sim for an unknown UDID`() {
        assumeTrue(System.getProperty("os.name").startsWith("Mac"))
        assumePs()
        assertEquals(emptyList(), LaunchdSim.running("00000000-0000-0000-0000-000000000000"))
    }

    /** Aborts the test where `ps` cannot start: it is setuid, so no process under `sandbox-exec`, as Loop's own check, starts it. */
    private fun assumePs() {
        try {
            val ps =
                ProcessBuilder("/bin/ps")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
            started += ps
            ps.waitFor(5, TimeUnit.SECONDS)
            return
        } catch (e: IOException) {
            if ("Operation not permitted" !in e.message.orEmpty()) throw e
        }
        val why = "this process cannot run ps, as inside Loop's check sandbox"
        if (!System.getenv("CI").isNullOrBlank()) fail("$why, and CI is set: CI must run this test")
        abort<Unit>(why)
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
            |  105 /Volumes/iOS 26.5.simruntime/Contents/sbin/launchd_sim /Users/a/Library/Developer/CoreSimulator/Devices/$mine/$file
            |  107 /usr/bin/tail /x/launchd_sim /Users/a/Library/Developer/CoreSimulator/Devices/$mine/$file
            |  106 /Volumes/x/launchd_simulator /Users/a/Library/Developer/CoreSimulator/Devices/$mine/$file
            """.trimMargin()
        assertEquals(listOf(101L, 105L), LaunchdSim.pids(ps, mine))
    }

    @Test
    fun `a process with very long arguments does not slow the search`() {
        val ps = "101 /usr/bin/perl ${"/launchd_sim /".repeat(64_000)}"
        val found =
            assertTimeoutPreemptively(ofSeconds(10), ThrowingSupplier { LaunchdSim.pids(ps, "7ADCD727-B0AC-45FD-8234-698582A24514") })
        assertEquals(emptyList<Long>(), found)
    }
}
