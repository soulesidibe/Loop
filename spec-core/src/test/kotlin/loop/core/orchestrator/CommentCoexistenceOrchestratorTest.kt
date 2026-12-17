package loop.core.orchestrator

import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import loop.api.AttemptId
import loop.api.AttemptLedger
import loop.api.CommentThread
import loop.api.DeliveryExecutor
import loop.api.LedgerTokens
import loop.api.PostedComment
import loop.api.ProjectId
import loop.api.PullRequest
import loop.api.Redactor
import loop.api.RiskReview
import loop.api.RiskReviewer
import loop.api.RunId
import loop.api.SecretRedactor
import loop.api.ThreadComment
import loop.core.approvals.ApprovalLog
import loop.core.approvals.ApprovalRequest
import loop.core.approvals.ApprovalTransaction
import loop.core.audit.AttemptAudits
import loop.core.channel.RequestComments
import loop.core.events.ApprovalRequestAnswered
import loop.core.events.ApprovalRequestedMidRun
import loop.core.events.CommentIgnored
import loop.core.events.Comments
import loop.core.events.QuestionAnswered
import loop.core.events.Tracker
import loop.core.log.KeyValueLog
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
import kotlin.coroutines.CoroutineContext
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * op-11: the comment channels of an approval wait (op-03), an ask (op-01) and the mid run requests (op-04) share one
 * read of an issue's thread per tick, route each comment to one of them, and touch the waits only on the tick's own
 * coroutine, the thread's network calls on `io`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CommentCoexistenceOrchestratorTest {
    private val root: Path = createTempDirectory("loop-comment-coexistence").toRealPath()
    private val project = ProjectId("p1")
    private val github = Instant.parse("2026-12-15T10:00:00Z")
    private val anchor = PostedComment("100", github)
    private val tracker = FakeTracker(listOf(issue("t-1")))
    private val thread = mutableListOf<ThreadComment>()
    private val pullRequestComments = mutableListOf<ThreadComment>()
    private val sink = FakeSink()

    /** The texts the comment reader of the approval wait was asked about. */
    private val read = mutableListOf<String>()

    /** The names of the coroutines that read a thread, one per read. */
    private val threadReads = mutableListOf<String?>()
    private var answer = """{"decision": "approve"}"""

    private val reviewer =
        RiskReviewer { request ->
            read += request.prompt
            Result.success(RiskReview(answer, TOKENS, 0.001))
        }

    init {
        tracker.thread = threadOf(thread)
        var next = 200L
        tracker.posts = { PostedComment((next++).toString(), github + 1.hours) }
    }

    private fun threadOf(comments: List<ThreadComment>): CommentThread =
        object : CommentThread {
            override suspend fun comments(): Result<List<ThreadComment>> {
                threadReads += currentCoroutineContext()[CoroutineName]?.name
                return Result.success(comments.toList())
            }

            override suspend fun tokenOwner(): Result<String> = Result.success("octocat")
        }

    private val delivery =
        object : DeliveryExecutor {
            override val repository: String = "o/r"

            override suspend fun push(
                sha: String,
                branch: String,
            ): Result<Unit> = Result.failure(UnsupportedOperationException("push"))

            override suspend fun findPullRequest(branch: String): Result<PullRequest?> = Result.success(null)

            override suspend fun openPullRequest(
                branch: String,
                title: String,
                body: String,
            ): Result<PullRequest> = Result.failure(UnsupportedOperationException("open"))

            override suspend fun updatePullRequest(
                number: Long,
                title: String,
                body: String,
            ): Result<PullRequest> = Result.failure(UnsupportedOperationException("update"))

            override fun pullRequestThread(url: String): CommentThread = threadOf(pullRequestComments)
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

    private fun TestScope.orchestrator(
        waiting: FakeWaitingIssues,
        io: CoroutineContext = CoroutineName(IO),
    ): Orchestrator {
        var next = 0
        val clock = SchedulerClock(testScheduler)
        val workflow = workflow()
        return Orchestrator(
            workflow = workflow,
            tracker = tracker,
            runner = FakeRunner(),
            sink = sink,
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
            io = io,
            deliveryFor = { delivery },
            approvalEvents = { projectId, since ->
                Result.success(sink.events.filter { it.projectId == projectId && it.kind in RequestComments.KINDS && it.ts > since })
            },
            approvalTransaction =
                ApprovalTransaction { projectId, decide ->
                    decide(sink.events.filter { it.projectId == projectId && it.kind in ApprovalLog.KINDS }).forEach { sink.record(it) }
                    Result.success(Unit)
                },
            audits = AttemptAudits.ofEmptyHome(),
            attemptLedger = AttemptLedger.NONE,
            commentReaderFor = { _, model -> reviewer.takeIf { model == "claude-haiku-4-5" } },
        )
    }

    private fun approvalWait(pullRequest: String? = null): FakeWaitingIssues =
        FakeWaitingIssues(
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
                    state = "todo",
                    pullRequest = pullRequest,
                ).anchored(anchor)
                .toRecord(),
        )

    /** Records the request [id] of the issue [issueId], t-1 by default, asked at [at], as the broker of `loop run` does. */
    private fun asked(
        at: Instant,
        id: String = REQUEST,
        issueId: String = "id-t-1",
    ): ApprovalRequest {
        sink.events +=
            ApprovalRequestedMidRun.event(
                ts = at,
                projectId = project,
                data =
                    mapOf(
                        ApprovalRequestedMidRun.REQUEST to id,
                        ApprovalRequestedMidRun.ACTION_KIND to ApprovalRequestedMidRun.HOST,
                        ApprovalRequestedMidRun.ACTION to "registry.npmjs.org",
                        ApprovalRequestedMidRun.REASON to "npm install",
                        ApprovalRequestedMidRun.DEADLINE to (at + 30.minutes).toString(),
                    ),
                runId = RunId("r1"),
                issueId = issueId,
                issueIdentifier = issueId.removePrefix("id-"),
                attemptId = AttemptId("a0"),
            )
        return ApprovalLog.requests(sink.events).single { it.id == id }
    }

    private fun comment(
        id: String,
        text: String,
    ): ThreadComment = ThreadComment(id, "octocat", github + 1.hours, github + 1.hours, text)

    private fun FakeWaitingIssues.approval(): Wait.Approval? = records[project.value to "id-t-1"]?.let { Wait.of(it) as? Wait.Approval }

    private fun repliesTo(id: String): List<String> =
        tracker.comments.map { it.second.text }.filter { it.contains("comment $id") || it.contains("#issuecomment-$id") }

    @Test
    fun `op-11 the waits are read and written on the tick's own coroutine, and only the thread's reads run on io`() =
        runTest {
            val store = approvalWait()
            val onIo = mutableListOf<String>()
            store.onAccess = { if (currentCoroutineContext()[CoroutineName]?.name == IO) onIo += "store reached on io" }
            val orchestrator = orchestrator(store)
            orchestrator.approvalRequested(asked(SchedulerClock(testScheduler).now()))
            thread += comment("201", "loop: looks good, merge it")

            orchestrator.tick()

            assertTrue(store.approval()!!.approved)
            assertEquals(emptyList(), onIo)
            assertTrue(threadReads.isNotEmpty())
            assertTrue(threadReads.all { it == IO }, threadReads.toString())
            assertEquals(1, threadReads.size, "the approval wait and the requests share one read of the thread per tick")
        }

    @Test
    fun `op-11 a decision on an open request goes to the request, any other loop comment to the approval wait`() =
        runTest {
            val store = approvalWait()
            val orchestrator = orchestrator(store)
            orchestrator.approvalRequested(asked(SchedulerClock(testScheduler).now()))
            thread += comment("201", "loop: approve $REQUEST")
            thread += comment("202", "loop: looks good, merge it")

            orchestrator.tick()

            val answered = sink.events.single { it.kind == ApprovalRequestAnswered.name }
            assertEquals("201", answered.data[Comments.COMMENT_ID])
            assertTrue(store.approval()!!.approved)
            assertEquals(setOf("202"), store.approval()!!.commentsRead)
            assertEquals(1, read.size)
            assertTrue(read.single().contains("looks good, merge it"))
            assertFalse(read.single().contains("approve $REQUEST"))
        }

    @Test
    fun `op-11 a comment an approval wait took is never read again by the requests once the wait has ended`() =
        runTest {
            val store = approvalWait()
            val orchestrator = orchestrator(store)
            orchestrator.approvalRequested(asked(SchedulerClock(testScheduler).now()))
            thread += comment("202", "loop: looks good, merge it")

            orchestrator.tick()
            val after = tracker.comments.size
            advanceTimeBy(1_000)
            orchestrator.tick()
            advanceTimeBy(1_000)
            orchestrator.tick()

            assertEquals(listOf("id-t-1" to "review"), tracker.moves)
            assertEquals(null, store.approval(), "the approved wait delivered and ended")
            assertEquals(after, tracker.comments.size, tracker.comments.toString())
            assertTrue(sink.events.none { it.kind == CommentIgnored.name && it.data[Comments.COMMENT_ID] == "202" })
            assertTrue(ApprovalLog.requests(sink.events).single().pending)
        }

    @Test
    fun `op-11 a comment a send back took is never read again by the requests once the wait has ended`() =
        runTest {
            answer = """{"decision": "send_back"}"""
            val store = approvalWait()
            val orchestrator = orchestrator(store)
            orchestrator.approvalRequested(asked(SchedulerClock(testScheduler).now()))
            thread += comment("202", "loop: the button needs a label")

            orchestrator.tick()
            val after = tracker.comments.size
            advanceTimeBy(1_000)
            orchestrator.tick()
            advanceTimeBy(1_000)
            orchestrator.tick()

            assertTrue(sink.events.none { it.kind == CommentIgnored.name && it.data[Comments.COMMENT_ID] == "202" })
            assertEquals(after, tracker.comments.size, tracker.comments.toString())
            assertTrue(ApprovalLog.requests(sink.events).single().pending)
        }

    @Test
    fun `op-11 a decision naming a request already answered never decides the approval wait, and gets one reply`() =
        runTest {
            val store = approvalWait()
            val orchestrator = orchestrator(store)
            orchestrator.approvalRequested(asked(SchedulerClock(testScheduler).now()))
            thread += comment("201", "loop: approve $REQUEST")
            // The request is decided before the wait reads, so only the next comment can reach the wait.
            orchestrator.tick()
            assertFalse(ApprovalLog.requests(sink.events).single().pending)
            read.clear()

            thread += comment("203", "loop: approve $REQUEST")
            advanceTimeBy(1_000)
            orchestrator.tick()
            advanceTimeBy(1_000)
            orchestrator.tick()

            val wait = store.approval()!!
            assertFalse(wait.approved, "the reader would have approved it")
            assertFalse(wait.sentBack)
            assertTrue("203" in wait.commentsRead, wait.toString())
            assertEquals(emptyList(), read, "the reader never sees a reply written for a request")
            assertEquals(1, repliesTo("203").size, repliesTo("203").toString())
            assertTrue(repliesTo("203").single().contains("already answered, not open"), repliesTo("203").single())
        }

    @Test
    fun `op-11 a decision naming an open request on the pull request never decides the approval wait, and gets one reply`() =
        runTest {
            val store = approvalWait(pullRequest = "https://github.com/o/r/pull/7")
            val orchestrator = orchestrator(store)
            orchestrator.approvalRequested(asked(SchedulerClock(testScheduler).now()))
            pullRequestComments += comment("301", "loop: approve $REQUEST")

            orchestrator.tick()
            advanceTimeBy(1_000)
            orchestrator.tick()

            assertTrue(ApprovalLog.requests(sink.events).single().pending)
            val wait = store.approval()!!
            assertFalse(wait.approved, "the reader would have approved it")
            assertTrue("301" in wait.commentsRead)
            assertEquals(emptyList(), read, "the reader never sees a reply written for a request")
            assertEquals(1, repliesTo("301").size, repliesTo("301").toString())
        }

    @Test
    fun `op-11 a near miss of a reply to a request, or one naming no request of the issue, never reaches the approval reader`() =
        runTest {
            val store = approvalWait()
            val orchestrator = orchestrator(store)
            orchestrator.approvalRequested(asked(SchedulerClock(testScheduler).now()))
            asked(SchedulerClock(testScheduler).now(), id = "cccc3333", issueId = "id-t-2")
            val replies =
                mapOf(
                    "401" to "loop: approve $REQUEST.",
                    "402" to "loop: approve $REQUEST thanks",
                    "403" to "loop: approve `$REQUEST`",
                    "404" to "loop: approve $REQUEST\n\n-- \nSoule",
                    "405" to "loop: deny $REQUEST, too risky",
                    "406" to "loop: approve 3f9a1c2f",
                    "407" to "loop: approve cccc3333",
                )
            replies.forEach { (id, text) -> thread += comment(id, text) }

            orchestrator.tick()
            advanceTimeBy(1_000)
            orchestrator.tick()

            val wait = store.approval()!!
            assertFalse(wait.approved, "the reader would have approved it")
            assertFalse(wait.sentBack)
            assertEquals(emptyList(), read, "the reader never sees a reply written for a request")
            assertTrue(ApprovalLog.requests(sink.events).first { it.id == REQUEST }.pending, "a near miss decides no request")
            for (id in replies.keys) {
                assertTrue(id in wait.commentsRead, "$id: ${wait.commentsRead}")
                assertEquals(1, repliesTo(id).size, "$id: ${repliesTo(id)}")
            }
        }

    /**
     * The comments of the review of attempt 4: each names a request of the issue, open ([REQUEST]) or ended ([ENDED]), or
     * of another issue ([OTHER]), whatever its first word. None is a reply the request channel reads, and none may reach
     * a wait's reader or answer a question.
     */
    private fun naming(): List<String> {
        val forms =
            listOf(
                "loop: approved %s",
                "loop: yes approve %s",
                "loop: I approve %s",
                "loop: please approve %s",
                "loop: ok %s",
                "loop: lgtm %s",
                "loop: allow %s",
                "loop: fine by me for %s",
                "loop: denied %s too risky",
                "loop: deny request %s",
                "loop: deny the %s request",
                "loop: deny host %s, not needed",
                "loop: deny it %s",
                "loop: deny no %s",
                "loop: approve request %s",
            )
        return forms.flatMap { form -> listOf(REQUEST, ENDED).map { form.format(it) } } + "loop: approve $OTHER."
    }

    /** Records the requests [naming] names: [REQUEST] open on the issue, [ENDED] past its deadline, [OTHER] of t-2. */
    private suspend fun TestScope.requests(orchestrator: Orchestrator) {
        val now = SchedulerClock(testScheduler).now()
        asked(now - 2.hours, id = ENDED)
        asked(now, id = OTHER, issueId = "id-t-2")
        orchestrator.approvalRequested(asked(now))
    }

    private fun askWait(): FakeWaitingIssues =
        FakeWaitingIssues(
            Wait
                .ask(project, "id-t-1", "t-1", AttemptId("a0"), RunId("r0"), github, state = "todo", questionKind = "product")
                .asking("Question for a human (product): Archived items?")
                .anchored(anchor)
                .toRecord(),
        )

    /** The ask wait of t-1, failing when it ended: an answered question dispatches the issue, which ends its wait. */
    private fun FakeWaitingIssues.ask(): Wait.Ask =
        Wait.of(assertNotNull(records[project.value to "id-t-1"], "the question was answered: ${sink.answered()}")) as Wait.Ask

    private fun FakeSink.answered(): List<String?> = events.filter { it.kind == QuestionAnswered.name }.map { it.data[Tracker.CHARS] }

    @Test
    fun `op-11 a comment naming a request whatever its first word never reaches the approval reader, and gets one reply`() =
        runTest {
            val store = approvalWait()
            val orchestrator = orchestrator(store)
            requests(orchestrator)
            val texts = naming().mapIndexed { i, text -> (500 + i).toString() to text }.toMap()
            texts.forEach { (id, text) -> thread += comment(id, text) }

            orchestrator.tick()
            advanceTimeBy(1_000)
            orchestrator.tick()

            val wait = store.approval()!!
            assertFalse(wait.approved, "the reader would have approved it")
            assertFalse(wait.sentBack)
            assertEquals(emptyList(), read, "the reader never sees a comment naming a request")
            assertTrue(ApprovalLog.requests(sink.events).first { it.id == REQUEST }.pending, "no comment decides the request")
            for ((id, text) in texts) {
                assertTrue(id in wait.commentsRead, "$text: ${wait.commentsRead}")
                assertEquals(1, repliesTo(id).size, "$text: ${repliesTo(id)}")
            }
        }

    @Test
    fun `op-11 a comment naming a request whatever its first word never answers the question, and gets one reply`() =
        runTest {
            val store = askWait()
            val orchestrator = orchestrator(store)
            requests(orchestrator)
            val texts = naming().mapIndexed { i, text -> (500 + i).toString() to text }.toMap()
            texts.forEach { (id, text) -> thread += comment(id, text) }

            orchestrator.tick()
            advanceTimeBy(1_000)
            orchestrator.tick()

            val wait = store.ask()
            assertEquals(null, wait.answer, "no comment naming a request is taken as the answer")
            assertEquals(emptyList(), sink.answered(), "no comment naming a request is taken as the answer")
            assertEquals(emptyList(), read)
            assertTrue(ApprovalLog.requests(sink.events).first { it.id == REQUEST }.pending, "no comment decides the request")
            for ((id, text) in texts) {
                assertTrue(id in wait.commentsRead, "$text: ${wait.commentsRead}")
                val reply = repliesTo(id).single()
                assertTrue("reword it without the id" in reply, reply)
                if (REQUEST in text) {
                    assertTrue("which is open" in reply, reply)
                    assertTrue("reply on the issue with exactly `loop: approve $REQUEST` or `loop: deny $REQUEST <reason>`" in reply, reply)
                } else {
                    assertTrue("already answered, not open" in reply, reply)
                }
            }
        }

    @Test
    fun `op-11 a word of a request id's shape that names no request leaves the comment to the wait`() =
        runTest {
            val store = askWait()
            val orchestrator = orchestrator(store)
            requests(orchestrator)
            thread += comment("601", "loop: looks good, fixed in deadbeef")

            orchestrator.tick()

            assertEquals(listOf("looks good, fixed in deadbeef".length.toString()), sink.answered(), "the wait took it as the answer")
        }

    @Test
    fun `op-11 an exact approval naming an 8 character number that is no request says to reword it or approve alone`() =
        runTest {
            val store = approvalWait()
            val orchestrator = orchestrator(store)
            thread += comment("701", "loop: approve 20261217")

            orchestrator.tick()
            advanceTimeBy(1_000)
            orchestrator.tick()

            assertFalse(store.approval()!!.approved)
            assertEquals(emptyList(), read)
            val reply = repliesTo("701").single()
            assertTrue("without the bare number 20261217" in reply, reply)
            assertTrue("write `loop: approve` alone to approve the result" in reply, reply)
        }

    @Test
    fun `op-11 an exact approval whose id is a request id one character short or long never reaches the approval reader`() =
        runTest {
            val store = approvalWait()
            val orchestrator = orchestrator(store)
            requests(orchestrator)
            thread += comment("801", "loop: approve ${REQUEST.dropLast(1)}")
            thread += comment("802", "loop: approve ${REQUEST}1")

            orchestrator.tick()
            advanceTimeBy(1_000)
            orchestrator.tick()

            assertFalse(store.approval()!!.approved, "the reader would have approved it")
            assertEquals(emptyList(), read)
            assertTrue(repliesTo("801").single().contains("without the bare number ${REQUEST.dropLast(1)}"), repliesTo("801").single())
            assertEquals(1, repliesTo("802").size)
        }

    private companion object {
        const val IO = "io"
        const val REQUEST = "3f9a1c2e"
        const val ENDED = "bbbb2222"
        const val OTHER = "cccc3333"
        val TOKENS = LedgerTokens(input = 900, output = 12, cacheRead = 0, cacheCreation = 0)
    }
}
