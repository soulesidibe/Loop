package loop.core.channel

import kotlinx.coroutines.withContext
import loop.api.CommentThread
import loop.api.ThreadComment
import kotlin.coroutines.CoroutineContext
import kotlin.time.Instant

/**
 * op-11: [thread] read at most once for a tick, its network calls on [io], so the tick's own coroutine, which alone
 * touches the waits, never runs them. op-16: a read since a time is answered by any read of the tick since that time or
 * earlier, every comment it needs being there, and is read again only when every read so far started later.
 */
internal class OnceThread(
    private val thread: CommentThread,
    private val io: CoroutineContext,
) : CommentThread {
    /** Each read of the tick, by the time it was read since, null for every comment. */
    private val reads = mutableListOf<Pair<Instant?, Result<List<ThreadComment>>>>()
    private var owner: Result<String>? = null

    override val postsAsBot: Boolean get() = thread.postsAsBot

    override val origin: String? get() = thread.origin

    override suspend fun comments(): Result<List<ThreadComment>> = comments(null)

    override suspend fun comments(since: Instant?): Result<List<ThreadComment>> {
        reads.firstOrNull { (read, _) -> read == null || (since != null && read <= since) }?.let { return it.second }
        return withContext(io) { thread.comments(since) }.also { reads += since to it }
    }

    override suspend fun tokenOwner(): Result<String> = owner ?: withContext(io) { thread.tokenOwner() }.also { owner = it }

    override suspend fun author(): Result<String> = if (thread.postsAsBot) withContext(io) { thread.author() } else tokenOwner()
}
