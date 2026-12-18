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
import loop.core.events.AttemptFinished
import loop.core.events.Delivery
import loop.core.events.EventDefinition
import loop.core.events.IssueMoved
import loop.core.events.MergeCheckFinished
import loop.core.events.MergeRequeued
import loop.core.events.NetworkRefused
import loop.core.events.QuestionAnswered
import loop.core.events.QuestionAsked
import loop.core.events.SentBack
import loop.core.events.Tracker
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
        approval("other.example.com", AttemptId("attempt-9"), issue = "default:t-2")

        assertTrue(connect(address, "registry.npmjs.org:443").startsWith("HTTP/1.1 200"))
        assertTrue(connect(address, "other.example.com:443").startsWith("HTTP/1.1 403"), "another issue's approval")

        broker.revoke(attempt)
        val env = broker.grant(grant(network = null))
        assertFalse(NetworkProxyEnv.PROXY in env)
        assertEquals(NetworkAudit.NOT_AUDITED, broker.networkAudit(attempt))
    }

    @Test
    fun `Loop-499 a host approved in attempt 1 opens to attempt 2 after an ask and its answer, with no refusal for the audit`() {
        broker.grant(grant(NetworkConfig()))
        approval("example.com", attempt)
        assertTrue(connect(checkNotNull(broker.address(attempt)), "example.com:443").startsWith("HTTP/1.1 200"))
        broker.revoke(attempt)
        issueEvent(AttemptFinished, mapOf(AttemptFinished.OUTCOME to "succeeded", AttemptFinished.EXIT_REASON to "waiting_ask"))
        issueEvent(QuestionAsked, mapOf(QuestionAsked.QUESTION_KIND to "product"))
        issueEvent(QuestionAnswered, mapOf(Tracker.BY to "soule"))

        val second = AttemptId("attempt-2")
        try {
            broker.grant(grant(NetworkConfig()).copy(attemptId = second))
            assertTrue(connect(checkNotNull(broker.address(second)), "example.com:443").startsWith("HTTP/1.1 200"))
            assertTrue(connect(checkNotNull(broker.address(second)), "example.com:80").startsWith("HTTP/1.1 200"))
            broker.revoke(second)
        } finally {
            broker.revoke(second)
        }

        // The audit's network violations are the attempt's network_refused events: there is none.
        assertEquals(emptyList(), recorded.filter { it.kind == NetworkRefused.name })
        assertEquals(NetworkAudit.AUDITED, broker.networkAudit(second))
    }

    @Test
    fun `Loop-499 the approval holds after a send back and a merge check rework, and not for another issue`() {
        approval("example.com", attempt)
        // Loop-504: the attempt that submitted the result ends waiting for approval, as the orchestrator records it.
        issueEvent(AttemptFinished, mapOf(AttemptFinished.OUTCOME to "succeeded", AttemptFinished.EXIT_REASON to "waiting_approval"))
        issueEvent(SentBack, mapOf(Delivery.BY to "soule", Delivery.REASON to "wrong title"))
        assertTrue(reaches("attempt-2", "example.com:443"), "after a send back")

        issueEvent(MergeCheckFinished, mapOf(Delivery.OUTCOME to "conflict", Delivery.ROUND to "1"))
        issueEvent(MergeRequeued, mapOf(Delivery.ROUND to "1"))
        assertTrue(reaches("attempt-3", "example.com:443"), "after a merge check rework")

        assertFalse(reaches("attempt-4", "example.com:443", issue = "default:t-2"), "another issue of the project")
        assertEquals(listOf("example.com:443"), recorded.filter { it.kind == NetworkRefused.name }.map { it.data[NetworkRefused.HOST] })
    }

    @Test
    fun `Loop-499 once the issue is delivered or closed, a new attempt of it does not reach the host`() {
        approval("example.com", attempt)
        issueEvent(IssueMoved, mapOf(Tracker.TO to "review", Tracker.BY to Tracker.BY_HOST, Tracker.VERIFIED to "true"))
        assertFalse(reaches("attempt-2", "example.com:443"), "after its delivery")

        approval("example.com", AttemptId("attempt-3"))
        assertTrue(reaches("attempt-3", "example.com:443"), "approved again after its delivery")
        issueEvent(AttemptFinished, mapOf(AttemptFinished.OUTCOME to "canceled", AttemptFinished.REASON to "terminal"))
        assertFalse(reaches("attempt-4", "example.com:443"), "after its closing")
    }

    /** Whether a new attempt [id] of [issue] reaches [target] through its own proxy. */
    private fun reaches(
        id: String,
        target: String,
        issue: String = "default:t-1",
    ): Boolean {
        val other = AttemptId(id)
        try {
            broker.grant(grant(NetworkConfig()).copy(attemptId = other, issueId = issue, issueIdentifier = issue.substringAfter(':')))
            return connect(checkNotNull(broker.address(other)), target).startsWith("HTTP/1.1 200")
        } finally {
            broker.revoke(other)
        }
    }

    /** Records an event of the issue `t-1`, outside any attempt, in the history the broker reads. */
    private fun issueEvent(
        definition: EventDefinition,
        data: Map<String, String>,
    ) {
        history +=
            definition.event(ts = Instant.parse("2026-12-05T10:05:00Z"), projectId = ProjectId("p"), data = data, issueId = "default:t-1")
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
        issue: String = "default:t-1",
    ) {
        val id = "req-$host-${of.value}"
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
                        ApprovalRequestedMidRun.SCOPE to ApprovalRequestedMidRun.SCOPE_ISSUE,
                    ),
                issueId = issue,
                issueIdentifier = issue.substringAfter(':'),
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
