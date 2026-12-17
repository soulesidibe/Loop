package loop.core.channel

import loop.api.CommentThread
import loop.api.LoopMarker
import loop.api.PostedComment
import java.util.concurrent.ConcurrentHashMap

/**
 * op-12: an anchor Loop posts carries the key of its wait or request in its marker ([LoopMarker.anchored]), so a Loop
 * that lost the anchor's id, a crash or a store write that failed right after GitHub took the post, finds it on the
 * thread and adopts it instead of posting a second anchor, on the question (op-01), the approval (op-03) and the mid run
 * request (op-04) alike.
 */
object AnchorAdoption {
    /** [text], already redacted, ending with the marker of the anchor [key]. The adapter then adds no second marker. */
    fun text(
        text: String,
        key: String,
    ): String = "$text\n\n${LoopMarker.anchored(key)}"

    /**
     * The anchor of [key] Loop posted on [thread], oldest first, null when there is none. Only a comment that ends with the
     * marker of that key, unedited and written by Loop counts: by the token's owner, or by a GitHub App, whose login ends
     * with `[bot]` and is no person's, when the tracker posts as one. So a stranger who writes the marker on the thread
     * is never adopted. A failure when the thread or the token's owner cannot be read: the caller posts nothing then.
     */
    suspend fun find(
        thread: CommentThread,
        key: String,
    ): Result<PostedComment?> {
        val comments = thread.comments().getOrElse { return Result.failure(it) }
        val keyed = comments.filter { !it.edited && LoopMarker.anchorOf(it.text) == key }
        if (keyed.isEmpty()) return Result.success(null)
        val owner = if (thread.postsAsBot) null else thread.tokenOwner().getOrElse { return Result.failure(it) }
        val found =
            keyed.firstOrNull {
                owner?.let { login -> it.author.equals(login, ignoreCase = true) } ?: it.author.endsWith(BOT_SUFFIX, ignoreCase = true)
            } ?: return Result.success(null)
        return Result.success(PostedComment(found.id, found.createdAt))
    }

    private const val BOT_SUFFIX = "[bot]"
}

/**
 * op-12: the anchors of the waits (op-01, op-03) GitHub took and the store did not record, by issue and anchor key, held
 * by the orchestrator for the run, as [RequestComments] keeps its own: the next tick records the same anchor again,
 * never posts a second one. Kept in memory only: after a restart [AnchorAdoption] finds the anchor on the thread.
 */
class UnrecordedAnchors {
    private val anchors = ConcurrentHashMap<String, PostedComment>()

    /** The anchors waiting to be recorded. */
    val size: Int get() = anchors.size

    /** The anchor of [key] on the issue [issueId] the store did not record, null when there is none. */
    fun get(
        issueId: String,
        key: String,
    ): PostedComment? = anchors[id(issueId, key)]

    /** Keeps [comment], the anchor of [key] on the issue [issueId], until it is recorded. */
    fun keep(
        issueId: String,
        key: String,
        comment: PostedComment,
    ) {
        anchors[id(issueId, key)] = comment
    }

    /** Forgets the anchor of [key] on the issue [issueId], recorded or no longer wanted. */
    fun drop(
        issueId: String,
        key: String,
    ) {
        anchors -= id(issueId, key)
    }

    private fun id(
        issueId: String,
        key: String,
    ) = "$issueId|$key"
}
