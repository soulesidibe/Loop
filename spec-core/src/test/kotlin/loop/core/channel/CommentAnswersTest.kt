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
import loop.core.events.CommentAnchorFailed
import loop.core.events.CommentIgnored
import loop.core.events.Comments
import loop.core.events.EventDefinition
import loop.core.events.HumanFacts
import loop.core.events.HumanTouched
import loop.core.events.QuestionAnswered
import loop.core.events.Tracker
import loop.core.orchestrator.FakeWaitingIssues
import loop.core.waiting.Answers
import loop.core.waiting.Asks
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
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * op-01: the comment channel of a `Waiting(ask)`, on a fake thread. The thread's times are GitHub's; the host clock runs
 * two hours ahead of them, so a comparison on the host's clock would read nothing.
 */
class CommentAnswersTest {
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

    /** The comments Loop posted, as GitHub would list them after: with the marker, by the token's owner. */
    private val ownThread = mutableListOf<ThreadComment>()

    /** A failure each record of the channel gives, none when null (op-11). */
    private var recordFailure: Exception? = null

    /** The warnings the channel logged. */
    private val warned = mutableListOf<String>()

    /** The replies whose post failed, kept across the channels built in a test as the orchestrator keeps them (op-11). */
    private val replies = UnsentReplies()

    private fun answers(
        approvers: List<String>? = null,
        unrecorded: UnrecordedAnchors = UnrecordedAnchors(),
    ) = CommentAnswers(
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
        approvers = approvers,
        warn = { _, reason -> warned += reason },
        replies = replies,
        unrecorded = unrecorded,
    )

    private val answers = answers()

    private fun wait(anchored: Boolean = true): Wait.Ask {
        val ask =
            Wait
                .ask(project, "26", "#26", AttemptId("a1"), RunId("r1"), github, "in_progress", "product")
                .asking("Question for a human (product): Which option?")
        return if (anchored) ask.anchored(anchor) else ask
    }

    private suspend fun stored(wait: Wait.Ask): Wait.Ask {
        waits.save(wait).getOrThrow()
        return wait
    }

    private suspend fun current(): Wait.Ask = waits.read().getOrThrow().single() as Wait.Ask

    private fun comment(
        id: Long,
        text: String,
        author: String = "octocat",
        minutes: Int = id.toInt() % 100,
        editedAfter: Int? = null,
    ): ThreadComment {
        val created = github + kotlin.time.Duration.parse("${minutes}m")
        val updated = editedAfter?.let { created + kotlin.time.Duration.parse("${it}m") } ?: created
        return ThreadComment(id.toString(), author, created, updated, text)
    }

    private fun thread(
        vararg comments: ThreadComment,
        owner: String = "octocat",
    ): CommentThread =
        object : CommentThread {
            override suspend fun comments(): Result<List<ThreadComment>> = Result.success(comments.toList() + ownThread)

            override suspend fun comments(since: Instant?): Result<List<ThreadComment>> {
                sinces += since
                return comments()
            }

            override suspend fun tokenOwner(): Result<String> = Result.success(owner)
        }

    /** The `since` each read of a thread asked with (op-16). */
    private val sinces = mutableListOf<Instant?>()

    @Test
    fun `op-16 the thread is read since a minute before the anchor`() =
        runTest {
            stored(wait())

            answers.read(current(), thread(), approvers = null)

            assertEquals(listOf<Instant?>(github - kotlin.time.Duration.parse("1m")), sinces)
        }

    private fun events(definition: EventDefinition) = recorded.filter { it.first == definition }.map { it.second }

