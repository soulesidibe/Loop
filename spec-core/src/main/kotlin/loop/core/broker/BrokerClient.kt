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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The tool process's side of the broker (m5-15): one connection to [socket] per request, its line sent, the reply
 * line read within [timeout]. A failure to reach the broker, or a reply that is not one, is a failure whose message
 * says why, without the request.
 */
class BrokerClient(
    private val socket: Path,
    private val timeout: Duration = TIMEOUT,
) {
    suspend fun send(request: BrokerRequest): Result<BrokerReply> {
        val line =
            withTimeoutOrNull(timeout) {
                runInterruptible(Dispatchers.IO) { exchange(encodeRequest(request)) }
            } ?: return Result.failure(IOException("loop run did not answer within ${timeout.inWholeSeconds} s"))
        return line.mapCatching { text ->
            decodeReply(text) ?: throw IOException("loop run answered with a line that is not a broker reply")
        }
    }

    private fun exchange(request: String): Result<String> =
        try {
            SocketChannel.open(UnixDomainSocketAddress.of(socket)).use { channel ->
                val out = ByteBuffer.wrap((request + "\n").toByteArray())
                while (out.hasRemaining()) channel.write(out)
                channel.shutdownOutput()
                val reply = ByteArrayOutputStream()
                val buffer = ByteBuffer.allocate(READ_CHUNK)
                while (true) {
                    buffer.clear()
                    val read = channel.read(buffer)
                    if (read < 0) break
                    reply.write(buffer.array(), 0, read)
                    if (reply.size() > MAX_REPLY_BYTES) throw IOException("loop run answered with a reply over 1 MiB")
                }
                Result.success(reply.toString(Charsets.UTF_8).trim())
            }
        } catch (e: IOException) {
            Result.failure(e)
        }

    companion object {
        /** How long a request may take, the broker's own queueing and recording included. */
        val TIMEOUT: Duration = 60.seconds
        private const val READ_CHUNK = 8 * 1024
        private const val MAX_REPLY_BYTES = 1 shl 20
    }
}
