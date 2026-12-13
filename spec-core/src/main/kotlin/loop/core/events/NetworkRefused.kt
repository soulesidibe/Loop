package loop.core.events

import loop.api.RecordedEvent

/**
 * The network proxy of an attempt refused a connection (m5-33, story 156): the [HOST] asked for, with its port, as
 * `host:port`, redacted and cut at [HOST_MAX] characters, and the [REASON], one of [REASONS]: [NOT_ALLOWED], a host on
 * neither the runner's hosts, `sandbox.network.allow` nor an approval of the attempt, or [LOCAL_ADDRESS], an approved
 * host whose name resolves to a loopback, link local, private or other address that is not public. The audit (m5-27)
 * reads it as a tried violation, or as evidence only for a host off the list the attempt then asked for, or when the
 * workflow lists no `sandbox.network.ask` host (Loop-291). The proxy records the first refusal of each host and reason
 * of its attempt only, so a loop of retries records one event.
 */
object NetworkRefused : EventDefinition("network_refused") {
    const val HOST = "host"
    const val REASON = "reason"

    const val NOT_ALLOWED = "not_allowed"
    const val LOCAL_ADDRESS = "local_address"
    val REASONS: List<String> = listOf(NOT_ALLOWED, LOCAL_ADDRESS)

    /** The longest [HOST] kept: a DNS name of 253 characters, its port, and room for an IPv6 literal. */
    const val HOST_MAX = 300

    /** The longest host the human log line shows. */
    private const val HUMAN_MAX = 120

    override val trace = TraceShow.TIMELINE
    override val human = HumanShow.ISSUE
    override val sample = mapOf(HOST to "exfil.example.org:443", REASON to NOT_ALLOWED)

    /** The data of a refusal of [host], which the caller redacted, for [reason]. */
    fun data(
        host: String,
        reason: String,
    ): Map<String, String> {
        require(reason in REASONS) { "unknown refusal reason $reason, not one of $REASONS" }
        return mapOf(HOST to host.take(HOST_MAX), REASON to reason)
    }

    /** `host=<host:port> reason=<reason>`. */
    override fun traceDetails(
        event: RecordedEvent,
        context: TraceContext,
    ) = traceDetails(context) {
        add(HOST, event.data[HOST])
        add(REASON, event.data[REASON])
    }

    /** `the network proxy refused exfil.example.org:443, a host off the allow list`, the host cut. */
    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ): String {
        val host = data[HOST].orEmpty().lineSequence().first()
        val shown = if (host.length > HUMAN_MAX) host.take(HUMAN_MAX) + "..." else host
        val why =
            when (data[REASON]) {
                LOCAL_ADDRESS -> "an approved host whose name resolves to an address that is not public"
                else -> "a host off the allow list"
            }
        return "the network proxy refused $shown, $why"
    }
}
