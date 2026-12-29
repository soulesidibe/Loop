package loop.core.channel

import kotlinx.coroutines.test.runTest
import loop.api.AttemptId
import loop.api.CommentThread
import loop.api.LoopMarker
import loop.api.PostedComment
import loop.api.ProjectId
import loop.api.RunId
import loop.api.ThreadComment
import loop.api.WaitReason
import loop.core.events.ApprovalGiven
import loop.core.events.CommentAnchorFailed
import loop.core.events.CommentIgnored
import loop.core.events.Comments
import loop.core.events.Delivery
import loop.core.events.EventDefinition
import loop.core.events.HumanTouched
import loop.core.events.SentBack
import loop.core.events.Tracker
import loop.core.orchestrator.FakeWaitingIssues
import loop.core.verify.DiffEntry
import loop.core.waiting.DiffScale
import loop.core.waiting.SendBacks
import loop.core.waiting.Wait
import loop.core.waiting.Waits
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * op-03: the comment channel of a verified result waiting for approval, on fake threads. The thread's times are
 * GitHub's; the host clock runs two hours ahead of them, so a comparison on the host's clock would read nothing. The
 * reader's decisions are recorded answers, keyed by the comment's text.
 */
class CommentApprovalsTest {
    private val project = ProjectId("aaaaaaaaaaaaaaaa")
    private val github = Instant.parse("2026-12-15T10:00:00Z")
    private val host = github + 2.hours
    private val clock =
        object : Clock {
            override fun now(): Instant = host
        }
    private val anchor = PostedComment("100", github)
    private val store = FakeWaitingIssues()
    private val waits = Waits(store, project)
    private val recorded = mutableListOf<Pair<EventDefinition, Map<String, String>>>()
    private val posted = mutableListOf<String>()
    private var nextId = 1000L
    private var postFailure: Throwable? = null

    /** The texts the reader was asked about, in order. */
    private val asked = mutableListOf<String>()

    /** The reader's recorded answers by comment text, prefix dropped; a text absent here fails, as a timeout would. */
    private val answers =
        mutableMapOf(
            "looks good, merge it" to ApprovalReading.Decision.Approve,
            "rename the button first" to ApprovalReading.Decision.SendBack,
            "let me check tonight" to ApprovalReading.Decision.None,
            "do not merge this yet" to ApprovalReading.Decision.None,
            "looks good, merge it, but rename the button first" to ApprovalReading.Decision.SendBack,
        )

    /** The comments Loop posted, as GitHub would list them after: with the marker, by the token's owner. */
    private val ownThread = mutableListOf<ThreadComment>()

    /** A failure each record of the channel gives, none when null (op-11). */
    private var recordFailure: Exception? = null

    /** The warnings the channel logged. */
    private val warned = mutableListOf<String>()

    /** The replies whose post failed, kept across the channels built in a test as the orchestrator keeps them (op-11). */
    private val replies = UnsentReplies()

    private fun approvals(approvers: List<String>? = null) =
        CommentApprovals(
            waits = waits,
            clock = clock,
            record = { _, definition, data ->
                recorded += definition to data
                recordFailure?.let { Result.failure(it) } ?: Result.success(Unit)
            },
            post = { _, text ->
                postFailure?.let { Result.failure(it) } ?: run {
                    posted += text
                    val comment = PostedComment((nextId++).toString(), github + 1.hours)
                    ownThread += ThreadComment(comment.id, "octocat", comment.at, comment.at, LoopMarker.mark(text))
                    Result.success(comment)
                }
            },
            redact = { it.replace("ghp_secret", "[REDACTED]") },
            read = { _, _, text ->
                asked += text
                answers[text]?.let { Result.success(it) } ?: Result.failure(IOException("the reader timed out"))
            },
            to = { it.to.orEmpty() },
            approvers = approvers,
            warn = { _, reason -> warned += reason },
            replies = replies,
        )

    private val approvals = approvals()

    private fun approval(
        pullRequest: String? = null,
        diff: DiffScale? = null,
        attempt: String = "a1",
    ): Wait.Approval =
        Wait.approval(
            project,
            "27",
            "#27",
            AttemptId(attempt),
            RunId("r1"),
            github,
            to = "review",
            fingerprint = "git:0123456789abcdef0123456789abcdef01234567:clean",
            pullRequest = pullRequest,
            state = "in_progress",
            diff = diff,
        )

    private suspend fun stored(wait: Wait.Approval): Wait.Approval {
        waits.save(wait).getOrThrow()
        return wait
    }

    private suspend fun current(): Wait.Approval = waits.read().getOrThrow().single() as Wait.Approval

    private fun comment(
        id: Long,
        text: String,
        author: String = "octocat",
        minutes: Int = (id % 100).toInt(),
        editedAfter: Int? = null,
    ): ThreadComment {
        val created = github + Duration.parse("${minutes}m")
        val updated = editedAfter?.let { created + Duration.parse("${it}m") } ?: created
        return ThreadComment(id.toString(), author, created, updated, text)
    }

    /** The `since` each read of a thread asked with, by the thread's origin (op-16). */
    private val sinces = mutableListOf<Pair<String?, Instant?>>()

    private fun thread(
        vararg comments: ThreadComment,
        own: Boolean = true,
        origin: String? = null,
    ): CommentThread =
        object : CommentThread {
            override suspend fun comments(): Result<List<ThreadComment>> =
                Result.success(comments.toList() + if (own) ownThread else emptyList())

