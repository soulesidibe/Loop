package loop.core.broker

import jdk.net.ExtendedSocketOptions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * m5-15: a run that starts while another one binds its socket must not take that socket for a stale one. Between the
 * bind and the listen a connect is refused, so a stale sweep at that moment would remove a live socket.
 */
class BrokerSocketTest {
    /**
     * Short, so the socket path stays under the macOS cap whatever the host. [Files.createTempDirectory] adds up to 20
     * characters, too many for `loop-<user>/<name>.sock` in the run folder of Loop's own check.
     */
    private val tmp: Path =
        Files.createDirectory(ShortTemp.base.resolve("lb" + UUID.randomUUID().toString().take(6))).toRealPath()

    private val opened = mutableListOf<BrokerSocket>()

    @AfterEach
    fun cleanUp() {
        synchronized(opened) { opened.forEach { it.close() } }
        tmp.toFile().deleteRecursively()
    }

    @Test
    fun `sockets opened at the same time in one folder all stay and answer`() {
        UnixSockets.assumeConnect()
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
        // The default fallback, /tmp/loop-<user>, cannot be written inside an outer sandbox.
        assumeTrue(ShortTemp.base == Path.of("/tmp"), "/tmp cannot be written here")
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

    @Test
    fun `more idle connections than the cap neither stall Dispatchers IO nor keep another call from its answer`() {
        UnixSockets.assumeConnect()
        val socket = open(tmp, BrokerSocket.Options(fallbackBase = tmp))
        // Each one connects and sends nothing, as a hostile process of the same user could, with no token needed.
        val idle = (1..IDLE_CONNECTIONS).map { SocketChannel.open(UnixDomainSocketAddress.of(socket.path)) }
        try {
            Thread.sleep(SETTLE_MS)
            runBlocking {
                val started = TimeSource.Monotonic.markNow()
                // loop run's own work: the orchestrator and the exporters use Dispatchers.IO.
                withTimeout(5.seconds) { List(IO_JOBS) { withContext(Dispatchers.IO) { Thread.sleep(1) } } }
                val reply = withTimeout(5.seconds) { BrokerClient(socket.path, 5.seconds).send(request()) }
                assertTrue(reply.getOrThrow().ok, "$reply")
                assertTrue(started.elapsedNow() < 5.seconds, "${started.elapsedNow()}")
            }
        } finally {
            idle.forEach { runCatching { it.close() } }
        }
    }

    @Test
    fun `a shared folder that belongs to another user falls back to the user's own folder`() {
        UnixSockets.assumeConnect()
        val shared = Files.createDirectories(tmp.resolve("base/loop"))
        val fallback = Files.createDirectories(tmp.resolve("f"))
        val options =
            BrokerSocket.Options(
                fallbackBase = fallback,
                ownerOf = { if (it == shared) "someone-else" else Files.getOwner(it).name },
            )

        val socket = open(tmp.resolve("base"), options)

        val user = System.getProperty("user.name").filter { it.isLetterOrDigit() }
        assertEquals(fallback.resolve("loop-$user"), socket.path.parent)
        SocketChannel.open(UnixDomainSocketAddress.of(socket.path)).close()
    }

    @Test
    fun `a base whose socket path would not fit creates no folder there`() {
        val base = Files.createDirectories(tmp.resolve("b".repeat(103 - 19 - tmp.toString().length - 1)))

        val socket = open(base, BrokerSocket.Options(fallbackBase = tmp))

        assertFalse(base.resolve("loop").exists(), "a folder whose socket path cannot fit was created")
        assertEquals(tmp.resolve("loop-" + System.getProperty("user.name").filter { it.isLetterOrDigit() }), socket.path.parent)
    }

    @Test
    fun `a request line over 4 MiB is refused as too large, and the request is never served`() {
        UnixSockets.assumeConnect()
        val served = AtomicInteger()
        val socket = open(tmp, BrokerSocket.Options(fallbackBase = tmp)) { served.incrementAndGet() }
        val head = "{\"token\":\"t\",\"tool\":\"submit_result\",\"result\":\""

        val reply = exchange(socket, head + "a".repeat(BrokerSocket.MAX_REQUEST_BYTES) + "\"}\n")

        assertEquals(false, reply?.ok, "$reply")
        assertEquals("the request is larger than 4 MiB. Nothing queued.", reply?.message)
        assertEquals(BrokerReply.EXIT_REJECTED_ARGUMENT, reply?.exit)
        assertEquals(0, served.get())
    }

    @Test
    fun `a request over 256 KiB of a small tool is refused before it is read in full or parsed`() {
        UnixSockets.assumeConnect()
        val served = AtomicInteger()
        val socket = open(tmp, BrokerSocket.Options(fallbackBase = tmp)) { served.incrementAndGet() }
        val head = "{\"token\":\"t\",\"tool\":\"comment\",\"text\":\""
        val unnamed = "{\"text\":\""

        val small = exchange(socket, head + "a".repeat(BrokerRules.SMALL_REQUEST_BYTES) + "\"}\n")
        val noTool = exchange(socket, unnamed + "a".repeat(BrokerRules.SMALL_REQUEST_BYTES) + "\"}\n")

        assertEquals("the comment request is larger than 256 KiB. Nothing queued.", small?.message)
        assertEquals(BrokerReply.EXIT_REJECTED_ARGUMENT, small?.exit)
        assertEquals(
            "the request is larger than 256 KiB and does not name submit_result or tool_output right after its token, " +
                "the only tools whose request may be larger. Nothing queued.",
            noTool?.message,
        )
        assertEquals(0, served.get())
    }

    // The read timeout is 30 s in loop run; this test shortens it through the option, so it does not wait 30 s.
    @Test
    fun `a client that sends nothing is dropped once the read timeout passes`() {
        UnixSockets.assumeConnect()
        val served = AtomicInteger()
        val socket = open(tmp, BrokerSocket.Options(fallbackBase = tmp, readTimeout = 300.milliseconds)) { served.incrementAndGet() }
        val started = TimeSource.Monotonic.markNow()

        SocketChannel.open(UnixDomainSocketAddress.of(socket.path)).use { channel ->
            assertEquals(-1, channel.read(ByteBuffer.allocate(16)), "the broker answered a client that sent nothing")
        }

        assertTrue(started.elapsedNow() < 5.seconds, "${started.elapsedNow()}")
        assertEquals(0, served.get())
    }

    @Test
    fun `a request still served after the serve timeout is answered that it may have been queued`() {
        UnixSockets.assumeConnect()
        val socket =
            open(tmp, BrokerSocket.Options(fallbackBase = tmp, serveTimeout = 300.milliseconds)) {
                delay(10.seconds)
            }

        val reply = runBlocking { BrokerClient(socket.path, 5.seconds).send(request()) }.getOrThrow()

        assertEquals(false, reply.ok)
        assertEquals(BrokerReply.EXIT_FAILURE, reply.exit)
        assertEquals(
            "loop run is still handling the request, so it may have been queued. Calling again may apply it twice.",
            reply.message,
        )
    }

    @Test
    fun `a peer that runs as another user is refused`() {
        UnixSockets.assumeConnect()
        val socket = open(tmp, BrokerSocket.Options(fallbackBase = tmp, peerUser = "someone-else"))
        SocketChannel.open(UnixDomainSocketAddress.of(socket.path)).use { channel ->
            assumeTrue(ExtendedSocketOptions.SO_PEERCRED in channel.supportedOptions(), "the platform cannot name the peer")
        }

        val reply = runBlocking { BrokerClient(socket.path, 5.seconds).send(request()) }.getOrThrow()

        assertEquals(false, reply.ok)
        assertEquals("the peer runs as another user than loop run. Nothing queued.", reply.message)
    }

    @Test
    fun `a request line over 4 MiB sent by the client gets the too large refusal, not a lost reply`() {
        UnixSockets.assumeConnect()
        val served = AtomicInteger()
        val socket = open(tmp, BrokerSocket.Options(fallbackBase = tmp)) { served.incrementAndGet() }
        val result = "a".repeat(BrokerSocket.MAX_REQUEST_BYTES)
        val large = BrokerRequest(token = "t", tool = BrokerTools.SUBMIT_RESULT, result = result, requestId = "r-1")

        val reply = runBlocking { BrokerClient(socket.path, 10.seconds).send(large) }.getOrThrow()

        assertEquals(false, reply.ok, "$reply")
        assertEquals("the request is larger than 4 MiB. Nothing queued.", reply.message)
        assertEquals(BrokerReply.EXIT_REJECTED_ARGUMENT, reply.exit)
        assertEquals(0, served.get())
    }

    @Test
    fun `a client past the connection cap, every connection served, is told the broker is busy`() {
        UnixSockets.assumeConnect()
        val entered = CountDownLatch(1)
        val release = CompletableDeferred<Unit>()
        val socket =
            open(tmp, BrokerSocket.Options(fallbackBase = tmp, maxConnections = 1)) { line ->
                if ("\"slow\"" in line) {
                    entered.countDown()
                    release.await()
                }
            }
        try {
            runBlocking {
                val slow = async(Dispatchers.IO) { BrokerClient(socket.path, 10.seconds).send(request().copy(token = "slow")) }
                assertTrue(entered.await(5, TimeUnit.SECONDS), "the first request was never served")

                val reply = BrokerClient(socket.path, 5.seconds).send(request()).getOrThrow()

                assertEquals(false, reply.ok, "$reply")
                assertEquals(BrokerReply.EXIT_FAILURE, reply.exit)
                assertEquals("loop run is busy with other requests: wait a few seconds, then call again. Nothing queued.", reply.message)
                release.complete(Unit)
                assertTrue(slow.await().getOrThrow().ok)
            }
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun `a client that keeps its connection open after its reply does not keep the next one from being served`() {
        UnixSockets.assumeConnect()
        val socket = open(tmp, BrokerSocket.Options(fallbackBase = tmp, maxConnections = 1))
        val lingering = mutableListOf<SocketChannel>()
        try {
            // Loop-271: each client calls as soon as the one before it saw the end of the broker's output, the moment a
            // held connection must already make room. Many rounds, so a window between that end and the room shows.
            repeat(HELD_ROUNDS) { round ->
                val channel = SocketChannel.open(UnixDomainSocketAddress.of(socket.path)).also { lingering += it }
                channel.write(ByteBuffer.wrap((encodeRequest(request()) + "\n").toByteArray()))
                // Its reply, then the end of the broker's output, while its own output stays open.
                val out = ByteArrayOutputStream()
                val buffer = ByteBuffer.allocate(1024)
                while (channel.read(buffer.clear()) >= 0) out.write(buffer.array(), 0, buffer.position())
                assertEquals(true, decodeReply(out.toString(Charsets.UTF_8).trim())?.ok, "round $round: $out")
            }

            val reply = runBlocking { BrokerClient(socket.path, 5.seconds).send(request()) }.getOrThrow()

            assertTrue(reply.ok, "$reply")
        } finally {
            lingering.forEach { runCatching { it.close() } }
        }
    }

    @Test
    fun `one attempt holds at most its share of the connections, and another attempt is still served`() {
        UnixSockets.assumeConnect()
        val entered = CountDownLatch(BrokerSocket.MAX_CONNECTIONS_PER_ATTEMPT)
        val release = CompletableDeferred<Unit>()
        val socket =
            open(tmp, BrokerSocket.Options(fallbackBase = tmp)) { line ->
                if ("\"slow\"" in line) {
                    entered.countDown()
                    release.await()
                }
            }
        try {
            runBlocking {
                // Slow calls of one attempt, as release_resource calls whose check takes long.
                val slow =
                    List(BrokerSocket.MAX_CONNECTIONS_PER_ATTEMPT) {
                        async(Dispatchers.IO) { BrokerClient(socket.path, 10.seconds).send(request().copy(token = "slow")) }
                    }
                assertTrue(entered.await(5, TimeUnit.SECONDS), "the slow requests were never all served")

                val more = BrokerClient(socket.path, 5.seconds).send(request().copy(token = "slow")).getOrThrow()
                val other = BrokerClient(socket.path, 5.seconds).send(request().copy(token = "other")).getOrThrow()

                assertEquals(false, more.ok, "$more")
                assertEquals(BrokerReply.EXIT_FAILURE, more.exit)
                assertEquals(
                    "this attempt already has ${BrokerSocket.MAX_CONNECTIONS_PER_ATTEMPT} requests in flight: wait for their " +
                        "replies, then call again. Nothing queued.",
                    more.message,
                )
                assertTrue(other.ok, "$other")
                release.complete(Unit)
                slow.forEach { assertTrue(it.await().getOrThrow().ok) }
            }
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun `decoy token keys at the head of a line get no extra share, the token the broker reads counts`() {
        UnixSockets.assumeConnect()
        val share = BrokerSocket.MAX_CONNECTIONS_PER_ATTEMPT
        val entered = CountDownLatch(share)
        val release = CompletableDeferred<Unit>()
        val socket =
            open(tmp, BrokerSocket.Options(fallbackBase = tmp)) { line ->
                if (tokenOf(line) == "slow") {
                    entered.countDown()
                    release.await()
                }
            }
        val pool = Executors.newFixedThreadPool(share + 1)
        try {
            // The broker reads the last of two keys: each line starts with a decoy, then names the slow attempt.
            val slow = List(share) { i -> pool.submit<BrokerReply?> { exchange(socket, decoy("decoy-$i")) } }
            assertTrue(entered.await(5, TimeUnit.SECONDS), "the slow requests were never all served")

            val more = pool.submit<BrokerReply?> { exchange(socket, decoy("decoy-more")) }.get(5, TimeUnit.SECONDS)

            assertEquals(false, more?.ok, "$more")
            assertEquals(
                "this attempt already has $share requests in flight: wait for their replies, then call again. Nothing queued.",
                more?.message,
            )
            release.complete(Unit)
            slow.forEach { assertEquals(true, it.get(5, TimeUnit.SECONDS)?.ok) }
        } finally {
            release.complete(Unit)
            pool.shutdownNow()
        }
    }

    @Test
    fun `a connection whose request line is read in full is never closed for a new one`() {
        UnixSockets.assumeConnect()
        val read = CountDownLatch(1)
        val next = CompletableDeferred<Unit>()
        val first = AtomicBoolean(true)
        val served = AtomicInteger()
        val socket =
            open(
                tmp,
                BrokerSocket.Options(
                    fallbackBase = tmp,
                    maxConnections = 1,
                    lineRead = {
                        // The first line waits, read in full, until the next client got its answer.
                        if (first.compareAndSet(true, false)) {
                            read.countDown()
                            withTimeout(10.seconds) { next.await() }
                        }
                    },
                ),
            ) { served.incrementAndGet() }
        val pool = Executors.newSingleThreadExecutor()
        try {
            val complete = pool.submit<BrokerReply?> { exchange(socket, encodeRequest(request()) + "\n") }
            assertTrue(read.await(5, TimeUnit.SECONDS), "the first line was never read")

            val reply = runBlocking { BrokerClient(socket.path, 5.seconds).send(request()) }
            next.complete(Unit)

            assertEquals(
                "loop run is busy with other requests: wait a few seconds, then call again. Nothing queued.",
                reply.getOrThrow().message,
            )
            val answer =
                try {
                    complete.get(5, TimeUnit.SECONDS)
                } catch (e: ExecutionException) {
                    throw AssertionError("the connection read in full got no reply", e.cause)
                }
            assertEquals(true, answer?.ok, "$answer")
            assertEquals(1, served.get())
        } finally {
            next.complete(Unit)
            pool.shutdownNow()
        }
    }

    @Test
    fun `a busy refusal past the cap of waiting refusals is still answered, not closed with no reply`() {
        UnixSockets.assumeConnect()
        val entered = CountDownLatch(1)
        val release = CompletableDeferred<Unit>()
        val socket =
            open(tmp, BrokerSocket.Options(fallbackBase = tmp, maxConnections = 1, maxRefusals = 0)) { line ->
                if ("\"slow\"" in line) {
                    entered.countDown()
                    release.await()
                }
            }
        try {
            runBlocking {
                val slow = async(Dispatchers.IO) { BrokerClient(socket.path, 10.seconds).send(request().copy(token = "slow")) }
                assertTrue(entered.await(5, TimeUnit.SECONDS), "the first request was never served")

                val reply = BrokerClient(socket.path, 5.seconds).send(request())

                assertEquals(
                    "loop run is busy with other requests: wait a few seconds, then call again. Nothing queued.",
                    reply.getOrThrow().message,
                )
                release.complete(Unit)
                assertTrue(slow.await().getOrThrow().ok)
            }
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun `a socket whose pid file names a live process started at another time is removed`() {
        val folder = Files.createDirectories(tmp.resolve("loop"))
        val reused = folder.resolve("reused01.sock")
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { it.bind(UnixDomainSocketAddress.of(reused)) }
        // This test's own pid, alive, but with a start time that is not its own: the pid was reused.
        Files.writeString(folder.resolve("reused01.pid"), "${ProcessHandle.current().pid()} 1000")

        assertEquals(listOf(reused), BrokerSocket.removeStale(folder))
    }

    @Test
    fun `a socket whose pid file names a live process the sandbox hides is kept, and the sweep does not throw`() {
        // Under a Seatbelt profile ProcessHandle.info() of a process outside the sandbox throws a RuntimeException,
        // "Operation not permitted", which stopped loop run with an internal error in a check of Loop-550.
        val folder = Files.createDirectories(tmp.resolve("loop"))
        val hidden = folder.resolve("hidden01.sock")
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { it.bind(UnixDomainSocketAddress.of(hidden)) }
        Files.writeString(folder.resolve("hidden01.pid"), "${ProcessHandle.current().pid()} 1000")

        val removed = BrokerSocket.removeStale(folder) { throw RuntimeException("Operation not permitted") }

        assertEquals(emptyList(), removed)
        assertTrue(hidden.exists(), "a run whose start cannot be read is taken as alive")
    }

    @Test
    fun `a socket whose pid file names its own live process with its start time stays`() {
        val socket = open(tmp, BrokerSocket.Options(fallbackBase = tmp))

        assertEquals(emptyList(), BrokerSocket.removeStale(socket.path.parent))
        assertTrue(socket.path.exists())
    }

    @Test
    fun `a second close leaves alone a socket bound at the same path since`() {
        val socket = open(tmp, BrokerSocket.Options(fallbackBase = tmp))
        socket.close()
        // Another run's socket, bound at the freed path.
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { other ->
            other.bind(UnixDomainSocketAddress.of(socket.path))

            socket.close()

            assertTrue(socket.path.exists(), "the second close removed a socket it no longer owns")
        }
    }

    private fun open(
        base: Path,
        options: BrokerSocket.Options,
        serve: suspend (String) -> Any = {},
    ): BrokerSocket =
        BrokerSocket
            .open(base, { serve(it).let { "{\"ok\":true}" } }, options = options)
            .getOrThrow()
            .also { synchronized(opened) { opened += it } }

    /** A comment request line whose first `token` key holds [head] and whose last, the one the broker reads, `slow`. */
    private fun decoy(head: String): String =
        "{\"token\":\"$head\",\"token\":\"slow\",\"tool\":\"comment\",\"text\":\"hi\",\"request_id\":\"r-1\"}\n"

    /** The token of [line] as the broker reads it. */
    private fun tokenOf(line: String): String? = (brokerJson.parseToJsonElement(line) as? JsonObject)?.get("token")?.jsonPrimitive?.content

    private fun request() = BrokerRequest(token = "t", tool = BrokerTools.COMMENT, text = "hi", requestId = "r-1")

    /** Sends [line] on a raw connection, its write in a thread of its own, and reads the reply line. */
    private fun exchange(
        socket: BrokerSocket,
        line: String,
    ): BrokerReply? =
        SocketChannel.open(UnixDomainSocketAddress.of(socket.path)).use { channel ->
            val writer =
                thread {
                    try {
                        val buffer = ByteBuffer.wrap(line.toByteArray())
                        while (buffer.hasRemaining()) channel.write(buffer)
                    } catch (e: IOException) {
                        // The broker stopped reading once the request was too large.
                    }
                }
            val out = ByteArrayOutputStream()
            val buffer = ByteBuffer.allocate(1024)
            // Up to the reply's newline, as BrokerClient reads it.
            while ('\n'.code.toByte() !in out.toByteArray()) {
                buffer.clear()
                val read = channel.read(buffer)
                if (read < 0) break
                out.write(buffer.array(), 0, read)
            }
            writer.join(5_000)
            decodeReply(out.toString(Charsets.UTF_8).trim()).also { assertNotNull(it, out.toString(Charsets.UTF_8)) }
        }

    private companion object {
        const val SWEEPERS = 4
        const val IDLE_CONNECTIONS = 100
        const val IO_JOBS = 80
        const val SETTLE_MS = 500L
        const val HELD_ROUNDS = 200
    }
}
