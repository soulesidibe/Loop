package loop.core.broker

import kotlinx.coroutines.runBlocking
import loop.api.AttemptId
import loop.api.EventSink
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.Redactor
import loop.api.RunId
import loop.core.audit.NetworkAudit
import loop.core.events.ApprovalRequestAnswered
import loop.core.events.ApprovalRequestedMidRun
import loop.core.events.NetworkRefused
import loop.core.sandbox.HostPattern
import loop.core.sandbox.NetworkConfig
import loop.core.sandbox.NetworkProxy
import loop.core.sandbox.NetworkProxyEnv
import loop.core.sandbox.Upstream
import loop.core.sandbox.ipv4Socket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * m5-33: the broker of `loop run` starts a network proxy for each attempt in the sandbox at its grant and stops it at its
 * revoke; the proxy records its refusals as events of the attempt, opens the runner's hosts and the hosts a human
 * approved for that attempt, and tells the audit whether it ran throughout. Every name reaches a local fake upstream.
 */
class NetworkProxyBrokerTest {
    private val loopback = NetworkProxy.LOOPBACK
    private val upstream = ServerSocket(0, 50, loopback)
    private val recorded = CopyOnWriteArrayList<RecordedEvent>()
    private val history = CopyOnWriteArrayList<RecordedEvent>()
    private val revoked = CopyOnWriteArrayList<AttemptId>()
    private val turns = CopyOnWriteArrayList<String>()
    private val attempt = AttemptId("attempt-1")

    init {
        thread(isDaemon = true) {
            while (!upstream.isClosed) {
                val socket = runCatching { upstream.accept() }.getOrNull() ?: break
                socket.use { it.getOutputStream().write("hello".toByteArray()) }
            }
        }
    }

    private val delegate =
        object : AttemptBroker {
            override fun grant(grant: AttemptGrant): Map<String, String> = mapOf(BrokerEnv.TOKEN to "t")

            override fun revoke(attemptId: AttemptId) {
                revoked += attemptId
            }

            override fun turnStarting(attemptId: AttemptId) {
                turns += "starting ${attemptId.value}"
            }

            override suspend fun turnEnded(attemptId: AttemptId) {
                turns += "ended ${attemptId.value}"
            }
        }

    private val broker =
        NetworkProxyBroker(
            delegate = delegate,
            sink =
                object : EventSink {
                    override suspend fun record(event: RecordedEvent): Result<Unit> {
                        recorded += event
                        return Result.success(Unit)
                    }
                },
            clock = Clock.System,
            redactor = Redactor { it },
            history = { Result.success(history.toList()) },
            upstream = Upstream { _, _, _ -> ipv4Socket(loopback, upstream.localPort) },
            newSecret = { SECRET },
        )

    @AfterTest
    fun tearDown() {
        broker.revoke(attempt)
        upstream.close()
    }

    private fun grant(network: NetworkConfig?) =
        AttemptGrant(ProjectId("p"), RunId("r"), attempt, "default:t-1", "t-1", Path.of("/tmp/a"), listOf("review"), network = network)

    @Test
    fun `an attempt in the sandbox gets its own proxy in its env, refusals are its events, and the audit hears it ran throughout`() {
        val env = broker.grant(grant(NetworkConfig(allow = listOf(HostPattern("repo.example.com")))))
        val address = checkNotNull(broker.address(attempt))

        assertEquals("t", env[BrokerEnv.TOKEN])
        assertEquals("http://loop:$SECRET@$address", env["HTTPS_PROXY"])
        assertEquals("http://loop:$SECRET@$address", env[NetworkProxyEnv.PROXY])
        assertEquals(env - BrokerEnv.TOKEN, broker.env(attempt), "a check of the attempt gets the same proxy env")
        assertTrue(connect(address, "repo.example.com:443").startsWith("HTTP/1.1 200"))
        assertTrue(connect(address, "api.example.com:443").startsWith("HTTP/1.1 403"))
        broker.allowHosts(attempt, listOf("api.example.com"))
        assertTrue(connect(address, "api.example.com:443").startsWith("HTTP/1.1 200"), "the runner's hosts open")

        broker.revoke(attempt)

        val refusal = recorded.single()
        assertEquals(NetworkRefused.name, refusal.kind)
        assertEquals(attempt, refusal.attemptId)
        assertEquals("t-1", refusal.issueIdentifier)
        assertEquals("api.example.com:443", refusal.data[NetworkRefused.HOST])
        assertNull(broker.address(attempt))
        assertNull(broker.env(attempt), "a check after the revoke gets no proxy")
        assertEquals(NetworkAudit.AUDITED, broker.networkAudit(attempt), "the proxy ran from the grant to the revoke")
        assertEquals(listOf(attempt), revoked)
    }

