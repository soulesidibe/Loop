package loop.core.events

/**
 * m5-30: the attempt of the event asked a human, with `request_approval`, for the [ACTION] of [ACTION_KIND], a
 * [HOST] or a [COMMAND] of `approvals.commands`, for [REASON]. [REQUEST] is the id the operator answers with, `loop
 * approve <issue> --request <id>` or `loop deny`. Recorded once per request: a call that only polls records nothing.
 * Named apart from the delivery's [ApprovalRequested]. The store keeps it, so a restart keeps the request.
 */
object ApprovalRequestedMidRun : EventDefinition("approval_requested_mid_run") {
    const val REQUEST = "request"
    const val ACTION_KIND = "action_kind"
    const val ACTION = "action"
    const val REASON = "reason"
    const val HOST = "host"
    const val COMMAND = "command"

    override val trace = TraceShow.TIMELINE
    override val human = HumanShow.ISSUE
    override val sample = mapOf(REQUEST to "3f9a1c2e", ACTION_KIND to HOST, ACTION to "registry.npmjs.org", REASON to "npm install")

    /** `asked for approval of host registry.npmjs.org (request 3f9a1c2e)`. */
    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ): String = "asked for approval of ${data[ACTION_KIND] ?: "action"} ${data[ACTION].orEmpty()} (request ${data[REQUEST].orEmpty()})"
}

/**
 * m5-30: an operator answered the mid run approval [REQUEST] with [ANSWER], [APPROVED] or [DENIED], as [BY], with the
 * [REASON] of a `loop deny` when one was given. The first answer of a request stands; a later one is refused.
 */
object ApprovalRequestAnswered : EventDefinition("approval_request_answered") {
    const val REQUEST = ApprovalRequestedMidRun.REQUEST
    const val ANSWER = "answer"
    const val BY = "by"
    const val REASON = "reason"
    const val APPROVED = "approved"
    const val DENIED = "denied"

    override val trace = TraceShow.TIMELINE_AND_ISSUE_LEVEL
    override val human = HumanShow.ISSUE
    override val sample = mapOf(REQUEST to "3f9a1c2e", ANSWER to DENIED, BY to "soule", REASON to "not from an agent")

    /** `soule denied approval request 3f9a1c2e`. */
    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ): String = "${data[BY] ?: "a human"} ${data[ANSWER] ?: "answered"} approval request ${data[REQUEST].orEmpty()}"
}