    @Test
    fun `an approver's loop comment after the anchor answers the wait with its text, prefix dropped, as loop answer does`() =
        runTest {
            stored(wait())

            val after = answers.read(current(), thread(comment(101, "LOOP:   use the second option  ")), approvers = null)

            assertNotNull(after)
            assertTrue(after.answered)
            val wait = current()
            assertEquals("use the second option", wait.answer)
            assertEquals("octocat", wait.answeredBy)
            // The same records as loop answer, with the surface the answer came through.
            assertEquals(
                listOf(
                    mapOf(
                        Tracker.BY to "octocat",
                        Tracker.CHARS to "21",
                        Comments.VIA to Comments.VIA_COMMENT,
                        Comments.COMMENT_ID to "101",
                    ),
                ),
                events(QuestionAnswered),
            )
            assertEquals(1, events(HumanTouched).size)
            assertEquals(1, posted.size)
            assertTrue(posted.single().contains("comment 101"), posted.single())
        }

    @Test
    fun `the trace sentence says the answer came from an issue comment`() {
        val data = mapOf(Tracker.BY to "octocat", Tracker.CHARS to "21", Comments.VIA to Comments.VIA_COMMENT, Comments.COMMENT_ID to "101")

        assertEquals(
            "got the answer to its question from octocat in the issue comment 101, Loop dispatches it again",
            QuestionAnswered.humanSentence(data, HumanFacts.NONE),
        )
        assertEquals(
            "got the answer to its question from alice, Loop dispatches it again",
            QuestionAnswered.humanSentence(mapOf(Tracker.BY to "alice", Tracker.CHARS to "3"), HumanFacts.NONE),
        )
    }

    @Test
    fun `the anchor is compared on GitHub's ids, never on the host's clock, which runs ahead`() =
        runTest {
            stored(wait())
            // Created on GitHub after the anchor, but hours before the host's now.
            val answer = comment(101, "loop: yes", minutes = 1)

            assertTrue(answers.read(current(), thread(answer), approvers = null)!!.answered)
        }

    @Test
    fun `without numeric ids the anchor is compared on GitHub's created_at`() {
        val anchor = PostedComment("IC_b", github)

        assertTrue(CommentAnswers.after(ThreadComment("IC_a", "o", github + 1.hours, github + 1.hours, ""), anchor))
        assertFalse(CommentAnswers.after(ThreadComment("IC_c", "o", github - 1.hours, github - 1.hours, ""), anchor))
        // By id, a later id is after even when its created_at is equal.
        assertTrue(CommentAnswers.after(ThreadComment("101", "o", github, github, ""), PostedComment("100", github)))
        assertFalse(CommentAnswers.after(ThreadComment("99", "o", github + 1.hours, github + 1.hours, ""), PostedComment("100", github)))
    }

    @Test
    fun `comments before the anchor, without the prefix, by Loop or with the marker are skipped with no record`() =
        runTest {
            stored(wait().own("150"))
            val skipped =
                arrayOf(
                    comment(99, "loop: written before the question", minutes = 0),
                    comment(101, "Triage note: the second option looks right"),
                    comment(102, "the operator says loop: not first"),
                    comment(103, "loop: from another Loop\n\n${LoopMarker.TEXT}"),
                    comment(104, "loop: posted by this process").copy(byLoop = true),
                    comment(150, "loop: a reply of Loop whose marker a human removed"),
                )

            val after = answers.read(current(), thread(*skipped), approvers = null)

            assertFalse(after!!.answered)
            assertEquals(emptyList(), recorded)
            assertEquals(emptyList(), posted)
        }

    @Test
    fun `a comment another reader claims, a reply to a mid run request on the issue, is skipped, not read nor recorded`() =
        runTest {
            stored(wait())
            val claimed: suspend (ThreadComment) -> RequestClaim = {
                if (it.text.contains("approve 3f9a1c2e")) RequestClaim.Skip else RequestClaim.None
            }

            answers.read(current(), thread(comment(101, "loop: approve 3f9a1c2e")), approvers = null, claimed = claimed)

            assertFalse(current().answered)
            assertFalse("101" in current().commentsRead)
            assertEquals(emptyList(), recorded)
            assertEquals(emptyList(), posted)

            answers.read(current(), thread(comment(101, "loop: approve 3f9a1c2e"), comment(102, "loop: second")), null, claimed)

            assertEquals("second", current().answer)
        }

