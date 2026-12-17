package loop.core.channel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import loop.api.PostedComment
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Instant

class UnsentRepliesTest {
    private val at = Instant.parse("2026-12-15T10:00:00Z")
    private val posted = mutableListOf<String>()
    private var failing = true
    private var cancelOn: String? = null

    private val post: suspend (String) -> Result<PostedComment?> = { text ->
        if (text == cancelOn) throw CancellationException("the tick was cancelled")
        if (failing) {
            Result.failure(IllegalStateException("GitHub is down"))
        } else {
            posted += text
            Result.success(PostedComment("1", at))
        }
    }

    @Test
    fun `op-11 a cancel during a retry keeps every reply not posted yet, the one it stopped included`() =
        runTest {
            val replies = UnsentReplies()
            listOf("one", "two", "three").forEach { replies.send(it, post) {} }
            assertEquals(3, replies.size)

            failing = false
            cancelOn = "two"
            assertFailsWith<CancellationException> { replies.retry() }

            assertEquals(listOf("one"), posted)
            assertEquals(2, replies.size, "two and three are kept")

            cancelOn = null
            replies.retry()
            assertEquals(listOf("one", "two", "three"), posted, "in the order they were sent")
            assertEquals(0, replies.size)
        }

    @Test
    fun `op-11 a reply is tried at most the number of tries in all, a cancelled try not counted`() =
        runTest {
            val replies = UnsentReplies(tries = 2)
            replies.send("one", post) {}
            cancelOn = "one"
            assertFailsWith<CancellationException> { replies.retry() }
            cancelOn = null

            replies.retry()
            assertEquals(0, replies.size, "two failed tries in all, then given up")
        }
}
