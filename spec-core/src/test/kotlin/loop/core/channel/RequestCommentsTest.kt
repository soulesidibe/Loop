package loop.core.channel

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import loop.api.AttemptId
import loop.api.CommentThread
import loop.api.LoopMarker
import loop.api.PostedComment
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.RunId
import loop.api.ThreadComment
import loop.core.approvals.ApprovalLog
import loop.core.approvals.ApprovalRequest
import loop.core.approvals.ApprovalRequests
import loop.core.approvals.ApprovalTransaction
import loop.core.approvals.RequestAnswers
import loop.core.events.ApprovalGiven
import loop.core.events.ApprovalRequestAnchored
import loop.core.events.ApprovalRequestAnswered
import loop.core.events.ApprovalRequestedMidRun
import loop.core.events.CommentAnchorFailed
import loop.core.events.CommentIgnored
import loop.core.events.Comments
import loop.core.events.HumanFacts
import loop.core.events.HumanTouched
import loop.core.events.QuestionAnswered
import loop.core.events.SentBack
import loop.core.events.Tracker
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * op-04: the comment channel of a mid run approval request, on a fake thread and an in-memory store. The thread's times
 * are GitHub's; the host clock runs two hours ahead of them, so a comparison on the host's clock would read nothing.
 */
class RequestCommentsTest {
    private val project = ProjectId("aaaaaaaaaaaaaaaa")
    private val github = Instant.parse("2026-12-15T10:00:00Z")
    private var host = github + 2.hours
    private val clock =
        object : Clock {
            override fun now(): Instant = host
        }

    /** The store: every event recorded, in order. */
    private val store = mutableListOf<RecordedEvent>()
    private val posted = mutableListOf<String>()
    private var nextId = 1000L
    private var postFailure: Throwable? = null
    private val warnings = mutableListOf<String>()

    /** The comments Loop posted, as GitHub would list them after: with the marker, by the token's owner. */
    private val ownThread = mutableListOf<ThreadComment>()

    private val transaction =
        ApprovalTransaction { projectId, decide ->
            store += decide(store.filter { it.projectId == projectId && it.kind in ApprovalLog.KINDS })
            Result.success(Unit)
        }

    /** The instants the store was read from, each read. */
    private val reads = mutableListOf<Instant>()

    /** Runs at each post, before it returns. */
    private var beforePost: suspend () -> Unit = {}

    /** True when each record suspends, as a store on another thread does. */
    private var recordSuspends = false

    /** A failure of the store's reads, null for none. */
    private var eventsFailure: Throwable? = null

    /** A failure of the store's records, null for none. */
    private var recordFailure: Throwable? = null

    /** The times the thread was read. */
    private var threadReads = 0

    private fun channel(
        timeout: Duration = ApprovalRequest.DEFAULT_TIMEOUT,
        approvers: List<String>? = null,
    ) = RequestComments(
        timeout = { timeout },
        approvers = { _ -> approvers },
        events = { projectId, since ->
            reads += since
            eventsFailure?.let { Result.failure(it) }
                ?: Result.success(store.filter { it.projectId == projectId && it.kind in RequestComments.KINDS && it.ts > since })
        },
        answers = RequestAnswers(transaction, clock),
        clock = clock,
        record = { request, definition, data ->
            recordFailure?.let { failure -> throw failure }
            if (recordSuspends) yield()
            store +=
                definition.event(
                    ts = clock.now(),
                    projectId = request.projectId,
                    data = data,
                    runId = RunId("r2"),
                    issueId = request.issueId,
                    issueIdentifier = request.identifier,
                    attemptId = request.attemptId,
                )
            Result.success(Unit)
        },
        post = { _, text ->
            beforePost()
            postFailure?.let { Result.failure(it) } ?: run {
                posted += text
                val id = nextId++
                val comment = PostedComment(id.toString(), github + (id - 1000).minutes)
                ownThread += ThreadComment(comment.id, "octocat", comment.at, comment.at, LoopMarker.mark(text))
                Result.success(comment)
            }
        },
        redact = { it.replace("ghp_secret", "[REDACTED]") },
        warn = { warnings += it },
    )

    private val comments = channel()

    /** Records a request of issue 26 asked now on the host's clock, with a deadline 30 minutes later. */
    private fun asked(
        id: String = "3f9a1c2e",
        issue: String = "26",
        action: String = "registry.npmjs.org",
        reason: String = "npm install needs the registry",
        guard: String? = null,
    ): ApprovalRequest {
        store +=
            ApprovalRequestedMidRun.event(
                ts = host,
                projectId = project,
                data =
                    mapOf(
                        ApprovalRequestedMidRun.REQUEST to id,
                        ApprovalRequestedMidRun.ACTION_KIND to ApprovalRequestedMidRun.HOST,
                        ApprovalRequestedMidRun.ACTION to action,
                        ApprovalRequestedMidRun.REASON to reason,
                        ApprovalRequestedMidRun.DEADLINE to (host + 30.minutes).toString(),
                    ) + listOfNotNull(guard?.let { ApprovalRequestedMidRun.GUARD to it }),
                runId = RunId("r1"),
                issueId = issue,
                issueIdentifier = "#$issue",
                attemptId = AttemptId("a1"),
            )
        return ApprovalLog.requests(store).single { it.id == id }
    }

    /** A comment GitHub created [minutes] after the first anchor's time, with id 2000 + [minutes] unless given. */
    private fun comment(
        minutes: Int,
        text: String,
        author: String = "octocat",
        id: Long = 2000L + minutes,
        editedAfter: Int? = null,
    ): ThreadComment {
        val created = github + minutes.minutes
        val updated = editedAfter?.let { created + it.minutes } ?: created
        return ThreadComment(id.toString(), author, created, updated, text)
    }

