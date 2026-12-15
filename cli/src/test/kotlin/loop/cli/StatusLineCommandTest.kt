package loop.cli

import kotlinx.coroutines.runBlocking
import loop.api.AttemptId
import loop.api.LedgerAttempt
import loop.api.LedgerSetup
import loop.api.LedgerTokens
import loop.api.ProjectId
import loop.api.Redactor
import loop.api.RunId
import loop.api.WaitReason
import loop.api.WaitingIssue
import loop.store.SqliteEventStore
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours

/**
 * `loop status --line` (op-06): one line for the Claude Code status line, read from the store only, end to end through
 * the installed launcher.
 */
class StatusLineCommandTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    private val project by lazy { ProjectId(fixture.projectId()) }

    /**
     * t-1 finished and spent 50 cents, t-2 waits for approval, t-4 runs in the live run with a pending mid-run request,
     * and the project's day budget is 2 dollars.
     */
    private fun seed() {
        val now = Clock.System.now()
        fixture.writeWorkflow(extra = "budgets:\n  per_day_usd: 2.0")
        fixture.seed(
            fixture.attemptStarted(T1_ATTEMPT, "t-1"),
            fixture.attemptFinished(T1_ATTEMPT, "t-1"),
            fixture.attemptStarted(T4_ATTEMPT, "t-4"),
            fixture.approvalRequested("req-1", T4_ATTEMPT, "t-4"),
        )
        SqliteEventStore.open(fixture.loopHome, fixture.projectDir, Redactor.NONE).getOrThrow().use { store ->
            runBlocking {
                store
                    .startWaiting(
                        WaitingIssue(
                            projectId = project,
                            issueId = "t-2",
                            identifier = "t-2",
                            reason = WaitReason.Approval,
                            attemptId = AttemptId(T2_ATTEMPT),
                            runId = RunId(LoopFixture.RUN_ID),
                            since = now - 1.hours,
                        ),
                    ).getOrThrow()
                store
                    .recordAttempt(
                        LedgerAttempt(
                            projectId = project,
                            runId = RunId(LoopFixture.RUN_ID),
                            issueId = "t-1",
                            identifier = "t-1",
                            attemptId = AttemptId(T1_ATTEMPT),
                            setup = LedgerSetup("files", null, "command", null, "t".repeat(64), null),
                            startedAt = now - 2.hours,
                            finishedAt = now - 1.hours,
                            outcome = "succeeded",
                            reason = null,
                            turns = 1,
                            issueState = "review",
                            tokens = LedgerTokens(1000, 200, 0, 0),
                            costUsd = 0.5,
                            checks = null,
                            guards = null,
                            verdict = null,
                        ),
                    ).getOrThrow()
            }
        }
    }

    private fun holdRunFile(): RunLock {
        val acquired = RunFiles(fixture.loopHome, project).acquire(RunRecord.ofCurrentProcess(LoopFixture.RUN_ID, fixture.workflow))
        return (acquired as? RunFiles.Acquired.Held)?.lock ?: fail("the run file is busy: $acquired")
    }

    /** Every row of every table of the store, as text, to compare before and after. */
    private fun dump(): Map<String, List<Map<String, String?>>> =
        fixture
            .query("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name")
            .map { it.getValue("name")!! }
            .associateWith { table -> fixture.query("SELECT * FROM \"$table\"") }

    @Test
    fun `it prints one line with what runs, what waits for you and the spend today, and writes nothing`() {
        seed()
        val before = dump()
        val lock = holdRunFile()
        try {
            val result = fixture.loop("status", "--line", fixture.workflow.toString())

            assertEquals(0, result.exitCode, result.toString())
            // The approval wait of t-2 and the mid-run request of t-4 wait for you.
            assertEquals("Loop: 1 running, 2 waiting for you, \$0.50 of \$2.00 today\n", result.stdout, result.toString())
            assertEquals("", result.stderr, result.toString())
        } finally {
            lock.release()
        }
        assertEquals(before, dump(), "loop status --line wrote to the store")
    }

    @Test
    fun `with no live run it says no run, and it runs inside an attempt like loop status`() {
        seed()

        val result = fixture.inProcess("status", "--line", fixture.workflow.toString(), env = mapOf("LOOP_ATTEMPT_ID" to T4_ATTEMPT))

        assertEquals(0, result.exitCode, result.toString())
        assertEquals("Loop: no run, 2 waiting for you, \$0.50 of \$2.00 today", result.stdout.trimEnd())
    }

    @Test
    fun `a missing store fails with exit 3 and is not created`() {
        fixture.writeWorkflow()
        val storeFile = fixture.loopHome.resolve(SqliteEventStore.FILE_NAME)
        assertFalse(Files.exists(storeFile))

        val result = fixture.inProcess("status", "--line", fixture.workflow.toString())

        assertEquals(3, result.exitCode, result.toString())
        assertEquals("", result.stdout, result.toString())
        assertTrue(result.stderr.startsWith("loop status: cannot open the store at $storeFile"), result.toString())
        assertFalse(Files.exists(storeFile), "loop status --line created the store")
    }

    @Test
    fun `--line takes neither --full-ids nor --live-runs`() {
        fixture.writeWorkflow()

        listOf("--full-ids", "--live-runs").forEach { flag ->
            val result = fixture.inProcess("status", "--line", flag)

            assertEquals(2, result.exitCode, result.toString())
            assertTrue("--line" in result.stderr, result.toString())
        }
    }

    private companion object {
        const val T1_ATTEMPT = "a1000000-0000-4000-8000-000000000000"
        const val T2_ATTEMPT = "a2000000-0000-4000-8000-000000000000"
        const val T4_ATTEMPT = "a4000000-0000-4000-8000-000000000000"
    }
}