            override suspend fun comments(since: Instant?): Result<List<ThreadComment>> {
                sinces += origin to since
                return comments()
            }

            override val origin: String? = origin

            override suspend fun tokenOwner(): Result<String> = Result.success("octocat")
        }

    private suspend fun read(
        issue: CommentThread,
        pullRequest: CommentThread? = null,
        state: String? = "in_progress",
    ): Wait.Approval? = approvals.read(current(), issue, pullRequest, approvers = null, state = state)

    private fun events(definition: EventDefinition) = recorded.filter { it.first == definition }.map { it.second }

    @Test
    fun `the anchor of a new wait names the commit the wait is for and how to answer`() =
        runTest {
            stored(approval())

            val anchored = approvals.anchor(current())

            assertNotNull(anchored)
            assertEquals(PostedComment("1000", github + 1.hours), current().anchor)
            val text = posted.single()
            assertTrue(text.contains("commit 0123456789abcdef0123456789abcdef01234567"), text)
            assertTrue(text.contains("starts with loop:"), text)
            assertFalse(text.contains("pull request"), text)
        }

    @Test
    fun `the anchor of a wait that holds a pull request says its conversation counts too`() =
        runTest {
            stored(approval(pullRequest = PULL_REQUEST))

            approvals.anchor(current())

            assertTrue(posted.single().contains("or on its pull request"), posted.single())
        }

    @Test
    fun `a failed anchor post is recorded once, and the next tick posts it again`() =
        runTest {
            stored(approval())
            postFailure = IOException("GitHub is down, ghp_secret")

            approvals.anchor(current())
            approvals.anchor(current())

            assertNull(current().anchor)
            val failed = events(CommentAnchorFailed).single()
            assertFalse(failed.getValue(Tracker.REASON).contains("ghp_secret"))
            postFailure = null
            approvals.anchor(current())
            assertNotNull(current().anchor)
            assertFalse(current().anchorFailed)
        }

    @Test
    fun `a wait that falls back from a refused merge drops its anchor and gets a new one that says why`() =
        runTest {
            val merge = approval().anchored(anchor).read("150", ignored = false).merging(31, PULL_REQUEST, github)
            val fellBack = merge.refused(host, "the merge was refused: CI is red on the merged commit")
            stored(fellBack)

            assertNull(current().anchor)
            assertTrue(current().commentsRead.isEmpty())
            approvals.anchor(current())

            val text = posted.single()
            assertTrue(text.contains("waits for approval again"), text)
            assertTrue(text.contains("CI is red on the merged commit"), text)
            assertTrue(text.contains("commit 0123456789abcdef0123456789abcdef01234567"), text)
            assertEquals("1000", current().anchor?.id)
        }

    @Test
    fun `a wait that falls back from a failed delivery gets a new anchor that says why`() =
        runTest {
            val approved = approval().anchored(anchor)
            stored(approved.unapproved("cannot push the branch: 403"))
            assertNull(current().anchor)

            approvals.anchor(current())

            assertTrue(posted.single().contains("cannot push the branch: 403"), posted.single())
            assertEquals("1000", current().anchor?.id)
        }

    @Test
    fun `a loop approval written during the merge wait never approves the wait after a refused merge or a red CI`() =
        runTest {
            val merge = approval().anchored(anchor).merging(31, PULL_REQUEST, github)
            stored(merge.refused(host, "CI is red"))
            // The orchestrator posts an anchor only for a wait that has none.
            assertNull(current().anchor)
            approvals.anchor(current())
            // Written during the merge wait: after the first anchor, before the new one, on either thread.
            val duringMerge = comment(500, "loop: looks good, merge it")
            val onPullRequest = comment(501, "loop: looks good, merge it")

            val after = read(thread(duringMerge), thread(onPullRequest, own = false))

            assertNotNull(after)
            assertFalse(current().approved)
            assertTrue(asked.isEmpty())
            assertTrue(recorded.isEmpty())
            assertEquals(1, posted.size, "only the new anchor")
        }

    @Test
    fun `an approver's loop comment after the anchor approves a wait with no pull request, as loop approve does`() =
        runTest {
            stored(approval().anchored(anchor))

            val after = read(thread(comment(101, "Loop:  looks good, merge it ")))

            assertNotNull(after)
            assertTrue(current().approved)
            assertEquals("octocat", current().approvedBy)
            assertEquals(
                listOf(
                    mapOf(
                        Delivery.BY to "octocat",
                        Delivery.TO to "review",
                        Comments.VIA to Comments.VIA_COMMENT,
                        Comments.COMMENT_ID to "101",
                    ),
                ),
                events(ApprovalGiven),
            )
            assertEquals(1, events(HumanTouched).size)
            assertTrue(posted.single().contains("approval"), posted.single())
            assertTrue(posted.single().contains("comment 101"), posted.single())
        }

