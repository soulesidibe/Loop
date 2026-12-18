package loop.core.events

/**
 * m5-30: the attempt of the event asked a human, with `request_approval`, for the [ACTION] of [ACTION_KIND], a
 * [HOST] or a [COMMAND] of `approvals.commands`, for [REASON]. [REQUEST] is the id the operator answers with, `loop
 * approve <issue> --request <id>` or `loop deny`. Recorded once per request: a call that only polls records nothing.
 * Named apart from the delivery's [ApprovalRequested]. The store keeps it, so a restart keeps the request. Since m5-31
 * [DEADLINE] is when a request nobody answered is denied, the request's time plus `approvals.timeout_minutes`. Since
 * m5-43 [GUARD] is the guard model that judges it before the operator, absent when none does. Since Loop-499 [REUSES]
 * names the earlier request of the issue that already approved the host, and Loop answers it at once, telling no one.
 */
object ApprovalRequestedMidRun : EventDefinition("approval_requested_mid_run") {
    const val REQUEST = "request"
    const val GUARD = "guard"
    const val ACTION_KIND = "action_kind"
    const val ACTION = "action"
    const val REASON = "reason"
    const val DEADLINE = "deadline"

    /** Loop-499: the earlier request of the issue whose approval this one reuses, approved at once with no human asked. */
    const val REUSES = "reuses"

    /**
     * Loop-499: [SCOPE_ISSUE] on a host request recorded since Loop-499, whose approval holds for the issue until it is
     * delivered or closed. A host request without it, recorded before, opened the host to its own attempt only.
     */
    const val SCOPE = "scope"
    const val SCOPE_ISSUE = "issue"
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

    /**
     * `asked for approval of host registry.npmjs.org (request 3f9a1c2e)`, with `, already approved for the issue as request
     * <id>` when it reuses one (Loop-499).
     */
    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ): String {
        val reuses = data[REUSES]?.let { ", already approved for the issue as request $it" }.orEmpty()
        val what = "${data[ACTION_KIND] ?: "action"} ${data[ACTION].orEmpty()}"
        return "asked for approval of $what (request ${data[REQUEST].orEmpty()})$reuses"
    }
}

/**
 * m5-30: an operator answered the mid run approval [REQUEST] with [ANSWER], [APPROVED] or [DENIED], as [BY], with the
 * [REASON] of a `loop deny` when one was given. The first answer of a request stands; a later one is refused. Since
 * m5-31 an answer given once the request's deadline passed has [DISMISSED] `true`: it only clears the notice, and the
 * request stays denied for want of an answer. Since m5-36 an answer of the guard model has [GUARD] `true` and [BY]
 * `guard`; no human gave it, so it is no human touch. Since op-04 an answer an approver gave with a reply on the issue
 * has [Comments.VIA] `comment` and the reply's [Comments.COMMENT_ID]. Since Loop-499 Loop approves at once, [BY] `loop`
 * with [REUSES], a host request already approved for the issue as the request [REUSES] names; no human gave it either.
 */
object ApprovalRequestAnswered : EventDefinition("approval_request_answered") {
    const val REQUEST = ApprovalRequestedMidRun.REQUEST
    const val ANSWER = "answer"
    const val BY = "by"
    const val REASON = "reason"
    const val APPROVED = "approved"
    const val DENIED = "denied"
    const val DISMISSED = "dismissed"
    const val GUARD = "guard"
    const val REUSES = ApprovalRequestedMidRun.REUSES

    override val trace = TraceShow.TIMELINE_AND_ISSUE_LEVEL
    override val human = HumanShow.ISSUE
    override val sample = mapOf(REQUEST to "3f9a1c2e", ANSWER to DENIED, BY to "soule", REASON to "not from an agent")

    /** `soule denied approval request 3f9a1c2e`, or `soule dismissed approval request 3f9a1c2e, denied with no answer in time`. */
    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ): String {
        // op-04: an answer given with a reply on the issue names it.
        val via = data[Comments.COMMENT_ID]?.let { " in the issue comment $it" }.orEmpty()
        return if (data[DISMISSED] == "true") {
            "${data[BY] ?: "a human"} dismissed approval request ${data[REQUEST].orEmpty()}$via, denied with no answer in time"
        } else {
            "${data[BY] ?: "a human"} ${data[ANSWER] ?: "answered"} approval request ${data[REQUEST].orEmpty()}$via"
        }
    }
}

