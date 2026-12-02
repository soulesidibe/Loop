package loop.core.broker

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The tool process's side of the broker (m5-15): one connection to [socket] per request, its line sent, the reply
 * line read within [timeout]. A failure to reach the broker, or a reply that is not one, is a failure whose message
 * says why, without the request. Since Loop-160 a failure once the whole line was sent, a timeout or a connection
 * dropped before the reply, is a [BrokerReplyLost]: the broker may have queued the request.
 */
class BrokerClient(
    private val socket: Path,
    private val timeout: Duration = TIMEOUT,
) {
    suspend fun send(request: BrokerRequest): Result<BrokerReply> {
        val sent = AtomicBoolean(false)
        val line =
            withTimeoutOrNull(timeout) {
                runInterruptible(Dispatchers.IO) { exchange(encodeRequest(request), sent) }
            } ?: return Result.failure(silent(sent.get()))
        return line.mapCatching { text ->
            decodeReply(text) ?: throw IOException("loop run answered with a line that is not a broker reply")
        }
    }

    /** The failure of a request with no reply within the timeout, a [BrokerReplyLost] once its line was [sent]. */
    private fun silent(sent: Boolean): IOException {
        val message = "loop run did not answer within ${timeout.inWholeSeconds} s"
        return if (sent) BrokerReplyLost(message) else IOException(message)
    }

    private fun exchange(
        request: String,
        sent: AtomicBoolean,
    ): Result<String> =
        try {
            SocketChannel.open(UnixDomainSocketAddress.of(socket)).use { channel ->
                val out = ByteBuffer.wrap((request + "\n").toByteArray())
                try {
                    while (out.hasRemaining()) channel.write(out)
                } catch (e: IOException) {
                    // Loop-160: a broker that refused the line before it was read in full, too large, answered first.
                    return@use Result.success(runCatching { readReply(channel) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: throw e)
                }
                sent.set(true)
                try {
                    // A broker that already answered and closed may refuse the shutdown; its reply is still to read.
                    runCatching { channel.shutdownOutput() }
                    val text = readReply(channel)
                    if (text.isEmpty()) throw BrokerReplyLost("loop run closed the connection without a reply")
                    Result.success(text)
                } catch (e: BrokerReplyLost) {
                    throw e
                } catch (e: IOException) {
                    throw BrokerReplyLost(e.message ?: e::class.simpleName.orEmpty(), e)
                }
            }
        } catch (e: IOException) {
            Result.failure(e)
        }

    /**
     * The reply line of [channel], read up to its newline, or to the end of input. Since Loop-160 nothing past the
     * newline is read: a broker that refused the request before reading it closes a connection with unread input,
     * which Linux turns into a reset after the reply, and the reply read before it is the answer.
     */
    private fun readReply(channel: SocketChannel): String {
        val reply = ByteArrayOutputStream()
        val buffer = ByteBuffer.allocate(READ_CHUNK)
        while (true) {
            buffer.clear()
            val read = channel.read(buffer)
            if (read < 0) break
            val bytes = buffer.array()
            val newline = (0 until read).firstOrNull { bytes[it] == NEWLINE }
            reply.write(bytes, 0, newline ?: read)
            if (reply.size() > MAX_REPLY_BYTES) throw IOException("loop run answered with a reply over 1 MiB")
            if (newline != null) break
        }
        return reply.toString(Charsets.UTF_8).trim()
    }

    companion object {
        /** How long a request may take, the broker's own queueing and recording included. */
        val TIMEOUT: Duration = 60.seconds
        private const val READ_CHUNK = 8 * 1024
        private const val MAX_REPLY_BYTES = 1 shl 20
        private const val NEWLINE = '\n'.code.toByte()
    }
}

/**
 * A request whose whole line reached the broker's socket, but whose reply did not come back (Loop-160): the broker may
 * have queued it. A call again with the same request id gets the first reply, or runs once when nothing was kept.
 */
class BrokerReplyLost(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)