    @Test
    fun `a comment another reader claims, a reply to a mid run request on the issue, is skipped, not read nor recorded`() =
        runTest {
            stored(approval().anchored(anchor))
            val claimed: suspend (ThreadComment, Boolean) -> RequestClaim = { comment, _ ->
                if (comment.text.contains("approve 3f9a1c2e")) RequestClaim.Skip else RequestClaim.None
            }
            val issue = thread(comment(101, "loop: approve 3f9a1c2e"))

            approvals.read(current(), issue, null, approvers = null, state = "in_progress", claimed = claimed)

            assertFalse(current().approved)
            assertFalse("101" in current().commentsRead)
            assertEquals(emptyList(), asked)
            assertEquals(emptyList(), recorded)
            assertEquals(emptyList(), posted)

            val next = thread(comment(101, "loop: approve 3f9a1c2e"), comment(102, "loop: looks good, merge it"))
            approvals.read(current(), next, null, approvers = null, state = "in_progress", claimed = claimed)

            assertTrue(current().approved)
            assertEquals(listOf("looks good, merge it"), asked)
        }

    @Test
    fun `a wait that holds a pull request is approved from its conversation`() =
        runTest {
            stored(approval(pullRequest = PULL_REQUEST).anchored(anchor))

            read(thread(), thread(comment(102, "loop: looks good, merge it"), own = false))

            assertTrue(current().approved)
            assertEquals("102", events(ApprovalGiven).single()[Comments.COMMENT_ID])
            assertEquals(1, posted.size)
        }

    @Test
    fun `op-16 the issue and the pull request are read since a minute before the anchor`() =
        runTest {
            stored(approval(pullRequest = PULL_REQUEST).anchored(anchor))

            read(thread(origin = "api.github.com"), thread(own = false, origin = "pr"))

            assertEquals(listOf<Pair<String?, Instant?>>("api.github.com" to github - 1.minutes, "pr" to github - 1.minutes), sinces)
        }

    @Test
    fun `op-16 the same id on the issue and on a pull request of another origin names two comments, both read`() =
        runTest {
            stored(approval(pullRequest = PULL_REQUEST).anchored(anchor))

            read(
                thread(comment(101, "loop: let me check tonight", minutes = 1), origin = "api.github.com"),
                thread(comment(101, "loop: looks good, merge it", minutes = 2), own = false, origin = "ghe.example.com"),
            )

            assertEquals(listOf("let me check tonight", "looks good, merge it"), asked)
            assertTrue(current().approved)
            assertEquals("101@ghe.example.com", events(ApprovalGiven).single()[Comments.COMMENT_ID])
            assertTrue("101" in current().commentsRead)
        }

    @Test
    fun `op-16 comments of two origins are read in GitHub's created_at order, never by their unrelated ids`() =
        runTest {
            stored(approval(pullRequest = PULL_REQUEST).anchored(anchor))

            read(
                thread(comment(150, "loop: rename the button first", minutes = 20), origin = "api.github.com"),
                thread(comment(200, "loop: looks good, merge it", minutes = 10), own = false, origin = "ghe.example.com"),
            )

            assertEquals(listOf("looks good, merge it"), asked)
            assertTrue(current().approved)
        }

    @Test
    fun `op-16 a comment of another origin follows the anchor by created_at, whatever its id`() =
        runTest {
            stored(approval(pullRequest = PULL_REQUEST).anchored(anchor))

            read(
                thread(origin = "api.github.com"),
                thread(
                    comment(500, "loop: rename the button first", minutes = -10),
                    comment(5, "loop: looks good, merge it", minutes = 30),
                    own = false,
                    origin = "ghe.example.com",
                ),
            )

            assertEquals(listOf("looks good, merge it"), asked)
            assertTrue(current().approved)
        }

    @Test
    fun `op-16 the same id on the issue and its pull request of the same origin is one comment`() =
        runTest {
            stored(approval(pullRequest = PULL_REQUEST).anchored(anchor))

            read(
                thread(comment(101, "loop: let me check tonight"), origin = "api.github.com"),
                thread(comment(101, "loop: let me check tonight"), own = false, origin = "api.github.com"),
            )

            assertEquals(listOf("let me check tonight"), asked)
        }

    @Test
    fun `a wait that holds a pull request is approved from its issue too`() =
        runTest {
            stored(approval(pullRequest = PULL_REQUEST).anchored(anchor))

            read(thread(comment(103, "loop: looks good, merge it")), thread(own = false))

            assertTrue(current().approved)
        }

    @Test
    fun `the first comment read as a decision ends the wait, a later one is never read for it`() =
        runTest {
            stored(approval(pullRequest = PULL_REQUEST).anchored(anchor))

            read(thread(comment(104, "loop: looks good, merge it")), thread(comment(105, "loop: rename the button first"), own = false))
            read(thread(comment(104, "loop: looks good, merge it")), thread(comment(105, "loop: rename the button first"), own = false))

            assertTrue(current().approved)
            assertFalse(current().sentBack)
            assertEquals(listOf("looks good, merge it"), asked)
            assertTrue(events(SentBack).isEmpty())
            assertEquals(1, posted.size)
        }

    @Test
    fun `rename the button first sends the wait back with the comment as the reason`() =
        runTest {
            stored(approval().anchored(anchor))

            read(thread(comment(106, "loop: rename the button first")))

            val wait = current()
            assertTrue(wait.sentBack)
            assertEquals("rename the button first", wait.sentBackReason)
            assertEquals(
                listOf(
                    mapOf(
                        Delivery.BY to "octocat",
                        Delivery.REASON to "rename the button first",
                        Comments.VIA to Comments.VIA_COMMENT,
                        Comments.COMMENT_ID to "106",
                    ),
                ),
                events(SentBack),
            )
            assertTrue(posted.single().contains("sent the result back"), posted.single())
        }

