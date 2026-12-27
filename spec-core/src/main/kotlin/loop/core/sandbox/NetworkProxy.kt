package loop.core.sandbox

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import loop.core.approvals.ApprovalHosts
import loop.core.events.EventDefinition
import loop.core.events.NetworkRefused
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.coroutines.cancellation.CancellationException

/**
 * Connects the network proxy to a host (m5-33). [connect] gives a socket connected to [host] at [port], or throws an
 * [IOException] when it cannot; with publicOnly it refuses, with a [LocalAddressException], a name that resolves to an
 * address that is not public ([ApprovalHosts.notPublic]), which is how an approved host is connected.
 */
fun interface Upstream {
    fun connect(
        host: String,
        port: Int,
        publicOnly: Boolean,
    ): Socket

    companion object {
        /** The longest wait for a host to accept a connection. */
        const val CONNECT_TIMEOUT_MS = 10_000

        /**
         * The upstream of `loop run`: [host] resolved once by [resolve], each address it gives tried in turn. The
         * addresses checked are the ones connected to, so a name cannot resolve to a public address for the check and to
         * a local one for the connection.
         */
        fun direct(resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() }): Upstream =
            Upstream { host, port, publicOnly ->
                val addresses = resolve(host)
                if (addresses.isEmpty()) throw UnknownHostException(host)
                if (publicOnly) {
                    addresses.firstNotNullOfOrNull { ApprovalHosts.notPublic(it) }?.let { why ->
                        throw LocalAddressException("$host resolves to an address that is not public: $why")
                    }
                }
                var last: IOException? = null
                for (address in addresses) {
                    val socket = Socket()
                    try {
                        socket.connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MS)
                        return@Upstream socket
                    } catch (e: IOException) {
                        socket.close()
                        last = e
                    }
                }
                throw last ?: IOException("cannot connect to $host:$port")
            }
    }
}

/** An approved host whose name resolves to a loopback, link local, private or other address that is not public. */
class LocalAddressException(
    message: String,
) : IOException(message)

/**
 * The slots of open connections shared by every network proxy of a run (review round 1 of #277): a connection takes one
 * while it is open, so the proxies of every attempt together never hold more than [max] client connections and their
 * hosts', which share Loop's file descriptors with the broker and the store.
 */
class ConnectionSlots(
    val max: Int,
) {
    private val free = Semaphore(max)

    /** Takes a slot, false when none is free. */
    fun take(): Boolean = free.tryAcquire()

    /** Gives back a slot [take] gave. */
    fun give() = free.release()

    companion object {
        /** The slots of `loop run`, shared by the proxies of every attempt of the run. */
        val SHARED = ConnectionSlots(512)
    }
}

/**
 * The limits of one network proxy (review rounds 1 to 4 of #277), so no process of the machine can use up Loop's file
 * descriptors, threads or store reads, nor keep an attempt's own client out:
 *
 * - A connection whose request head is not read yet holds no slot. At most [unauthenticated] such connections wait per
 *   proxy. A new one past them closes the oldest when that one waited [headFloorMs] or more, so strangers that trickle a
 *   head or hold their connections open never keep the attempt's client, which sends its head at once, out; else, all of
 *   them younger than that, the new one is answered `503` and closed (review rounds 3 and 4 of #277), so a burst of
 *   strangers never closes a client that waits a few milliseconds before its head. Either way the record has a gap,
 *   since Loop cannot tell whose connection it closed. Each head must arrive whole within [headTimeoutMs] from the
 *   connection, however it trickles, or the connection is closed.
 * - Only a request with the attempt's secret takes a slot: at most [connections] of them open at once, each taking a
 *   slot of the run's [slots] too, a request past either answered `503`.
 * - A tunnel or a plain request is closed once nothing passed either way for [idleTimeoutMs].
 * - The approvals are read at most [lookupsPerSecond] times a second, whatever the hosts, and at most [asked] hosts are
 *   kept, those with a read under way and those a read said no to, with the time it ended. A read, and a request that
 *   waits for one, ends after [lookupTimeoutMs] (review round 4 of #277): the request is answered `503` and the record
 *   has a gap.
 */
data class ProxyLimits(
    val connections: Int = 128,
    val slots: ConnectionSlots = ConnectionSlots.SHARED,
    val headTimeoutMs: Int = 10_000,
    val idleTimeoutMs: Int = 10 * 60 * 1000,
    val lookupsPerSecond: Int = 5,
    val asked: Int = 256,
    val unauthenticated: Int = 64,
    val headFloorMs: Int = 30,
    val lookupTimeoutMs: Int = 5_000,
)

