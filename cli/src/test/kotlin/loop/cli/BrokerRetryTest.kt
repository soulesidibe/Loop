package loop.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import loop.core.broker.BrokerEnv
import loop.core.broker.BrokerReply
import loop.core.broker.encodeReply
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Loop-160: a `loop tool` call whose reply is lost once its request reached the socket calls again with the same
 * request id, so the broker replays the first reply instead of queueing twice; when that fails too, the tool says the
 * request may be queued, never that nothing was.
 */
class BrokerRetryTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    private val folder: Path = Files.createTempDirectory(ShortTemp.base, "lbr")
    private val socket: Path = folder.resolve("b.sock")

    /** Every request line the fake broker read, in order. */
    private val lines: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @AfterTest
    fun cleanUp() {
        folder.toFile().deleteRecursively()
    }

    /** A fake broker that reads each request line, then drops the connection for the first [drops], else answers ok. */
    private fun broker(drops: Int): ServerSocketChannel {
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(UnixDomainSocketAddress.of(socket))
        thread(isDaemon = true) {
            while (true) {
                val channel =
                    try {
                        server.accept()
                    } catch (e: IOException) {
                        break
                    }
                channel.use {
                    val line = readLine(it)
                    lines += line
                    if (lines.size > drops) {
                        it.write(ByteBuffer.wrap((encodeReply(BrokerReply(ok = true, issue = "t-1", chars = 5)) + "\n").toByteArray()))
                    }
                }
            }
        }
        return server
    }

    private fun readLine(channel: SocketChannel): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteBuffer.allocate(8 * 1024)
        while (true) {
            buffer.clear()
            val read = channel.read(buffer)
            if (read < 0) break
            out.write(buffer.array(), 0, read)
            if (out.toByteArray().contains('\n'.code.toByte())) break
        }
        return out.toString(Charsets.UTF_8).trim()
    }

    private fun requestIdOf(line: String): String =
        Json
            .parseToJsonElement(line)
            .jsonObject
            .getValue("request_id")
            .jsonPrimitive.content

    private fun comment(): LoopResult {
        fixture.issue("t-1")
        fixture.seed(fixture.attemptStarted(ATTEMPT, "t-1"))
        val env = fixture.toolEnv(ATTEMPT, "t-1") + (BrokerEnv.SOCKET to socket.toString())
        return fixture.inProcess("tool", "comment", "hello", cwd = root, env = env)
    }

    @Test
    fun `a reply lost after the request was sent is asked again with the same request id`() {
        UnixSockets.assumeConnect()
        broker(drops = 1).use {
            val result = comment()

            assertEquals(0, result.exitCode, result.toString())
            assertEquals(2, lines.size, "$lines")
            assertEquals(requestIdOf(lines[0]), requestIdOf(lines[1]), "the retry carries the first request id")
        }
    }

    @Test
    fun `a reply lost twice says the request may be queued, never that nothing was`() {
        UnixSockets.assumeConnect()
        broker(drops = 2).use {
            val result = comment()

            assertEquals(1, result.exitCode, result.toString())
            assertEquals(2, lines.size, "one retry only: $lines")
            assertTrue(result.stderr.contains("may have been queued"), result.stderr)
            assertFalse(result.stderr.contains("Nothing queued"), result.stderr)
        }
    }

    private companion object {
        const val ATTEMPT = "7c1e9d2a-0000-4000-8000-000000000160"
    }
}
