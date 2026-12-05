package loop.core.broker

import loop.api.AttemptId
import loop.api.EventSink
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.Redactor
import loop.core.approvals.ApprovalKind
import loop.core.approvals.ApprovalLog
import loop.core.events.EventDefinition
import loop.core.sandbox.HostPattern
import loop.core.sandbox.NetworkConfig
import loop.core.sandbox.NetworkProxy
import loop.core.sandbox.NetworkProxyEnv
import loop.core.sandbox.Upstream
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock

/**
 * The broker of `loop run` with the network proxy of each attempt (m5-33, story 156). A grant whose attempt runs in the
 * sandbox ([AttemptGrant.network] not null) starts the attempt's own [NetworkProxy] before the agent's first turn, and
 * adds its address to the env [delegate] gives ([NetworkProxyEnv.of]); the revoke stops it. Without a sandbox no proxy
 * starts: nothing would make the processes use it.
 *
 * Every refusal of the proxy is a `network_refused` event of the attempt, through [sink], its host redacted by
 * [redactor]. A host off the allow list passes once a human approved a `request_approval` of the attempt for it ([history],
 * the store's approval events): an approval opens it at once, for the rest of the attempt. Only under the sandbox, where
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
) : AttemptBroker {
    private val proxies = ConcurrentHashMap<AttemptId, NetworkProxy>()

    /** Whether the proxy of each attempt whose proxy stopped ran from its grant to its revoke ([NetworkProxy.ranThroughout]). */
    private val ran = ConcurrentHashMap<AttemptId, Boolean>()

    override fun grant(grant: AttemptGrant): Map<String, String> {
        val env = delegate.grant(grant)
        // A second grant of the attempt replaces its proxy: what the audit hears is the new one's.
        stop(grant.attemptId)
        ran.remove(grant.attemptId)
        val network = grant.network ?: return env
        val proxy =
            NetworkProxy(
                allow = network.allow,
                record = { definition, data -> record(grant, definition, data) },
                approved = { host, port -> approved(grant, network, host, port) },
                upstream = upstream,
                redact = redactor::redact,
                warn = { warn("${grant.issueIdentifier}: $it") },
            )
        try {
            proxy.start()
        } catch (e: Exception) {
            proxy.close()
            runCatching { delegate.revoke(grant.attemptId) }
            throw IllegalStateException("cannot start the network proxy of the attempt: ${e.message ?: e}", e)
        }
        proxies[grant.attemptId] = proxy
        return env + NetworkProxyEnv.of(proxy.address)
    }

    override fun revoke(attemptId: AttemptId) {
        try {
            stop(attemptId)
        } finally {
            delegate.revoke(attemptId)
        }
    }

    /** Where the network proxy of [attemptId] listens, `127.0.0.1:<port>`; null when the attempt has none running. */
    fun address(attemptId: AttemptId): String? = proxies[attemptId]?.address

    /**
     * Adds [hosts], what a runner's process declares ([loop.api.SandboxNeeds.hosts]), to the allow list of the proxy of
     * [attemptId], for the rest of the attempt. A host that is not a [HostPattern] is told to [warn] and left out.
     */
    fun allowHosts(
        attemptId: AttemptId,
        hosts: List<String>,
    ) {
        val proxy = proxies[attemptId] ?: return
        val patterns =
            hosts.mapNotNull { host ->
                HostPattern.parse(host).also { if (it == null) warn("a runner declares $host, which is not a host the proxy can allow") }
            }
        proxy.allowHosts(patterns)
    }

    /**
     * Whether the network of [attemptId] is audited (m5-27): its proxy started at the grant, before the agent's first
     * turn, and never stopped but by the revoke. False for an attempt with no proxy.
     */
    fun networkAudited(attemptId: AttemptId): Boolean = proxies[attemptId]?.ranThroughout() ?: ran[attemptId] ?: false

    private fun stop(attemptId: AttemptId) {
        proxies.remove(attemptId)?.let { proxy ->
            ran[attemptId] = proxy.ranThroughout()
            proxy.close()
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

    /** Whether a human approved a host request of [grant]'s attempt that covers [host] at [port], one [network] lets it ask. */
    private suspend fun approved(
        grant: AttemptGrant,
        network: NetworkConfig,
        host: String,
        port: Int,
    ): Boolean {
        if (!network.askable(host, port)) return false
        val events = history(grant.projectId).getOrThrow()
        return ApprovalLog.requests(events).any { request ->
            request.attemptId == grant.attemptId &&
                request.kind == ApprovalKind.Host &&
                request.answer?.approved == true &&
                HostPattern.parse(request.action)?.matches(host, port) == true
        }
    }
}