    @Test
    fun `op-11 a reply that names a closed request is never the answer, is read and replied to once`() =
        runTest {
            stored(wait())
            val claimed: suspend (ThreadComment) -> RequestClaim = {
                if (it.text.contains("3f9a1c2e")) RequestClaim.Closed("3f9a1c2e") else RequestClaim.None
            }
            val issue = thread(comment(101, "loop: deny 3f9a1c2e"))

            answers.read(current(), issue, approvers = null, claimed = claimed)
            answers.read(current(), issue, approvers = null, claimed = claimed)

            assertFalse(current().answered)
            assertEquals(setOf("101"), current().commentsRead)
            assertTrue(posted.single().contains("approval request 3f9a1c2e, which is already answered, not open"), posted.single())
            assertTrue(posted.single().contains("never answers the question"), posted.single())
            assertTrue(posted.single().contains("reword it without the id 3f9a1c2e"), posted.single())
            assertEquals(listOf(CommentIgnored.NOT_WAITING), events(CommentIgnored).map { it[Tracker.REASON] })
        }

    @Test
    fun `op-11 a stranger's reply is never asked about as a request's, and an ignored record that fails is logged`() =
        runTest {
            stored(wait())
            val claims = mutableListOf<String>()
            val claimed: suspend (ThreadComment) -> RequestClaim = {
                claims += it.id
                RequestClaim.Skip
            }
            recordFailure = IOException("disk full")

            answers.read(current(), thread(comment(101, "loop: approve 3f9a1c2e", author = "mallory")), null, claimed)

            assertEquals(emptyList(), claims)
            assertTrue(warned.any { it.contains("cannot record comment 101 as ignored") }, warned.toString())
        }

    @Test
    fun `a stranger's loop comment is recorded once with no reply, and the approver's after it answers`() =
        runTest {
            stored(wait())
            val stranger = comment(101, "loop: use the first option", author = "mallory")

            answers.read(current(), thread(stranger), approvers = listOf("octocat"))
            answers.read(current(), thread(stranger), approvers = listOf("octocat"))

            assertEquals(
                listOf(mapOf(Comments.COMMENT_ID to "101", Tracker.BY to "mallory", Tracker.REASON to CommentIgnored.NOT_APPROVER)),
                events(CommentIgnored),
            )
            assertEquals(emptyList(), posted)
            assertFalse(current().answered)

            answers.read(current(), thread(stranger, comment(102, "loop: second")), approvers = listOf("OctoCat"))

            assertEquals("second", current().answer)
            assertEquals(1, events(CommentIgnored).size)
        }

    @Test
    fun `a comment edited before it was read is refused with a reply, recorded once`() =
        runTest {
            stored(wait())
            val edited = comment(101, "loop: use the first option after all", editedAfter = 4)

            answers.read(current(), thread(edited), approvers = null)
            answers.read(current(), thread(edited), approvers = null)

            assertFalse(current().answered)
            assertEquals(listOf(CommentIgnored.EDITED), events(CommentIgnored).map { it[Tracker.REASON] })
            assertEquals(1, posted.size)
            assertTrue(posted.single().contains("edited"), posted.single())
        }

    @Test
    fun `a comment read once is never read again, even edited later`() =
        runTest {
            stored(wait())
            answers.read(current(), thread(comment(101, "loop:")), approvers = null)

            // The operator edits the refused comment into a valid answer: it was read, it changes nothing.
            answers.read(current(), thread(comment(101, "loop: now valid", editedAfter = 1)), approvers = null)

            assertFalse(current().answered)
            assertEquals(1, events(CommentIgnored).size)
            assertEquals(1, posted.size)
        }

