package loop.runner.codex

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.runBlocking
import loop.api.SandboxDenial
import loop.api.SandboxedCommand
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * m5-21, the review of PR #229: the wrapped `loop tool mcp` of a call is freed when its answer cannot be written to the
 * app server, its denials unread, and kept for the denials when the answer went out.
 */
class LoopToolCallReleaseTest {
    private class Recorded : SandboxedCommand {
        var released = 0
        override val argv: List<String> = listOf("loop", "tool", "mcp")
        override val environment: Map<String, String> = emptyMap()

        override fun denials(): List<SandboxDenial> = emptyList()

        override fun release() {
            released++
        }
    }

    @Test
    fun `m5-21 an answer that cannot be sent frees the wrapped loop tool mcp and rethrows`() {
        val wrapped = Recorded()
        val stdin = Channel<String>(Channel.UNLIMITED).also { it.close() }

        assertFailsWith<ClosedSendChannelException> {
            runBlocking { LoopToolCall.Reply(true, "Queued.", wrapped).answerWith { stdin.send(it.text) } }
        }

        assertEquals(1, wrapped.released)
    }

    @Test
    fun `m5-21 an answer sent keeps the wrapped loop tool mcp for its denials`() {
        val wrapped = Recorded()
        val stdin = Channel<String>(Channel.UNLIMITED)

        runBlocking { LoopToolCall.Reply(true, "Queued.", wrapped).answerWith { stdin.send(it.text) } }

        assertEquals(0, wrapped.released)
        assertEquals("Queued.", stdin.tryReceive().getOrNull())
    }
}
