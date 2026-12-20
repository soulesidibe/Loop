package loop.core.orchestrator

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import loop.api.AttemptId
import loop.api.AttemptLedger
import loop.api.CommentThread
import loop.api.LedgerAttempt
import loop.api.LedgerRow
import loop.api.LedgerTokens
import loop.api.PostedComment
import loop.api.ProjectId
import loop.api.Redactor
import loop.api.RiskReview
import loop.api.RiskReviewRequest
import loop.api.RiskReviewer
import loop.api.RunId
import loop.api.SecretRedactor
import loop.api.ThreadComment
import loop.core.audit.AttemptAudits
import loop.core.channel.CommentApprovals
import loop.core.channel.CommentReader
import loop.core.channel.ReaderJobs
import loop.core.log.KeyValueLog
import loop.core.merge.RiskReviewRow
import loop.core.waiting.Wait
import loop.core.workflow.AgentConfig
import loop.core.workflow.BudgetsConfig
import loop.core.workflow.ChannelConfig
import loop.core.workflow.HooksConfig
import loop.core.workflow.RetriesConfig
import loop.core.workflow.WorkflowConfig
import loop.core.workflow.WorkflowFile
import loop.core.workflow.commandRunner
import loop.core.workspace.WorkspaceManager
import loop.core.workspace.Workspaces
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * op-03: the orchestrator runs the comment channel of an unapproved `Waiting(approval)` on each tick while
 * `channel.comments` is on: it anchors a wait that has none, reads an approver's `loop:` comment after the anchor with
 * the reader of `channel.reader`, writes the reader's spend to the ledger, and delivers an approval on the next tick.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CommentApprovalOrchestratorTest {
    private val root: Path = createTempDirectory("loop-comment-approval").toRealPath()
    private val project = ProjectId("p1")
    private val github = Instant.parse("2026-12-15T10:00:00Z")
    private val anchor = PostedComment("100", github)
    private val tracker = FakeTracker(listOf(issue("t-1")))
    private val thread = mutableListOf<ThreadComment>()
    private val rows = mutableListOf<LedgerAttempt>()
    private val requests = mutableListOf<RiskReviewRequest>()
    private var answer: Result<RiskReview> = Result.success(RiskReview("""{"decision": "approve"}""", TOKENS, COST))

    private val ledger =
        object : AttemptLedger by AttemptLedger.NONE {
            override suspend fun recordAttempt(attempt: LedgerAttempt): Result<Unit> {
                rows += attempt
                return Result.success(Unit)
            }

            override suspend fun attemptRows(
                projectId: ProjectId,
                issueId: String,
            ): Result<List<LedgerRow>> = Result.success((earlier + rows).filter { it.issueId == issueId }.map { LedgerRow(it, 0, 0) })
        }

    /** Rows the ledger held before the run, such as an earlier attempt's spend. */
    private val earlier = mutableListOf<LedgerAttempt>()

    /** The lines the run logged. */
    private val logged = mutableListOf<String>()

    /** When set, each reader session waits for it before it answers. */
    private var gate: CompletableDeferred<Unit>? = null

    private val reviewer =
        RiskReviewer { request ->
            requests += request
            gate?.await()
            answer
        }

    init {
        tracker.thread =
            object : CommentThread {
                override suspend fun comments(): Result<List<ThreadComment>> = Result.success(thread.toList())

                override suspend fun tokenOwner(): Result<String> = Result.success("octocat")
            }
        var next = 200L
        tracker.posts = { PostedComment((next++).toString(), github + 1.hours) }
    }

    private fun workflow(budgets: BudgetsConfig = BudgetsConfig()): WorkflowFile =
        WorkflowFile(
            path = root.resolve("WORKFLOW.md"),
            trackerKind = "files",
            trackerDir = root.resolve(".loop/issues"),
            activeStates = listOf("todo"),
            terminalStates = listOf("done", "canceled"),
            requiredLabels = listOf("ready-for-agent"),
            workspaceRoot = root.resolve("workspaces"),
            runner = commandRunner("./agent.sh"),
            pollingIntervalMs = 1000,
            promptTemplate = "Work on {{ issue.identifier }}.",
            config =
                WorkflowConfig(
                    agent = AgentConfig(maxTurns = 1, maxRetryBackoffMs = 1000),
                    retries = RetriesConfig(maxAttempts = 5),
                    channel = ChannelConfig(comments = true, reader = "claude-haiku-4-5"),
                    budgets = budgets,
                ),
        )

    private fun TestScope.orchestrator(
        waiting: FakeWaitingIssues,
        workflow: WorkflowFile = workflow(),
        runner: FakeRunner = FakeRunner(),
    ): Orchestrator {
        var next = 0
        val clock = SchedulerClock(testScheduler)
        return Orchestrator(
            workflow = workflow,
            tracker = tracker,
            runner = runner,
            sink = FakeSink(),
            log = KeyValueLog(out = { logged += it }, clock = clock, redactor = Redactor.NONE),
            clock = clock,
            workspaces = WorkspaceManager(Workspaces(workflow.workspaceRoot), HooksConfig(), FakeHookRunner()),
            newId = { "a${++next}" },
            runId = RunId("r1"),
            projectId = project,
            launcher = root.resolve("install/bin/loop"),
            loopHome = root.resolve("home"),
            hostPath = "/usr/bin",
            parked = FakeParkedIssues(),
            redactor = SecretRedactor(),
            secretsOf = { emptyMap() },
            waiting = waiting,
            audits = AttemptAudits.ofEmptyHome(),
            attemptLedger = ledger,
            commentReaderFor = { _, model -> reviewer.takeIf { model == "claude-haiku-4-5" } },
        )
    }

    private fun waiting(anchored: Boolean): FakeWaitingIssues {
        val wait =
            Wait.approval(
                project,
                "id-t-1",
                "t-1",
                AttemptId("a0"),
                RunId("r0"),
                github,
                to = "review",
                fingerprint = "git:0123456789abcdef0123456789abcdef01234567:clean",
                state = "todo",
            )
        return FakeWaitingIssues((if (anchored) wait.anchored(anchor) else wait).toRecord())
    }

    private fun FakeWaitingIssues.approval(): Wait.Approval? = records[project.value to "id-t-1"]?.let { Wait.of(it) as? Wait.Approval }

    @Test
    fun `an approver's loop comment approves the wait, the reader's spend is in the ledger, and the next tick delivers`() =
        runTest {
            val store = waiting(anchored = true)
            thread += ThreadComment("101", "octocat", github + 1.hours, github + 1.hours, "loop: looks good, merge it")
            val orchestrator = orchestrator(store)

            orchestrator.tick()

            assertEquals("octocat", store.approval()?.approvedBy)
            val request = requests.single()
            assertFalse(request.tools)
            assertEquals("claude-haiku-4-5", request.model)
            val row = rows.single()
            assertEquals(RiskReviewRow.RUNNER, row.setup.runner)
            assertEquals(RiskReviewRow.READER_REASON, row.reason)
            assertEquals("claude-haiku-4-5", row.setup.model)
            assertEquals(TOKENS, row.tokens)
            assertEquals(COST, row.costUsd)
            assertEquals("id-t-1", row.issueId)
            assertTrue(
                tracker.comments
                    .single()
                    .second.text
                    .contains("comment 101"),
                tracker.comments.toString(),
            )

            advanceTimeBy(1_000)
            orchestrator.tick()

            assertEquals(listOf("id-t-1" to "review"), tracker.moves)
        }

    @Test
    fun `a reader that fails leaves the comment unread, its spend still in the ledger, and the next tick reads it again`() =
        runTest {
            val store = waiting(anchored = true)
            thread += ThreadComment("101", "octocat", github + 1.hours, github + 1.hours, "loop: looks good, merge it")
            answer = Result.failure(IOException("rate limited"))
            val orchestrator = orchestrator(store)

            orchestrator.tick()

            assertFalse(store.approval()!!.approved)
            assertTrue(store.approval()!!.commentsRead.isEmpty())
            assertEquals(listOf("failed"), rows.map { it.outcome })
            assertTrue(tracker.comments.isEmpty())

            answer = Result.success(RiskReview("""{"decision": "approve"}""", TOKENS, COST))
            // Loop-469: the next tick within the backoff starts no session.
            advanceTimeBy(1_000)
            orchestrator.tick()
            assertFalse(store.approval()!!.approved)
            assertEquals(1, requests.size)

            advanceTimeBy(ReaderJobs.BACKOFF.inWholeMilliseconds)
            orchestrator.tick()

            assertTrue(store.approval()!!.approved)
            assertEquals(listOf("failed", "succeeded"), rows.map { it.outcome })
        }

    @Test
    fun `Loop-469 a reader that keeps failing backs off, twice as long each time, then holds the comment with one warning`() =
        runTest {
            val store = waiting(anchored = true)
            thread += ThreadComment("101", "octocat", github + 1.hours, github + 1.hours, "loop: looks good, merge it")
            answer = Result.failure(IOException("rate limited"))
            val orchestrator = orchestrator(store)

            // Six hours of ticks 30 seconds apart: 720 ticks, never 720 sessions.
            repeat(720) {
                orchestrator.tick()
                advanceTimeBy(30_000)
            }

            assertEquals(ReaderJobs.TRIES_MAX, requests.size)
            assertEquals(List(ReaderJobs.TRIES_MAX) { "failed" }, rows.map { it.outcome })
            assertFalse(store.approval()!!.approved)
            assertTrue(store.approval()!!.commentsRead.isEmpty())
            assertEquals(1, logged.count { "stops reading comment 101" in it }, logged.joinToString("\n"))
            assertEquals(ReaderJobs.TRIES_MAX - 1, logged.count { "Loop tries again in" in it }, logged.joinToString("\n"))
        }

    @Test
    fun `Loop-469 a spend budget used up starts no reader session, and says so once`() =
        runTest {
            val store = waiting(anchored = true)
            thread += ThreadComment("101", "octocat", github + 1.hours, github + 1.hours, "loop: looks good, merge it")
            earlier += spent("id-t-1", costUsd = 2.0)
            val orchestrator = orchestrator(store, workflow(BudgetsConfig(perIssueUsd = 1.0)))

            repeat(3) {
                orchestrator.tick()
                advanceTimeBy(30_000)
            }

            assertTrue(requests.isEmpty())
            assertTrue(rows.isEmpty())
            assertFalse(store.approval()!!.approved)
            assertTrue(store.approval()!!.commentsRead.isEmpty())
            assertEquals(1, logged.count { "spend budget" in it && "comment 101" in it }, logged.joinToString("\n"))
        }

    @Test
    fun `Loop-469 a slow reader runs beside the run's ticks, which go on to dispatch and read again, and its decision lands after`() =
        runTest {
            val store = waiting(anchored = true)
            thread += ThreadComment("101", "octocat", github + 1.hours, github + 1.hours, "loop: looks good, merge it")
            tracker.issues += issue("t-2")
            gate = CompletableDeferred()
            val runner = FakeRunner()
            val orchestrator = orchestrator(store, runner = runner)

            val run = launch { orchestrator.runUntilCancelled() }
            eventually { requests.size == 1 }
            val readsBefore = store.reads
            advanceTimeBy(5_000)
            runCurrent()

            // The tick did not wait for the reader: the candidate was dispatched and later ticks read the waits again.
            assertTrue("t-2" in runner.calls.map { it.first.issue.identifier }, runner.calls.toString())
            assertTrue(store.reads >= readsBefore + 3, "${store.reads} reads, $readsBefore before")
            assertEquals(1, requests.size, "one session for the comment, never a second one while it runs")
            assertFalse(store.approval()!!.approved)

            gate!!.complete(Unit)
            eventually { store.approval()?.approved == true }
            run.cancel()

            assertEquals("octocat", store.approval()?.approvedBy)
            assertEquals(listOf("succeeded"), rows.filter { it.reason == RiskReviewRow.READER_REASON }.map { it.outcome })
        }

    @Test
    fun `Loop-469 the startup cleanup deletes the reader folders a killed run left, never a newer one or another folder`() =
        runTest {
            val root = workflow().workspaceRoot
            val stale = Files.createDirectories(root.resolve("${CommentReader.FOLDER_PREFIX}stale"))
            Files.writeString(stale.resolve("note"), "left behind")
            val fresh = Files.createDirectories(root.resolve("${CommentReader.FOLDER_PREFIX}fresh"))
            val other = Files.createDirectories(root.resolve("notes"))
            val orchestrator = orchestrator(waiting(anchored = true))
            val now = SchedulerClock(testScheduler).now()
            Files.setLastModifiedTime(stale, FileTime.fromMillis((now - 1.hours).toEpochMilliseconds()))
            Files.setLastModifiedTime(fresh, FileTime.fromMillis(now.toEpochMilliseconds()))
            Files.setLastModifiedTime(other, FileTime.fromMillis((now - 1.hours).toEpochMilliseconds()))

            orchestrator.removeTerminalWorkspaces()

            assertFalse(stale.exists())
            assertTrue(fresh.exists())
            assertTrue(other.exists())
        }

    /** Advances the run until [done], the reader's folder being made on a thread of its own. */
    private suspend fun TestScope.eventually(done: () -> Boolean) {
        repeat(200) {
            if (done()) return
            Thread.sleep(5)
            advanceTimeBy(100)
            runCurrent()
        }
        assertTrue(done(), "never happened")
    }

    private fun spent(
        issueId: String,
        costUsd: Double,
    ): LedgerAttempt =
        LedgerAttempt(
            projectId = project,
            runId = RunId("r0"),
            issueId = issueId,
            identifier = "t-1",
            attemptId = AttemptId("a0"),
            setup = LedgerMeter.setupOf(workflow()),
            startedAt = github,
            finishedAt = github,
            outcome = "succeeded",
            reason = null,
            turns = 1,
            issueState = "todo",
            tokens = null,
            costUsd = costUsd,
            checks = null,
            guards = null,
            verdict = null,
        )

    @Test
    fun `a wait with no anchor gets one that says how to answer, and reads no comment on that tick`() =
        runTest {
            val store = waiting(anchored = false)
            thread += ThreadComment("201", "octocat", github + 2.hours, github + 2.hours, "loop: looks good, merge it")
            val orchestrator = orchestrator(store)

            orchestrator.tick()

            val posted =
                tracker.comments
                    .single()
                    .second.text
            assertTrue(posted.contains(CommentApprovals.HOW_TO_ANSWER), posted)
            assertTrue(posted.contains("0123456789abcdef0123456789abcdef01234567"), posted)
            assertNotNull(store.approval()?.anchor)
            assertTrue(requests.isEmpty())

            advanceTimeBy(1_000)
            orchestrator.tick()

            assertTrue(store.approval()!!.approved)
        }

    @Test
    fun `Loop-560 an approver's send back comment on a merge wait whose merge is not called sends it back before the merge`() =
        runTest {
            val merge =
                Wait
                    .approval(
                        project,
                        "id-t-1",
                        "t-1",
                        AttemptId("a0"),
                        RunId("r0"),
                        github,
                        to = "review",
                        fingerprint = "git:0123456789abcdef0123456789abcdef01234567:clean",
                        pullRequest = PULL_REQUEST,
                        state = "todo",
                        approvedBy = "octocat",
                        approvedAt = github,
                    ).anchored(anchor)
                    .merging(31, PULL_REQUEST, github)
            val store = FakeWaitingIssues(merge.toRecord())
            thread += ThreadComment("101", "octocat", github + 1.hours, github + 1.hours, "loop: rename the button first")
            answer = Result.success(RiskReview("""{"decision": "send_back"}""", TOKENS, COST))
            val runner = FakeRunner()
            val template = "Work on {{ issue.identifier }}.{% if loop.verify_findings %}\nFindings: {{ loop.verify_findings }}{% endif %}"
            val orchestrator = orchestrator(store, workflow().copy(promptTemplate = template), runner)

            orchestrator.tick()

            // The send back ended the merge wait before the queue ran, and the issue was dispatched with the reason.
            assertEquals(1, requests.size)
            assertTrue(store.records.isEmpty(), store.records.toString())
            assertEquals("Work on t-1.\nFindings: Sent back by octocat: rename the button first", runner.calls.single().second)
            assertTrue(
                tracker.comments.any { it.second.text.contains("sent the result back with comment 101") },
                tracker.comments.toString(),
            )
            assertTrue(logged.any { it.contains("sent the result back with a comment before its merge") }, logged.toString())
        }

    private companion object {
        const val PULL_REQUEST = "https://github.com/octocat/Hello-World/pull/31"
        val TOKENS = LedgerTokens(input = 900, output = 12, cacheRead = 0, cacheCreation = 0)
        const val COST = 0.0011
    }
}
