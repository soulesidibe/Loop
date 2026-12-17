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

    private fun approvals(approvers: List<String>? = null) =
        CommentApprovals(
            waits = waits,
            clock = clock,
            record = { _, definition, data -> recorded += definition to data },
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
        )

    private val approvals = approvals()

    private fun approval(
        pullRequest: String? = null,
        diff: DiffScale? = null,
    ): Wait.Approval =
        Wait.approval(
            project,
            "27",
            "#27",
            AttemptId("a1"),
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

    private fun thread(
        vararg comments: ThreadComment,
        own: Boolean = true,
    ): CommentThread =
        object : CommentThread {
            override suspend fun comments(): Result<List<ThreadComment>> =
                Result.success(comments.toList() + if (own) ownThread else emptyList())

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
            val claimed: suspend (ThreadComment) -> Boolean = { it.text.contains("approve 3f9a1c2e") }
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
            assertTrue(recorded.isEmpty())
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
                posted.single().endsWith(
                    "or on its pull request with a comment that starts with loop:, for example " +
                        "loop: looks good, merge it. To send it back, say what to change, for example loop: rename the button first. " +
                        "Only the comments of the approvers written after this one count, and Loop replies when it reads one.\n\n" +
                        "For the approvers: @alice, @bob.",
                ),
                posted.single(),
            )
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
            assertTrue(text.endsWith(CommentApprovals.HOW_TO_ANSWER_WITH_PULL_REQUEST), text)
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
            assertTrue(text.endsWith(CommentApprovals.HOW_TO_ANSWER), text)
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
}