    private fun thread(
        vararg comments: ThreadComment,
        owner: String = "octocat",
    ): CommentThread =
        object : CommentThread {
            override suspend fun comments(): Result<List<ThreadComment>> {
                threadReads++
                return Result.success((ownThread + comments).sortedBy { it.id.toLong() })
            }

            override suspend fun comments(since: Instant?): Result<List<ThreadComment>> {
                sinces += since
                return comments()
            }

            override suspend fun tokenOwner(): Result<String> = Result.success(owner)
        }

    /** The `since` each read of a thread asked with (op-16). */
    private val sinces = mutableListOf<Instant?>()

    @Test
    fun `op-16 the issue is read since a minute before the earliest anchor of its requests`() =
        runTest {
            comments.anchor(asked())
            comments.anchor(asked(id = "44cc55dd", action = "pypi.org"))

            tick(thread())

            assertEquals(listOf<Instant?>(github - 1.minutes), sinces)
        }

    private suspend fun tick(
        thread: CommentThread,
        approvers: List<String>? = null,
        waiting: Boolean = false,
        channel: RequestComments = comments,
        readByWait: Set<String> = emptySet(),
    ) = channel.read(project, { if (it == "26") thread else null }, approvers, { readByWait }) { waiting }

    private fun request(id: String = "3f9a1c2e") = ApprovalLog.requests(store).single { it.id == id }

    private fun events(kind: String) = store.filter { it.kind == kind }.map { it.data }

    private fun ignored() = events(CommentIgnored.name).map { it[Comments.COMMENT_ID] to it[Tracker.REASON] }

    @Test
    fun `a new request is posted once with its id, action, reason, deadline and the two replies, a later anchor call posts nothing`() =
        runTest {
            val request = asked(reason = "npm install\nneeds ghp_secret")

            comments.anchor(request)
            comments.anchor(request)
            tick(thread())

            val text = posted.single()
            assertTrue("Approval request 3f9a1c2e: the agent asks for host ` registry.npmjs.org (ports 443 and 80) `." in text, text)
            assertTrue("The agent's reason, as it wrote it: ` npm install needs [REDACTED] `" in text, text)
            assertTrue("Deadline: 2026-12-15T12:30:00Z, 30 minutes after the request" in text, text)
            assertTrue("`loop: approve 3f9a1c2e`" in text, text)
            assertTrue("`loop: deny 3f9a1c2e`" in text, text)
            assertEquals(
                listOf(
                    mapOf(
                        ApprovalRequestAnchored.REQUEST to "3f9a1c2e",
                        Comments.COMMENT_ID to "1000",
                        ApprovalRequestAnchored.COMMENT_AT to "2026-12-15T10:00:00Z",
                    ),
                ),
                events(ApprovalRequestAnchored.name),
            )
        }

    @Test
    fun `a restarted channel reads the anchor from the store and posts none again`() =
        runTest {
            comments.anchor(asked())

            channel().anchor(request())
            tick(thread(), channel = channel())

            assertEquals(1, posted.size)
        }

    @Test
    fun `an anchor that fails is recorded once and posted again on the next tick, a request with no anchor reads nothing`() =
        runTest {
            postFailure = IOException("The tracker answered 502: Bad Gateway")
            comments.anchor(asked())
            tick(thread(comment(1, "loop: approve 3f9a1c2e")))
            tick(thread(comment(1, "loop: approve 3f9a1c2e")))

            assertTrue(request().pending)
            assertEquals(
                listOf(mapOf(Tracker.REASON to "The tracker answered 502: Bad Gateway", Comments.REQUEST to "3f9a1c2e")),
                events(CommentAnchorFailed.name),
            )

            postFailure = null
            nextId = 3000
            tick(thread(comment(1, "loop: approve 3f9a1c2e")))

            // Anchored now, after GitHub's comment 2001: the earlier approval is before the anchor and decides nothing.
            assertEquals(1, posted.size)
            assertTrue(request().pending)
        }

    @Test
    fun `an approver's exact approval after the anchor, in any case, approves through RequestAnswers with via comment`() =
        runTest {
            comments.anchor(asked())

            tick(thread(comment(5, "  LOOP: Approve 3F9A1C2E ")))

            val answer = request().answer!!
            assertTrue(answer.approved)
            assertEquals("octocat", answer.by)
            val answered = events(ApprovalRequestAnswered.name).single()
            assertEquals(Comments.VIA_COMMENT, answered[Comments.VIA])
            assertEquals("2005", answered[Comments.COMMENT_ID])
            assertEquals(1, store.count { it.kind == HumanTouched.name })
            assertEquals(
                "octocat approved approval request 3f9a1c2e in the issue comment 2005",
                ApprovalRequestAnswered.humanSentence(answered, HumanFacts.NONE),
            )
            assertTrue(
                posted.last().startsWith(
                    "Loop approved request 3f9a1c2e, host ` registry.npmjs.org (ports 443 and 80) `, with comment 2005 by octocat.",
                ),
                posted.last(),
            )
            assertContains(posted.last(), "The host stays approved for this issue until it is delivered or closed.")
        }

    @Test
    fun `an approver's denial with a reason denies it with that reason`() =
        runTest {
            comments.anchor(asked())

            tick(thread(comment(5, "Loop: deny 3f9a1c2e use the internal mirror\nghp_secret")))

            val answer = request().answer!!
            assertFalse(answer.approved)
            assertEquals("use the internal mirror [REDACTED]", answer.reason)
            assertTrue("reason: use the internal mirror [REDACTED]" in posted.last(), posted.last())
        }

