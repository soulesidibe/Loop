package loop.core.sandbox

import kotlinx.coroutines.runBlocking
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
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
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
 * The network proxy of one attempt (m5-33, story 156). Seatbelt cannot filter by host name, so the agent's and the
 * checks' profiles allow outbound connections only to the loopback interface, where this proxy listens, at
 * `127.0.0.1:<port>`, and their environment names it ([NetworkProxyEnv]). It takes two kinds of request:
 *
 * - `CONNECT host:port`, the tunnel an HTTPS client asks for, answered `200` and then passed both ways, untouched.
 * - A plain HTTP request in the absolute form (`GET http://host/path`), which a client of `http_proxy` sends: passed on
 *   in the origin form, with `Connection: close`, and the answer passed back.
 *
 * A host passes when a pattern of [allow] covers it, `sandbox.network.allow` and the runner's hosts ([allowHosts]), or
 * when [approved] says a human approved it for the attempt (`request_approval`, m5-30): read on each host off the list,
 * at most once a second per host and port, and kept for the rest of the attempt once true, so an approval opens the host
 * at once. An approved host is connected only to a public address ([Upstream]). Any other host is answered `403` and
 * recorded as a `network_refused` event through [record], its host redacted by [redact], once per host, port and reason,
 * at most [MAX_RECORDED] of them: the audit reads the first as a violation, and a loop of retries records nothing more.
 * A request in any other form is answered `400`, and a host that cannot be reached `502`, neither recorded.
 *
 * Each connection runs on a virtual thread; [close] stops the proxy and every connection it holds.
 */
