package loop.core.channel

import loop.api.PostedComment
import loop.core.waiting.Wait
import kotlin.coroutines.cancellation.CancellationException

/**
 * op-12: the anchor of an approval wait that falls back unapproved, a refused merge, a red CI, an auto merge that falls
 * back or a failed delivery, posted first. The comment that says why ends with how to answer and the wait's key, so it is
 * the wait's anchor: the wait is saved anchored on it, and only then is the human told, so a reply written as soon as the
 * notice comes counts, and the issue gets one comment, not a reason and then an anchor a tick later.
 */
object FallbackAnchor {
    /**
     * Posts [text], the comment of the fall back already redacted and ending with [CommentApprovals.answerLines], with the
     * marker of [wait]'s key, through [post]. [wait] anchored on it once posted; else [wait] holding a recorded anchor
     * failure, once [failed] was told the reason, so the tick posts its anchor again and records nothing more.
     */
    suspend fun post(
        wait: Wait.Approval,
        text: String,
        post: suspend (String) -> Result<PostedComment?>,
        failed: suspend (String) -> Unit,
    ): Wait.Approval {
        val posted =
            try {
                post(AnchorAdoption.text(text.trim(), wait.anchorKey))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        posted.getOrNull()?.let { return wait.anchored(it) }
        val error = posted.exceptionOrNull()
        failed(error?.let { it.message ?: it::class.simpleName } ?: "the tracker gave no id for the comment")
        return wait.anchorFailure()
    }
}
