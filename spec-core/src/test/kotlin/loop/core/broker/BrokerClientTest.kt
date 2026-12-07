package loop.core.broker

import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * Loop-160: the client tells a request that never reached the broker from one whose reply was lost once it was sent,
 * which the broker may have queued.
 */
class BrokerClientTest {
    private val folder: Path = Files.createTempDirectory(ShortTemp.base, "lbc")
    private val socket: Path = folder.resolve("b.sock")

    @AfterTest
    fun cleanUp() {
        folder.toFile().deleteRecursively()
    }

    /** A server that reads each request line, then runs [answer] on its connection. */
    private fun server(answer: (SocketChannel) -> Unit): ServerSocketChannel {
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(UnixDomainSocketAddress.of(socket))
        thread(isDaemon = true) {
            while (true) {
                val channel =
                    try {
                        server.accept()
                    } catch (e: IOException) {
                        break
                    }
                thread(isDaemon = true) {
                    try {
                        val buffer = ByteBuffer.allocate(64 * 1024)
                        while (channel.read(buffer) >= 0) {
                            if (buffer.array().take(buffer.position()).contains('\n'.code.toByte())) break
                        }
                        answer(channel)
                    } catch (e: IOException) {
                        // The client went away.
                    }
                }
            }
        }
        return server
    }

    private val request = BrokerRequest(token = "t", tool = BrokerTools.COMMENT, text = "hello", requestId = "r1")

    @Test
    fun `a broker that cannot be reached is a plain failure, so nothing was sent`() {
        val result = runBlocking { BrokerClient(socket, 500.milliseconds).send(request) }

        val error = result.exceptionOrNull()
        assertIs<IOException>(error)
        assertFalse(error is BrokerReplyLost, "$error")
    }

    @Test
    fun `a connection closed after the request was sent is a lost reply`() {
        UnixSockets.assumeConnect()
        server { it.close() }.use {
            val result = runBlocking { BrokerClient(socket, 2_000.milliseconds).send(request) }

            assertIs<BrokerReplyLost>(result.exceptionOrNull())
        }
    }

    @Test
    fun `a timeout after the request was sent is a lost reply, which says it may be queued`() {
        UnixSockets.assumeConnect()
        server { Thread.sleep(5_000) }.use {
            val result = runBlocking { BrokerClient(socket, 300.milliseconds).send(request) }

            val error = assertIs<BrokerReplyLost>(result.exceptionOrNull())
            assertTrue(error.message.orEmpty().contains("did not answer within"), error.message)
        }
    }

    @Test
    fun `a request the broker refuses as too large before it is read in full gets that refusal, not a broken pipe`() {
        UnixSockets.assumeConnect()
        val broker =
            BrokerSocket
                .open(
                    folder,
                    { error("never served") },
                    options = BrokerSocket.Options(fallbackBase = folder),
                ).getOrThrow()
        broker.use {
            val large = request.copy(text = "a".repeat(BrokerSocket.MAX_REQUEST_BYTES))

            val reply = runBlocking { BrokerClient(broker.path, 5_000.milliseconds).send(large) }.getOrThrow()

            assertEquals(false, reply.ok)
            assertEquals("the comment request is larger than 256 KiB. Nothing queued.", reply.message)
        }
    }

    @Test
    fun `a reply is read as before`() {
        UnixSockets.assumeConnect()
        server { channel ->
            channel.write(ByteBuffer.wrap((encodeReply(BrokerReply(ok = true, issue = "t-1")) + "\n").toByteArray()))
            channel.close()
        }.use {
            val result = runBlocking { BrokerClient(socket, 2_000.milliseconds).send(request) }

            assertEquals(BrokerReply(ok = true, issue = "t-1"), result.getOrThrow())
        }
    }

    @Test
    fun `a reply line is the answer as soon as its newline comes, even when the connection stays open`() {
        UnixSockets.assumeConnect()
        server { channel ->
            channel.write(ByteBuffer.wrap((encodeReply(BrokerReply(ok = true, issue = "t-1")) + "\n").toByteArray()))
            Thread.sleep(5_000)
        }.use {
            val result = runBlocking { BrokerClient(socket, 2_000.milliseconds).send(request) }

            assertEquals(BrokerReply(ok = true, issue = "t-1"), result.getOrThrow())
        }
    }

    @Test
    fun `a refusal written before the request was read is the answer, though the close resets the connection`() {
        UnixSockets.assumeConnect()
        // Reads nothing: on Linux the close of a connection with unread input resets it, after the reply line.
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(UnixDomainSocketAddress.of(socket))
        val refusal = encodeReply(BrokerReply.refused("refused", BrokerReply.EXIT_NOT_LIVE)) + "\n"
        server.use {
            thread(isDaemon = true) {
                runCatching {
                    server.accept().use { channel ->
                        channel.write(ByteBuffer.wrap(refusal.toByteArray()))
                        Thread.sleep(200)
                    }
                }
            }

            val result = runBlocking { BrokerClient(socket, 2_000.milliseconds).send(request) }

            assertEquals(BrokerReply.refused("refused", BrokerReply.EXIT_NOT_LIVE), result.getOrThrow())
        }
    }
}
