package loop.core.orchestrator

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import loop.api.AttemptId
import loop.api.CommentThread
import loop.api.PostedComment
import loop.api.ProjectId
import loop.api.Redactor
import loop.api.RunId
import loop.api.RunnerEvent
import loop.api.SecretRedactor
import loop.api.SessionId
import loop.api.ThreadComment
import loop.api.TurnId
import loop.core.audit.AttemptAudits
import loop.core.log.KeyValueLog
import loop.core.waiting.Asks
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
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * op-01: the orchestrator runs the comment channel of a `Waiting(ask)` on each tick while `channel.comments` is on: it
 * anchors a wait that has no anchor, and an approver's `loop:` comment after the anchor answers it, so the next dispatch
 * carries the answer as after `loop answer`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CommentChannelOrchestratorTest {
    private val root: Path = createTempDirectory("loop-comment-channel").toRealPath()
    private val project = ProjectId("p1")
    private val github = Instant.parse("2026-12-15T10:00:00Z")
    private val anchor = PostedComment("100", github)
    private val tracker = FakeTracker(listOf(issue("t-1")))
    private val thread = mutableListOf<ThreadComment>()

    /** op-07: true when the tracker posts as a GitHub App, whose anchors then mention the approvers. */
    private var bot = false

    init {
        tracker.thread =
            object : CommentThread {
                override suspend fun comments(): Result<List<ThreadComment>> = Result.success(thread.toList())

                override suspend fun tokenOwner(): Result<String> = Result.success("octocat")

                override val postsAsBot: Boolean get() = bot
            }
        var next = 200L
        tracker.posts = { PostedComment((next++).toString(), github + 1.hours) }
    }

    private fun workflow(
        comments: Boolean,
        approvers: List<String>? = null,
    ): WorkflowFile =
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
            promptTemplate =
                "Work on {{ issue.identifier }}. kind=[{{ loop.retry_kind }}]" +
                    "{% if loop.answer %}\n{{ loop.answer }}{% endif %}",
            config =
                WorkflowConfig(
                    agent = AgentConfig(maxTurns = 1, maxRetryBackoffMs = 1000),
                    retries = RetriesConfig(maxAttempts = 5),
                    channel = ChannelConfig(comments = comments, approvers = approvers),
                ),
        )

    private fun TestScope.orchestrator(
        runner: FakeRunner,
        waiting: FakeWaitingIssues,
        comments: Boolean = true,
        approvers: List<String>? = null,
    ): Orchestrator {
        var next = 0
        val clock = SchedulerClock(testScheduler)
        val workflow = workflow(comments, approvers)
        return Orchestrator(
            workflow = workflow,
            tracker = tracker,
            runner = runner,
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
        )
    }

    private fun runner(): FakeRunner = FakeRunner().apply { sessionScript = { turn, _ -> completed(turn) } }

    private fun completed(turn: Int): Flow<RunnerEvent> =
        flow {
            val session = SessionId("th1-tu$turn")
            val id = TurnId("tu$turn")
            emit(RunnerEvent.SessionStarted(session, threadId = "th1", turnId = id))
            emit(RunnerEvent.TurnCompleted(session, id, exitCode = 0))
        }

    private fun asked(anchored: Boolean): FakeWaitingIssues {
        val wait =
            Wait
                .ask(project, "id-t-1", "t-1", AttemptId("a0"), RunId("r0"), github, state = "todo", questionKind = "product")
                .asking("Question for a human (product): Archived items?")
        return FakeWaitingIssues((if (anchored) wait.anchored(anchor) else wait).toRecord())
    }

    private fun FakeWaitingIssues.ask(): Wait.Ask = Wait.of(records.getValue(project.value to "id-t-1")) as Wait.Ask

    @Test
    fun `an approver's loop comment answers the wait and the next dispatch carries the answer`() =
        runTest {
            val store = asked(anchored = true)
            thread += ThreadComment("101", "octocat", github + 1.hours, github + 1.hours, "loop: Leave them out.")
            val runner = runner()
            val orchestrator = orchestrator(runner, store)

            // op-11: the answer is in memory once the store took it, so the same tick dispatches the issue with it.
            orchestrator.tick()
            assertTrue(
                tracker.comments
                    .first()
                    .second.text
                    .contains("comment 101"),
                tracker.comments.toString(),
            )

            assertEquals(
                listOf(
                    "Work on t-1. kind=[answer]\nQuestion for a human (product): Archived items?\n\nAnswer from octocat: Leave them out.",
                ),
                runner.turnInputs.map { it.second },
            )
        }

    @Test
    fun `op-07 the anchor mentions the approvers only when the tracker posts as a GitHub App`() =
        runTest {
            val anchors =
                listOf(false, true).map { asBot ->
                    bot = asBot
                    tracker.comments.clear()
                    orchestrator(runner(), asked(anchored = false), approvers = listOf("octocat", "hubot")).tick()
                    tracker.comments
                        .single()
                        .second.text
                }

            assertTrue("For the approvers" !in anchors[0], anchors[0])
            assertTrue("For the approvers: @octocat, @hubot." in anchors[1], anchors[1])
        }

    @Test
    fun `with channel comments off the orchestrator reads no comment and posts no anchor`() =
        runTest {
            val store = asked(anchored = false)
            thread += ThreadComment("101", "octocat", github + 1.hours, github + 1.hours, "loop: Leave them out.")
            val runner = runner()
            val orchestrator = orchestrator(runner, store, comments = false)

            orchestrator.tick()
            advanceTimeBy(1_000)
            orchestrator.tick()

            assertEquals(null, store.ask().answer)
            assertEquals(emptyList(), tracker.comments)
            assertEquals(emptyList(), runner.turnInputs)
        }

    @Test
    fun `a wait with no anchor reads nothing on its tick, gets its anchor posted, and reads the comments after it`() =
        runTest {
            val store = asked(anchored = false)
            thread += ThreadComment("201", "octocat", github + 2.hours, github + 2.hours, "loop: Leave them out.")
            val runner = runner()
            val orchestrator = orchestrator(runner, store)

            orchestrator.tick()

            assertEquals(null, store.ask().answer)
            val posted =
                tracker.comments
                    .single()
                    .second.text
            assertTrue(posted.contains(Asks.HOW_TO_ANSWER), posted)
            assertNotNull(store.ask().anchor)

            advanceTimeBy(1_000)
            orchestrator.tick()

            assertEquals(1, runner.turnInputs.size, "the answer dispatched the issue on the tick that read it")
            assertTrue(
                runner.turnInputs
                    .single()
                    .second
                    .endsWith("Answer from octocat: Leave them out."),
                runner.turnInputs.toString(),
            )
        }
}
