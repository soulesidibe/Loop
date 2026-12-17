package loop.core.orchestrator

import loop.api.CommentThread
import loop.api.HumanChannel
import loop.api.HumanNotice
import loop.api.LedgerTokens
import loop.api.LoopMarker
import loop.api.PostedComment
import loop.api.RiskReview
import loop.api.RiskReviewer
import loop.api.ThreadComment
import loop.api.TrackerError
import loop.core.channel.CommentApprovals
import loop.core.waiting.Wait
import loop.core.workflow.ChannelConfig
import loop.core.workflow.WorkflowFile
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * op-12: the comment channel of an approval wait that falls back unapproved, seen from the human's side. It is the
 * tracker's comment thread, where Loop's comments get ids from 300 up, and the human channel, which keeps what the
 * tracker and the store held when each notice came, so a test checks that the anchor was posted and saved first.
 */
internal class AnchorFirstFixture(
    private val tracker: FakeTracker,
    private val waiting: FakeWaitingIssues,
) : HumanChannel {
    /** What the tracker and the store held when a notice came. */
    class AtNotice(
        val notice: HumanNotice,
        val comments: List<String>,
        val ids: List<String>,
        val wait: Wait.Approval?,
    )

    /** The comments of the thread a human wrote, in order. */
    val replies = mutableListOf<ThreadComment>()

    /** The ids of Loop's comments, in order. */
    val posted = mutableListOf<String>()

    /** One per notice, in order. */
    val notices = mutableListOf<AtNotice>()

    /** The texts the reader was asked about. */
    val read = mutableListOf<String>()

    private var next = 300L

    /** Loop's comments as the thread shows them, written by the token's owner and carrying the marker. */
    private val ours = mutableListOf<ThreadComment>()

    init {
        tracker.thread =
            object : CommentThread {
                override suspend fun comments(): Result<List<ThreadComment>> = Result.success((ours + replies).sortedBy { it.id.toLong() })

                override suspend fun tokenOwner(): Result<String> = Result.success(OWNER)
            }
        tracker.posts = { comment ->
            val id = (next++).toString().also { posted += it }
            ours += ThreadComment(id, OWNER, AT, AT, LoopMarker.mark(comment.text), byLoop = true)
            PostedComment(id, AT)
        }
    }

    override fun notify(notice: HumanNotice): Result<Unit> {
        val wait =
            waiting.records.values
                .singleOrNull()
                ?.let { Wait.of(it) as? Wait.Approval }
        notices += AtNotice(notice, tracker.comments.map { it.second.text }, posted.toList(), wait)
        return Result.success(Unit)
    }

    /** The reader of `channel.reader`, which approves `looks good, merge it`. */
    val reader: (WorkflowFile, String) -> RiskReviewer? = { _, model ->
        RiskReviewer { request ->
            read += request.toString()
            Result.success(RiskReview("""{"decision": "approve"}""", TOKENS, 0.001))
        }.takeIf { model == READER }
    }

    /**
     * Checks the one notice: Loop had posted exactly [before] + 1 comments, the last one the anchor of the unapproved
     * approval wait already in the store, ending with how to answer and the marker of the wait's key. The anchor's id.
     */
    fun assertAnchoredBeforeNotice(before: Int): String {
        val seen = notices.single()
        assertEquals(before + 1, seen.comments.size, seen.comments.joinToString("\n---\n"))
        val text = seen.comments.last()
        val wait = assertNotNull(seen.wait, "the wait is saved before the notice")
        assertFalse(wait.approved)
        val anchor = assertNotNull(wait.anchor, "the wait is anchored before the notice")
        assertEquals(seen.ids.last(), anchor.id)
        val howToAnswer = if (wait.pullRequest != null) CommentApprovals.HOW_TO_ANSWER_WITH_PULL_REQUEST else CommentApprovals.HOW_TO_ANSWER
        assertTrue(text.contains(howToAnswer), text)
        assertEquals(wait.anchorKey, LoopMarker.anchorOf(text), text)
        return anchor.id
    }

    /**
     * Checks the one notice of a fall back whose anchored post failed: Loop had posted [before] comments, none of the fall
     * back, and the wait was saved with no anchor and its failure recorded, so a later tick posts the anchor.
     */
    fun assertUnanchoredAtNotice(before: Int) {
        val seen = notices.single()
        assertEquals(before, seen.comments.size, seen.comments.joinToString("\n---\n"))
        val wait = assertNotNull(seen.wait, "the wait is saved before the notice")
        assertNull(wait.anchor)
        assertTrue(wait.anchorFailed)
    }

    /** The text of the anchor the store holds now, Loop's last comment, with the marker of the wait's key. */
    fun anchorText(): String {
        val wait =
            assertNotNull(
                waiting.records.values
                    .singleOrNull()
                    ?.let { Wait.of(it) as? Wait.Approval },
            )
        val anchor = assertNotNull(wait.anchor, "the wait is anchored")
        assertEquals(posted.last(), anchor.id)
        val text =
            tracker.comments
                .last()
                .second.text
        assertEquals(wait.anchorKey, LoopMarker.anchorOf(text), text)
        return text
    }

    /**
     * The token owner's reply that approves, written right after the anchor [anchorId], its id above any id Loop gives
     * its own comments.
     */
    fun approve(anchorId: String) {
        val id = (anchorId.toLong() * REPLY_IDS + 1).toString()
        replies += ThreadComment(id, OWNER, AT + 1.minutes, AT + 1.minutes, "loop: looks good, merge it")
    }

    companion object {
        const val OWNER = "octocat"
        const val READER = "claude-haiku-4-5"
        private const val REPLY_IDS = 10

        /** Fails each post of an anchor, a comment ending with a keyed marker, on [tracker], until the call it returns. */
        fun failAnchors(tracker: FakeTracker): () -> Unit {
            tracker.commentFailureFor = {
                if (LoopMarker.anchorOf(it.text) != null) TrackerError.Unavailable(IOException("connection reset")) else null
            }
            return { tracker.commentFailureFor = { null } }
        }

        val AT: Instant = Instant.parse("2026-12-15T10:00:00Z")
        val CHANNEL = ChannelConfig(comments = true, reader = READER)
        private val TOKENS = LedgerTokens(input = 900, output = 12, cacheRead = 0, cacheCreation = 0)
    }
}