/**
 * The network proxy of one attempt (m5-33, story 156). Seatbelt cannot filter by host name, so the agent's and the
 * checks' profiles allow outbound connections only to the loopback interface, where this proxy listens, at
 * `127.0.0.1:<port>`, and their environment names it ([NetworkProxyEnv]). It listens at `[::1]:<port>` too, the
 * address the JVM gets (Loop-550). It takes two kinds of request:
 *
 * - `CONNECT host:port`, the tunnel an HTTPS client asks for, answered `200` and then passed both ways, untouched. The
 *   proxy sees the host the client names, never the name inside the TLS handshake (SNI): a client could name an allowed
 *   host and ask the server there for another one, which only a server that serves both names answers.
 * - A plain HTTP request in the absolute form (`GET http://host/path`), which a client of `http_proxy` sends: passed on
 *   in the origin form, with the target as its `Host` header whatever the client wrote and `Connection: close`, and the
 *   answer passed back.
 *
 * Each request must carry the attempt's [secret] as its `Proxy-Authorization` (`Basic`, user `loop`), which the
 * attempt's processes get in the proxy's URL: one without it is answered `407` and recorded nowhere, since it may come
 * from another attempt's process that found the port on the shared loopback interface.
 *
 * A host passes when a pattern of [allow] covers it, `sandbox.network.allow` and the runner's hosts ([allowHosts]), or
 * when [approved] says a human approved it for the attempt (`request_approval`, m5-30): read once at a time per host
 * and port, the requests that come while it runs waiting for its answer (review round 3 of #277), read again no sooner
 * than a second after a read that said no ended, at most [ProxyLimits.lookupsPerSecond] times a second in all, and kept
 * for the rest of the attempt once true, so an approval opens the host at once. A request the lookup limit kept from a
 * read, or whose read failed, is answered `503` with `Retry-After: 1` and recorded nowhere (review round 2 of #277): only
 * a read that said no refuses. A host is connected only to a public address ([Upstream]), unless the pattern that allows
 * it says local ([HostPattern.local]). Any other host is answered `403` and recorded as a
 * `network_refused` event through [record], its host redacted by [redact], once per host, port and reason, at most
 * [MAX_RECORDED] of them: the audit reads the first as a violation, and a loop of retries records nothing more. A record
 * that fails is not kept, so the next try records it again, and the proxy no longer says it recorded every refusal
 * ([recordedAll]), nor once it turned a request of its attempt away for lack of a slot, closed a connection before its
 * head for lack of room, or could not read the approvals. A request in any other form is
 * answered `400`, and a host that cannot be reached `502`, neither recorded. The [limits] bound what the proxy holds.
 *
 * Each connection runs on a thread [spawn] starts, a virtual one; [close] stops the proxy and every connection it holds.
 */