    @Test
    fun `a host a human approved for the attempt opens, and an attempt outside the sandbox gets no proxy`() {
        broker.grant(grant(NetworkConfig()))
        val address = checkNotNull(broker.address(attempt))
        approval("registry.npmjs.org", attempt)
        approval("other.example.com", AttemptId("attempt-2"))

        assertTrue(connect(address, "registry.npmjs.org:443").startsWith("HTTP/1.1 200"))
        assertTrue(connect(address, "other.example.com:443").startsWith("HTTP/1.1 403"), "another attempt's approval")

        broker.revoke(attempt)
        val env = broker.grant(grant(network = null))
        assertFalse(NetworkProxyEnv.PROXY in env)
        assertEquals(NetworkAudit.NOT_AUDITED, broker.networkAudit(attempt))
    }

    @Test
    fun `a turn's start and end reach the broker it wraps, which stops the approved commands of an ended turn (m5-31)`() {
        broker.grant(grant(NetworkConfig()))

        broker.turnStarting(attempt)
        runBlocking { broker.turnEnded(attempt) }

        assertEquals(listOf("starting attempt-1", "ended attempt-1"), turns.toList())
    }

    @Test
    fun `each attempt's proxy has a secret of its own, and a refusal the sink could not keep makes the network incomplete`() {
        val failing =
            NetworkProxyBroker(
                delegate = delegate,
                sink =
                    object : EventSink {
                        override suspend fun record(event: RecordedEvent): Result<Unit> =
                            Result.failure(IllegalStateException("store down"))
                    },
                clock = Clock.System,
                redactor = Redactor { it },
                history = { Result.success(emptyList()) },
            )
        val other = AttemptId("attempt-2")
        try {
            val one = failing.grant(grant(NetworkConfig()))
            val two = failing.grant(grant(NetworkConfig()).copy(attemptId = other))
            val secret = checkNotNull(NetworkProxyEnv.secret(one))

            assertTrue(secret.length >= 32, secret)
            assertTrue(secret != NetworkProxyEnv.secret(two), "two attempts share a secret")
            assertTrue(connect(checkNotNull(failing.address(attempt)), "exfil.example.org:443", secret).startsWith("HTTP/1.1 403"))
            assertEquals(NetworkAudit.INCOMPLETE, failing.networkAudit(attempt))
            failing.revoke(attempt)
            assertEquals(NetworkAudit.INCOMPLETE, failing.networkAudit(attempt), "still incomplete once stopped")
        } finally {
            failing.revoke(attempt)
            failing.revoke(other)
        }
    }

    private fun approval(
        host: String,
        of: AttemptId,
    ) {
        val id = "req-$host"
        val at = Instant.parse("2026-12-05T10:00:00Z")
        history +=
            ApprovalRequestedMidRun.event(
                ts = at,
                projectId = ProjectId("p"),
                data =
                    mapOf(
                        ApprovalRequestedMidRun.REQUEST to id,
                        ApprovalRequestedMidRun.ACTION_KIND to ApprovalRequestedMidRun.HOST,
                        ApprovalRequestedMidRun.ACTION to host,
                        ApprovalRequestedMidRun.REASON to "needed",
                    ),
                issueId = "default:t-1",
                issueIdentifier = "t-1",
                attemptId = of,
            )
        history +=
            ApprovalRequestAnswered.event(
                ts = at,
                projectId = ProjectId("p"),
                data =
                    mapOf(
                        ApprovalRequestedMidRun.REQUEST to id,
                        ApprovalRequestAnswered.ANSWER to ApprovalRequestAnswered.APPROVED,
                        ApprovalRequestAnswered.BY to "soule",
                    ),
            )
    }

    /** Asks the proxy at [address] for a tunnel to [target]: its answer's status line. */
    private fun connect(
        address: String,
        target: String,
        secret: String = SECRET,
    ): String =
        ipv4Socket().use { socket ->
            socket.soTimeout = 10_000
            socket.connect(InetSocketAddress(loopback, address.substringAfterLast(':').toInt()), 10_000)
            val auth = Base64.getEncoder().encodeToString("loop:$secret".toByteArray())
            socket.getOutputStream().write(
                "CONNECT $target HTTP/1.1\r\nHost: $target\r\nProxy-Authorization: Basic $auth\r\n\r\n".toByteArray(),
            )
            socket.getInputStream().bufferedReader().readLine()
        }

    private companion object {
        const val SECRET = "secret-of-the-test"
    }
}