    @Test
    fun `loop approve id followed by more text is a remark, replied to once, recorded, and decides nothing`() =
        runTest {
            comments.anchor(asked())

            tick(thread(comment(5, "loop: approve 3f9a1c2e and the next one too")))

            assertTrue(request().pending)
            assertEquals(listOf("2005" to CommentIgnored.REMARK), ignored())
            assertTrue(posted.last().startsWith("Loop read comment 2005 by octocat as a remark and did nothing."), posted.last())
        }

    @Test
    fun `free text addressed to Loop is a remark, and a reply without the prefix is not read at all`() =
        runTest {
            comments.anchor(asked())

            tick(thread(comment(5, "approve 3f9a1c2e"), comment(6, "loop: sure, go ahead")))

            assertTrue(request().pending)
            assertEquals(listOf("2006" to CommentIgnored.REMARK), ignored())
            assertEquals(2, posted.size)
        }

    @Test
    fun `a reply edited before it was read decides nothing, is recorded and replied to`() =
        runTest {
            comments.anchor(asked())

            tick(thread(comment(5, "loop: approve 3f9a1c2e", editedAfter = 1)))

            assertTrue(request().pending)
            assertEquals(listOf("2005" to CommentIgnored.EDITED), ignored())
            assertTrue("it was edited before Loop read it" in posted.last())
        }

    @Test
    fun `a reply by someone outside approvers never decides, is recorded once and gets no reply`() =
        runTest {
            comments.anchor(asked())
            val stranger = thread(comment(5, "loop: approve 3f9a1c2e", author = "mallory"))

            tick(stranger)
            tick(stranger)

            assertTrue(request().pending)
            assertEquals(listOf("2005" to CommentIgnored.NOT_APPROVER), ignored())
            assertEquals("3f9a1c2e", events(CommentIgnored.name).single()[Comments.REQUEST])
            assertEquals(1, posted.size)
        }

    @Test
    fun `the listed approvers decide in place of the token's owner, compared in any case`() =
        runTest {
            comments.anchor(asked())

            tick(thread(comment(5, "loop: approve 3f9a1c2e", author = "octocat")), approvers = listOf("Alice"))
            assertTrue(request().pending)

            tick(thread(comment(6, "loop: approve 3f9a1c2e", author = "alice")), approvers = listOf("Alice"))
            assertTrue(request().answer!!.approved)
        }

    @Test
    fun `a reply posted before the request's comment never decides it and is skipped with no record, though the host's clock is ahead`() =
        runTest {
            nextId = 2010
            comments.anchor(asked())

            tick(thread(comment(-5, "loop: approve 3f9a1c2e", id = 2005)))

            assertTrue(request().pending)
            assertEquals(emptyList(), ignored())
            assertEquals(1, posted.size)
        }

    @Test
    fun `a comment Loop posted and a comment with Loop's marker never decide`() =
        runTest {
            comments.anchor(asked())

            tick(
                thread(
                    comment(5, "loop: approve 3f9a1c2e\n\n${LoopMarker.TEXT}"),
                    comment(6, "loop: approve 3f9a1c2e").copy(byLoop = true),
                ),
            )

            assertTrue(request().pending)
            assertEquals(emptyList(), ignored())
            assertEquals(1, posted.size)
        }

    @Test
    fun `a reply with another request's id never decides this one`() =
        runTest {
            comments.anchor(asked())
            asked(id = "77aa88bb", issue = "27")

            tick(thread(comment(5, "loop: approve 77aa88bb")))

            assertTrue(request().pending)
            assertTrue(request("77aa88bb").pending)
            assertEquals(listOf("2005" to CommentIgnored.REMARK), ignored())
        }

    @Test
    fun `two requests on one issue are each decided by the reply naming it`() =
        runTest {
            comments.anchor(asked())
            comments.anchor(asked(id = "44cc55dd", action = "pypi.org"))

            tick(thread(comment(5, "loop: deny 44cc55dd"), comment(6, "loop: approve 3f9a1c2e")))

            assertTrue(request().answer!!.approved)
            assertFalse(request("44cc55dd").answer!!.approved)
            assertEquals(emptyList(), ignored())
        }

    @Test
    fun `a reply read after the deadline is a dismissal, though GitHub created it before, and the request stays denied`() =
        runTest {
            comments.anchor(asked())
            host += 31.minutes

            tick(thread(comment(29, "loop: approve 3f9a1c2e")))

            val request = request()
            assertNull(request.answer)
            assertFalse(request.pending)
            assertEquals("true", events(ApprovalRequestAnswered.name).single()[ApprovalRequestAnswered.DISMISSED])
            assertEquals(0, store.count { it.kind == HumanTouched.name })
            assertTrue(posted.last().startsWith("Request 3f9a1c2e had no answer in 30 minutes, so it was denied"), posted.last())
        }

    @Test
    fun `the first answer stands, a later reply changes nothing and is told so`() =
        runTest {
            comments.anchor(asked())

            tick(thread(comment(5, "loop: deny 3f9a1c2e"), comment(6, "loop: approve 3f9a1c2e")))

            assertFalse(request().answer!!.approved)
            assertEquals(listOf("2006" to CommentIgnored.NOT_WAITING), ignored())
            assertTrue(posted.last().startsWith("Request 3f9a1c2e was already denied by octocat"), posted.last())
        }

