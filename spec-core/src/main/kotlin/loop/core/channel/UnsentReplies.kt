package loop.core.channel

import loop.api.PostedComment
import java.util.concurrent.ConcurrentLinkedDeque
import kotlin.coroutines.cancellation.CancellationException

/**
 * op-11: the replies of the comment channels of the waits, the question's (op-01) and the approval's (op-03), whose post
 * failed: posted again on the next ticks ([retry]), at most [RequestComments.REPLY_TRIES] times in all, as the channel
 * of the mid run requests does. Held by the orchestrator for the run, since those channels are built on each tick, and
 * kept in memory only: the comment the reply is about is read already, so it never gets a second reply on its own.
 */
class UnsentReplies(
    private val tries: Int = RequestComments.REPLY_TRIES,
) {
    private class Unsent(
        val text: String,
        val post: suspend (String) -> Result<PostedComment?>,
        val warn: (String) -> Unit,
        var tries: Int = 0,
    )

    private val queue = ConcurrentLinkedDeque<Unsent>()

    /** The replies waiting for their next try. */
    val size: Int get() = queue.size

    /**
     * Posts [text] through [post]. One that fails is logged through [warn] and kept for the next [retry], until
     * [RequestComments.REPLY_TRIES] tries. What the first post gave.
     */
    suspend fun send(
        text: String,
        post: suspend (String) -> Result<PostedComment?>,
        warn: (String) -> Unit,
    ): Result<PostedComment?> = send(Unsent(text, post, warn))

    /**
     * Posts each reply that failed before, in order, one try more each. Taken off the queue one at a time (op-11), so a
     * cancel keeps the replies not tried yet; the one whose post a cancel stopped is put back at the front, so the order
     * stays.
     */
    suspend fun retry() {
        repeat(queue.size) {
            val reply = queue.poll() ?: return
            try {
                send(reply)
            } catch (e: CancellationException) {
                reply.tries--
                queue.addFirst(reply)
                throw e
            }
        }
    }

    private suspend fun send(reply: Unsent): Result<PostedComment?> {
        reply.tries++
        val posted =
            try {
                reply.post(reply.text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        posted.onFailure {
            val again = reply.tries < tries
            if (again) queue += reply
            val then = if (again) "posted again on the next tick" else "given up after $tries tries"
            reply.warn("cannot post the reply to a comment, $then: ${it.message ?: it::class.simpleName ?: "unknown error"}")
        }
        return posted
    }
}
