package loop.core.broker

import org.junit.jupiter.api.AfterEach
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * m5-15: a run that starts while another one binds its socket must not take that socket for a stale one. Between the
 * bind and the listen a connect is refused, so a stale sweep at that moment would remove a live socket.
 */
class BrokerSocketTest {
    /** Short, so the socket path stays under the macOS cap whatever the host. */
    private val tmp: Path = Files.createTempDirectory(Path.of("/tmp"), "lb").toRealPath()

    private val opened = mutableListOf<BrokerSocket>()

    @AfterEach
    fun cleanUp() {
        synchronized(opened) { opened.forEach { it.close() } }
        tmp.toFile().deleteRecursively()
    }

    @Test
    fun `sockets opened at the same time in one folder all stay and answer`() {
        val count = 24
        val rounds = 5
        val pool = Executors.newFixedThreadPool(count + SWEEPERS)
        val sweeping = AtomicBoolean(true)
        // Other runs starting meanwhile: each one sweeps the folder for stale sockets.
        repeat(SWEEPERS) {
            pool.submit {
                while (sweeping.get()) BrokerSocket.removeStale(tmp.resolve("loop"))
            }
        }
        try {
            repeat(rounds) {
                val start = CountDownLatch(1)
                Files.createDirectories(tmp.resolve("loop"))
                val results =
                    (1..count).map {
                        pool.submit<Result<BrokerSocket>> {
                            start.await()
                            BrokerSocket.open(tmp, { "{\"ok\":true}" })
                        }
                    }
                start.countDown()
                val sockets = results.map { it.get(30, TimeUnit.SECONDS).getOrThrow() }
                synchronized(opened) { opened += sockets }
            }
        } finally {
            sweeping.set(false)
            pool.shutdownNow()
        }

        assertEquals(count * rounds, opened.size)
        opened.forEach { socket ->
            assertTrue(socket.path.exists(), "${socket.path} was removed while its run listens on it")
            SocketChannel.open(UnixDomainSocketAddress.of(socket.path)).close()
        }
    }

    @Test
    fun `a socket whose pid file names a finished process is removed with its pid file`() {
        val folder = Files.createDirectories(tmp.resolve("loop"))
        val dead = ProcessBuilder("true").start().also { it.waitFor() }.pid()
        val stale = folder.resolve("deadrun1.sock")
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { it.bind(UnixDomainSocketAddress.of(stale)) }
        Files.writeString(folder.resolve("deadrun1.pid"), dead.toString())

        assertEquals(listOf(stale), BrokerSocket.removeStale(folder))
        assertFalse(stale.exists())
        assertFalse(folder.resolve("deadrun1.pid").exists())
    }

    @Test
    fun `a base whose socket path would be 103 bytes still opens, the JDK binding at most 102 on macOS`() {
        // <base>/loop/<8 characters>.sock adds 19 bytes to the base.
        val base = Files.createDirectories(tmp.resolve("b".repeat(103 - 19 - tmp.toString().length - 1)))
        assertEquals(
            103,
            base
                .resolve("loop/abcdefgh.sock")
                .toString()
                .toByteArray()
                .size,
        )

        val socket = BrokerSocket.open(base, { "{\"ok\":true}" }).getOrThrow().also { synchronized(opened) { opened += it } }

        assertTrue(
            socket.path
                .toString()
                .toByteArray()
                .size <= BrokerSocket.MAX_PATH_BYTES,
            "${socket.path}",
        )
        SocketChannel.open(UnixDomainSocketAddress.of(socket.path)).close()
    }

    private companion object {
        const val SWEEPERS = 4
    }
}
