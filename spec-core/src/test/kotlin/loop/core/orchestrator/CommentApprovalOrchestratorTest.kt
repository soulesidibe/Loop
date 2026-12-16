package loop.core.orchestrator

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import loop.api.AttemptId
import loop.api.AttemptLedger
import loop.api.CommentThread
import loop.api.LedgerAttempt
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
import loop.core.log.KeyValueLog
import loop.core.merge.RiskReviewRow
import loop.core.waiting.Wait
import loop.core.workflow.AgentConfig
import loop.core.workflow.ChannelConfig
import loop.core.workflow.HooksConfig
import loop.core.workflow.RetriesConfig
import loop.core.workflow.WorkflowConfig
import loop.core.workflow.WorkflowFile
import loop.core.workflow.commandRunner
import loop.core.workspace.WorkspaceManager
import loop.core.workspace.Workspaces
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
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
        }

    private val reviewer =
        RiskReviewer { request ->
            requests += request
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

    private fun workflow(): WorkflowFile =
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
                ),
        )

    private fun TestScope.orchestrator(waiting: FakeWaitingIssues): Orchestrator {
        var next = 0
        val clock = SchedulerClock(testScheduler)
        val workflow = workflow()
        return Orchestrator(
            workflow = workflow,
            tracker = tracker,
            runner = FakeRunner(),
            sink = FakeSink(),
            log = KeyValueLog(out = {}, clock = clock, redactor = Redactor.NONE),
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
            advanceTimeBy(1_000)
            orchestrator.tick()

            assertTrue(store.approval()!!.approved)
            assertEquals(listOf("failed", "succeeded"), rows.map { it.outcome })
        }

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

    private companion object {
        val TOKENS = LedgerTokens(input = 900, output = 12, cacheRead = 0, cacheCreation = 0)
        const val COST = 0.0011
    }
}