    @Test
    fun `Loop replies once per reply it reads and never reads its replies back, across ticks and a restart`() =
        runTest {
            comments.anchor(asked(id = "44cc55dd", action = "pypi.org"))
            comments.anchor(asked())
            val replies =
                thread(
                    comment(5, "loop: approve 3f9a1c2e"),
                    comment(6, "loop: what is this for?"),
                    comment(7, "loop: approve 44cc55dd", editedAfter = 1),
                )

            tick(replies)
            val after = posted.size
            tick(replies)
            tick(replies, channel = channel())

            assertEquals(5, after)
            assertEquals(after, posted.size)
            assertEquals(listOf("2006" to CommentIgnored.REMARK, "2007" to CommentIgnored.EDITED), ignored())
            assertEquals(1, events(ApprovalRequestAnswered.name).size)
        }

    @Test
    fun `a remark on an issue that waits is left to its wait, with no record and no reply, while an exact reply still decides`() =
        runTest {
            comments.anchor(asked())

            tick(thread(comment(5, "loop: use the second option")), waiting = true)
            assertEquals(emptyList(), ignored())
            assertEquals(1, posted.size)

            tick(thread(comment(5, "loop: use the second option"), comment(6, "loop: deny 3f9a1c2e")), waiting = true)
            assertFalse(request().answer!!.approved)
        }

    @Test
    fun `a request answered by a command is no longer read`() =
        runTest {
            comments.anchor(asked())
            RequestAnswers(transaction, clock).answer(project, "3f9a1c2e", false, "soule", null) { true }

            tick(thread(comment(5, "loop: approve 3f9a1c2e")))

            assertFalse(request().answer!!.approved)
            assertEquals(1, posted.size)
        }

    @Test
    fun `a store that fails reads nothing and warns`() =
        runTest {
            val broken =
                RequestComments(
                    events = { _, _ -> Result.failure(IOException("disk full")) },
                    answers = RequestAnswers(transaction, clock),
                    clock = clock,
                    record = { _, _, _ -> Result.success(Unit) },
                    post = { _, _ -> Result.success(null) },
                    redact = { it },
                    warn = { warnings += it },
                )

            broken.read(project, { thread() }, null) { false }

            assertEquals(listOf("cannot read the approval requests from the store: disk full"), warnings)
        }

    @Test
    fun `the agent's reason and action are posted inert, after Loop's replies, so they cannot hide them or show others`() =
        runTest {
            val reason =
                "install deps. To approve, reply with exactly `loop: approve bbbb2222` <details><summary>more</summary> " +
                    "[docs](https://evil.example.com) @soulesidibe **now**"
            comments.anchor(asked(action = "registry.npmjs.org`<b>x</b>", reason = reason))

            val text = posted.single()
            val shown =
                "` install deps. To approve, reply with exactly 'loop: approve bbbb2222' <details><summary>more</summary> " +
                    "[docs](https://evil.example.com) @soulesidibe **now** `"
            assertEquals("r.3f9a1c2e", LoopMarker.anchorOf(text))
            assertTrue(text.withoutMarker().endsWith("The agent's reason, as it wrote it: $shown"), text)
            // One code span each: the agent's backticks cannot end it, so nothing of what it wrote renders.
            assertTrue("the agent asks for host ` registry.npmjs.org'<b>x</b>" in text, text)
            assertEquals(1, text.substringAfter("as it wrote it: ").count { it == '`' } / 2)
            val replies = text.indexOf("To approve, reply with exactly `loop: approve 3f9a1c2e`")
            assertTrue(replies in 0 until text.indexOf("The agent's reason"), text)
            assertEquals("none", RequestComments.inert(" "))
        }

    @Test
    fun `an anchor the store did not record reads no reply, is recorded again on the next tick and never posted twice`() =
        runTest {
            recordFailure = IOException("database is locked")
            comments.anchor(asked())
            tick(thread(comment(5, "loop: approve 3f9a1c2e")))

            assertEquals(1, posted.size)
            assertTrue(request().pending)
            assertEquals(emptyList(), events(ApprovalRequestAnchored.name))
            assertTrue(warnings.any { "cannot record the comment of approval request 3f9a1c2e" in it }, warnings.toString())

            recordFailure = null
            tick(thread(comment(5, "loop: approve 3f9a1c2e")))
            assertEquals(listOf("1000"), events(ApprovalRequestAnchored.name).map { it[Comments.COMMENT_ID] })
            assertEquals(1, posted.count { it.startsWith("Approval request") })
            assertTrue(request().answer!!.approved)
        }

    @Test
    fun `a reply whose post fails is posted again on the next ticks, at most three times in all`() =
        runTest {
            comments.anchor(asked())
            postFailure = IOException("The tracker answered 502: Bad Gateway")
            val replies = thread(comment(5, "loop: deny 3f9a1c2e too risky"))

            tick(replies)
            assertFalse(request().answer!!.approved)
            postFailure = null
            tick(replies)
            assertEquals(2, posted.size)
            assertTrue(posted.last().startsWith("Loop denied request 3f9a1c2e"), posted.last())
            tick(replies)
            assertEquals(2, posted.size)

            comments.anchor(asked(id = "44cc55dd", action = "pypi.org"))
            postFailure = IOException("The tracker answered 502: Bad Gateway")
            val more = thread(comment(30, "loop: approve 44cc55dd"))
            repeat(5) { tick(more) }
            postFailure = null
            tick(more)
            assertTrue(request("44cc55dd").answer!!.approved)
            assertEquals(3, posted.size)
            assertTrue(warnings.any { "given up after 3 tries" in it }, warnings.toString())
        }

    @Test
    fun `a request hours past its deadline is no longer read, and the store is read only back to then`() =
        runTest {
            // timeout_minutes raised to two hours since the request, which waited 30 minutes: the store reads it still.
            val channel = channel(timeout = 2.hours)
            channel.anchor(asked())
            host += 30.minutes + RequestComments.STALE_AFTER - 1.minutes
            tick(thread(comment(5, "loop: what now?")), channel = channel)
            assertEquals(1, threadReads)

            host += 2.minutes
            repeat(3) { tick(thread(comment(6, "loop: approve 3f9a1c2e")), channel = channel) }

            assertEquals(1, threadReads)
            assertTrue(request().pending)
            assertEquals(host - 2.hours - RequestComments.STALE_AFTER, reads.last())
        }

