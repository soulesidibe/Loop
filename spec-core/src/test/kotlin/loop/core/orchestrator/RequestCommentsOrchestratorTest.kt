package loop.core.orchestrator

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import loop.api.AttemptId
import loop.api.CommentThread
import loop.api.PostedComment
import loop.api.ProjectId
import loop.api.Redactor
import loop.api.RunId
import loop.api.SecretRedactor
import loop.api.ThreadComment
import loop.core.approvals.ApprovalLog
import loop.core.approvals.ApprovalRequest
import loop.core.approvals.ApprovalTransaction
import loop.core.audit.AttemptAudits
import loop.core.channel.RequestComments
import loop.core.events.ApprovalRequestAnchored
import loop.core.events.ApprovalRequestAnswered
import loop.core.events.ApprovalRequestedMidRun
import loop.core.events.Comments
import loop.core.log.KeyValueLog
import loop.core.workflow.AgentConfig
import loop.core.workflow.ChannelConfig
import loop.core.workflow.HooksConfig
import loop.core.workflow.WorkflowConfig
import loop.core.workflow.WorkflowFile
import loop.core.workflow.commandRunner
import loop.core.workspace.WorkspaceManager
import loop.core.workspace.Workspaces
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * op-04: the orchestrator posts a mid run approval request on its GitHub issue when it is told of it, and reads the
 * replies on each tick while `channel.comments` is on, through the store of the requests `loop run` gives it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RequestCommentsOrchestratorTest {
    private val root: Path = createTempDirectory("loop-request-channel").toRealPath()
    private val project = ProjectId("p1")
    private val github = Instant.parse("2026-12-15T10:00:00Z")

    // The issue is not ready for an agent, so no tick dispatches it.
    private val tracker = FakeTracker(listOf(issue("t-1", labels = emptyList())))
    private val thread = mutableListOf<ThreadComment>()
    private val sink = FakeSink()

    init {
        tracker.thread =
            object : CommentThread {
                override suspend fun comments(): Result<List<ThreadComment>> = Result.success(thread.toList())

                override suspend fun tokenOwner(): Result<String> = Result.success("octocat")
            }
        var next = 200L
        tracker.posts = { PostedComment((next++).toString(), github) }
    }

    private fun workflow(comments: Boolean): WorkflowFile =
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
                    channel = ChannelConfig(comments = comments),
                ),
        )

    private fun TestScope.orchestrator(comments: Boolean = true): Orchestrator {
        val clock = SchedulerClock(testScheduler)
        val workflow = workflow(comments)
        return Orchestrator(
            workflow = workflow,
            tracker = tracker,
            runner = FakeRunner(),
            sink = sink,
            log = KeyValueLog(out = {}, clock = clock, redactor = Redactor.NONE),
            clock = clock,
            workspaces = WorkspaceManager(Workspaces(workflow.workspaceRoot), HooksConfig(), FakeHookRunner()),
            newId = { "a1" },
            runId = RunId("r1"),
            projectId = project,
            launcher = root.resolve("install/bin/loop"),
            loopHome = root.resolve("home"),
            hostPath = "/usr/bin",
            parked = FakeParkedIssues(),
            redactor = SecretRedactor(),
            secretsOf = { emptyMap() },
            approvalEvents = { projectId, since ->
                Result.success(sink.events.filter { it.projectId == projectId && it.kind in RequestComments.KINDS && it.ts > since })
            },
            approvalTransaction =
                ApprovalTransaction { projectId, decide ->
                    decide(sink.events.filter { it.projectId == projectId && it.kind in ApprovalLog.KINDS }).forEach { sink.record(it) }
                    Result.success(Unit)
                },
            audits = AttemptAudits.ofEmptyHome(),
        )
    }

    /** Records a request of issue t-1 asked at [at], as the broker of `loop run` does. */
    private fun asked(at: Instant): ApprovalRequest {
        sink.events +=
            ApprovalRequestedMidRun.event(
                ts = at,
                projectId = project,
                data =
                    mapOf(
                        ApprovalRequestedMidRun.REQUEST to "3f9a1c2e",
                        ApprovalRequestedMidRun.ACTION_KIND to ApprovalRequestedMidRun.HOST,
                        ApprovalRequestedMidRun.ACTION to "registry.npmjs.org",
                        ApprovalRequestedMidRun.REASON to "npm install",
                        ApprovalRequestedMidRun.DEADLINE to (at + 30.minutes).toString(),
                    ),
                runId = RunId("r1"),
                issueId = "id-t-1",
                issueIdentifier = "t-1",
                attemptId = AttemptId("a0"),
            )
        return ApprovalLog.requests(sink.events).single()
    }

    @Test
    fun `a request told to the orchestrator is posted on its issue, and an approver's reply on the next tick approves it`() =
        runTest {
            val orchestrator = orchestrator()
            val request = asked(SchedulerClock(testScheduler).now())

            orchestrator.approvalRequested(request)
            thread += ThreadComment("201", "octocat", github, github, "loop: approve 3f9a1c2e")
            orchestrator.tick()

            assertEquals("id-t-1", tracker.comments.first().first)
            assertTrue(
                tracker.comments
                    .first()
                    .second.text
                    .startsWith("Approval request 3f9a1c2e: the agent asks for host"),
            )
            assertEquals("200", sink.events.single { it.kind == ApprovalRequestAnchored.name }.data[Comments.COMMENT_ID])
            val answered = sink.events.single { it.kind == ApprovalRequestAnswered.name }
            assertEquals(ApprovalRequestAnswered.APPROVED, answered.data[ApprovalRequestAnswered.ANSWER])
            assertEquals(Comments.VIA_COMMENT, answered.data[Comments.VIA])
            assertEquals("201", answered.data[Comments.COMMENT_ID])
            assertEquals(RunId("r1"), answered.runId)
            assertEquals(2, tracker.comments.size)
            assertTrue(
                ApprovalLog
                    .requests(sink.events)
                    .single()
                    .answer!!
                    .approved,
            )
        }

    @Test
    fun `with channel comments off a request is not posted and no reply is read`() =
        runTest {
            val orchestrator = orchestrator(comments = false)
            val request = asked(SchedulerClock(testScheduler).now())

            orchestrator.approvalRequested(request)
            thread += ThreadComment("201", "octocat", github, github, "loop: approve 3f9a1c2e")
            orchestrator.tick()

            assertEquals(emptyList(), tracker.comments)
            assertTrue(ApprovalLog.requests(sink.events).single().pending)
        }
}
