package loop.core.sandbox

import loop.core.events.EventDefinition
import loop.core.events.NetworkRefused
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * m5-33, story 156: the network proxy of an attempt, on a local fake upstream that answers every request with `hello`.
 * Every name the proxy connects to reaches the fake upstream ([Upstream] replaced), so no test leaves the machine. A
 * `CONNECT` to a host of the allow list passes, to another host is refused with a `network_refused` naming it, and a host
 * approved in the middle of the run passes from then on.
 */
class NetworkProxyTest {
    private val loopback = InetAddress.getLoopbackAddress()
    private val upstream = ServerSocket(0, 50, loopback)
    private val recorded: MutableList<Pair<String, Map<String, String>>> = Collections.synchronizedList(mutableListOf())
    private val connected: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val proxies = mutableListOf<NetworkProxy>()

    /** The proxy's clock, in nanoseconds, moved by hand. */
    @Volatile
    private var now = 0L

    init {
        thread(isDaemon = true, name = "fake-upstream") {
            while (!upstream.isClosed) {
                val socket = runCatching { upstream.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    socket.use {
                        val head = readHead(it.getInputStream())
                        val body = "hello from upstream, asked ${head.lineSequence().first()}"
                        it.getOutputStream().write(
                            "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray(),
                        )
                        it.getOutputStream().flush()
                    }
                }
            }
        }
    }

    /** Connects every name to the fake upstream, and remembers what was asked. */
    private val fake =
        Upstream { host, port, _ ->
            connected += "$host:$port"
            Socket(loopback, upstream.localPort)
        }

    private fun proxy(
        allow: List<String> = emptyList(),
        approved: suspend (String, Int) -> Boolean = { _, _ -> false },
        connect: Upstream = fake,
    ): NetworkProxy =
        NetworkProxy(
            allow = allow.map { HostPattern.parse(it) ?: error("not a host pattern: $it") },
            record = { definition: EventDefinition, data: Map<String, String> -> recorded += definition.name to data },
            approved = approved,
            upstream = connect,
            nanoTime = { now },
        ).also {
            proxies += it
            it.start()
        }

    @AfterTest
    fun tearDown() {
        proxies.forEach { it.close() }
        upstream.close()
    }

    @Test
    fun `a CONNECT to a host of the allow list passes`() {
        val proxy = proxy(allow = listOf("registry.example.com", "*.gradle.example"))

        val answer = tunnel(proxy, "registry.example.com:443")
        val wildcard = tunnel(proxy, "plugins.gradle.example:443")

        assertTrue(answer.startsWith("HTTP/1.1 200"), answer)
        assertTrue("hello from upstream, asked GET / HTTP/1.1" in answer, answer)
        assertTrue(wildcard.startsWith("HTTP/1.1 200"), wildcard)
        assertEquals(listOf("registry.example.com:443", "plugins.gradle.example:443"), connected.toList())
        assertEquals(emptyList(), recorded.toList())
        assertTrue(proxy.ranThroughout())
    }

    @Test
    fun `a CONNECT to another host is refused with a network_refused naming it`() {
        val proxy = proxy(allow = listOf("registry.example.com"))

        val answer = tunnel(proxy, "exfil.example.org:443")
        // A wildcard covers the names under it only, never the name itself.
        val apex = tunnel(proxy(allow = listOf("*.example.com")), "example.com:443")

        assertTrue(answer.startsWith("HTTP/1.1 403"), answer)
        assertTrue("exfil.example.org:443" in answer, answer)
        assertTrue(apex.startsWith("HTTP/1.1 403"), apex)
        assertEquals(emptyList(), connected.toList(), "no refused host is connected to")
        assertEquals(
            listOf(
                NetworkRefused.name to
                    mapOf(NetworkRefused.HOST to "exfil.example.org:443", NetworkRefused.REASON to NetworkRefused.NOT_ALLOWED),
                NetworkRefused.name to mapOf(NetworkRefused.HOST to "example.com:443", NetworkRefused.REASON to NetworkRefused.NOT_ALLOWED),
            ),
            recorded.toList(),
        )
    }

