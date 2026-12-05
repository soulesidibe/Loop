package loop.core.events

/**
 * m5-30: the attempt of the event asked a human, with `request_approval`, for the [ACTION] of [ACTION_KIND], a
 * [HOST] or a [COMMAND] of `approvals.commands`, for [REASON]. [REQUEST] is the id the operator answers with, `loop
 * approve <issue> --request <id>` or `loop deny`. Recorded once per request: a call that only polls records nothing.
 * Named apart from the delivery's [ApprovalRequested]. The store keeps it, so a restart keeps the request. Since m5-31
 * [DEADLINE] is when a request nobody answered is denied, the request's time plus `approvals.timeout_minutes`.
 */
object ApprovalRequestedMidRun : EventDefinition("approval_requested_mid_run") {
    const val REQUEST = "request"
    const val ACTION_KIND = "action_kind"
    const val ACTION = "action"
    const val REASON = "reason"
    const val DEADLINE = "deadline"
    const val HOST = "host"
    const val COMMAND = "command"

    override val trace = TraceShow.TIMELINE
    override val human = HumanShow.ISSUE
    override val sample =
        mapOf(
            REQUEST to "3f9a1c2e",
            ACTION_KIND to HOST,
            ACTION to "registry.npmjs.org",
            REASON to "npm install",
            DEADLINE to "2026-12-02T10:30:00Z",
        )

    /** `asked for approval of host registry.npmjs.org (request 3f9a1c2e)`. */
    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ): String = "asked for approval of ${data[ACTION_KIND] ?: "action"} ${data[ACTION].orEmpty()} (request ${data[REQUEST].orEmpty()})"
}

/**
 * m5-30: an operator answered the mid run approval [REQUEST] with [ANSWER], [APPROVED] or [DENIED], as [BY], with the
 * [REASON] of a `loop deny` when one was given. The first answer of a request stands; a later one is refused. Since
 * m5-31 an answer given once the request's deadline passed has [DISMISSED] `true`: it only clears the notice, and the
 * request stays denied for want of an answer.
 */
object ApprovalRequestAnswered : EventDefinition("approval_request_answered") {
    const val REQUEST = ApprovalRequestedMidRun.REQUEST
    const val ANSWER = "answer"
    const val BY = "by"
    const val REASON = "reason"
    const val APPROVED = "approved"
    const val DENIED = "denied"
    const val DISMISSED = "dismissed"

    override val trace = TraceShow.TIMELINE_AND_ISSUE_LEVEL
    override val human = HumanShow.ISSUE
    override val sample = mapOf(REQUEST to "3f9a1c2e", ANSWER to DENIED, BY to "soule", REASON to "not from an agent")

    /** `soule denied approval request 3f9a1c2e`, or `soule dismissed approval request 3f9a1c2e, denied with no answer in time`. */
    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ): String =
        if (data[DISMISSED] == "true") {
            "${data[BY] ?: "a human"} dismissed approval request ${data[REQUEST].orEmpty()}, denied with no answer in time"
        } else {
            "${data[BY] ?: "a human"} ${data[ANSWER] ?: "answered"} approval request ${data[REQUEST].orEmpty()}"
        }
}

/**
 * m5-31: Loop ran the [COMMAND] a human approved for the mid run request [REQUEST], host side in the attempt's workspace
 * in the check profile: its [EXIT_CODE] when it ended by itself, [TIMED_OUT] `true` when Loop stopped it at its timeout,
 * how long it ran ([DURATION_MS]), and the [ERROR] that kept it from starting. Its output goes to the agent only, never
 * to the store. Recorded once per request, so a restart never runs it again.
 */
object ApprovedCommandRan : EventDefinition("approved_command_ran") {
    const val REQUEST = ApprovalRequestedMidRun.REQUEST
    const val COMMAND = ApprovalRequestedMidRun.COMMAND
    const val EXIT_CODE = "exit_code"
    const val TIMED_OUT = "timed_out"
    const val DURATION_MS = "duration_ms"
    const val ERROR = "error"

    override val trace = TraceShow.TIMELINE
    override val human = HumanShow.ISSUE
    override val sample =
        mapOf(REQUEST to "3f9a1c2e", COMMAND to "make deploy-staging", EXIT_CODE to "0", TIMED_OUT to "false", DURATION_MS to "1200")

    /** `ran the approved command make deploy-staging (request 3f9a1c2e), exit 0`. */
    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ): String {
        val end =
            when {
                data[ERROR] != null -> "it could not start"
                data[TIMED_OUT] == "true" -> "stopped at its timeout"
                else -> "exit ${data[EXIT_CODE].orEmpty()}"
            }
        return "ran the approved command ${data[COMMAND].orEmpty()} (request ${data[REQUEST].orEmpty()}), $end"
    }
}