class NetworkProxy(
    allow: List<HostPattern>,
    private val record: suspend (EventDefinition, Map<String, String>) -> Unit,
    private val approved: suspend (host: String, port: Int) -> Boolean = { _, _ -> false },
    private val upstream: Upstream = Upstream.direct(),
    private val redact: (String) -> String = { it },
    /** Told what went wrong in the proxy itself, as one sentence without its final period: a record or a lookup failed. */
    private val warn: (String) -> Unit = {},
    /** The time in nanoseconds, which spaces the lookups of [approved]. */
    private val nanoTime: () -> Long = System::nanoTime,
) : AutoCloseable {
    private val allowed = CopyOnWriteArrayList(allow)

    /** The hosts and ports a human approved, as asked, connected to a public address only. */
    private val opened: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** When [approved] was last asked about each host and port, in nanoseconds. */
    private val asked = ConcurrentHashMap<String, Long>()

    /** The host, port and reason of each refusal recorded. */
    private val refusals: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val connections: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val server = ServerSocket()

    @Volatile
    private var started = false

    @Volatile
    private var broken = false

    /** The port the proxy listens on, on 127.0.0.1, once [start]ed. */
    val port: Int get() = server.localPort

    /** Where the proxy listens, `127.0.0.1:<port>`. */
    val address: String get() = "${LOOPBACK.hostAddress}:$port"

    /** Starts listening on a free port of 127.0.0.1. Throws an [IOException] when it cannot. */
    fun start(): NetworkProxy {
        server.bind(InetSocketAddress(LOOPBACK, 0), BACKLOG)
        started = true
        Thread.ofVirtual().name("loop-network-proxy-$port").start(::accept)
        return this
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

    override fun close() {
        runCatching { server.close() }
        connections.forEach { runCatching { it.close() } }
    }

    private fun accept() {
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
                } catch (e: Error) {
                    broken = true
                    throw e
                }
            Thread.ofVirtual().start { serve(socket) }
        }
    }

    private fun serve(client: Socket) {
        connections += client
        try {
            client.use {
                client.soTimeout = HEAD_TIMEOUT_MS
                val input = BufferedInputStream(client.getInputStream())
                val head = readHead(input) ?: return answer(client, BAD_REQUEST, "the request head is incomplete or too long")
                val request = ProxyRequest.parse(head) ?: return answer(client, BAD_REQUEST, UNSUPPORTED)
                val target = "${request.host}:${request.port}"
                val publicOnly =
                    when (admit(request.host, request.port)) {
                        Admitted.LISTED -> false
                        Admitted.APPROVED -> true
                        null -> return refuse(client, target, NetworkRefused.NOT_ALLOWED)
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
        } catch (e: IOException) {
            // The client or the host went away: nothing to answer.
        } finally {
            connections -= client
        }
    }

    /** Passes [request] on to [remote], then the bytes both ways until the host is done. */
    private fun pass(
        client: Socket,
        input: InputStream,
        remote: Socket,
        request: ProxyRequest,
    ) {
        client.soTimeout = 0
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
        val forward =
            Thread.ofVirtual().start {
                copy(input, remote.getOutputStream())
                runCatching { remote.shutdownOutput() }
            }
        copy(remote.getInputStream(), client.getOutputStream())
        runCatching { client.shutdownOutput() }
        // The host is done: the client's side is closed with it, which ends the forward copy.
        forward.interrupt()
    }

    /** Whether a connection to [host] at [port] may go out, and why; null when it may not. */
    private fun admit(
        host: String,
        port: Int,
    ): Admitted? {
        if (allowed.any { it.matches(host, port) }) return Admitted.LISTED
        val key = "$host:$port"
        if (key in opened) return Admitted.APPROVED
        val now = nanoTime()
        val last = asked[key]
        if (last != null && now - last < APPROVAL_LOOKUP_NANOS) return null
        asked[key] = now
        val yes =
            try {
                runBlocking { approved(host, port) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                warn("the network proxy could not read the approvals of $key: ${e.message ?: e}")
                false
            }
        if (!yes) return null
        opened += key
        return Admitted.APPROVED
    }

    private enum class Admitted { LISTED, APPROVED }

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
                throw e
            } catch (e: Exception) {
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
    ) {
        val body = (message + "\n").toByteArray(Charsets.UTF_8)
        val head =
            "HTTP/1.1 $status\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${body.size}\r\n" +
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

        /** The most refusals one proxy records; the audit needs only the first. */
        const val MAX_RECORDED = 50

        /** The longest request head taken, its request line and headers. */
        const val HEAD_MAX = 16 * 1024

        /** The longest wait for a client's request head. */
        const val HEAD_TIMEOUT_MS = 30_000

        private const val BACKLOG = 128
        private const val ACCEPT_BACKOFF_MS = 100L
        private const val APPROVAL_LOOKUP_NANOS = 1_000_000_000L
        private const val BUFFER = 16 * 1024
        private const val BAD_REQUEST = "400 Bad Request"
        private const val FORBIDDEN = "403 Forbidden"
        private const val BAD_GATEWAY = "502 Bad Gateway"
        private const val UNSUPPORTED =
            "Loop's network proxy takes a CONNECT host:port or a plain http request in the absolute form, nothing else"
        private val ESTABLISHED = "HTTP/1.1 200 Connection established\r\n\r\n".toByteArray(Charsets.ISO_8859_1)

        /** The head of a request, up to its empty line, null when the stream ends first or it passes [HEAD_MAX]. */
        private fun readHead(input: InputStream): String? {
            val head = StringBuilder()
            while (head.length < HEAD_MAX) {
                val byte = input.read()
                if (byte < 0) return null
                head.append(byte.toChar())
                if (head.endsWith("\r\n\r\n")) return head.toString()
            }
            return null
        }

        private fun copy(
            from: InputStream,
            to: OutputStream,
        ) {
            val buffer = ByteArray(BUFFER)
            try {
                while (true) {
                    val read = from.read(buffer)
                    if (read < 0) return
                    to.write(buffer, 0, read)
                    to.flush()
                }
            } catch (e: IOException) {
                // One side went away.
            }
        }
    }
}

/**
 * A request to the proxy: a tunnel ([connect]) to [host] at [port], or a plain HTTP request whose [originHead] is what
 * the host gets, its target in the origin form, the proxy's own headers dropped and `Connection: close` added.
 */
internal class ProxyRequest(
    val connect: Boolean,
    val host: String,
    val port: Int,
    val originHead: String,
) {
    companion object {
        private const val HTTP_PORT = 80
        private const val SCHEME = "http://"
        private val DROPPED = setOf("proxy-connection", "proxy-authorization", "connection", "keep-alive")

        /** The request [head] holds, null when it is neither a `CONNECT host:port` nor a plain absolute form request. */
        fun parse(head: String): ProxyRequest? {
            val lines = head.removeSuffix("\r\n\r\n").split("\r\n")
            val parts = lines.first().split(' ')
            if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) return null
            val (method, target, version) = parts
            if (method == "CONNECT") {
                val (host, port) = HostPattern.normalize(target) ?: return null
                return ProxyRequest(true, host, port ?: return null, "")
            }
            if (!target.startsWith(SCHEME, ignoreCase = true)) return null
            val rest = target.substring(SCHEME.length)
            val end = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
            val authority = rest.substring(0, end)
            if ('@' in authority) return null
            val (host, port) = HostPattern.normalize(authority) ?: return null
            val path = rest.substring(end).let { if (it.isEmpty() || !it.startsWith("/")) "/$it" else it }
            val headers = lines.drop(1).filter { it.substringBefore(':').trim().lowercase() !in DROPPED }
            val origin = (listOf("$method $path $version") + headers + "Connection: close").joinToString("\r\n", postfix = "\r\n\r\n")
            return ProxyRequest(false, host, port ?: HTTP_PORT, origin)
        }
    }
}