    @Test
    fun `an empty or too long answer is refused with a reply, and the next comment is read`() =
        runTest {
            stored(wait())
            val tooLong = "loop: " + "x".repeat(Answers.MAX_CHARS + 1)

            answers.read(
                current(),
                thread(comment(101, "loop:   "), comment(102, tooLong), comment(103, "loop: the second one")),
                approvers = null,
            )

            assertEquals("the second one", current().answer)
            assertEquals(listOf(CommentIgnored.EMPTY, CommentIgnored.TOO_LONG), events(CommentIgnored).map { it[Tracker.REASON] })
            assertEquals(3, posted.size)
            assertTrue(posted[0].contains("the answer is empty"), posted[0])
            assertTrue(posted[1].contains("over the limit of ${Answers.MAX_CHARS}"), posted[1])
            assertEquals(1, events(QuestionAnswered).size)
        }

    @Test
    fun `Loop replies once per approver comment it reads, and never reads its replies back`() =
        runTest {
            stored(wait())
            answers.read(current(), thread(comment(101, "loop:")), approvers = null)
            assertEquals(1, posted.size)

            // The thread now lists Loop's reply, marked; the next ticks read nothing new.
            repeat(3) { answers.read(current(), thread(comment(101, "loop:")), approvers = null) }

            assertEquals(1, posted.size)
            assertEquals(1, events(CommentIgnored).size)
            assertEquals(listOf("1000"), current().ownComments.filter { it != anchor.id })
        }

    @Test
    fun `at most 20 comment_ignored records per wait, a stranger flooding the thread gets nothing more`() =
        runTest {
            stored(wait())
            val flood = (1..30).map { comment(100L + it, "loop: spam $it", author = "mallory", minutes = it) }.toTypedArray()

            answers.read(current(), thread(*flood), approvers = null)
            answers.read(current(), thread(*flood), approvers = null)

            assertEquals(CommentAnswers.MAX_IGNORED, events(CommentIgnored).size)
            assertEquals(emptyList(), posted)
        }

    @Test
    fun `a wait with no anchor reads no comment`() =
        runTest {
            stored(wait(anchored = false))

            val after = answers.read(current(), thread(comment(101, "loop: yes")), approvers = null)

            assertFalse(after!!.answered)
            assertEquals(emptyList(), recorded)
            assertEquals(emptyList(), posted)
        }

    @Test
    fun `a failed anchor post is tried again on each tick and recorded once, then the anchor is kept`() =
        runTest {
            stored(wait(anchored = false))
            postFailure = IOException("The tracker answered 502: Bad Gateway, ghp_secret")

            answers.anchor(current())
            answers.anchor(current())
            answers.anchor(current())

            assertEquals(listOf(mapOf(Tracker.REASON to "The tracker answered 502: Bad Gateway, [REDACTED]")), events(CommentAnchorFailed))
            assertNull(current().anchor)
            assertTrue(current().anchorFailed)

            postFailure = null
            answers.anchor(current())

            assertEquals(PostedComment("1000", github + 1.hours), current().anchor)
            assertFalse(current().anchorFailed)
            assertTrue(posted.single().contains(Asks.HOW_TO_ANSWER), posted.single())
            assertEquals(1, events(CommentAnchorFailed).size)
        }

    @Test
    fun `the token's owner is the approver by default, and only them`() =
        runTest {
            stored(wait())

            answers.read(current(), thread(comment(101, "loop: from alice", author = "alice"), owner = "octocat"), approvers = null)

            assertFalse(current().answered)
            assertEquals(listOf("alice"), events(CommentIgnored).map { it[Tracker.BY] })
        }

    @Test
    fun `an answer loop answer gave since the read wins, and the comment answers nothing`() =
        runTest {
            val read = stored(wait())
            waits.answer("26", "soule", "from the Mac", host).getOrThrow()

            assertNull(answers.read(read, thread(comment(101, "loop: from the phone")), approvers = null))

            assertEquals("from the Mac", current().answer)
            assertEquals(emptyList(), events(QuestionAnswered))
            assertEquals(WaitReason.Ask, current().reason)
        }

