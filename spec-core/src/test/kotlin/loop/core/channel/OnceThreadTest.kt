package loop.core.channel

import kotlinx.coroutines.test.runTest
import loop.api.CommentThread
import loop.api.ThreadComment
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/** op-11, op-16: a tick reads a thread once for every reader whose `since` an earlier read covers, and keeps its origin. */
class OnceThreadTest {
    private val early = Instant.parse("2026-12-15T10:00:00Z")
    private val late = Instant.parse("2026-12-15T11:00:00Z")
    private val asked = mutableListOf<Instant?>()

    private val thread =
        object : CommentThread {
            override suspend fun comments(): Result<List<ThreadComment>> = comments(null)

            override suspend fun comments(since: Instant?): Result<List<ThreadComment>> {
                asked += since
                return Result.success(emptyList())
            }

            override val origin: String = "ghe.example.com"

            override suspend fun tokenOwner(): Result<String> = Result.success("octocat")
        }

    @Test
    fun `a read since a later time is answered by the read since an earlier one, never the other way`() =
        runTest {
            val once = OnceThread(thread, EmptyCoroutineContext)

            once.comments(late)
            once.comments(early)
            once.comments(late)
            once.comments(early)

            assertEquals(listOf<Instant?>(late, early), asked)
        }

    @Test
    fun `a read of every comment answers every later read, and the thread's origin is kept`() =
        runTest {
            val once = OnceThread(thread, EmptyCoroutineContext)

            once.comments()
            once.comments(early)

            assertEquals(listOf<Instant?>(null), asked)
            assertEquals("ghe.example.com", once.origin)
        }
}