    @Test
    fun `a comment the wait of a question read is never read for a request, from the wait or from the store`() =
        runTest {
            comments.anchor(asked())
            store +=
                QuestionAnswered.event(
                    ts = host,
                    projectId = project,
                    data =
                        mapOf(
                            Tracker.BY to "octocat",
                            Tracker.CHARS to "9",
                            Comments.VIA to Comments.VIA_COMMENT,
                            Comments.COMMENT_ID to "2006",
                        ),
                    issueId = "26",
                )

            tick(thread(comment(5, "loop: use npm ci"), comment(6, "loop: the mirror")), readByWait = setOf("2005"))
            tick(thread(comment(5, "loop: use npm ci"), comment(6, "loop: the mirror")), channel = channel(), readByWait = setOf("2005"))

            assertEquals(1, posted.size)
            assertEquals(emptyList(), ignored())
        }

    @Test
    fun `the approval or the denial of a request anchored on the issue is claimed, so the wait of a question skips it`() =
        runTest {
            comments.anchor(asked())

            assertEquals(RequestClaim.Skip, comments.claims(project, "26", "loop: approve 3F9A1C2E"))
            assertEquals(RequestClaim.Skip, channel().claims(project, "26", "loop: deny 3f9a1c2e not now"))
            assertEquals(RequestClaim.Closed("3f9a1c2e"), comments.claims(project, "27", "loop: approve 3f9a1c2e"), "another issue's")
            assertEquals(
                RequestClaim.Closed("99999999", named = false),
                comments.claims(project, "26", "loop: approve 99999999"),
                "mistyped",
            )
            assertEquals(
                RequestClaim.Closed("3f9a1c2e", open = true),
                comments.claims(project, "26", "loop: approve 3f9a1c2e please"),
                "near miss",
            )
            assertEquals(RequestClaim.None, comments.claims(project, "26", "loop: use the mirror"))
        }

    @Test
    fun `op-11 a near miss naming a request of the issue in any state is closed, never the wait's to read`() =
        runTest {
            comments.anchor(asked())
            comments.anchor(asked("bbbb2222"))
            RequestAnswers(transaction, clock).answer(project, "bbbb2222", true, "soule", null) { true }
            val nearMisses =
                listOf(
                    "loop: approve 3f9a1c2e.",
                    "loop: approve 3f9a1c2e thanks",
                    "loop: approve request 3f9a1c2e",
                    "loop: approve `3f9a1c2e`",
                    "loop: approve 3F9A1C2E\n\n-- \nSoule, sent from my phone",
                    "loop: approve 3f9a1c2e\n\n> On Dec 15 Loop wrote:\n> Approval request 3f9a1c2e",
                    "loop: deny 3f9a1c2e, too risky",
                    "loop: Approve: 3f9a1c2e!",
                )

            for (text in nearMisses) {
                assertEquals(RequestClaim.Closed("3f9a1c2e", open = true), comments.claims(project, "26", text), text)
                assertEquals(
                    RequestClaim.Closed("bbbb2222"),
                    comments.claims(project, "26", text.replace("3f9a1c2e", "bbbb2222", ignoreCase = true)),
                    text,
                )
            }
            assertEquals(
                RequestClaim.Closed("3f9a1c2e", open = true),
                comments.claims(project, "26", "loop: approve 3f9a1c2e", onIssue = false),
            )
        }

    @Test
    fun `op-11 an exact reply naming an id of a request's shape that is no request of the issue is closed`() =
        runTest {
            comments.anchor(asked())
            asked("cccc3333", issue = "27")

            assertEquals(
                RequestClaim.Closed("3f9a1c2f", named = false),
                comments.claims(project, "26", "loop: approve 3f9a1c2f"),
                "mistyped",
            )
            assertEquals(RequestClaim.Closed("cccc3333"), comments.claims(project, "26", "loop: deny cccc3333 no"), "another issue's")
        }

    @Test
    fun `op-11 a comment naming a request of the project in any state is closed whatever its first word`() =
        runTest {
            comments.anchor(asked())
            comments.anchor(asked("bbbb2222"))
            RequestAnswers(transaction, clock).answer(project, "bbbb2222", true, "soule", null) { true }
            asked("cccc3333", issue = "27")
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
                    "loop: approve %s.",
                    "loop: deny request %s",
                    "loop: deny the %s request",
                    "loop: deny host %s, not needed",
                    "loop: deny it %s",
                    "loop: deny no %s",
                    "loop: approve request %s",
                    "loop: approve it %s",
                )

