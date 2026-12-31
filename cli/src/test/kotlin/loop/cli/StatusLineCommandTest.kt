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
import loop.core.operator.OperatorView
import loop.core.trackers.IssueIdDisplay
import loop.core.workflow.BudgetsConfig
import loop.store.SqliteEventStore
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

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

    // The name is the one op-06 gave this test. Since op-17 a missing store no longer fails: the line is the empty one,
    // exit 0, as loop operator mcp --all answers, and the store is still not created.
    @Test
    fun `a missing store fails with exit 3 and is not created`() {
        fixture.writeWorkflow()
        val storeFile = fixture.loopHome.resolve(SqliteEventStore.FILE_NAME)
        assertFalse(Files.exists(storeFile))

        val result = fixture.inProcess("status", "--line", fixture.workflow.toString())

        assertEquals(0, result.exitCode, result.toString())
        assertEquals("Loop: no run, 0 waiting for you, \$0.00 today", result.stdout.trimEnd(), result.toString())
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

    @Test
    fun `op-17 --all sums what runs, what waits for you and the spend of every project under LOOP_HOME, reading no workflow`() {
        // A project quiet for 30 days with a wait still open counts, with its wait; one with nothing waiting does not.
        OtherProject.seedStale(fixture)
        seed()
        OtherProject.seed(fixture)
        val before = dump()
        val ours = holdRunFile()
        val other = OtherProject.holdRunFile(fixture)
        try {
            val result = fixture.inProcess("status", "--line", "--all")

            assertEquals(0, result.exitCode, result.toString())
            // t-4 and o-1 run; t-2, the request of t-4, o-2 and s-2 wait for you; 50 and 25 cents were spent.
            assertEquals("Loop, 3 active projects: 2 running, 4 waiting for you, \$0.75 today", result.stdout.trimEnd(), result.toString())
        } finally {
            other.release()
            ours.release()
        }
        assertEquals(before, dump(), "loop status --line --all wrote to the store")

        // Without a live run in either project, nothing runs, and the machine day budget is the one the line shows.
        fixture.loopHome
            .resolve("config.yaml")
            .toFile()
            .writeText("machine:\n  per_day_usd: 5\n")
        val idle = fixture.inProcess("status", "--line", "--all")
        assertEquals("Loop, 3 active projects: no run, 4 waiting for you, \$0.75 of \$5.00 today", idle.stdout.trimEnd(), idle.toString())
    }

    @Test
    fun `op-17 --all on a Loop home with no store gives the empty line with exit 0 and creates nothing`() {
        val result = fixture.inProcess("status", "--line", "--all")

        assertEquals(0, result.exitCode, result.toString())
        assertEquals("Loop, 0 active projects: no run, 0 waiting for you, \$0.00 today", result.stdout.trimEnd(), result.toString())
        assertFalse(Files.exists(fixture.loopHome.resolve(SqliteEventStore.FILE_NAME)), "loop status --line --all created the store")
    }

    @Test
    fun `op-17 --all takes no workflow, and only goes with --line`() {
        fixture.writeWorkflow()

        val withWorkflow = fixture.inProcess("status", "--line", "--all", fixture.workflow.toString())
        assertEquals(2, withWorkflow.exitCode, withWorkflow.toString())
        assertTrue("--all" in withWorkflow.stderr, withWorkflow.toString())

        val withoutLine = fixture.inProcess("status", "--all", fixture.workflow.toString())
        assertEquals(2, withoutLine.exitCode, withoutLine.toString())
        assertTrue("--all" in withoutLine.stderr, withoutLine.toString())
    }

    /** Writes the status snapshot of the run [runId] counted [secondsAgo] seconds ago, with the line [line]. */
    private fun writeSnapshot(
        line: String,
        runId: String = LoopFixture.RUN_ID,
        secondsAgo: Int = 1,
    ) {
        val snapshot =
            StatusSnapshot(
                runId = runId,
                ts = (Clock.System.now() - secondsAgo.seconds).toString(),
                running = 7,
                waiting = 0,
                approvalRequests = 0,
                spendUsd = 1.0,
                budgetUsd = null,
                line = line,
            )
        StatusSnapshots.write(RunFiles(fixture.loopHome, project).statusFile, snapshot)
    }

    @Test
    fun `a fresh snapshot of the live run gives the line without opening the store`() {
        fixture.writeWorkflow()
        val lock = holdRunFile()
        try {
            writeSnapshot("Loop: 7 running, 0 waiting for you, \$1.00 today")

            val result = fixture.inProcess("status", "--line", fixture.workflow.toString())

            assertEquals(0, result.exitCode, result.toString())
            assertEquals("Loop: 7 running, 0 waiting for you, \$1.00 today", result.stdout.trimEnd(), result.toString())
            assertFalse(Files.exists(fixture.loopHome.resolve(SqliteEventStore.FILE_NAME)), "the store was opened")
        } finally {
            lock.release()
        }
        assertFalse(Files.exists(RunFiles(fixture.loopHome, project).statusFile), "the end of the run removes the snapshot")
    }

    @Test
    fun `a live loop run keeps its status snapshot, the line reads it, and the stop removes it`() {
        UnixSockets.assumeConnect()
        fixture.writeWorkflow()
        fixture.agentScript.toFile().writeText("#!/bin/sh\nsleep 60\n")
        fixture.agentScript.makeExecutable()
        fixture.issue("s-run")
        val statusFile = RunFiles(fixture.loopHome, project).statusFile
        val running = fixture.start("run", fixture.workflow.toString())
        try {
            val deadline = System.nanoTime() + 90_000_000_000L
            var last: String? = null
            while (System.nanoTime() < deadline) {
                last = if (Files.exists(statusFile)) Files.readString(statusFile) else null
                if (last != null && "\"running\":1" in last) break
                Thread.sleep(300)
            }
            assertTrue(
                last != null && "\"running\":1" in last,
                "no snapshot of the running attempt: $last\n${running.stdoutSoFar()}\n${running.stderrSoFar()}",
            )
            assertTrue("\"line\":\"Loop: 1 running, 0 waiting for you, \$0.00 today\"" in last, last)

            val line = fixture.inProcess("status", "--line", fixture.workflow.toString())
            assertEquals("Loop: 1 running, 0 waiting for you, \$0.00 today", line.stdout.trimEnd(), line.toString())

            val stop = fixture.loop("stop", fixture.workflow.toString())
            assertEquals(0, stop.exitCode, stop.toString())
            assertEquals(0, running.await().exitCode)
            assertFalse(Files.exists(statusFile), "the stop left the snapshot")
        } finally {
            running.process.descendants().forEach { it.destroyForcibly() }
            running.process.destroyForcibly()
            running.process.waitFor()
        }
    }

    @Test
    fun `a stale snapshot, one of another run, or one with no live run falls back to the store read only`() {
        seed()
        val store = "Loop: 1 running, 2 waiting for you, \$0.50 of \$2.00 today"
        val lock = holdRunFile()
        try {
            writeSnapshot("Loop: stale", secondsAgo = 300)
            assertEquals(store, fixture.inProcess("status", "--line", fixture.workflow.toString()).stdout.trimEnd())

            writeSnapshot("Loop: another run", runId = "5b2f0c3d-0000-4000-8000-000000000002")
            assertEquals(store, fixture.inProcess("status", "--line", fixture.workflow.toString()).stdout.trimEnd())
        } finally {
            lock.release()
        }

        // A run that crashed leaves its snapshot, but no live run reads it.
        writeSnapshot("Loop: crashed run")
        val result = fixture.inProcess("status", "--line", fixture.workflow.toString())
        assertEquals(0, result.exitCode, result.toString())
        assertEquals("Loop: no run, 2 waiting for you, \$0.50 of \$2.00 today", result.stdout.trimEnd())
    }

    @Test
    fun `the snapshot's line goes through the project's redactor`() {
        val secret = "Lp7secretQ93xZ0vK2mN5"
        fixture.writeWorkflow()
        val text = fixture.workflow.toFile().readText()
        fixture.workflow.toFile().writeText(text.replace("  kind: files\n", "  kind: files\n  provider:\n    token: \$LOOP_TEST_SECRET\n"))
        val lock = holdRunFile()
        try {
            writeSnapshot("Loop: 1 running, $secret")

            val result = fixture.inProcess("status", "--line", fixture.workflow.toString(), env = mapOf("LOOP_TEST_SECRET" to secret))

            assertEquals(0, result.exitCode, result.toString())
            assertEquals("Loop: 1 running, [redacted:LOOP_TEST_SECRET]", result.stdout.trimEnd(), result.toString())
        } finally {
            lock.release()
        }
    }

    /**
     * op-15: a store of 20,000 events and 600 attempts over 10 runs, most of them turns and usage of the older runs. Once
     * the store is open, the line and the status of the read model take well under 100 ms.
     */
    @Test
    fun `on a large store the line and the status of the live run read in well under 100 ms`() {
        fixture.writeWorkflow(extra = "budgets:\n  per_day_usd: 20.0")
        SqliteEventStore.open(fixture.loopHome, fixture.projectDir, Redactor.NONE).getOrThrow().close()
        val now = Clock.System.now()
        val runs = (1..RUNS).map { "run-$it" }
        DriverManager.getConnection("jdbc:sqlite:${fixture.loopHome.resolve(SqliteEventStore.FILE_NAME)}").use { c ->
            c.autoCommit = false
            c
                .prepareStatement(
                    "INSERT INTO events (ts, run_id, project_id, issue_id, issue_identifier, attempt_id, kind, data) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                ).use { st ->
                    var n = 0
                    runs.forEachIndexed { r, run ->
                        repeat(ATTEMPTS_PER_RUN) { a ->
                            val issue = "t-$a"
                            val attempt = "$run-attempt-$a"
                            val kinds =
                                listOf("attempt_started") + List(EVENTS_PER_ATTEMPT - 2) { if (it % 2 == 0) "turn_started" else "usage" } +
                                    // The live run, the last, keeps its attempts of even issues running.
                                    if (r == runs.lastIndex && a % 2 == 0) listOf("context_usage") else listOf("attempt_finished")
                            kinds.forEach { kind ->
                                st.setString(1, (now - (RUNS - r).hours + (n++ % 1000).seconds).toString())
                                st.setString(2, run)
                                st.setString(3, project.value)
                                st.setString(4, issue)
                                st.setString(5, issue)
                                st.setString(6, attempt)
                                st.setString(7, kind)
                                st.setString(8, if (kind == "usage") """{"attempt_tokens":"100","total_cost_usd":"0.01"}""" else "{}")
                                st.addBatch()
                            }
                        }
                    }
                    st.executeBatch()
                }
            c.commit()
        }
        SqliteEventStore.open(fixture.loopHome, fixture.projectDir, Redactor.NONE).getOrThrow().use { store ->
            runBlocking {
                runs.forEach { run ->
                    repeat(ATTEMPTS_PER_RUN) { a ->
                        store.recordAttempt(ledgerAttempt("$run-attempt-$a", "t-$a", now - 1.hours, 0.01)).getOrThrow()
                    }
                }
            }
        }
        assertTrue(
            fixture
                .query("SELECT COUNT(*) AS n FROM events")
                .single()
                .getValue("n")!!
                .toInt() >= 20_000,
        )
        assertTrue(
            fixture
                .query("SELECT COUNT(*) AS n FROM attempts")
                .single()
                .getValue("n")!!
                .toInt() >= 500,
        )

        SqliteEventStore.openReadOnly(fixture.loopHome, Redactor.NONE).getOrThrow().use { store ->
            val view =
                OperatorView(
                    StoreReads(store),
                    project,
                    IssueIdDisplay("default", listOf("default"), namespaced = false),
                    RunId(runs.last()),
                    BudgetsConfig(perDayUsd = 20.0),
                    null,
                )
            val line = runBlocking { view.line().getOrThrow() }
            assertTrue(line.startsWith("Loop: ${ATTEMPTS_PER_RUN / 2} running, "), line)

            val lineMs = bestOf { runBlocking { view.line().getOrThrow() } }
            val statusMs = bestOf { runBlocking { view.status().getOrThrow() } }

            println("op-15 large store: line $lineMs ms, status $statusMs ms")
            assertTrue(lineMs < 100, "line took $lineMs ms")
            assertTrue(statusMs < 100, "status took $statusMs ms")
        }
    }

    /** The fastest of five timed runs of [block], after two that warm the JVM up, in milliseconds. */
    private fun bestOf(block: () -> Unit): Long {
        repeat(2) { block() }
        return (1..5).minOf { measureTimeMillis(block) }
    }

    private fun ledgerAttempt(
        attemptId: String,
        issue: String,
        finishedAt: Instant,
        costUsd: Double,
    ) = LedgerAttempt(
        projectId = project,
        runId = RunId(LoopFixture.RUN_ID),
        issueId = issue,
        identifier = issue,
        attemptId = AttemptId(attemptId),
        setup = LedgerSetup("files", null, "command", null, "t".repeat(64), null),
        startedAt = finishedAt - 1.hours,
        finishedAt = finishedAt,
        outcome = "succeeded",
        reason = null,
        turns = 1,
        issueState = "review",
        tokens = LedgerTokens(1000, 200, 0, 0),
        costUsd = costUsd,
        checks = null,
        guards = null,
        verdict = null,
    )

    private companion object {
        const val RUNS = 10
        const val ATTEMPTS_PER_RUN = 60
        const val EVENTS_PER_ATTEMPT = 34
        const val T1_ATTEMPT = "a1000000-0000-4000-8000-000000000000"
        const val T2_ATTEMPT = "a2000000-0000-4000-8000-000000000000"
        const val T4_ATTEMPT = "a4000000-0000-4000-8000-000000000000"
    }
}
