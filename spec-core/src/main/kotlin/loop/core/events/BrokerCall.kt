package loop.core.events

/**
 * One call to the broker of `loop run` (m5-16) by the attempt its token names: the [TOOL] it asked for, cut to a label,
 * its [REQUEST_ID], and its [OUTCOME], [ACCEPTED], [REFUSED] with a [REASON], or [REPLAYED] for a request id the attempt
 * sent before, which changed nothing. Every call is recorded, but a flood past the rate limit records its first
 * refusal of each window only. A call whose token names no live attempt is refused and not recorded, since it names
 * no attempt. Silent in the trace and the human log: a resource poll is a call too. `loop query` reads them.
 */
object BrokerCall : EventDefinition("broker_call") {
    const val TOOL = "tool"
    const val REQUEST_ID = "request_id"
    const val OUTCOME = "outcome"
    const val REASON = "reason"

    const val ACCEPTED = "accepted"
    const val REFUSED = "refused"
    const val REPLAYED = "replayed"

    override val sample = mapOf(TOOL to "move", REQUEST_ID to "5f0c2a9e", OUTCOME to REFUSED, REASON to "illegal_move")
}