            for (form in forms) {
                for (id in listOf("3f9a1c2e", "bbbb2222", "cccc3333")) {
                    val text = form.format(id)
                    assertEquals(RequestClaim.Closed(id, open = id == "3f9a1c2e"), comments.claims(project, "26", text), text)
                }
            }
            assertEquals(RequestClaim.None, comments.claims(project, "26", "loop: looks good, fixed in deadbeef"))
        }

    /**
     * op-11: every form a human may write around a request id, whatever [RequestReply.parse] makes of it. None may be the
     * wait's to read: only the exact reply to the open request anchored on the issue is the channel's, any other is closed.
     */
    @Test
    fun `op-11 no form of a comment naming a request is ever the wait's, however it parses`() =
        runTest {
            comments.anchor(asked())
            comments.anchor(asked("bbbb2222"))
            RequestAnswers(transaction, clock).answer(project, "bbbb2222", true, "soule", null) { true }
            asked("cccc3333", issue = "27")
            val verbs = listOf("approve", "deny", "approved", "denied", "ok", "yes", "")
            val before = listOf("", "request ", "the ", "it ", "no ", "host ", "`", "id: ")
            val after = listOf("", ".", "`", " request", ", not needed", " thanks", "\n\n-- \nSoule", "\n\n> Approval request x")

            for (verb in verbs) {
                for (lead in before) {
                    for (tail in after) {
                        for (id in listOf("3f9a1c2e", "3F9A1C2E", "bbbb2222", "cccc3333")) {
                            val text = "loop: $verb $lead$id$tail"
                            val exact = RequestReply.parse(text).let { it is RequestReply.Approve || it is RequestReply.Deny }
                            val expected =
                                when {
                                    !id.equals("3f9a1c2e", ignoreCase = true) -> RequestClaim.Closed(id)
                                    exact && lead.isEmpty() -> RequestClaim.Skip
                                    else -> RequestClaim.Closed("3f9a1c2e", open = true)
                                }
                            assertEquals(expected, comments.claims(project, "26", text), text)
                        }
                    }
                }
            }
        }

    @Test
    fun `op-11 an exact reply whose id holds a digit and has 6 to 10 hex characters but names no request is closed`() =
        runTest {
            comments.anchor(asked())
            val before = reads.size

            for (id in listOf("3f9a1c2", "3f9a1c2e1", "3f9a1c", "3f9a1c2e10")) {
                assertEquals(RequestClaim.Closed(id, named = false), comments.claims(project, "26", "loop: approve $id"), id)
                assertEquals(RequestClaim.Closed(id, named = false), comments.claims(project, "26", "loop: deny $id no"), id)
            }
            for (text in listOf("loop: approve facade", "loop: approve 3f9a1", "loop: approve 3f9a1c2e101", "loop: deny 12345g7 no")) {
                assertEquals(RequestClaim.None, comments.claims(project, "26", text), text)
            }
            assertEquals(before, reads.size, "no word of 8 hex characters, no read of the store")
        }

    @Test
    fun `op-11 a reply whose words have no request id's shape is the wait's and costs no read of the store`() =
        runTest {
            comments.anchor(asked())
            val before = reads.size

            for (text in listOf("loop: approve it", "loop: approve this", "loop: deny it, the tests fail", "loop: approve, looks good")) {
                assertEquals(RequestClaim.None, comments.claims(project, "26", text, commentId = "2005"), text)
            }
            assertEquals(before, reads.size)

            // A near miss whose word of that shape names no request: read once, then known.
            val commit = "loop: approve, fixed in deadbeef"
            assertEquals(RequestClaim.None, comments.claims(project, "26", commit, commentId = "2006"))
            val once = reads.size
            assertEquals(RequestClaim.None, comments.claims(project, "26", commit, commentId = "2006"))
            assertEquals(once, reads.size)
            assertEquals(
                RequestClaim.Closed("3f9a1c2e", open = true),
                comments.claims(project, "26", "loop: looks good 3f9a1c2e"),
                "names a request",
            )
        }

    @Test
    fun `op-11 the exact reply to an open request whose anchor is posted and not yet recorded is skipped, not used up`() =
        runTest {
            recordFailure = IOException("database is locked")
            comments.anchor(asked())
            recordFailure = null

            assertEquals(RequestClaim.Skip, comments.claims(project, "26", "loop: approve 3f9a1c2e"))
        }

    @Test
    fun `op-07 the anchor mentions the approvers after Loop's replies and before the agent's reason`() =
        runTest {
            channel(approvers = listOf("alice", "bob")).anchor(asked())

            val text = posted.single()
            val mention = text.indexOf("For the approvers: @alice, @bob.")
            assertTrue(mention > text.indexOf("With no answer by then the request is denied."), text)
            assertTrue(mention < text.indexOf("The agent's reason"), text)
        }

    @Test
    fun `op-11 the anchor of a request the guard advised to deny shows the advice inert, after the agent's reason`() {
        val advised = asked().copy(advice = ApprovalRequest.deniedAdvice("the issue needs no `network` <b>here</b>"))

        val text = RequestComments.anchorText(advised)

        assertTrue(
            text.endsWith("The guard's advice: ` the guard advises deny: the issue needs no 'network' <b>here</b> `"),
            text,
        )
        assertTrue(text.indexOf("The guard's advice") > text.indexOf("The agent's reason"), text)
        assertFalse("guard's advice" in RequestComments.anchorText(asked("bbbb2222")))
    }

    @Test
    fun `op-11 a request whose guard decision was not recorded is anchored with its advice and still reads its replies`() =
        runTest {
            val checking = asked(guard = "haiku")
            assertTrue(checking.guardChecking)
            val told = checking.copy(advice = ApprovalRequest.deniedAdvice("not needed"))

            comments.anchor(told)
            tick(thread(comment(5, "loop: approve 3f9a1c2e")))

            assertTrue("The guard's advice: ` the guard advises deny: not needed `" in posted.first(), posted.first())
            assertTrue(request().answer!!.approved)
        }

    @Test
    fun `op-11 a denial reason is redacted before it is cut, so a cut never leaves part of a secret`() =
        runTest {
            comments.anchor(asked())
            val reason = "x".repeat(ApprovalRequests.REASON_MAX - 5) + "ghp_secret"

            tick(thread(comment(5, "loop: deny 3f9a1c2e $reason")))

            val kept = request().answer!!.reason!!
            assertFalse("ghp_" in kept, kept)
            assertTrue(kept.endsWith("[REDA"), kept)
        }

    @Test
    fun `op-11 a reply to a request denied by its deadline says so, never that someone denied it`() =
        runTest {
            comments.anchor(asked())
            host += 31.minutes

            tick(thread(comment(5, "loop: approve 3f9a1c2e"), comment(6, "loop: approve 3f9a1c2e")))

            assertTrue(posted[1].startsWith("Request 3f9a1c2e had no answer in 30 minutes, so it was denied before"), posted[1])
            assertEquals(
                "Request 3f9a1c2e had no answer in 30 minutes, so it was already denied, and comment 2006 by octocat changed nothing.",
                posted[2].substringBefore("\n"),
            )
        }

    @Test
    fun `op-11 a remark after a reply decided the only request of the tick is not answered with how to decide it`() =
        runTest {
            comments.anchor(asked())

            tick(thread(comment(5, "loop: approve 3f9a1c2e"), comment(6, "loop: thanks")))

            assertTrue(request().answer!!.approved)
            assertEquals(2, posted.size)
            assertFalse(posted.any { "To decide request" in it }, posted.toString())
        }

    @Test
    fun `op-11 only an open request is claimed, a reply naming one answered or stale is closed, never the wait's to decide`() =
        runTest {
            comments.anchor(asked())
            comments.anchor(asked("bbbb2222"))
            assertEquals(RequestClaim.Skip, comments.claims(project, "26", "loop: approve 3f9a1c2e"))

            RequestAnswers(transaction, clock).answer(project, "3f9a1c2e", true, "soule", null) { true }
            assertEquals(
                RequestClaim.Closed("3f9a1c2e"),
                comments.claims(project, "26", "loop: approve 3f9a1c2e"),
                "answered from a terminal",
            )

            host += 30.minutes + RequestComments.STALE_AFTER
            assertEquals(
                RequestClaim.Closed("bbbb2222"),
                comments.claims(project, "26", "loop: deny bbbb2222"),
                "past its deadline and stale",
            )

            host += 30.days
            assertEquals(RequestClaim.Closed("bbbb2222"), comments.claims(project, "26", "loop: deny bbbb2222"), "past the read window")
            assertEquals(RequestClaim.None, comments.claims(project, "26", "loop: approve it"), "no request of the issue")
        }

    @Test
    fun `op-11 a reply to an open request is closed on the pull request or when the request has no anchor`() =
        runTest {
            comments.anchor(asked())
            asked("bbbb2222")

            assertEquals(
                RequestClaim.Closed("3f9a1c2e", open = true),
                comments.claims(project, "26", "loop: approve 3f9a1c2e", onIssue = false),
            )
            assertEquals(RequestClaim.Closed("bbbb2222", open = true), comments.claims(project, "26", "loop: approve bbbb2222"))
        }

    @Test
    fun `op-11 a store that cannot be read skips a reply for this tick, never leaves it to the wait`() =
        runTest {
            comments.anchor(asked())
            eventsFailure = IOException("database is locked")

            assertEquals(RequestClaim.Skip, comments.claims(project, "26", "loop: approve 3f9a1c2e"))
            assertEquals(RequestClaim.None, comments.claims(project, "26", "loop: looks good"), "no reply to a request, no read")
        }

    @Test
    fun `op-11 a comment a wait read is never read as a reply once the wait ended, its decision event lost`() =
        runTest {
            comments.anchor(asked())
            comments.learnRead(listOf("2005"))

            tick(thread(comment(5, "loop: looks good, merge it")))

            assertEquals(1, posted.size, "the anchor alone")
            assertEquals(emptyList(), ignored())
        }

    @Test
    fun `op-11 what the channel keeps of a request and its comments goes once it left the read window`() =
        runTest {
            comments.anchor(asked())
            tick(thread(comment(5, "loop: approve 3f9a1c2e")))
            comments.learnRead(listOf("2007"))
            assertEquals(RequestClaim.Skip, comments.claims(project, "26", "loop: approve 3f9a1c2e", commentId = "2005"))

            host += ApprovalRequest.DEFAULT_TIMEOUT + RequestComments.STALE_AFTER + 1.minutes
            tick(thread())

            assertEquals(0, comments.kept(), "nothing kept past the window")
        }

    @Test
    fun `op-11 a comment that answered a request stays claimed once the request is answered, so no wait reads it again`() =
        runTest {
            comments.anchor(asked())
            tick(thread(comment(5, "loop: approve 3f9a1c2e")))
            assertTrue(request().answer!!.approved)

            assertEquals(RequestClaim.Skip, comments.claims(project, "26", "loop: approve 3f9a1c2e", commentId = "2005"))
            assertEquals(
                RequestClaim.Closed("3f9a1c2e"),
                comments.claims(project, "26", "loop: approve 3f9a1c2e", commentId = "2009"),
                "a later comment is closed for the wait",
            )

            // A restarted channel learns it from the store.
            val restarted = channel()
            assertEquals(RequestClaim.Skip, restarted.claims(project, "26", "loop: approve 3f9a1c2e", commentId = "2005"))
        }

    @Test
    fun `op-11 a comment a wait took as its approval or send back is never read as a reply`() =
        runTest {
            comments.anchor(asked())
            for ((definition, id) in listOf(ApprovalGiven to "2005", SentBack to "2006")) {
                store +=
                    definition.event(
                        ts = host,
                        projectId = project,
                        data = mapOf(Comments.VIA to Comments.VIA_COMMENT, Comments.COMMENT_ID to id),
                        runId = RunId("r1"),
                        issueId = "26",
                        issueIdentifier = "#26",
                        attemptId = AttemptId("a1"),
                    )
            }

            tick(thread(comment(5, "loop: looks good, merge it"), comment(6, "loop: rename the button first")))

            assertEquals(1, posted.size)
            assertEquals(emptyList(), ignored())
        }

    @Test
    fun `op-11 a remark the store does not record gets no reply, and the next tick records it and replies once`() =
        runTest {
            comments.anchor(asked())
            val remark = thread(comment(5, "loop: use the mirror"))

            recordFailure = IOException("disk full")
            tick(remark)
            assertEquals(1, posted.size, "no reply while the record failed")

            recordFailure = null
            tick(remark)
            tick(remark)

            assertEquals(listOf("2005" to CommentIgnored.REMARK), ignored())
            assertEquals(2, posted.size)
        }

    @Test
    fun `op-11 a flood of strangers past the cap never silences an approver's records`() =
        runTest {
            comments.anchor(asked())
            val flood = (1..25).map { comment(it, "loop: approve 3f9a1c2e", author = "mallory") }

            tick(thread(*(flood + comment(30, "loop: use the mirror")).toTypedArray()))

            val reasons = ignored().map { it.second }
            assertEquals(CommentAnswers.MAX_IGNORED, reasons.count { it == CommentIgnored.NOT_APPROVER })
            assertEquals(1, reasons.count { it == CommentIgnored.REMARK })
        }

    @Test
    fun `op-11 an anchor the store did not record is recorded again after the deadline, never posted twice`() =
        runTest {
            recordFailure = IOException("disk full")
            comments.anchor(asked())
            recordFailure = null
            host += 31.minutes

            tick(thread())

            assertEquals(1, posted.size)
            assertEquals("1000", events(ApprovalRequestAnchored.name).single()[Comments.COMMENT_ID])
        }

    @Test
    fun `op-11 an anchor call with a stale copy of a request answered since posts nothing`() =
        runTest {
            val stale = asked()
            RequestAnswers(transaction, clock).answer(project, "3f9a1c2e", false, "soule", null) { true }

            comments.anchor(stale)

            assertEquals(emptyList(), posted)
        }

    @Test
    fun `op-11 a lower timeout loaded since never hides a request asked with a longer one`() =
        runTest {
            var timeout = 120.minutes
            val live =
                RequestComments(
                    events = { projectId, since ->
                        reads += since
                        Result.success(store.filter { it.projectId == projectId && it.kind in RequestComments.KINDS && it.ts > since })
                    },
                    answers = RequestAnswers(transaction, clock),
                    clock = clock,
                    record = { request, definition, data ->
                        store += definition.event(ts = clock.now(), projectId = request.projectId, data = data, issueId = request.issueId)
                        Result.success(Unit)
                    },
                    post = { _, text ->
                        posted += text
                        Result.success(PostedComment((nextId++).toString(), github))
                    },
                    redact = { it },
                    timeout = { timeout },
                )
            live.read(project, { null }, null) { false }

            timeout = 5.minutes
            live.read(project, { null }, null) { false }

            assertEquals(reads[0], reads[1], "the store is read back as far as before the reload")
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `op-11 an anchor post never waits behind a tick that reads a slow thread`() =
        runTest {
            comments.anchor(asked())
            val gate = CompletableDeferred<Unit>()
            val slow =
                object : CommentThread {
                    override suspend fun comments(): Result<List<ThreadComment>> {
                        gate.await()
                        return Result.success(ownThread.toList())
                    }

                    override suspend fun tokenOwner(): Result<String> = Result.success("octocat")
                }

            val reading = launch { tick(slow) }
            runCurrent()
            comments.anchor(asked("bbbb2222", issue = "27"))

            assertEquals(2, posted.size, "the second anchor is posted while the tick still waits for the thread")
            gate.complete(Unit)
            reading.join()
        }

    @Test
    fun `op-12 a request's anchor GitHub took and the store lost is adopted by the next Loop, never posted twice`() =
        runTest {
            recordFailure = IOException("database is locked")
            comments.anchor(asked())
            recordFailure = null
            assertEquals(1, posted.size)
            assertEquals(RequestComments.anchorKey(request()), LoopMarker.anchorOf(posted.single()))

            // A restart: a new channel keeps nothing in memory.
            tick(thread(), channel = channel())

            assertEquals(1, posted.size, posted.toString())
            assertEquals("1000", events(ApprovalRequestAnchored.name).single()[Comments.COMMENT_ID])
        }

    @Test
    fun `op-12 a thread that cannot be read posts no request anchor, warned and recorded once, and a later tick posts it`() =
        runTest {
            asked()
            val broken =
                object : CommentThread {
                    override suspend fun comments(): Result<List<ThreadComment>> = Result.failure(IOException("GitHub is down"))

                    override suspend fun tokenOwner(): Result<String> = Result.success("octocat")
                }

            repeat(3) { tick(broken) }

            assertEquals(emptyList(), posted)
            assertEquals(1, warnings.count { it.contains("cannot look for the comment of approval request 3f9a1c2e") }, warnings.toString())
            val failed = events(CommentAnchorFailed.name).single()
            assertEquals("3f9a1c2e", failed[Comments.REQUEST])
            assertTrue(failed[Tracker.REASON].orEmpty().contains("GitHub is down"), failed.toString())

            tick(thread())
            assertEquals(1, posted.size)
        }

    @Test
    fun `op-12 a request's anchor marker written by a stranger is never adopted`() =
        runTest {
            asked()
            val forged = comment(1, "Hello\n\n${LoopMarker.anchored(RequestComments.anchorKey(request()))}", author = "mallory")

            tick(thread(forged))

            assertEquals(1, posted.size, posted.toString())
            assertEquals("1000", events(ApprovalRequestAnchored.name).single()[Comments.COMMENT_ID])
        }
}