    @Test
    fun `op-11 an answer loop answer gave since the read is replied to with a whole sentence, and the loop stops`() =
        runTest {
            val read = stored(wait())
            waits.answer("26", "soule", "from the Mac", host).getOrThrow()

            assertNull(answers.read(read, thread(comment(101, "loop: from the phone"), comment(102, "loop: and this")), approvers = null))

            assertEquals(
                "Loop did not take comment 101 by octocat as the answer: the issue is already answered, Loop dispatches it with " +
                    "the first answer. Nothing changed. Answer with a new comment that starts with loop:",
                posted.single(),
            )
            assertEquals(listOf("101"), events(CommentIgnored).map { it[Comments.COMMENT_ID] })
        }

    @Test
    fun `op-11 an answer read for an earlier wait of the issue says so, and changes nothing`() =
        runTest {
            val read = stored(wait())
            val newer =
                stored(
                    Wait
                        .ask(project, "26", "#26", AttemptId("a2"), RunId("r1"), github + 1.hours, "in_progress", "product")
                        .asking("Question for a human (product): Which colour?")
                        .anchored(anchor),
                )

            assertNull(answers.read(read, thread(comment(101, "loop: use the second option")), approvers = null))

            assertEquals(
                "Loop did not take comment 101 by octocat as the answer: it was written for an earlier wait. Nothing changed. " +
                    "Answer with a new comment that starts with loop:",
                posted.single(),
            )
            assertFalse(current().answered)
            assertEquals(newer.attemptId, current().attemptId)
        }

    @Test
    fun `op-11 a store write that fails leaves the answering comment unread, and the next tick answers with it`() =
        runTest {
            stored(wait())
            store.writeFailure = IOException("the disk is full")

            assertNull(answers.read(current(), thread(comment(101, "loop: use the second option")), approvers = null))

            store.writeFailure = null
            assertFalse(current().answered)
            assertEquals(emptySet(), current().commentsRead, "the comment that answers is read only with the answer")
            assertEquals(emptyList(), events(QuestionAnswered))
            assertEquals(emptyList(), posted)

            val after = answers.read(current(), thread(comment(101, "loop: use the second option")), approvers = null)

            assertTrue(after!!.answered)
            assertEquals("use the second option", current().answer)
            assertEquals(setOf("101"), current().commentsRead, "read in the same write as the answer")
            assertEquals(1, events(QuestionAnswered).size)
        }

    @Test
    fun `op-11 a stranger flood past the cap never silences an approver's records`() =
        runTest {
            stored(wait())
            val flood = (1..25).map { comment(100L + it, "loop: spam $it", author = "mallory", minutes = it) }
            val approver = comment(130, "loop:  ", minutes = 30)

            answers.read(current(), thread(*(flood + approver).toTypedArray()), approvers = listOf("octocat"))

            val ignored = events(CommentIgnored)
            assertEquals(CommentAnswers.MAX_IGNORED, ignored.count { it[Tracker.BY] == "mallory" })
            assertEquals(listOf(CommentIgnored.EMPTY), ignored.filter { it[Tracker.BY] == "octocat" }.map { it[Tracker.REASON] })
            assertEquals(CommentAnswers.MAX_IGNORED, current().commentsIgnored, "only strangers count toward the cap")
            assertEquals(1, posted.size, "the approver gets a reply, no stranger does")
        }

    @Test
    fun `op-11 a reply that cannot be posted lets the loop read on, and the next comment answers`() =
        runTest {
            stored(wait())
            postFailure = IOException("The tracker answered 502")

            val after =
                answers.read(
                    current(),
                    thread(comment(101, "loop: first", editedAfter = 1), comment(102, "loop: second")),
                    approvers = null,
                )

            assertTrue(after!!.answered)
            assertEquals("second", current().answer)
        }