/**
 * op-04: Loop posted the mid run approval [REQUEST] on its GitHub issue as the comment [Comments.COMMENT_ID], which
 * GitHub created at [COMMENT_AT], on GitHub's clock. It is the request's anchor: only a reply GitHub created after it
 * can decide the request. Recorded once per request.
 */
object ApprovalRequestAnchored : KeyedEvent("approval_request_anchored", ApprovalRequestedMidRun.REQUEST, Comments.COMMENT_ID) {
    const val REQUEST = ApprovalRequestedMidRun.REQUEST
    const val COMMENT_AT = "comment_at"

    override val sample = mapOf(REQUEST to "3f9a1c2e", Comments.COMMENT_ID to "2310000000", COMMENT_AT to "2026-12-15T10:00:00Z")

    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ) = "posted approval request ${data[REQUEST].orEmpty()} on the issue as comment ${data[Comments.COMMENT_ID].orEmpty()}, " +
        "an approver answers it with a reply"
}

/**
 * m5-31: Loop ran the [COMMAND] a human approved for the mid run request [REQUEST], host side in the attempt's workspace
 * in the check profile: its [EXIT_CODE] when it ended by itself, [TIMED_OUT] `true` when Loop stopped it at its timeout,
 * and how long it ran ([DURATION_MS]). [STOPPED] says Loop stopped it before its end, `turn_ended` or `attempt_ended`,
 * and then [STOP_JOINED] `false` says its run had not ended within the wait of the stop, so its processes may have
 * outlived it. Its output goes to the agent only, never to the store. Recorded once per request, so a restart never runs
 * it again.
 */
object ApprovedCommandRan : EventDefinition("approved_command_ran") {
    const val REQUEST = ApprovalRequestedMidRun.REQUEST
    const val COMMAND = ApprovalRequestedMidRun.COMMAND
    const val EXIT_CODE = "exit_code"
    const val TIMED_OUT = "timed_out"
    const val DURATION_MS = "duration_ms"
    const val STOPPED = "stopped"
    const val STOP_JOINED = "stop_joined"

    override val trace = TraceShow.TIMELINE
    override val human = HumanShow.ISSUE
    override val sample =
        mapOf(REQUEST to "3f9a1c2e", COMMAND to "make deploy-staging", EXIT_CODE to "0", TIMED_OUT to "false", DURATION_MS to "1200")

    /** `ran the approved command make deploy-staging (request 3f9a1c2e), exit 0`. */
    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ): String {
        val stopped = data[STOPPED]?.let { if (it == "attempt_ended") "the attempt ended" else "the turn ended" }
        val end =
            when {
                stopped != null && data[STOP_JOINED] == "false" -> "stopped when $stopped, still not ended after the wait"
                stopped != null -> "stopped when $stopped"
                data[TIMED_OUT] == "true" -> "stopped at its timeout"
                else -> "exit ${data[EXIT_CODE].orEmpty()}"
            }
        return "ran the approved command ${data[COMMAND].orEmpty()} (request ${data[REQUEST].orEmpty()}), $end"
    }
}

/**
 * m5-31: Loop did not start the [COMMAND] a human approved for the mid run request [REQUEST], for [REASON]: it is not a
 * command of the attempt's `approvals.commands`, the approval is older than the request's timeout, or the command could
 * not start. Recorded when the agent is told; the request is then over, and the same action asked again is a new request
 * a human answers anew.
 */
object ApprovedCommandRefused : EventDefinition("approved_command_refused") {
    const val REQUEST = ApprovalRequestedMidRun.REQUEST
    const val COMMAND = ApprovalRequestedMidRun.COMMAND
    const val REASON = "reason"

    override val trace = TraceShow.TIMELINE
    override val human = HumanShow.ISSUE
    override val sample =
        mapOf(REQUEST to "3f9a1c2e", COMMAND to "make deploy-staging", REASON to "the approval is 31 minutes old, over the 30 allowed")

    /** `did not run the approved command make deploy-staging (request 3f9a1c2e): <reason>`. */
    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ): String =
        "did not run the approved command ${data[COMMAND].orEmpty()} (request ${data[REQUEST].orEmpty()}): ${data[REASON].orEmpty()}"
}
