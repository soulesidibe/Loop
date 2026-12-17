package loop.core.channel

import kotlinx.coroutines.withContext
import loop.api.CommentThread
import loop.api.PostedComment
import loop.core.waiting.Wait
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * op-12: the anchor of an approval wait that falls back unapproved, a refused merge, a red CI, an auto merge that falls
 * back or a failed delivery, posted first. The comment that says why ends with how to answer and the wait's key, so it is
 * the wait's anchor: the wait is saved anchored on it, and only then is the human told, so a reply written as soon as the
 * notice comes counts, and the issue gets one comment, not a reason and then an anchor a tick later.
 *
 * Posted once per key, as the anchors of [CommentApprovals] are: an anchor this process posted and the store did not
 * take is in [UnrecordedAnchors] until the wait is saved, and one a stopped Loop posted is found on the thread
 * ([AnchorAdoption]). So a fall back that runs again, the store having lost the wait, adopts the anchor it posted
 * before, and a reply written after that anchor counts.
 */
object FallbackAnchor {
    /**
     * The anchor of [wait] on the issue of [thread]: the one [unrecorded] keeps for its key, else the one with its key
     * found on [thread], else [text], the comment of the fall back already redacted and ending with
     * [CommentApprovals.answerLines], posted with the marker of the key through [post]. [wait] anchored on it, the anchor
     * kept in [unrecorded] until the caller [saved] the wait. Else [wait] holding a recorded anchor failure, once [failed] was
     * told the reason, so the tick posts its anchor again and records nothing more: [keep], the comment without how to
     * answer, is then kept in the wait, so the anchor the tick posts still says it. A [thread] that cannot be read posts
     * nothing and fails so. The thread is read on [io].
     */
    suspend fun post(
        wait: Wait.Approval,
        text: String,
        thread: CommentThread,
        unrecorded: UnrecordedAnchors,
        post: suspend (String) -> Result<PostedComment?>,
        failed: suspend (String) -> Unit,
        keep: String? = null,
        io: CoroutineContext = EmptyCoroutineContext,
    ): Wait.Approval {
        val key = wait.anchorKey
        val unposted = keep?.let(wait::keepingAnchorText) ?: wait
        val earlier =
            unrecorded.get(wait.issueId, key)
                ?: guarded { withContext(io) { AnchorAdoption.find(thread, key) } }.getOrElse {
                    failed("cannot look for the anchor of the wait on the issue: ${describe(it)}")
                    return unposted.anchorFailure()
                }
        val posted = earlier?.let { Result.success(it) } ?: guarded { post(AnchorAdoption.text(text.trim(), key)) }
        posted.getOrNull()?.let {
            // Kept until the store holds the wait, so a save that fails again adopts it without reading the thread.
            unrecorded.keep(wait.issueId, key, it)
            return wait.anchored(it)
        }
        failed(posted.exceptionOrNull()?.let(::describe) ?: "the tracker gave no id for the comment")
        return unposted.anchorFailure()
    }

    /** Forgets the anchor of [wait] in [unrecorded] once the store holds [wait] anchored on it. */
    fun saved(
        wait: Wait.Approval,
        unrecorded: UnrecordedAnchors,
    ) {
        if (wait.anchor != null) unrecorded.drop(wait.issueId, wait.anchorKey)
    }

    private suspend fun <T> guarded(block: suspend () -> Result<T>): Result<T> =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    private fun describe(error: Throwable): String = error.message ?: error::class.simpleName ?: "unknown error"
}