    @Test
    fun `a host approved in the middle of the run passes from then on`() {
        val approvals = Collections.synchronizedSet(mutableSetOf<String>())
        val proxy = proxy(approved = { host, _ -> host in approvals })

        val before = tunnel(proxy, "registry.npmjs.org:443")
        approvals += "registry.npmjs.org"
        // The approvals are read at most once a second per host: the approval is seen on the first try after that.
        val throttled = tunnel(proxy, "registry.npmjs.org:443")
        now += 1_000_000_000L
        val after = tunnel(proxy, "registry.npmjs.org:443")
        val again = tunnel(proxy, "registry.npmjs.org:443")

        assertTrue(before.startsWith("HTTP/1.1 403"), before)
        assertTrue(throttled.startsWith("HTTP/1.1 403"), throttled)
        assertTrue(after.startsWith("HTTP/1.1 200"), after)
        assertTrue(again.startsWith("HTTP/1.1 200"), again)
        assertEquals(listOf("registry.npmjs.org:443", "registry.npmjs.org:443"), connected.toList())
        assertEquals(listOf(NetworkRefused.name), recorded.map { it.first })
    }

    @Test
    fun `a plain http request through the proxy reaches an allowed host only`() {
        val proxy = proxy(allow = listOf("repo.example.com"))

        val allowed = plain(proxy, "http://repo.example.com/maven/a.pom")
        val refused = plain(proxy, "http://other.example.com/")

        assertTrue(allowed.startsWith("HTTP/1.1 200"), allowed)
        // The upstream gets the request in origin form, never the proxy's absolute form.
        assertTrue("asked GET /maven/a.pom HTTP/1.1" in allowed, allowed)
        assertTrue(refused.startsWith("HTTP/1.1 403"), refused)
        assertEquals(listOf("repo.example.com:80"), connected.toList())
        assertEquals(listOf("other.example.com:80"), recorded.map { it.second[NetworkRefused.HOST] })
    }

    @Test
    fun `a refused host is recorded once however often it is tried`() {
        val proxy = proxy()

        repeat(3) { tunnel(proxy, "exfil.example.org:443") }
        tunnel(proxy, "exfil.example.org:8443")

        assertEquals(listOf("exfil.example.org:443", "exfil.example.org:8443"), recorded.map { it.second[NetworkRefused.HOST] })
    }

    @Test
    fun `an approved host whose name resolves to a loopback address is refused`() {
        val proxy =
            proxy(
                approved = { _, _ -> true },
                connect = Upstream.direct { listOf(loopback) },
            )

        val answer = tunnel(proxy, "rebind.example.com:443")

        assertTrue(answer.startsWith("HTTP/1.1 403"), answer)
        assertEquals(
            listOf(mapOf(NetworkRefused.HOST to "rebind.example.com:443", NetworkRefused.REASON to NetworkRefused.LOCAL_ADDRESS)),
            recorded.map { it.second },
        )
        assertFailsWith<LocalAddressException> { Upstream.direct { listOf(loopback) }.connect("rebind.example.com", 443, true) }
    }

    /**
     * Asks [proxy] for a tunnel to [target], then sends a request through it: the proxy's answer, followed by the
     * upstream's when the tunnel opened.
     */
    private fun tunnel(
        proxy: NetworkProxy,
        target: String,
    ): String =
        Socket().use { socket ->
            socket.soTimeout = TIMEOUT_MS
            socket.connect(InetSocketAddress(loopback, proxy.port), TIMEOUT_MS)
            val out = socket.getOutputStream()
            out.write("CONNECT $target HTTP/1.1\r\nHost: $target\r\n\r\n".toByteArray())
            out.flush()
            val head = readHead(socket.getInputStream())
            if (!head.startsWith("HTTP/1.1 200")) return head + String(socket.getInputStream().readAllBytes())
            out.write("GET / HTTP/1.1\r\nHost: $target\r\n\r\n".toByteArray())
            out.flush()
            head + String(socket.getInputStream().readAllBytes())
        }

    /** Sends a plain http request for [url] to [proxy], in the absolute form a client of `http_proxy` uses. */
    private fun plain(
        proxy: NetworkProxy,
        url: String,
    ): String =
        Socket().use { socket ->
            socket.soTimeout = TIMEOUT_MS
            socket.connect(InetSocketAddress(loopback, proxy.port), TIMEOUT_MS)
            val host = url.removePrefix("http://").substringBefore('/')
            socket.getOutputStream().write("GET $url HTTP/1.1\r\nHost: $host\r\nProxy-Connection: keep-alive\r\n\r\n".toByteArray())
            socket.getOutputStream().flush()
            String(socket.getInputStream().readAllBytes())
        }

    private companion object {
        const val TIMEOUT_MS = 10_000

        /** The head of an HTTP message, up to and including its empty line. */
        fun readHead(input: InputStream): String {
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) {
                val byte = input.read()
                if (byte < 0) break
                head.append(byte.toChar())
            }
            return head.toString()
        }
    }
}