    @Test
    fun `a comment that approves and asks for a change sends the wait back`() =
        runTest {
            stored(approval().anchored(anchor))

            read(thread(comment(107, "loop: looks good, merge it, but rename the button first")))

            assertTrue(current().sentBack)
            assertFalse(current().approved)
        }

    @Test
    fun `a remark, a negation and a quoted approval do nothing but a reply, each read once`() =
        runTest {
            stored(approval().anchored(anchor))
            answers["The build took long.\n> Looks good, merge it"] = ApprovalReading.Decision.None
            val comments =
                arrayOf(
                    comment(108, "loop: let me check tonight"),
                    comment(109, "loop: do not merge this yet"),
                    comment(110, "loop: The build took long.\n> Looks good, merge it"),
                )

            read(thread(*comments))
            read(thread(*comments))

            val wait = current()
            assertFalse(wait.approved)
            assertFalse(wait.sentBack)
            assertEquals(setOf("108", "109", "110"), wait.commentsRead)
            assertEquals(3, asked.size)
            assertEquals(3, posted.size)
            assertTrue(posted.all { it.contains("as a remark and did nothing") }, posted.toString())
            // op-11: each remark is recorded, so the channel of the mid run requests never reads it once the wait ends.
            assertEquals(listOf("108", "109", "110"), recorded.map { it.second[Comments.COMMENT_ID] })
            assertTrue(
                recorded.all { it.first == CommentIgnored && it.second[Tracker.REASON] == CommentIgnored.REMARK },
                recorded.toString(),
            )
            assertEquals(0, wait.commentsIgnored, "a remark does not count toward the cap of strangers")
        }

    @Test
    fun `a comment whose reader fails is neither read nor ignored, and the next tick reads it again`() =
        runTest {
            stored(approval().anchored(anchor))
            answers.remove("looks good, merge it")
            val comments = arrayOf(comment(111, "loop: looks good, merge it"), comment(112, "loop: let me check tonight"))

            read(thread(*comments))

            assertTrue(current().commentsRead.isEmpty())
            assertFalse(current().approved)
            assertTrue(recorded.isEmpty())
            assertTrue(posted.isEmpty())
            // No later comment is read before it.
            assertEquals(listOf("looks good, merge it"), asked)

            answers["looks good, merge it"] = ApprovalReading.Decision.Approve
            read(thread(*comments))

            assertTrue(current().approved)
            assertEquals("111", events(ApprovalGiven).single()[Comments.COMMENT_ID])
        }

    @Test
    fun `comments before the anchor, without the prefix, by Loop or with its marker are never read`() =
        runTest {
            stored(approval().anchored(anchor))
            val before = comment(99, "loop: looks good, merge it", minutes = 200)
            val noPrefix = comment(113, "looks good, merge it")
            val marked = comment(114, LoopMarker.mark("loop: looks good, merge it"))
            val byLoop = ThreadComment("115", "octocat", github, github, "loop: looks good, merge it", byLoop = true)

            read(thread(before, noPrefix, marked, byLoop))

            assertFalse(current().approved)
            assertTrue(asked.isEmpty())
            assertTrue(recorded.isEmpty())
            assertTrue(posted.isEmpty())
        }

    @Test
    fun `a stranger's loop comment is ignored once with no reply, an edited one once with a reply`() =
        runTest {
            stored(approval().anchored(anchor))
            val stranger = comment(116, "loop: looks good, merge it", author = "mallory")
            val edited = comment(117, "loop: looks good, merge it", editedAfter = 3)

            read(thread(stranger, edited))
            read(thread(stranger, edited))

            assertFalse(current().approved)
            assertTrue(asked.isEmpty())
            assertEquals(
                listOf("116" to CommentIgnored.NOT_APPROVER, "117" to CommentIgnored.EDITED),
                events(CommentIgnored).map { it[Comments.COMMENT_ID] to it[Tracker.REASON] },
            )
            assertEquals(1, posted.size)
            assertTrue(posted.single().contains("edited"), posted.single())
        }

    @Test
    fun `an approval the core of loop approve refuses records one comment_ignored and one reply`() =
        runTest {
            stored(approval().anchored(anchor))
            val approve = comment(118, "loop: looks good, merge it")

            // A human moved the issue since the wait started: loop approve refuses it.
            read(thread(approve), state = "todo")
            read(thread(approve), state = "todo")

            assertFalse(current().approved)
            assertEquals(
                listOf("118" to CommentIgnored.MOVED),
                events(CommentIgnored).map { it[Comments.COMMENT_ID] to it[Tracker.REASON] },
            )
            assertEquals(1, posted.size)
            assertEquals(1, asked.size)
        }

    @Test
    fun `a loop approval written before a send back never approves the next result, even with a backdated head commit`() =
        runTest {
            stored(approval().anchored(anchor))
            val early = comment(119, "loop: let me check tonight")
            read(thread(early))
            // The next attempt's result, its head commit dated before everything, waits with its own anchor.
            waits.end(current()).getOrThrow()
            val next =
                Wait
                    .approval(
                        project,
                        "27",
                        "#27",
                        AttemptId("a2"),
                        RunId("r1"),
                        host,
                        to = "review",
                        fingerprint = "git:fedcba9876543210fedcba9876543210fedcba98:clean",
                        state = "in_progress",
                    ).anchored(PostedComment("2000", github + 3.hours))
            stored(next)
            val approvalForEarlier = comment(120, "loop: looks good, merge it", minutes = 300)

            read(thread(early, approvalForEarlier))

            assertFalse(current().approved)
            assertEquals(listOf("let me check tonight"), asked)
        }