class NetworkProxy(
    allow: List<HostPattern>,
    private val secret: String,
    private val record: suspend (EventDefinition, Map<String, String>) -> Unit,
    private val approved: suspend (host: String, port: Int) -> Boolean = { _, _ -> false },
    private val upstream: Upstream = Upstream.direct(),
    private val redact: (String) -> String = { it },
    /** Told what went wrong in the proxy itself, as one sentence without its final period: a record or a lookup failed. */
    private val warn: (String) -> Unit = {},
    /** The time in nanoseconds, which spaces the lookups of [approved]. */
    private val nanoTime: () -> Long = System::nanoTime,
    private val limits: ProxyLimits = ProxyLimits(),
    private val spawn: (Runnable) -> Unit = { Thread.ofVirtual().start(it) },
    /** Where the second listener binds, [IPV6_LOOPBACK]; a test gives an address the host does not own. */
    private val ipv6Loopback: InetAddress = IPV6_LOOPBACK,
) : AutoCloseable {
    private val allowed = CopyOnWriteArrayList(allow)

    /** The hosts and ports a human approved, as asked, connected to a public address only. */
    private val opened: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * When the last read of [approved] that said no ended, in nanoseconds, per host and port, guarded by [lookupLock]:
     * with [reading], at most [ProxyLimits.asked] of them.
     */
    private val asked = HashMap<String, Long>()

    /** The read of [approved] under way per host and port, its answer null when it failed, guarded by [lookupLock]. */
    private val reading = HashMap<String, CompletableFuture<Boolean?>>()

    /** The start of the second of lookups under way, in nanoseconds, and how many it made, guarded by [lookupLock]. */
    private var lookupWindow = Long.MIN_VALUE
    private var lookupCount = 0
    private val lookupLock = Any()

    /** The host, port and reason of each refusal recorded. */
    private val refusals: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val connections: MutableSet<Socket> = ConcurrentHashMap.newKeySet()

    /** The connections whose request head is not read yet, oldest first, with when each came, guarded by itself. */
    private val unread = LinkedHashMap<Socket, Long>()
    private val clients = AtomicInteger()

    /** The listeners, at 127.0.0.1 and at ::1 on the same port, once [start]ed. */
    @Volatile
    private var listeners: List<ServerSocket> = emptyList()

    /** The thread that accepts on each of the [listeners]. */
    @Volatile
    private var acceptors: List<Thread> = emptyList()

    @Volatile
    private var closed = false

    /** The `Proxy-Authorization` value each request must carry. */
    private val expected = "Basic " + Base64.getEncoder().encodeToString("${NetworkProxyEnv.USER}:$secret".toByteArray(Charsets.UTF_8))

    @Volatile
    private var started = false

    @Volatile
    private var broken = false

    @Volatile
    private var recordFailed = false

    @Volatile
    private var strangerTold = false

    @Volatile
    private var turnedAway = false

    @Volatile
    private var crowded = false

    @Volatile
    private var lookupFailed = false

    /** The port the proxy listens on, at 127.0.0.1 and ::1, once [start]ed; -1 before. */
    val port: Int get() = listeners.firstOrNull()?.localPort ?: -1

    /** Where the proxy listens, `127.0.0.1:<port>`. */
    val address: String get() = "${LOOPBACK.hostAddress}:$port"

    /**
     * Starts listening on a free port of 127.0.0.1, and on the same port of ::1, where the JVM connects (Loop-550): a
     * port taken on ::1 makes it try another, [BIND_TRIES] times in all. Throws an [IOException], listening nowhere, when
     * it cannot listen on both. It never falls back to 127.0.0.1 alone: the JVM is sent to ::1 whatever happens, so a
     * process of another attempt holding `[::1]:<port>` would get the JVM's request and its secret (review of #556).
     */
    fun start(): NetworkProxy {
        listeners = bind()
        if (closed) close()
        started = true
        // Not virtual threads: [close] waits for them, however busy the virtual ones are.
        acceptors =
            listeners.map { listener ->
                thread(start = false, isDaemon = true, name = "loop-network-proxy-$port") { accept(listener) }
            }
        acceptors.forEach { it.start() }
        return this
    }

    private fun bind(): List<ServerSocket> {
        var failure: IOException? = null
        repeat(BIND_TRIES) {
            val ipv4 = bindIpv4()
            val ipv6 = ServerSocket()
            try {
                ipv6.bind(InetSocketAddress(ipv6Loopback, ipv4.localPort), BACKLOG)
                return listOf(ipv4, ipv6)
            } catch (e: IOException) {
                runCatching { ipv6.close() }
                runCatching { ipv4.close() }
                failure = e
            }
        }
        throw IOException("cannot listen on [$IPV6_LOOPBACK_HOST], where a JVM reaches the proxy: ${failure?.message ?: failure}", failure)
    }

    /** A listener on a free port of 127.0.0.1. */
    private fun bindIpv4(): ServerSocket {
        val ipv4 = ServerSocket()
        try {
            ipv4.bind(InetSocketAddress(LOOPBACK, 0), BACKLOG)
        } catch (e: IOException) {
            runCatching { ipv4.close() }
            throw e
        }
        return ipv4
    }

    /** Adds [hosts] to the allow list for the rest of the attempt: the hosts a runner's process declares. */
    fun allowHosts(hosts: List<HostPattern>) {
        allowed.addAllAbsent(hosts)
    }

    /** The allow list as it stands, the hosts a human approved apart. */
    fun allowList(): List<HostPattern> = allowed.toList()

    /**
     * True when the proxy started and its listener never stopped but by [close]: every connection the profiles let out
     * went through it, so the audit can read its refusals as the whole record.
     */
    fun ranThroughout(): Boolean = started && !broken

    /**
     * False once a refusal could not be recorded, a request of the attempt was turned away for lack of a slot (review
     * round 2 of #277), a connection was closed before its head for lack of room, or the approvals could not be read
     * (review round 3): the audit's record of the network is then incomplete.
     */
    fun recordedAll(): Boolean = !recordFailed && !turnedAway && !crowded && !lookupFailed

    /** How many hosts the proxy keeps for its lookups, at most [ProxyLimits.asked]. */
    internal fun askedCount(): Int = synchronized(lookupLock) { asked.size + reading.size }

    /** How many connections wait for their head, for the tests. */
    internal fun unreadCount(): Int = synchronized(unread) { unread.size }

    override fun close() {
        closed = true
        listeners.forEach { runCatching { it.close() } }
        awaitAcceptors()
        connections.forEach { runCatching { it.close() } }
    }

    /**
     * Waits, [CLOSE_WAIT_MS] at most, until no thread is in `accept()`: a closed listener keeps its port open until the
     * thread waiting there wakes up, always for a virtual thread, and on Linux for any. An acceptor that closes the proxy
     * itself waits for none, nor for the other one, which may be closing it too.
     */
    private fun awaitAcceptors() {
        if (Thread.currentThread() in acceptors) return
        val deadline = System.nanoTime() + CLOSE_WAIT_MS * NANOS_PER_MS
        var interrupted = false
        for (acceptor in acceptors) {
            while (acceptor.isAlive) {
                val left = (deadline - System.nanoTime()) / NANOS_PER_MS
                if (left <= 0) break
                try {
                    acceptor.join(left)
                } catch (e: InterruptedException) {
                    interrupted = true
                }
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    /** Takes connections on [server] until [close]; anything else that stops it marks the proxy broken, and stops listening. */
    private fun accept(server: ServerSocket) {
        try {
            while (!server.isClosed) {
                val socket =
                    try {
                        server.accept()
                    } catch (e: IOException) {
                        if (server.isClosed) return
                        // A transient failure, out of file descriptors for example: wait, then take connections again.
                        warn("the network proxy could not accept a connection: ${e.message ?: e}")
                        Thread.sleep(ACCEPT_BACKOFF_MS)
                        continue
                    }
                take(socket)
            }
        } catch (e: Throwable) {
            // Review round 1 of #277: a failure past a closed listener, a thread that cannot start for example, ends the
            // proxy. Its profiles reach nothing else, so the attempt loses its network, and the audit hears it broke.
            broken = true
            runCatching { warn("the network proxy stopped: ${e.message ?: e::class.simpleName}") }
            close()
        }
    }

    /**
     * Hands [socket] to a thread of its own, which reads its head holding no slot. Past [ProxyLimits.unauthenticated]
     * connections with no head read yet, the oldest is closed when it waited [ProxyLimits.headFloorMs] or more (review
     * rounds 2 and 4 of #277), else [socket] is answered `503` and closed (review round 3).
     */
    private fun take(socket: Socket) {
        val now = nanoTime()
        val floor = limits.headFloorMs * NANOS_PER_MS
        var admitted = true
        val oldest =
            synchronized(unread) {
                val oldest =
                    if (unread.size < limits.unauthenticated) {
                        null
                    } else {
                        val (first, since) = unread.entries.first()
                        first.takeIf { now - since >= floor }
                    }
                when {
                    oldest != null -> unread.remove(oldest)
                    unread.size >= limits.unauthenticated -> admitted = false
                }
                if (admitted) unread[socket] = now
                oldest
            }
        if (oldest != null || !admitted) crowd()
        oldest?.let { runCatching { it.close() } }
        if (!admitted) {
            socket.use { answer(it, UNAVAILABLE, "Loop's network proxy holds as many connections as it may; try again shortly.", RETRY) }
            return
        }
        connections += socket
        // Accepted as the proxy closed: [close] may have gone through the connections before this one was among them.
        if (closed) runCatching { socket.close() }
        try {
            spawn {
                try {
                    serve(socket)
                } finally {
                    read(socket)
                    connections -= socket
                }
            }
        } catch (e: Throwable) {
            read(socket)
            connections -= socket
            runCatching { socket.close() }
            throw e
        }
    }

    /** [socket] no longer waits for its head. */
    private fun read(socket: Socket) {
        synchronized(unread) { unread.remove(socket) }
    }

    private fun serve(client: Socket) {
        try {
            client.use {
                val input = BufferedInputStream(client.getInputStream())
                val head =
                    try {
                        readHead(client, input, System.nanoTime() + limits.headTimeoutMs * NANOS_PER_MS)
                    } finally {
                        read(client)
                    } ?: return answer(client, BAD_REQUEST, "the request head is incomplete or too long")
                val request = ProxyRequest.parse(head) ?: return answer(client, BAD_REQUEST, UNSUPPORTED)
                if (!authorized(request)) return stranger(client, request)
                if (!takeSlot()) return busy(client)
                try {
                    forward(client, input, request)
                } finally {
                    clients.decrementAndGet()
                    limits.slots.give()
                }
            }
        } catch (e: IOException) {
            // The client or the host went away, or its head missed the deadline: nothing to answer.
        }
    }

    /**
     * Marks the record incomplete once a connection was closed before its head for lack of room (review round 3 of #277):
     * it may have been one of the attempt's, which then lost a call the proxy never judged.
     */
    private fun crowd() {
        if (!crowded) {
            crowded = true
            warn("the network proxy closed a connection before its request head, with as many waiting for theirs as it keeps")
        }
    }

    /** Takes a slot of the proxy and one of the run for a request of the attempt, false when either holds as many as it may. */
    private fun takeSlot(): Boolean {
        if (!limits.slots.take()) return false
        if (clients.incrementAndGet() > limits.connections) {
            clients.decrementAndGet()
            limits.slots.give()
            return false
        }
        return true
    }

    /**
     * Answers `503` to a request of the attempt that found no slot, and marks the record incomplete (review round 2 of
     * #277): the attempt may have lost a call the proxy never judged.
     */
    private fun busy(client: Socket) {
        if (!turnedAway) {
            turnedAway = true
            warn("the network proxy turned a request of its attempt away, with every connection slot taken")
        }
        answer(client, UNAVAILABLE, "Loop's network proxy holds as many connections as it may; try again shortly.", RETRY)
    }

    /** Admits [request] and passes it on to its host, or refuses it. */
    private fun forward(
        client: Socket,
        input: InputStream,
        request: ProxyRequest,
    ) {
        val target = "${request.host}:${request.port}"
        val publicOnly =
            when (val admission = admit(request.host, request.port)) {
                Admission.Refused -> return refuse(client, target, NetworkRefused.NOT_ALLOWED)
                Admission.Later ->
                    return answer(client, UNAVAILABLE, "Loop's network proxy cannot read the approvals of $target now; try again.", RETRY)
                is Admission.Pass -> admission.publicOnly
            }
        val remote =
            try {
                upstream.connect(request.host, request.port, publicOnly)
            } catch (e: LocalAddressException) {
                return refuse(client, target, NetworkRefused.LOCAL_ADDRESS)
            } catch (e: IOException) {
                return answer(client, BAD_GATEWAY, "cannot connect to $target: ${e.message ?: e::class.simpleName}")
            }
        connections += remote
        try {
            remote.use { pass(client, input, it, request) }
        } finally {
            connections -= remote
        }
    }

    /** Whether [request] carries the attempt's secret, compared in constant time. */
    private fun authorized(request: ProxyRequest): Boolean {
        val given = request.authorization ?: return false
        return MessageDigest.isEqual(given.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
    }

    /**
     * Answers `407` to a [request] without the attempt's secret, recorded nowhere. A wrong secret is told once to [warn],
     * a missing one never: many clients of the attempt, Java's and Maven's among them, send a first request without it
     * and the secret only once they got the `407`. Which process sent the request is not known.
     */
    private fun stranger(
        client: Socket,
        request: ProxyRequest,
    ) {
        if (request.authorization != null && !strangerTold) {
            strangerTold = true
            warn("the network proxy answered 407 to a request with a wrong secret")
        }
        answer(
            client,
            AUTH_REQUIRED,
            "Loop's network proxy takes only the requests of its own attempt, with the proxy's URL as given.",
            "Proxy-Authenticate: Basic realm=\"Loop\"\r\n",
        )
    }

    /**
     * Passes [request] on to [remote], then the bytes both ways until the host is done or nothing passed either way for
     * [ProxyLimits.idleTimeoutMs], when both sockets are closed.
     */
    private fun pass(
        client: Socket,
        input: InputStream,
        remote: Socket,
        request: ProxyRequest,
    ) {
        client.soTimeout = limits.idleTimeoutMs
        remote.soTimeout = limits.idleTimeoutMs
        if (request.connect) {
            client.getOutputStream().apply {
                write(ESTABLISHED)
                flush()
            }
        } else {
            remote.getOutputStream().apply {
                write(request.originHead.toByteArray(Charsets.ISO_8859_1))
                flush()
            }
        }
        val activity = AtomicLong(System.nanoTime())
        val idle = {
            runCatching { client.close() }
            runCatching { remote.close() }
        }
        val forward =
            Thread.ofVirtual().start {
                if (copy(input, remote.getOutputStream(), activity)) idle() else runCatching { remote.shutdownOutput() }
            }
        if (copy(remote.getInputStream(), client.getOutputStream(), activity)) idle() else runCatching { client.shutdownOutput() }
        // The host is done: the client's side is closed with it, which ends the forward copy.
        forward.interrupt()
    }

    /**
     * Copies [from] to [to] until [from] ends or fails; true when it stopped since nothing passed either way, [activity]
     * the time of the last bytes of both copies, for [ProxyLimits.idleTimeoutMs].
     */
    private fun copy(
        from: InputStream,
        to: OutputStream,
        activity: AtomicLong,
    ): Boolean {
        val buffer = ByteArray(BUFFER)
        val idleNanos = limits.idleTimeoutMs * NANOS_PER_MS
        try {
            while (true) {
                val read =
                    try {
                        from.read(buffer)
                    } catch (e: SocketTimeoutException) {
                        if (System.nanoTime() - activity.get() >= idleNanos) return true
                        continue
                    }
                if (read < 0) return false
                activity.set(System.nanoTime())
                to.write(buffer, 0, read)
                to.flush()
            }
        } catch (e: IOException) {
            // One side went away.
            return false
        }
    }

    /** Whether a connection may go out ([Pass], whether only a public address may be connected to), not ([Refused]), or not yet ([Later]). */
    private sealed interface Admission {
        data class Pass(
            val publicOnly: Boolean,
        ) : Admission

        data object Refused : Admission

        data object Later : Admission
    }

    /** Whether a connection to [host] at [port] may go out. */
    private fun admit(
        host: String,
        port: Int,
    ): Admission {
        val listed = allowed.filter { it.matches(host, port) }
        if (listed.isNotEmpty()) return Admission.Pass(publicOnly = listed.none { it.local })
        val key = "$host:$port"
        if (key in opened) return Admission.Pass(publicOnly = true)
        val answer =
            when (val lookup = lookUp(key)) {
                Lookup.Opened -> true
                Lookup.Recent -> false
                Lookup.Limited -> return Admission.Later
                // Review round 3 of #277: a request that comes while its host is read waits for that read's answer.
                is Lookup.Wait -> waitFor(key, lookup.answer)
                is Lookup.Read -> readApprovals(host, port, key, lookup.answer)
            }
        return when (answer) {
            true -> Admission.Pass(publicOnly = true)
            false -> Admission.Refused
            null -> Admission.Later
        }
    }

    /**
     * The answer of the read under way for [key], or null, a gap in the record answered `503`, when it did not come
     * within [ProxyLimits.lookupTimeoutMs] (review round 4 of #277), so a hung read never holds its waiters' slots.
     */
    private fun waitFor(
        key: String,
        answer: CompletableFuture<Boolean?>,
    ): Boolean? =
        try {
            answer.get(limits.lookupTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            null.also { lookupFailed = true }
        } catch (e: Exception) {
            lookupFailed = true
            runCatching { warn("the network proxy waited in vain for the approvals of $key: ${e.message ?: e::class.simpleName}") }
            null
        }

    /**
     * Reads [approved] for [host] at [port] on a thread of its own, for at most [ProxyLimits.lookupTimeoutMs], then hands
     * its answer to the requests waiting on [answer]: true opens the host, false is kept with the time the read ended, and
     * a read that fails, takes longer, or ends by a cancellation or an error gives null, a gap in the record (review
     * rounds 3 and 4 of #277), and is answered `503` to try again. A read past its bound may still run on: its late
     * answer is dropped, and the next request reads again.
     */
    private fun readApprovals(
        host: String,
        port: Int,
        key: String,
        answer: CompletableFuture<Boolean?>,
    ): Boolean? {
        var yes: Boolean? = null
        var failure = "it ended with no answer"
        try {
            val read = CompletableFuture<Boolean>()
            Thread.ofVirtual().name("loop-network-proxy-approvals").start {
                try {
                    read.complete(runBlocking { withTimeout(limits.lookupTimeoutMs.toLong()) { approved(host, port) } })
                } catch (e: Throwable) {
                    read.completeExceptionally(e)
                }
            }
            yes = read.get(limits.lookupTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            failure = "it took more than ${limits.lookupTimeoutMs} ms"
        } catch (e: ExecutionException) {
            val cause = e.cause ?: e
            failure = cause.message ?: cause::class.simpleName.orEmpty()
        } catch (e: CancellationException) {
            // CompletableFuture.get gives a read cancelled as it is, unwrapped.
            failure = "it was cancelled: ${e.message ?: e}"
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            failure = "the request was interrupted"
        } finally {
            if (yes == null) {
                lookupFailed = true
                runCatching { warn("the network proxy could not read the approvals of $key: $failure") }
            }
            if (yes == true) opened += key
            synchronized(lookupLock) {
                if (yes == false) asked[key] = nanoTime()
                reading.remove(key)
            }
            answer.complete(yes)
        }
        return yes
    }

    /**
     * What [lookUp] allows: the host is [Opened] already, a [Read] of the approvals now, whose answer the caller gives,
     * a [Wait] for the read under way, none since a read said no less than a second ago ([Recent]), or none yet
     * ([Limited]).
     */
    private sealed interface Lookup {
        data object Opened : Lookup

        data object Recent : Lookup

        data object Limited : Lookup

        class Read(
            val answer: CompletableFuture<Boolean?>,
        ) : Lookup

        class Wait(
            val answer: CompletableFuture<Boolean?>,
        ) : Lookup
    }

    /**
     * Whether the approvals may be read for [key] now: once at a time per host and port, no sooner than a second after a
     * read that said no ended, at most [ProxyLimits.lookupsPerSecond] times a second in all, and with no more than
     * [ProxyLimits.asked] hosts kept.
     */
    private fun lookUp(key: String): Lookup {
        val now = nanoTime()
        synchronized(lookupLock) {
            if (key in opened) return Lookup.Opened
            reading[key]?.let { return Lookup.Wait(it) }
            val last = asked[key]
            if (last != null && now - last < APPROVAL_LOOKUP_NANOS) return Lookup.Recent
            if (asked.size + reading.size >= limits.asked) {
                asked.entries.removeIf { now - it.value >= APPROVAL_LOOKUP_NANOS }
                if (asked.size + reading.size >= limits.asked) return Lookup.Limited
            }
            if (lookupWindow == Long.MIN_VALUE || now - lookupWindow >= APPROVAL_LOOKUP_NANOS) {
                lookupWindow = now
                lookupCount = 0
            }
            if (lookupCount >= limits.lookupsPerSecond) return Lookup.Limited
            lookupCount++
            asked.remove(key)
            return Lookup.Read(CompletableFuture<Boolean?>().also { reading[key] = it })
        }
    }

    /** Records the refusal of [target] for [reason], once, then answers `403`. */
    private fun refuse(
        client: Socket,
        target: String,
        reason: String,
    ) {
        val shown = redact(target)
        val key = "$shown $reason"
        if (key !in refusals && refusals.size < MAX_RECORDED && refusals.add(key)) {
            try {
                runBlocking { record(NetworkRefused, NetworkRefused.data(shown, reason)) }
            } catch (e: CancellationException) {
                refusals -= key
                throw e
            } catch (e: Exception) {
                // Review round 1 of #277: not kept, so the next try records it again, and the audit hears the gap.
                refusals -= key
                recordFailed = true
                warn("the network proxy could not record its refusal of $shown: ${e.message ?: e}")
            }
        }
        val why =
            when (reason) {
                NetworkRefused.LOCAL_ADDRESS -> "its name resolves to an address that is not public"
                else ->
                    "it is not on the allow list of this attempt: the runner's hosts, sandbox.network.allow and the hosts a " +
                        "human approved through request_approval"
            }
        answer(client, FORBIDDEN, "Loop's network proxy refused $shown: $why.")
    }

    private fun answer(
        client: Socket,
        status: String,
        message: String,
        headers: String = "",
    ) {
        val body = (message + "\n").toByteArray(Charsets.UTF_8)
        val head =
            "HTTP/1.1 $status\r\n${headers}Content-Type: text/plain; charset=utf-8\r\nContent-Length: ${body.size}\r\n" +
                "Connection: close\r\n\r\n"
        try {
            client.getOutputStream().apply {
                write(head.toByteArray(Charsets.ISO_8859_1))
                write(body)
                flush()
            }
        } catch (e: IOException) {
            // The client went away before its answer.
        }
    }

    companion object {
        /** 127.0.0.1, where every proxy listens. */
        val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

        /** ::1, where every proxy listens too, at the same port: the address the JVM gets ([NetworkProxyEnv.jvmOptions]). */
        val IPV6_LOOPBACK: InetAddress = InetAddress.getByAddress(ByteArray(16).also { it[15] = 1 })

        /** How [IPV6_LOOPBACK] is written in a JVM system property. */
        const val IPV6_LOOPBACK_HOST = "::1"

        /** The most refusals one proxy records; the audit needs only the first. */
        const val MAX_RECORDED = 50

        /** The longest request head taken, its request line and headers. */
        const val HEAD_MAX = 16 * 1024

        private const val BACKLOG = 128
        private const val BIND_TRIES = 8
        private const val ACCEPT_BACKOFF_MS = 100L
        private const val CLOSE_WAIT_MS = 2_000L
        private const val APPROVAL_LOOKUP_NANOS = 1_000_000_000L
        private const val NANOS_PER_MS = 1_000_000L
        private const val BUFFER = 16 * 1024
        private const val BAD_REQUEST = "400 Bad Request"
        private const val FORBIDDEN = "403 Forbidden"
        private const val AUTH_REQUIRED = "407 Proxy Authentication Required"
        private const val BAD_GATEWAY = "502 Bad Gateway"
        private const val UNAVAILABLE = "503 Service Unavailable"
        private const val RETRY = "Retry-After: 1\r\n"
        private const val UNSUPPORTED =
            "Loop's network proxy takes a CONNECT host:port or a plain http request in the absolute form, nothing else"
        private val ESTABLISHED = "HTTP/1.1 200 Connection established\r\n\r\n".toByteArray(Charsets.ISO_8859_1)

        /**
         * The head of a request from [client], up to its empty line, null when the stream ends first or it passes
         * [HEAD_MAX]. Throws a [SocketTimeoutException] once [deadline], in [System.nanoTime], passed, however the bytes
         * trickle in (review round 2 of #277).
         */
        private fun readHead(
            client: Socket,
            input: InputStream,
            deadline: Long,
        ): String? {
            val head = StringBuilder()
            while (head.length < HEAD_MAX) {
                val left = (deadline - System.nanoTime()) / NANOS_PER_MS
                if (left <= 0) throw SocketTimeoutException("the request head did not arrive in time")
                client.soTimeout = left.toInt()
                val byte = input.read()
                if (byte < 0) return null
                head.append(byte.toChar())
                if (head.endsWith("\r\n\r\n")) return head.toString()
            }
            return null
        }
    }
}

/**
 * A request to the proxy: a tunnel ([connect]) to [host] at [port], or a plain HTTP request whose [originHead] is what
 * the host gets, its target in the origin form, the proxy's own headers dropped, the target as its `Host` and
 * `Connection: close` added. [authorization] is its `Proxy-Authorization` value, null without one.
 */
internal class ProxyRequest(
    val connect: Boolean,
    val host: String,
    val port: Int,
    val originHead: String,
    val authorization: String?,
) {
    companion object {
        private const val HTTP_PORT = 80
        private const val SCHEME = "http://"
        private const val AUTHORIZATION = "proxy-authorization"
        private val DROPPED = setOf("proxy-connection", AUTHORIZATION, "connection", "keep-alive", "host")

        /** The request [head] holds, null when it is neither a `CONNECT host:port` nor a plain absolute form request. */
        fun parse(head: String): ProxyRequest? {
            val lines = head.removeSuffix("\r\n\r\n").split("\r\n")
            val parts = lines.first().split(' ')
            if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) return null
            val (method, target, version) = parts
            val headers = lines.drop(1)
            val authorization =
                headers
                    .firstOrNull { it.substringBefore(':').trim().lowercase() == AUTHORIZATION }
                    ?.substringAfter(':')
                    ?.trim()
            if (method == "CONNECT") {
                val (host, port) = HostPattern.normalize(target) ?: return null
                return ProxyRequest(true, host, port ?: return null, "", authorization)
            }
            if (!target.startsWith(SCHEME, ignoreCase = true)) return null
            val rest = target.substring(SCHEME.length)
            val end = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
            val authority = rest.substring(0, end)
            if ('@' in authority) return null
            val (host, port) = HostPattern.normalize(authority) ?: return null
            val path = rest.substring(end).let { if (it.isEmpty() || !it.startsWith("/")) "/$it" else it }
            val kept = headers.filter { it.substringBefore(':').trim().lowercase() !in DROPPED }
            // Review round 1 of #277: the host gets the target as its Host, so no request names an allowed host to the
            // proxy and another one to the server behind it.
            val hostHeader = "Host: " + host + (port?.takeIf { it != HTTP_PORT }?.let { ":$it" } ?: "")
            val origin =
                (listOf("$method $path $version", hostHeader) + kept + "Connection: close").joinToString("\r\n", postfix = "\r\n\r\n")
            return ProxyRequest(false, host, port ?: HTTP_PORT, origin, authorization)
        }
    }
}
