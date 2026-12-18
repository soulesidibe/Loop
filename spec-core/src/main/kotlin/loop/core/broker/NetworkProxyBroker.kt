package loop.core.broker

import loop.api.AttemptId
import loop.api.EventSink
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.Redactor
import loop.core.approvals.HostApprovals
import loop.core.audit.NetworkAudit
import loop.core.events.EventDefinition
import loop.core.sandbox.HostPattern
import loop.core.sandbox.NetworkConfig
import loop.core.sandbox.NetworkProxy
import loop.core.sandbox.NetworkProxyEnv
import loop.core.sandbox.ProxyLimits
import loop.core.sandbox.Upstream
import java.security.SecureRandom
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock

/**
 * The broker of `loop run` with the network proxy of each attempt (m5-33, story 156). A grant whose attempt runs in the
 * sandbox ([AttemptGrant.network] not null) starts the attempt's own [NetworkProxy] before the agent's first turn, with
 * a new secret, and adds its URL to the env [delegate] gives ([NetworkProxyEnv.of]); the revoke stops it. Without a
 * sandbox no proxy starts: nothing would make the processes use it. Every proxy of the broker shares the run's
 * connection slots ([ProxyLimits]).
 *
 * Every refusal of the proxy is a `network_refused` event of the attempt, through [sink], its host redacted by
 * [redactor]. A host off the allow list passes once a `request_approval` of the issue for it was approved ([history], the
 * store's events of [HostApprovals.KINDS]): an approval opens it at once, for the rest of the attempt and, since Loop-499,
 * for every later attempt of the issue from its start, until the issue is delivered or closed. Only under the sandbox, where
 * every profile denies `LOOP_HOME` and so the store, the attempt cannot have written that approval itself (the
 * constraint of 2026-12-02). With hosts under `sandbox.network.ask`, only an approval of one of them opens a host.
 */