    @Test
    fun `a wait with no anchor reads no comment`() =
        runTest {
            stored(approval())

            read(thread(comment(121, "loop: looks good, merge it")))

            assertFalse(current().approved)
            assertTrue(asked.isEmpty())
        }

    @Test
    fun `a wait already approved by the auto policy reads no comment`() =
        runTest {
            val auto =
                Wait.approval(
                    project,
                    "27",
                    "#27",
                    AttemptId("a1"),
                    RunId("r1"),
                    github,
                    to = "review",
                    fingerprint = "git:0123456789abcdef0123456789abcdef01234567:clean",
                    approvedBy = "auto",
                    approvedAt = github,
                )
            stored(auto)

            read(thread(comment(122, "loop: rename the button first")))

            assertTrue(asked.isEmpty())
            assertFalse(current().sentBack)
            assertEquals(WaitReason.Approval, current().reason)
        }

    private companion object {
        const val PULL_REQUEST = "https://github.com/octocat/Hello-World/pull/31"
    }

    @Test
    fun `op-07 the anchor ends by mentioning the approvers, so GitHub notifies them`() =
        runTest {
            stored(approval(pullRequest = PULL_REQUEST))

            approvals(listOf("alice", "bob")).anchor(current())

            assertTrue(
                posted.single().withoutMarker().endsWith(
                    "or on its pull request with a comment that starts with loop:, for example " +
                        "loop: looks good, merge it. To send it back, say what to change, for example loop: rename the button first. " +
                        "Only the comments of the approvers written after this one count, and Loop replies when it reads one.\n\n" +
                        "For the approvers: @alice, @bob.",
                ),
                posted.single(),
            )
        }

    @Test
    fun `op-11 a store write that fails leaves the approving comment unread, and the next tick approves with it`() =
        runTest {
            stored(approval().anchored(anchor))
            store.writeFailure = IOException("the disk is full")

            assertNull(read(thread(comment(101, "loop: looks good, merge it"))))

            store.writeFailure = null
            assertFalse(current().approved)
            assertEquals(emptySet(), current().commentsRead, "the comment that approves is read only with the approval")
            assertEquals(emptyList(), events(ApprovalGiven))

            read(thread(comment(101, "loop: looks good, merge it")))

            assertTrue(current().approved)
            assertEquals(setOf("101"), current().commentsRead, "read in the same write as the approval")
            assertEquals(1, events(ApprovalGiven).size)
        }

    @Test
    fun `op-11 a send back the store refuses since the read stops the loop with a whole sentence`() =
        runTest {
            val read = stored(approval().anchored(anchor))
            waits.sendBack("27", "soule", "Use Save.", host).getOrThrow()

            val after =
                approvals.read(
                    read,
                    thread(comment(101, "loop: rename the button first"), comment(102, "loop: looks good, merge it")),
                    null,
                    approvers = null,
                    state = "in_progress",
                )

            assertNull(after)
            assertEquals(listOf("rename the button first"), asked)
            assertTrue(
                posted.single().startsWith(
                    "Loop did not act on comment 101 by octocat: the result is already sent back, Loop dispatches it with the first reason.",
                ),
                posted.single(),
            )
            assertEquals("Use Save.", current().sentBackReason)
        }

    @Test
    fun `op-11 an approval or a send back read for an earlier wait of the issue says so, and changes nothing`() =
        runTest {
            for (text in listOf("loop: looks good, merge it", "loop: rename the button first")) {
                posted.clear()
                val read = stored(approval().anchored(anchor))
                stored(approval(attempt = "a2").anchored(anchor))

                assertNull(approvals.read(read, thread(comment(101, text)), null, approvers = null, state = "in_progress"))

                assertTrue(
                    posted.single().startsWith(
                        "Loop did not act on comment 101 by octocat: it was written for an earlier wait. Nothing changed.",
                    ),
                    posted.single(),
                )
                assertFalse(current().approved, text)
                assertFalse(current().sentBack, text)
                assertEquals(AttemptId("a2"), current().attemptId)
            }
        }

    @Test
    fun `op-11 a reason over the cap is refused, read once, and the next comment still decides`() =
        runTest {
            stored(approval().anchored(anchor))
            val long = "x".repeat(SendBacks.MAX_CHARS + 1)
            answers[long] = ApprovalReading.Decision.SendBack

            read(thread(comment(101, "loop: $long"), comment(102, "loop: looks good, merge it")))

            assertTrue(current().approved)
            assertFalse(current().sentBack)
            assertEquals(setOf("101", "102"), current().commentsRead)
            assertTrue(
                posted.first().startsWith(
                    "Loop did not act on comment 101 by octocat: the reason is ${SendBacks.MAX_CHARS + 1} characters, over the limit of " +
                        "${SendBacks.MAX_CHARS}. Nothing changed.",
                ),
                posted.first(),
            )
            assertEquals(listOf(CommentIgnored.TOO_LONG), events(CommentIgnored).map { it[Tracker.REASON] })
        }

