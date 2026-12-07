package loop.core.broker

import org.junit.jupiter.api.Assumptions.abort
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import kotlin.test.fail

/**
 * Whether this process can connect to a Unix socket it bound itself (m5-40). Inside Loop's check profile it cannot: a
 * check connects to no Unix socket, so a test whose `loop run` broker or fake agent needs one, `loop tool` and `loop tool
 * mcp` for example, calls [assumeConnect] first, before it starts `loop run` or a broker, since some of them otherwise
 * wait minutes for a reply that never comes.
 */
internal object UnixSockets {
    /** Binds a socket in a folder of [ShortTemp.base] and connects to it: false when either is refused (`EPERM`). */
    val connect: Boolean by lazy {
        val folder = Files.createTempDirectory(ShortTemp.base, "us")
        val socket = folder.resolve("p.sock")
        try {
            val address = UnixDomainSocketAddress.of(socket)
            ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { server ->
                SocketChannel.open(StandardProtocolFamily.UNIX).use { client ->
                    try {
                        server.bind(address)
                        client.connect(address)
                        true
                    } catch (e: IOException) {
                        if (e.message?.contains(REFUSED) != true) throw e
                        false
                    }
                }
            }
        } finally {
            Files.deleteIfExists(socket)
            Files.delete(folder)
        }
    }

    /**
     * Skips the test when this process cannot connect to a Unix socket, as inside Loop's check profile. Fails it instead
     * when `CI` is set, so a change of the runner can never drop these tests from CI with a green build.
     */
    fun assumeConnect() {
        if (connect) return
        val why = "this process cannot connect to a Unix socket it bound itself, as inside Loop's check sandbox"
        if (!System.getenv("CI").isNullOrBlank()) fail("$why, and CI is set: CI must run this test")
        abort<Unit>(why)
    }

    private const val REFUSED = "Operation not permitted"
}