    @Test
    fun `op-07 the anchor of a question mentions the approvers after how to answer`() =
        runTest {
            stored(wait(anchored = false))

            answers(listOf("alice")).anchor(current())

            val text = posted.single()
            assertEquals(current().anchorKey, LoopMarker.anchorOf(text))
            assertTrue(text.withoutMarker().endsWith("${Asks.HOW_TO_ANSWER}\n\nFor the approvers: @alice."), text)
        }

    @Test
    fun `op-12 an anchor GitHub took and the store lost is adopted after a restart, never posted twice`() =
        runTest {
            stored(wait(anchored = false))
            store.writeFailure = IOException("database is locked")

            assertNull(answers().anchor(current(), thread()))
            assertEquals(1, posted.size)
            assertEquals(current().anchorKey, LoopMarker.anchorOf(posted.single()))
            assertNull(current().anchor)

            // A restart: nothing kept in memory, the store works again.
            store.writeFailure = null
            val after = answers().anchor(current(), thread())

            assertEquals(1, posted.size, posted.toString())
            assertEquals(PostedComment("1000", github + 1.hours), current().anchor)
            assertEquals(current(), after)
        }

    @Test
    fun `op-12 an anchor the store did not record is kept in memory and recorded on the next tick, even with no thread`() =
        runTest {
            stored(wait(anchored = false))
            val unrecorded = UnrecordedAnchors()
            store.writeFailure = IOException("database is locked")

            answers(unrecorded = unrecorded).anchor(current(), thread())
            assertEquals(1, unrecorded.size)
            assertTrue(warned.any { it.contains("cannot write the anchor of the question") }, warned.toString())

            store.writeFailure = null
            answers(unrecorded = unrecorded).anchor(current())

            assertEquals(1, posted.size, posted.toString())
            assertEquals(PostedComment("1000", github + 1.hours), current().anchor)
            assertEquals(0, unrecorded.size)
        }

    @Test
    fun `op-12 an anchor's marker written by a stranger, or the anchor of another wait, is never adopted`() =
        runTest {
            stored(wait(anchored = false))
            val key = current().anchorKey
            val forged = comment(150, "Hello\n\n${LoopMarker.anchored(key)}", author = "mallory")
            val other = comment(151, "Hello\n\n${LoopMarker.anchored("q.1")}")

            answers().anchor(current(), thread(forged, other))

            assertEquals(1, posted.size, posted.toString())
            assertEquals(PostedComment("1000", github + 1.hours), current().anchor)
        }

    @Test
    fun `op-12 a thread that cannot be read posts no anchor, warned and recorded once, and the next tick does`() =
        runTest {
            stored(wait(anchored = false))
            val broken =
                object : CommentThread {
                    override suspend fun comments(): Result<List<ThreadComment>> = Result.failure(IOException("GitHub is down"))

                    override suspend fun tokenOwner(): Result<String> = Result.success("octocat")
                }

            repeat(3) { answers().anchor(current(), broken) }
            assertEquals(emptyList(), posted)
            assertEquals(1, warned.count { it.contains("cannot look for the anchor of the question") }, warned.toString())
            assertTrue(events(CommentAnchorFailed).single()[Tracker.REASON].orEmpty().contains("GitHub is down"))
            assertTrue(current().anchorFailed)

            answers().anchor(current(), thread())
            assertEquals(1, posted.size)
        }

    @Test
    fun `op-12 a reply whose post fails transiently is posted again on the next tick`() =
        runTest {
            stored(wait())
            postFailure = IOException("The tracker answered 502")

            answers.read(current(), thread(comment(101, "loop: first", editedAfter = 1)), approvers = null)
            assertEquals(1, replies.size)

            postFailure = null
            replies.retry()

            assertEquals(0, replies.size)
            assertTrue(posted.single().contains("comment 101") || posted.single().contains("#issuecomment-101"), posted.toString())
        }
}