    @Test
    fun `op-11 a pull request comment is asked about as one off the issue, which no open request claims`() =
        runTest {
            stored(approval(pullRequest = PULL_REQUEST).anchored(anchor))
            val claims = mutableListOf<Pair<String, Boolean>>()
            val claimed: suspend (ThreadComment, Boolean) -> RequestClaim = { comment, onIssue ->
                claims += comment.id to onIssue
                if (onIssue) RequestClaim.Skip else RequestClaim.None
            }

            approvals.read(
                current(),
                thread(comment(101, "loop: approve 3f9a1c2e")),
                thread(comment(102, "loop: looks good, merge it"), own = false),
                approvers = null,
                state = "in_progress",
                claimed = claimed,
            )

            assertEquals(listOf("101" to true, "102" to false), claims)
            assertTrue(current().approved)
            assertEquals(setOf("102"), current().commentsRead)
        }

    @Test
    fun `op-11 a reply that names a closed request is never shown to the reader, is read and replied to once`() =
        runTest {
            stored(approval(pullRequest = PULL_REQUEST).anchored(anchor))
            val claimed: suspend (ThreadComment, Boolean) -> RequestClaim = { comment, _ ->
                if (comment.text.contains("3f9a1c2e")) RequestClaim.Closed("3f9a1c2e") else RequestClaim.None
            }
            val issue = thread(comment(101, "loop: approve 3f9a1c2e"))
            val pullRequest = thread(comment(102, "loop: deny 3f9a1c2e too risky"), own = false)

            approvals.read(current(), issue, pullRequest, approvers = null, state = "in_progress", claimed = claimed)
            approvals.read(current(), issue, pullRequest, approvers = null, state = "in_progress", claimed = claimed)

            assertFalse(current().approved)
            assertFalse(current().sentBack)
            assertEquals(emptyList(), asked)
            assertEquals(setOf("101", "102"), current().commentsRead)
            assertEquals(2, posted.size, posted.toString())
            posted.forEach { assertTrue(it.contains("approval request 3f9a1c2e, which is already answered, not open"), it) }
            assertEquals(listOf(CommentIgnored.NOT_WAITING, CommentIgnored.NOT_WAITING), events(CommentIgnored).map { it[Tracker.REASON] })
        }

    @Test
    fun `op-11 a stranger's reply is never asked about as a request's, the approver check runs first`() =
        runTest {
            stored(approval().anchored(anchor))
            val claims = mutableListOf<String>()
            val claimed: suspend (ThreadComment, Boolean) -> RequestClaim = { comment, _ ->
                claims += comment.id
                RequestClaim.Skip
            }
            val flood = (1..25).map { comment(100L + it, "loop: approve 3f9a1c2e", author = "mallory", minutes = it) }

            approvals.read(current(), thread(*flood.toTypedArray()), null, approvers = null, state = "in_progress", claimed = claimed)
            approvals.read(current(), thread(*flood.toTypedArray()), null, approvers = null, state = "in_progress", claimed = claimed)

            assertEquals(emptyList(), claims)
        }

    @Test
    fun `op-11 an ignored comment whose record fails is logged`() =
        runTest {
            stored(approval().anchored(anchor))
            recordFailure = IOException("disk full")

            read(thread(comment(101, "loop: approve", editedAfter = 1)))

            assertTrue(warned.any { it.contains("cannot record comment 101 as ignored") && it.contains("disk full") }, warned.toString())
            assertEquals(1, posted.size)
        }

    @Test
    fun `op-11 a reply whose post fails is posted again on the next ticks, three tries in all`() =
        runTest {
            stored(approval().anchored(anchor))
            postFailure = IOException("GitHub is down")

            read(thread(comment(101, "loop: approve", editedAfter = 1)))
            assertEquals(1, replies.size)
            replies.retry()
            assertEquals(1, replies.size)
            replies.retry()
            assertEquals(0, replies.size)
            assertTrue(warned.any { it.contains("given up after 3 tries") }, warned.toString())

            stored(approval().anchored(anchor))
            read(thread(comment(102, "loop: approve", editedAfter = 1)))
            postFailure = null
            replies.retry()
            assertEquals(0, replies.size)
            assertTrue(posted.single().contains("comment 102"), posted.toString())
        }

    @Test
    fun `op-11 a stranger flood past the cap never silences an approver's records`() =
        runTest {
            stored(approval().anchored(anchor))
            val flood = (1..25).map { comment(100L + it, "loop: spam $it", author = "mallory", minutes = it) }

            read(thread(*(flood + comment(130, "loop: let me check tonight", minutes = 30)).toTypedArray()))

            val ignored = events(CommentIgnored)
            assertEquals(CommentAnswers.MAX_IGNORED, ignored.count { it[Tracker.BY] == "mallory" })
            assertEquals(listOf(CommentIgnored.REMARK), ignored.filter { it[Tracker.BY] == "octocat" }.map { it[Tracker.REASON] })
        }

    @Test
    fun `op-07 the evidence summary that anchors a wait mentions the approvers after how to answer`() {
        val lines = CommentApprovals.answerLines("abc1234", pullRequest = false, approvers = listOf("alice"))

        assertEquals("This approval is for the commit abc1234.\n\n${CommentApprovals.HOW_TO_ANSWER}\n\nFor the approvers: @alice.", lines)
        assertEquals(
            "This approval is for the commit abc1234.\n\n${CommentApprovals.HOW_TO_ANSWER}",
            CommentApprovals.answerLines("abc1234", false),
        )
    }