class NetworkProxyBroker(
    private val delegate: AttemptBroker,
    private val sink: EventSink,
    private val clock: Clock,
    private val redactor: Redactor,
    private val history: suspend (ProjectId) -> Result<List<RecordedEvent>>,
    /** Told what went wrong in a proxy, as one sentence without its final period. */
    private val warn: (String) -> Unit = {},
    private val upstream: Upstream = Upstream.direct(),
    private val limits: ProxyLimits = ProxyLimits(),
    private val newSecret: () -> String = ::secret,
) : AttemptBroker {
    private val proxies = ConcurrentHashMap<AttemptId, Running>()

    /** What the audit can say of the network of each attempt whose proxy stopped ([networkAudit]). */
    private val ran = ConcurrentHashMap<AttemptId, NetworkAudit>()

    /** A proxy of an attempt and the secret its processes give it. */
    private class Running(
        val proxy: NetworkProxy,
        val secret: String,
    )

    override fun grant(grant: AttemptGrant): Map<String, String> {
        val env = delegate.grant(grant)
        // A second grant of the attempt replaces its proxy: what the audit hears is the new one's.
        stop(grant.attemptId)
        ran.remove(grant.attemptId)
        val network = grant.network ?: return env
        val secret = newSecret()
        val proxy =
            NetworkProxy(
                allow = network.allow,
                secret = secret,
                record = { definition, data -> record(grant, definition, data) },
                approved = { host, port -> approved(grant, network, host, port) },
                upstream = upstream,
                redact = redactor::redact,
                warn = { warn("${grant.issueIdentifier}: $it") },
                limits = limits,
            )
        try {
            proxy.start()
        } catch (e: Exception) {
            proxy.close()
            runCatching { delegate.revoke(grant.attemptId) }
            throw IllegalStateException("cannot start the network proxy of the attempt: ${e.message ?: e}", e)
        }
        proxies[grant.attemptId] = Running(proxy, secret)
        return env + NetworkProxyEnv.of(proxy.address, secret)
    }

    override fun revoke(attemptId: AttemptId) {
        try {
            stop(attemptId)
        } finally {
            delegate.revoke(attemptId)
        }
    }

    /** m5-31: the turns' starts and ends are [delegate]'s, which stops the approved commands of an ended turn. */
    override fun turnStarting(attemptId: AttemptId) {
        delegate.turnStarting(attemptId)
    }

    override suspend fun turnEnded(attemptId: AttemptId) {
        delegate.turnEnded(attemptId)
    }

    /** Where the network proxy of [attemptId] listens, `127.0.0.1:<port>`; null when the attempt has none running. */
    fun address(attemptId: AttemptId): String? = proxies[attemptId]?.proxy?.address

    /**
     * The env that sends a process of [attemptId] through its running network proxy ([NetworkProxyEnv.of]), a check's;
     * null when the attempt has none running, whose processes then reach only loopback.
     */
    fun env(attemptId: AttemptId): Map<String, String>? = proxies[attemptId]?.let { NetworkProxyEnv.of(it.proxy.address, it.secret) }

    /**
     * Adds [hosts], what a runner's process declares ([loop.api.SandboxNeeds.hosts]), to the allow list of the proxy of
     * [attemptId], for the rest of the attempt. A host that is not a [HostPattern] is told to [warn] and left out.
     */
    fun allowHosts(
        attemptId: AttemptId,
        hosts: List<String>,
    ) {
        val proxy = proxies[attemptId]?.proxy ?: return
        val patterns =
            hosts.mapNotNull { host ->
                HostPattern.parse(host).also { if (it == null) warn("a runner declares $host, which is not a host the proxy can allow") }
            }
        proxy.allowHosts(patterns)
    }

    /**
     * What the audit (m5-27) can say of the network of [attemptId]: audited when its proxy started at the grant, before
     * the agent's first turn, never stopped but by the revoke and recorded every refusal; incomplete when it ran so but a
     * refusal could not be recorded; not audited otherwise, an attempt with no proxy included.
     */
    fun networkAudit(attemptId: AttemptId): NetworkAudit =
        proxies[attemptId]?.proxy?.let(::auditOf) ?: ran[attemptId] ?: NetworkAudit.NOT_AUDITED

    private fun auditOf(proxy: NetworkProxy): NetworkAudit =
        when {
            !proxy.ranThroughout() -> NetworkAudit.NOT_AUDITED
            !proxy.recordedAll() -> NetworkAudit.INCOMPLETE
            else -> NetworkAudit.AUDITED
        }

    private fun stop(attemptId: AttemptId) {
        proxies.remove(attemptId)?.let { running ->
            ran[attemptId] = auditOf(running.proxy)
            running.proxy.close()
        }
    }

    private suspend fun record(
        grant: AttemptGrant,
        definition: EventDefinition,
        data: Map<String, String>,
    ) {
        val event =
            definition.event(
                ts = clock.now(),
                projectId = grant.projectId,
                data = data,
                runId = grant.runId,
                issueId = grant.issueId,
                issueIdentifier = grant.issueIdentifier,
                attemptId = grant.attemptId,
            )
        sink.record(event).getOrThrow()
    }

    /**
     * Whether a host request of [grant]'s issue covers [host] at [port], approved in this attempt or an earlier one since
     * the issue was last delivered or closed ([HostApprovals], Loop-499), and one [network] lets it ask.
     */
    private suspend fun approved(
        grant: AttemptGrant,
        network: NetworkConfig,
        host: String,
        port: Int,
    ): Boolean {
        if (!network.askable(host, port)) return false
        val events = history(grant.projectId).getOrThrow()
        return HostApprovals.covering(HostApprovals.of(events, grant.issueId, grant.attemptId), host, port) != null
    }
}

/** A new secret of a proxy: 32 random bytes in hex, as a broker token. */
private fun secret(): String = HexFormat.of().formatHex(ByteArray(SECRET_BYTES).also(SecureRandom()::nextBytes))

private const val SECRET_BYTES = 32
