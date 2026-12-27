package loop.core.sandbox

import loop.core.events.EventDefinition
import loop.core.events.NetworkRefused
import java.io.InputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
    private val loopback = NetworkProxy.LOOPBACK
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
                        val host = head.lineSequence().firstOrNull { line -> line.startsWith("Host:", ignoreCase = true) }
                        val body = "hello from upstream, asked ${head.lineSequence().first()}, $host"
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
            ipv4Socket(loopback, upstream.localPort)
        }

    private fun proxy(
        allow: List<String> = emptyList(),
        approved: suspend (String, Int) -> Boolean = { _, _ -> false },
        connect: Upstream = fake,
        limits: ProxyLimits = ProxyLimits(),
        record: suspend (EventDefinition, Map<String, String>) -> Unit = { definition, data -> recorded += definition.name to data },
        spawn: (Runnable) -> Unit = { Thread.ofVirtual().start(it) },
        patterns: List<HostPattern> = allow.map { HostPattern.parse(it) ?: error("not a host pattern: $it") },
        warn: (String) -> Unit = {},
    ): NetworkProxy =
        NetworkProxy(
            allow = patterns,
            secret = SECRET,
            record = record,
            approved = approved,
            upstream = connect,
            nanoTime = { now },
            limits = limits,
            spawn = spawn,
            warn = warn,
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
    fun `parallel first requests to an approved host wait for the one read in flight, all pass and nothing is recorded`() {
        // Review round 3 of #277: a request that came while the read of its host was under way was refused and recorded.
        val reads = AtomicInteger()
        val proxy =
            proxy(approved = { _, _ ->
                reads.incrementAndGet()
                Thread.sleep(200)
                true
            })

        val answers = parallel(8) { tunnel(proxy, "approved.example.org:443") }

        answers.forEach { assertTrue(it.startsWith("HTTP/1.1 200"), it) }
        assertEquals(1, reads.get(), "one read for the host")
        assertEquals(emptyList(), recorded.toList())
        assertEquals(true, proxy.recordedAll())
    }

    @Test
    fun `parallel first requests to a host not approved share the read that said no, recorded once`() {
        val reads = AtomicInteger()
        val proxy =
            proxy(approved = { _, _ ->
                reads.incrementAndGet()
                Thread.sleep(200)
                false
            })

        val answers = parallel(8) { tunnel(proxy, "exfil.example.org:443") }

        answers.forEach { assertTrue(it.startsWith("HTTP/1.1 403"), it) }
        assertEquals(1, reads.get(), "one read for the host")
        assertEquals(listOf("exfil.example.org:443"), recorded.map { it.second[NetworkRefused.HOST] })
    }

    @Test
    fun `the time a read said no is taken when it ended, so an approval during a slow read is seen a second later`() {
        val approvals = Collections.synchronizedSet(mutableSetOf<String>())
        val proxy =
            proxy(approved = { host, _ ->
                val yes = host in approvals
                // The read is slow: the clock moves past a second while it runs.
                now += 1_500_000_000L
                yes
            })

        val before = tunnel(proxy, "registry.npmjs.org:443")
        approvals += "registry.npmjs.org"
        now += 500_000_000L
        val soon = tunnel(proxy, "registry.npmjs.org:443")
        now += 500_000_000L
        val after = tunnel(proxy, "registry.npmjs.org:443")

        assertTrue(before.startsWith("HTTP/1.1 403"), before)
        assertTrue(soon.startsWith("HTTP/1.1 403"), "the no is less than a second old: $soon")
        assertTrue(after.startsWith("HTTP/1.1 200"), after)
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

    @Test
    fun `a request without the attempt's secret, or with another, is answered 407 and records nothing`() {
        val proxy = proxy(allow = listOf("registry.example.com"))

        val none = tunnel(proxy, "registry.example.com:443", secret = null)
        val wrong = tunnel(proxy, "registry.example.com:443", secret = "another-attempts")
        val refused = tunnel(proxy, "exfil.example.org:443", secret = null)
        val plainNone = plain(proxy, "http://registry.example.com/", secret = null)

        listOf(none, wrong, refused, plainNone).forEach { answer ->
            assertTrue(answer.startsWith("HTTP/1.1 407"), answer)
            assertTrue("Proxy-Authenticate: Basic realm=\"Loop\"" in answer, answer)
        }
        assertEquals(emptyList(), connected.toList(), "nothing went out")
        assertEquals(emptyList(), recorded.toList(), "a request of another attempt is never recorded on this one")
        assertTrue(tunnel(proxy, "registry.example.com:443").startsWith("HTTP/1.1 200"), "with the secret it passes")
    }

    @Test
    fun `a request with no secret is answered 407 without a warning, as many clients send one before they log in`() {
        val warned = mutableListOf<String>()
        val proxy = proxy(allow = listOf("registry.example.com"), warn = { synchronized(warned) { warned += it } })

        val first = tunnel(proxy, "registry.example.com:443", secret = null)
        val second = tunnel(proxy, "registry.example.com:443")

        assertTrue(first.startsWith("HTTP/1.1 407"), first)
        assertTrue(second.startsWith("HTTP/1.1 200"), second)
        assertEquals(emptyList(), warned.toList())
    }

    @Test
    fun `a request with a wrong secret is answered 407 and told once, whatever process sent it`() {
        val warned = mutableListOf<String>()
        val proxy = proxy(allow = listOf("registry.example.com"), warn = { synchronized(warned) { warned += it } })

        repeat(2) {
            val wrong = tunnel(proxy, "registry.example.com:443", secret = "another-attempts")
            assertTrue(wrong.startsWith("HTTP/1.1 407"), wrong)
        }

        assertEquals(listOf("the network proxy answered 407 to a request with a wrong secret"), warned.toList())
    }

    @Test
    fun `the proxy listens on the IPv6 loopback address at the same port as on the IPv4 one, with the same secret check`() {
        // Loop-550: the JVM gets ::1 as its proxy host, as its dual stack socket to 127.0.0.1 is denied on macOS 26.
        val proxy = proxy(allow = listOf("registry.example.com"))
        val ipv6 = NetworkProxy.IPV6_LOOPBACK

        val tunneled = tunnel(proxy, "registry.example.com:443", at = ipv6)
        val plainAnswer = plain(proxy, "http://registry.example.com/", at = ipv6)
        val none = tunnel(proxy, "registry.example.com:443", secret = null, at = ipv6)
        val wrong = plain(proxy, "http://registry.example.com/", secret = "another-attempts", at = ipv6)
        val refused = tunnel(proxy, "exfil.example.org:443", at = ipv6)

        assertTrue(tunneled.startsWith("HTTP/1.1 200"), tunneled)
        assertTrue("hello from upstream" in tunneled, tunneled)
        assertTrue(plainAnswer.startsWith("HTTP/1.1 200"), plainAnswer)
        listOf(none, wrong).forEach { assertTrue(it.startsWith("HTTP/1.1 407"), it) }
        assertTrue(refused.startsWith("HTTP/1.1 403"), refused)
        assertEquals(listOf("registry.example.com:443", "registry.example.com:80"), connected.toList())
        assertEquals(listOf("exfil.example.org:443"), recorded.map { it.second[NetworkRefused.HOST] })
        assertTrue(tunnel(proxy, "registry.example.com:443").startsWith("HTTP/1.1 200"), "127.0.0.1 still takes requests")
        assertTrue(proxy.ranThroughout())
    }

    @Test
    fun `a proxy that cannot listen on the IPv6 loopback address fails to start and listens nowhere`() {
        // Review of #556: the JVM is sent to ::1 whatever happens, so a proxy on 127.0.0.1 alone would leave [::1]:<port> to
        // a process of another attempt, which would take the JVM's secret. 2001:db8::1 is a documentation address no host owns.
        val proxy =
            NetworkProxy(
                allow = emptyList(),
                secret = SECRET,
                record = { _, _ -> },
                ipv6Loopback = InetAddress.getByName("2001:db8::1"),
            ).also { proxies += it }

        val failure = assertFailsWith<java.io.IOException> { proxy.start() }

        assertTrue("::1" in (failure.message ?: ""), failure.message)
        assertEquals(-1, proxy.port, "no listener is left on 127.0.0.1")
    }

    @Test
    fun `closing the proxy stops both listeners`() {
        val proxy = proxy(allow = listOf("registry.example.com"))
        val port = proxy.port

        proxy.close()

        for (address in listOf(loopback, NetworkProxy.IPV6_LOOPBACK)) {
            val connect = runCatching { clientSocket(address).use { it.connect(InetSocketAddress(address, port), TIMEOUT_MS) } }
            assertTrue(connect.isFailure, "something still listens on $address:$port")
        }
    }

    @Test
    fun `no listener outlives close, however busy the virtual threads are`() {
        // A thread waiting in accept() can keep the port open after close() until it wakes up, which a busy machine delays.
        val proxy = proxy(allow = listOf("registry.example.com"))
        val port = proxy.port
        assertTrue(tunnel(proxy, "registry.example.com:443").startsWith("HTTP/1.1 200"))
        val carriers = Runtime.getRuntime().availableProcessors()
        val busy = CountDownLatch(carriers)
        val done = AtomicBoolean()
        val spinners =
            List(carriers) {
                Thread.ofVirtual().start {
                    busy.countDown()
                    while (!done.get()) Thread.onSpinWait()
                }
            }

        val open =
            try {
                assertTrue(busy.await(TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS), "the virtual threads did not start")
                proxy.close()
                listOf(loopback, NetworkProxy.IPV6_LOOPBACK).filter { address ->
                    runCatching { clientSocket(address).use { it.connect(InetSocketAddress(address, port), TIMEOUT_MS) } }.isSuccess
                }
            } finally {
                done.set(true)
                spinners.forEach { it.join() }
            }

        assertEquals(emptyList(), open, "still listening on port $port")
    }

    @Test
    fun `closing on an interrupted thread still stops both listeners, and keeps the interrupt`() {
        val proxy = proxy(allow = listOf("registry.example.com"))
        val port = proxy.port

        Thread.currentThread().interrupt()
        proxy.close()

        assertTrue(Thread.interrupted(), "the interrupt is lost")
        for (address in listOf(loopback, NetworkProxy.IPV6_LOOPBACK)) {
            val connect = runCatching { clientSocket(address).use { it.connect(InetSocketAddress(address, port), TIMEOUT_MS) } }
            assertTrue(connect.isFailure, "something still listens on $address:$port")
        }
    }

    @Test
    fun `a connection accepted while the proxy closes is not served`() {
        lateinit var proxy: NetworkProxy
        proxy =
            NetworkProxy(
                allow = listOf(HostPattern.parse("registry.example.com")!!),
                secret = SECRET,
                record = { _, _ -> },
                upstream = fake,
                // Read first thing once a connection is accepted, before the proxy holds it.
                nanoTime = {
                    proxy.close()
                    now
                },
            ).also { proxies += it }
        proxy.start()

        val answer = runCatching { tunnel(proxy, "registry.example.com:443") }.getOrDefault("")

        assertEquals("", answer)
        assertEquals(emptyList(), connected.toList())
        assertTrue(proxy.ranThroughout())
    }

    @Test
    fun `a host of the allow list whose name resolves to a private or loopback address is refused, unless its entry says local`() {
        val resolvesLocal = Upstream.direct { listOf(loopback) }
        val public = proxy(allow = listOf("repo.example.com"), connect = resolvesLocal)
        val port = upstream.localPort
        val local = proxy(patterns = listOf(HostPattern("repo.example.com", port = port, local = true)), connect = resolvesLocal)

        val refused = tunnel(public, "repo.example.com:443")
        val passed = tunnel(local, "repo.example.com:$port")

        assertTrue(refused.startsWith("HTTP/1.1 403"), refused)
        assertTrue(passed.startsWith("HTTP/1.1 200"), passed)
        assertEquals(
            listOf(mapOf(NetworkRefused.HOST to "repo.example.com:443", NetworkRefused.REASON to NetworkRefused.LOCAL_ADDRESS)),
            recorded.map { it.second },
        )
    }

    @Test
    fun `a host written with no port covers ports 443 and 80 only`() {
        val proxy = proxy(allow = listOf("registry.example.com"))

        assertTrue(tunnel(proxy, "registry.example.com:443").startsWith("HTTP/1.1 200"))
        assertTrue(plain(proxy, "http://registry.example.com/").startsWith("HTTP/1.1 200"))
        val other = tunnel(proxy, "registry.example.com:8443")

        assertTrue(other.startsWith("HTTP/1.1 403"), other)
        assertEquals(listOf("registry.example.com:8443"), recorded.map { it.second[NetworkRefused.HOST] })
    }

    @Test
    fun `a plain http request goes out with its target as the Host header, never the one the client wrote`() {
        val proxy = proxy(allow = listOf("repo.example.com"))

        val answer = plain(proxy, "http://repo.example.com/a.pom", host = "fronted.example.org")
        val ported = plain(proxy(allow = listOf("repo.example.com:8080")), "http://repo.example.com:8080/a.pom", host = "x.example.org")

        assertTrue("Host: repo.example.com" in answer && "fronted" !in answer, answer)
        assertTrue("Host: repo.example.com:8080" in ported && "x.example.org" !in ported, ported)
    }

    @Test
    fun `connections past the proxy's cap or the run's shared cap are answered 503, and a slot frees when one ends`() {
        val proxy = proxy(allow = listOf("registry.example.com"), limits = ProxyLimits(connections = 2, slots = ConnectionSlots(10)))
        val shared = ConnectionSlots(3)
        val a = proxy(allow = listOf("registry.example.com"), limits = ProxyLimits(slots = shared))
        val b = proxy(allow = listOf("registry.example.com"), limits = ProxyLimits(slots = shared))

        val held = List(2) { openTunnel(proxy, "registry.example.com:443") }
        val past = tunnel(proxy, "registry.example.com:443")
        held.first().close()
        val freed = eventually { tunnel(proxy, "registry.example.com:443") }
        val heldShared = List(2) { openTunnel(a, "registry.example.com:443") } + openTunnel(b, "registry.example.com:443")
        val pastShared = tunnel(b, "registry.example.com:443")

        assertTrue(past.startsWith("HTTP/1.1 503"), past)
        assertTrue(freed.startsWith("HTTP/1.1 200"), freed)
        assertTrue(pastShared.startsWith("HTTP/1.1 503"), pastShared)
        (held + heldShared).forEach { it.close() }
        assertEquals(emptyList(), recorded.toList(), "a busy proxy records no refusal")
        // Review round 2 of #277: a request of the attempt turned away for lack of a slot is a gap in the record.
        assertEquals(false, proxy.recordedAll(), "the proxy turned a request of its attempt away")
        assertEquals(false, b.recordedAll(), "the proxy turned a request of its attempt away")
        assertEquals(true, a.recordedAll(), "the proxy turned nothing away")
    }

    @Test
    fun `a slow loris without the secret holds no slot and never starves the attempt's own client`() {
        // Review round 2 of #277: strangers that trickle a head forever, more of them than the proxy keeps unread.
        val proxy =
            proxy(
                allow = listOf("registry.example.com"),
                limits = ProxyLimits(connections = 2, slots = ConnectionSlots(2), unauthenticated = 4),
            )
        val strangers =
            List(12) {
                ipv4Socket().apply {
                    soTimeout = TIMEOUT_MS
                    connect(InetSocketAddress(loopback, proxy.port), TIMEOUT_MS)
                    getOutputStream().write("CONNECT registry.example.com:443 HTTP/1.1\r\n".toByteArray())
                    getOutputStream().flush()
                }
            }
        try {
            // The proxy keeps the first four and turns the other eight away. The clock moves only once it answered all
            // eight: a stranger it takes after the move would close an old one and hold its place, younger than the floor
            // on a clock that no longer moves (CI of #277, a loaded runner).
            strangers.drop(4).forEach { assertClosedByProxy(it) }
            assertEquals(false, proxy.recordedAll(), "strangers were turned away before their head")
            // Review round 3 of #277: a connection waits a second for its head before a newer one may close it.
            now += 1_000_000_000L
            val first = tunnel(proxy, "registry.example.com:443")
            val second = tunnel(proxy, "registry.example.com:443")

            assertTrue(first.startsWith("HTTP/1.1 200") && "hello from upstream" in first, first)
            assertTrue(second.startsWith("HTTP/1.1 200") && "hello from upstream" in second, second)
            assertEquals(-1, strangers.first().getInputStream().read(), "the oldest stranger was closed for the newer ones")
            // A connection closed before its head may have been the attempt's own: the record has a gap.
            assertEquals(false, proxy.recordedAll(), "connections were closed before their head")
            assertEquals(emptyList(), recorded.toList(), "a stranger records nothing")
        } finally {
            strangers.forEach { runCatching { it.close() } }
        }
    }

    @Test
    fun `a flood of new connections never closes one that waited less than a short floor for its head`() {
        // Review round 3 of #277: a client that waited a little before its head was closed by a flood of strangers.
        val proxy = proxy(allow = listOf("registry.example.com"), limits = ProxyLimits(unauthenticated = 4))
        val client = ipv4Socket()
        client.soTimeout = TIMEOUT_MS
        client.connect(InetSocketAddress(loopback, proxy.port), TIMEOUT_MS)
        val strangers =
            List(12) {
                ipv4Socket().apply {
                    soTimeout = TIMEOUT_MS
                    connect(InetSocketAddress(loopback, proxy.port), TIMEOUT_MS)
                }
            }
        try {
            val turnedAway = strangers.takeLast(4).map { runCatching { String(it.getInputStream().readAllBytes()) }.getOrDefault("") }
            client.getOutputStream().write(
                "CONNECT registry.example.com:443 HTTP/1.1\r\nHost: registry.example.com:443\r\n${auth(SECRET)}\r\n".toByteArray(),
            )
            client.getOutputStream().flush()
            val head = readHead(client.getInputStream())

            assertTrue(head.startsWith("HTTP/1.1 200"), head)
            turnedAway.forEach { assertTrue(it.isEmpty() || it.startsWith("HTTP/1.1 503"), it) }
            assertEquals(false, proxy.recordedAll(), "connections were turned away before their head")
            assertEquals(emptyList(), recorded.toList())
        } finally {
            client.close()
            strangers.forEach { runCatching { it.close() } }
        }
    }

    @Test
    fun `a flood that keeps every unread place taken closes the oldest past a short floor, so a new client still gets in`() {
        // Review round 4 of #277: 4,096 strangers held open made every new connection get 503 while the flood lasted.
        val proxy = proxy(allow = listOf("registry.example.com"), limits = ProxyLimits(unauthenticated = 4, headFloorMs = 30))
        val strangers =
            List(4) {
                ipv4Socket().apply {
                    soTimeout = TIMEOUT_MS
                    connect(InetSocketAddress(loopback, proxy.port), TIMEOUT_MS)
                }
            }
        try {
            eventually { proxy.unreadCount() == 4 }
            now += 31_000_000L
            val client = tunnel(proxy, "registry.example.com:443")

            assertTrue(client.startsWith("HTTP/1.1 200") && "hello from upstream" in client, client)
            assertEquals(-1, strangers.first().getInputStream().read(), "the oldest stranger was closed for the client")
            assertEquals(false, proxy.recordedAll(), "a connection was closed before its head")
            assertEquals(emptyList(), recorded.toList())
        } finally {
            strangers.forEach { runCatching { it.close() } }
        }
    }

    @Test
    fun `a head still incomplete at the deadline is closed, however it trickles`() {
        val proxy = proxy(allow = listOf("registry.example.com"), limits = ProxyLimits(headTimeoutMs = 300))

        ipv4Socket().use { socket ->
            socket.soTimeout = TIMEOUT_MS
            socket.connect(InetSocketAddress(loopback, proxy.port), TIMEOUT_MS)
            val started = System.nanoTime()
            val trickle =
                thread(isDaemon = true) {
                    runCatching {
                        "CONNECT registry.example.com:443 HTTP/1.1\r\nHost: x\r\n".forEach { char ->
                            socket.getOutputStream().write(char.code)
                            socket.getOutputStream().flush()
                            Thread.sleep(50)
                        }
                    }
                }
            val read = runCatching { socket.getInputStream().read() }.getOrDefault(-1)
            val waited = (System.nanoTime() - started) / 1_000_000
            trickle.interrupt()

            assertEquals(-1, read, "the proxy answered a head it never got whole")
            assertTrue(waited in 250..2_000, "closed after $waited ms, the deadline is 300 ms")
        }
    }

    @Test
    fun `a tunnel idle past the idle timeout is closed`() {
        val proxy = proxy(allow = listOf("registry.example.com"), limits = ProxyLimits(idleTimeoutMs = 200))

        openTunnel(proxy, "registry.example.com:443").use { socket ->
            val started = System.nanoTime()
            val read = socket.getInputStream().read()
            val waited = (System.nanoTime() - started) / 1_000_000

            assertEquals(-1, read, "the tunnel was closed")
            assertTrue(waited < TIMEOUT_MS, "closed after $waited ms")
        }
    }

    @Test
    fun `the approvals are read at most a few times a second per attempt, whatever the hosts, and the hosts asked stay bounded`() {
        val lookups = AtomicInteger()
        val proxy =
            proxy(
                approved = { _, _ ->
                    lookups.incrementAndGet()
                    false
                },
                limits = ProxyLimits(lookupsPerSecond = 3, asked = 8),
            )

        repeat(10) { tunnel(proxy, "rotate$it.example.org:443") }
        val first = lookups.get()
        now += 1_000_000_000L
        repeat(20) { tunnel(proxy, "again$it.example.org:443") }

        assertEquals(3, first, "the lookups of one second")
        assertEquals(6, lookups.get(), "three more in the next second")
        assertTrue(proxy.askedCount() <= 8, "asked holds ${proxy.askedCount()}")
        // Review round 2 of #277: a host the limit kept from a lookup is answered 503, never refused or recorded.
        assertEquals(6, recorded.size, "only the hosts looked up and not approved are recorded: $recorded")
    }

    @Test
    fun `a host approved while the lookups are limited is answered 503 to retry, never refused, then passes`() {
        val proxy =
            proxy(
                approved = { host, _ -> host == "approved.example.org" },
                limits = ProxyLimits(lookupsPerSecond = 2),
            )

        tunnel(proxy, "rotate0.example.org:443")
        tunnel(proxy, "rotate1.example.org:443")
        val limited = tunnel(proxy, "approved.example.org:443")
        now += 1_000_000_000L
        val passed = tunnel(proxy, "approved.example.org:443")

        assertTrue(limited.startsWith("HTTP/1.1 503") && "Retry-After: 1" in limited, limited)
        assertTrue(passed.startsWith("HTTP/1.1 200"), passed)
        assertEquals(
            listOf("rotate0.example.org:443", "rotate1.example.org:443"),
            recorded.map { it.second[NetworkRefused.HOST] },
        )
        assertEquals(true, proxy.recordedAll())
    }

    @Test
    fun `a lookup of the approvals that fails is answered 503 and records nothing`() {
        var failing = true
        val proxy =
            proxy(approved = { _, _ ->
                if (failing) error("the store is down")
                true
            })

        val failed = tunnel(proxy, "approved.example.org:443")
        failing = false
        val passed = tunnel(proxy, "approved.example.org:443")

        assertTrue(failed.startsWith("HTTP/1.1 503"), failed)
        assertTrue(passed.startsWith("HTTP/1.1 200"), passed)
        assertEquals(emptyList(), recorded.toList())
        // Review round 3 of #277: the proxy could not judge a request of its attempt, a gap in the record.
        assertEquals(false, proxy.recordedAll(), "a failed read stays told")
    }

    @Test
    fun `a read of the approvals ended by a cancellation or an error is answered 503 and makes the record incomplete`() {
        // Review round 4 of #277: such a read was not counted as failed.
        val cancelled = proxy(approved = { _, _ -> throw CancellationException("the run stops") })
        val errored = proxy(approved = { _, _ -> throw NotImplementedError("no store") })

        val first = tunnel(cancelled, "approved.example.org:443")
        val second = tunnel(errored, "approved.example.org:443")

        assertTrue(first.startsWith("HTTP/1.1 503"), first)
        assertTrue(second.startsWith("HTTP/1.1 503"), second)
        assertEquals(false, cancelled.recordedAll(), "a cancelled read is a gap in the record")
        assertEquals(false, errored.recordedAll(), "a read ended by an error is a gap in the record")
        assertEquals(emptyList(), recorded.toList())
    }

    @Test
    fun `a read of the approvals that hangs is answered 503 at its bound, its waiters too, and makes the record incomplete`() {
        // Review round 4 of #277: with a hung read, the requests for one unlisted host waited with no end, each holding a slot.
        val release = CountDownLatch(1)
        val proxy =
            proxy(
                approved = { _, _ ->
                    release.await()
                    true
                },
                limits = ProxyLimits(lookupTimeoutMs = 300),
            )
        val pool = Executors.newFixedThreadPool(4)
        try {
            val started = System.nanoTime()
            val answers =
                List(4) {
                    pool.submit<String> { tunnel(proxy, "hung.example.org:443") }
                }.map { it.get(TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS) }
            val waited = (System.nanoTime() - started) / 1_000_000

            answers.forEach { assertTrue(it.startsWith("HTTP/1.1 503") && "Retry-After: 1" in it, it) }
            assertTrue(waited < TIMEOUT_MS, "answered after $waited ms")
            assertEquals(false, proxy.recordedAll(), "a read past its bound is a gap in the record")
            assertEquals(emptyList(), recorded.toList())
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `a refusal whose record failed is not kept, so it is recorded on the next try, and the record is incomplete`() {
        var fail = true
        val proxy =
            proxy(record = { definition, data ->
                if (fail) error("the store is down")
                recorded += definition.name to data
            })

        tunnel(proxy, "exfil.example.org:443")
        assertTrue(proxy.ranThroughout())
        assertEquals(false, proxy.recordedAll())
        fail = false
        tunnel(proxy, "exfil.example.org:443")

        assertEquals(listOf("exfil.example.org:443"), recorded.map { it.second[NetworkRefused.HOST] })
        assertEquals(false, proxy.recordedAll(), "a failed record stays told")
    }

    @Test
    fun `a connection the accept loop cannot hand to a thread marks the proxy broken and stops it`() {
        val proxy = proxy(allow = listOf("registry.example.com"), spawn = { throw OutOfMemoryError("no thread") })

        val answer = runCatching { tunnel(proxy, "registry.example.com:443") }.getOrDefault("")

        assertTrue(!answer.startsWith("HTTP/1.1 200"), answer)
        assertTrue(eventually { !proxy.ranThroughout() }, "the proxy still says it ran throughout")
    }

    /** Runs [block] on [count] threads at once, its answers in order. */
    private fun <T> parallel(
        count: Int,
        block: () -> T,
    ): List<T> {
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(count)
        try {
            val futures =
                List(count) {
                    pool.submit<T> {
                        start.await()
                        block()
                    }
                }
            start.countDown()
            return futures.map { it.get(TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    /** [block] until it gives a value that is not false and holds no `503`, or its last value after two seconds. */
    private fun <T> eventually(block: () -> T): T {
        val end = System.nanoTime() + 2_000_000_000L
        while (true) {
            val value = block()
            val done = value != false && !(value is String && value.startsWith("HTTP/1.1 503"))
            if (done || System.nanoTime() > end) return value
            Thread.sleep(20)
        }
    }

    /**
     * Waits, at most the socket's read timeout, until the proxy closed [socket] before its head: its read ends by a `503`,
     * an end or a reset (the proxy closed it with the stranger's bytes unread), never by the timeout.
     */
    private fun assertClosedByProxy(socket: Socket) {
        val answer = runCatching { String(socket.getInputStream().readAllBytes()) }
        val timedOut = answer.exceptionOrNull() is SocketTimeoutException
        assertTrue(!timedOut, "the proxy still held a connection past the ones it keeps")
        answer.getOrNull()?.let { assertTrue(it.isEmpty() || it.startsWith("HTTP/1.1 503"), it) }
    }

    /** A tunnel to [target] through [proxy], opened and left open with nothing sent through it. */
    private fun openTunnel(
        proxy: NetworkProxy,
        target: String,
    ): Socket {
        val socket = ipv4Socket()
        socket.soTimeout = TIMEOUT_MS
        socket.connect(InetSocketAddress(loopback, proxy.port), TIMEOUT_MS)
        socket.getOutputStream().write("CONNECT $target HTTP/1.1\r\nHost: $target\r\n${auth(SECRET)}\r\n".toByteArray())
        socket.getOutputStream().flush()
        val head = readHead(socket.getInputStream())
        assertTrue(head.startsWith("HTTP/1.1 200"), head)
        return socket
    }

    /**
     * Asks [proxy] for a tunnel to [target], then sends a request through it: the proxy's answer, followed by the
     * upstream's when the tunnel opened.
     */
    private fun tunnel(
        proxy: NetworkProxy,
        target: String,
        secret: String? = SECRET,
        at: InetAddress = loopback,
    ): String =
        clientSocket(at).use { socket ->
            socket.soTimeout = TIMEOUT_MS
            socket.connect(InetSocketAddress(at, proxy.port), TIMEOUT_MS)
            val out = socket.getOutputStream()
            out.write("CONNECT $target HTTP/1.1\r\nHost: $target\r\n${auth(secret)}\r\n".toByteArray())
            out.flush()
            val head = readHead(socket.getInputStream())
            // A proxy that answers before it read the request, a busy one, may reset the connection after its answer.
            if (!head.startsWith("HTTP/1.1 200")) {
                return head +
                    runCatching { String(socket.getInputStream().readAllBytes()) }.getOrDefault("")
            }
            out.write("GET / HTTP/1.1\r\nHost: $target\r\n\r\n".toByteArray())
            out.flush()
            head + String(socket.getInputStream().readAllBytes())
        }

    /** An unconnected client socket for [at]: an IPv4 only one for an IPv4 address (Loop-319), a dual stack one for ::1. */
    private fun clientSocket(at: InetAddress): Socket = if (at is Inet6Address) Socket() else ipv4Socket()

    /** Sends a plain http request for [url] to [proxy], in the absolute form a client of `http_proxy` uses. */
    private fun plain(
        proxy: NetworkProxy,
        url: String,
        secret: String? = SECRET,
        host: String = url.removePrefix("http://").substringBefore('/'),
        at: InetAddress = loopback,
    ): String =
        clientSocket(at).use { socket ->
            socket.soTimeout = TIMEOUT_MS
            socket.connect(InetSocketAddress(at, proxy.port), TIMEOUT_MS)
            socket.getOutputStream().write(
                "GET $url HTTP/1.1\r\nHost: $host\r\nProxy-Connection: keep-alive\r\n${auth(secret)}\r\n".toByteArray(),
            )
            socket.getOutputStream().flush()
            String(socket.getInputStream().readAllBytes())
        }

    private companion object {
        const val TIMEOUT_MS = 10_000

        /** The secret of every proxy of the tests. */
        const val SECRET = "0123456789abcdef"

        /** The `Proxy-Authorization` line of [secret], with its line end; nothing for none. */
        fun auth(secret: String?): String =
            secret?.let { "Proxy-Authorization: Basic ${Base64.getEncoder().encodeToString("loop:$it".toByteArray())}\r\n" }.orEmpty()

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