    @Test
    fun `op-17 the anchor gives the pull request and the scale of the diff, redacted, before how to answer`() =
        runTest {
            stored(approval(pullRequest = "$PULL_REQUEST?t=ghp_secret", diff = DiffScale(files = 3, added = 42, removed = 7)))

            approvals.anchor(current())

            val text = posted.single()
            assertTrue(
                text.contains(
                    "Pull request: $PULL_REQUEST?t=[REDACTED]\n" +
                        "Diff: 3 files changed, 42 lines added, 7 lines removed.\n\n" +
                        "This approval is for the commit 0123456789abcdef0123456789abcdef01234567.",
                ),
                text,
            )
            assertFalse(text.contains("ghp_secret"), text)
            assertTrue(text.withoutMarker().endsWith(CommentApprovals.HOW_TO_ANSWER_WITH_PULL_REQUEST), text)
        }

    @Test
    fun `op-17 a wait that falls back keeps its scale in the new anchor`() =
        runTest {
            stored(approval(diff = DiffScale(files = 2, added = 1, removed = 0, uncounted = 1)))
            waits.save(current().anchored(anchor).unapproved("the merge was refused")).getOrThrow()

            approvals.anchor(current())

            val text = posted.single()
            assertTrue(text.contains("Diff: 2 files changed, 1 line added, 0 lines removed, 1 file not counted.\n\n"), text)
            assertFalse(text.contains("Pull request:"), text)
            assertTrue(text.withoutMarker().endsWith(CommentApprovals.HOW_TO_ANSWER), text)
        }

    @Test
    fun `op-17 the evidence summary that anchors a wait gives the scale before the commit line`() {
        val lines = CommentApprovals.answerLines("abc1234", pullRequest = false, facts = CommentApprovals.facts(null, DiffScale(1, 10, 4)))

        assertEquals(
            "Diff: 1 file changed, 10 lines added, 4 lines removed.\n\nThis approval is for the commit abc1234.\n\n" +
                CommentApprovals.HOW_TO_ANSWER,
            lines,
        )
        assertNull(CommentApprovals.facts(null, null))
    }

    @Test
    fun `op-17 the scale of a diff is kept in the wait as one value and read back, a bad one read as none`() {
        val scale = DiffScale.of(listOf(DiffEntry("a.kt", 5, 2), DiffEntry("b.png", 0, 0, counted = false)))

        assertEquals(DiffScale(files = 2, added = 5, removed = 2, uncounted = 1), scale)
        assertEquals(scale, DiffScale.parse(scale?.wire()))
        assertNull(DiffScale.parse("three"))
        assertNull(DiffScale.parse("1,-1,0,0"))
        assertNull(DiffScale.of(emptyList()))
    }

    @Test
    fun `op-12 an approval anchor posted again after a failed summary holds the wait's checks and judgment calls`() =
        runTest {
            val wait =
                Wait.approval(
                    project,
                    "27",
                    "#27",
                    AttemptId("a1"),
                    RunId("r1"),
                    github,
                    to = "review",
                    fingerprint = "git:0123456789abcdef0123456789abcdef01234567:clean",
                    checks = "- ./gradlew test passed\n- ./gradlew ktlintCheck passed",
                    judgmentCalls = 2,
                    unproved = listOf("The copy is clear.", "Ask @acme/admins."),
                    state = "in_progress",
                )
            stored(wait)

            approvals.anchor(current(), thread())

            val text = posted.single()
            assertTrue("- ./gradlew test passed\n- ./gradlew ktlintCheck passed" in text, text)
            assertTrue("passed\n\nJudgment calls left to a human: 2\n- ` The copy is clear. `\n- ` Ask @acme/admins. `\n" in text, text)
            assertTrue("Fingerprint: git:0123456789abcdef0123456789abcdef01234567:clean" in text, text)
            assertTrue(text.withoutMarker().endsWith(CommentApprovals.HOW_TO_ANSWER), text)
            assertEquals(current().anchorKey, LoopMarker.anchorOf(text))
        }

    @Test
    fun `op-12 an approval anchor GitHub took and the store lost is adopted after a restart, never posted twice`() =
        runTest {
            stored(approval())
            store.writeFailure = IOException("database is locked")

            assertNull(approvals().anchor(current(), thread()))
            assertEquals(1, posted.size)
            assertNull(current().anchor)

            // A restart: a new channel keeps nothing in memory, the store works again.
            store.writeFailure = null
            approvals().anchor(current(), thread())

            assertEquals(1, posted.size, posted.toString())
            assertEquals(PostedComment("1000", github + 1.hours), current().anchor)
        }

    @Test
    fun `op-12 a thread that cannot be read posts no approval anchor, warned and recorded once, and a later tick posts it`() =
        runTest {
            stored(approval())
            val broken =
                object : CommentThread {
                    override suspend fun comments(): Result<List<ThreadComment>> = Result.failure(IOException("GitHub is down"))

                    override suspend fun tokenOwner(): Result<String> = Result.success("octocat")
                }

            repeat(3) { approvals.anchor(current(), broken) }

            assertEquals(emptyList(), posted)
            assertEquals(1, warned.count { it.contains("cannot look for the anchor of the wait") }, warned.toString())
            assertTrue(events(CommentAnchorFailed).single()[Tracker.REASON].orEmpty().contains("GitHub is down"))
            assertTrue(current().anchorFailed)

            approvals.anchor(current(), thread())
            assertEquals(1, posted.size)
            assertEquals(PostedComment("1000", github + 1.hours), current().anchor)
        }

    @Test
    fun `op-12 under a GitHub App only an anchor of the App's own bot login is adopted, never another App's`() =
        runTest {
            stored(approval())
            val key = current().anchorKey
            val other = comment(150, "Hello\n\n${LoopMarker.anchored(key)}", author = "other-app[bot]")
            val ours = comment(151, "Hello\n\n${LoopMarker.anchored(key)}", author = "loop-app[bot]")

            fun app(vararg comments: ThreadComment) =
                object : CommentThread {
                    override suspend fun comments(): Result<List<ThreadComment>> = Result.success(comments.toList())

                    override suspend fun tokenOwner(): Result<String> = Result.failure(IOException("an installation token has no user"))

                    override val postsAsBot: Boolean = true

                    override suspend fun author(): Result<String> = Result.success("loop-app[bot]")
                }

            approvals.anchor(current(), app(other))
            assertEquals(1, posted.size, "another App's marker is not Loop's anchor")

            stored(approval())
            approvals.anchor(current(), app(other, ours))
            assertEquals(1, posted.size, posted.toString())
            assertEquals(PostedComment("151", ours.createdAt), current().anchor)
        }

    @Test
    fun `op-12 an approval reply whose post fails transiently is posted again on the next tick`() =
        runTest {
            stored(approval().anchored(anchor))
            postFailure = IOException("The tracker answered 502")

            read(thread(comment(101, "loop: approve", editedAfter = 1)))
            assertEquals(1, replies.size)

            postFailure = null
            replies.retry()

            assertEquals(0, replies.size)
            assertTrue(posted.single().contains("comment 101"), posted.toString())
        }

    @Test
    fun `op-12 the anchor of an earlier fall back of the wait is never adopted for the next one`() =
        runTest {
            stored(approval())
            approvals.anchor(current(), thread())
            val first = current()
            // A refused merge sends the wait back unapproved: a new round, so a new anchor.
            stored(first.unapproved("the merge was refused"))
            assertEquals(null, current().anchor)
            assertTrue(current().anchorKey != first.anchorKey, current().anchorKey)

            approvals.anchor(current(), thread())

            assertEquals(2, posted.size, posted.toString())
            assertEquals(PostedComment("1001", github + 1.hours), current().anchor)
        }

    /** Loop-560: the merge wait that follows an anchored approval wait approved by octocat, its merge [called] or not. */
    private suspend fun merging(called: Boolean = false): Wait.Merge {
        val approved =
            Wait
                .approval(
                    project,
                    "27",
                    "#27",
                    AttemptId("a1"),
                    RunId("r1"),
                    github,
                    to = "review",
                    fingerprint = "git:0123456789abcdef0123456789abcdef01234567:clean",
                    pullRequest = PULL_REQUEST,
                    approvedBy = "octocat",
                    approvedAt = github,
                ).anchored(anchor)
        val merge = approved.merging(31, PULL_REQUEST, github).let { if (called) it.callingMerge() else it }
        waits.save(merge).getOrThrow()
        return merge
    }

    @Test
    fun `Loop-560 a send back comment on a merge wait whose merge is not called sends it back as loop send-back does`() =
        runTest {
            val merge = merging()
            assertEquals(anchor, merge.anchor)

            val after = approvals.readMerge(merge, thread(comment(106, "loop: rename the button first")), null, approvers = null)

            val wait = current()
            assertEquals(wait, after)
            assertEquals(WaitReason.Approval, wait.reason)
            assertTrue(wait.sentBack)
            assertFalse(wait.approved)
            assertEquals("rename the button first", wait.sentBackReason)
            assertEquals(
                listOf(
                    mapOf(
                        Delivery.BY to "octocat",
                        Delivery.REASON to "rename the button first",
                        Comments.VIA to Comments.VIA_COMMENT,
                        Comments.COMMENT_ID to "106",
                    ),
                ),
                events(SentBack),
            )
            assertEquals(1, events(HumanTouched).size, recorded.toString())
            assertTrue(posted.single().contains("sent the result back"), posted.single())
        }

    @Test
    fun `Loop-560 a merge wait whose merge is called reads no comment`() =
        runTest {
            val merge = merging(called = true)

            approvals.readMerge(merge, thread(comment(106, "loop: rename the button first")), null, approvers = null)

            assertTrue(asked.isEmpty())
            assertEquals(
                WaitReason.Merge,
                waits
                    .read()
                    .getOrThrow()
                    .single()
                    .reason,
            )
            assertTrue(recorded.isEmpty() && posted.isEmpty(), "$recorded $posted")
        }

    @Test
    fun `Loop-560 a merge wait takes only a send back, reads every other comment once and writes nothing for it`() =
        runTest {
            val merge = merging()
            val issue =
                thread(
                    comment(105, "loop: looks good, merge it"),
                    comment(106, "loop: let me check tonight"),
                    comment(107, "loop: rename the button first", author = "mallory"),
                )

            assertEquals(merge, approvals.readMerge(merge, issue, null, approvers = null))
            assertEquals(merge, approvals.readMerge(merge, issue, null, approvers = null))

            assertEquals(listOf("looks good, merge it", "let me check tonight"), asked)
            assertEquals(merge, waits.read().getOrThrow().single())
            assertTrue(recorded.isEmpty() && posted.isEmpty(), "$recorded $posted")
        }
}
