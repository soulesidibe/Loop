package loop.api

import kotlin.time.Instant

/**
 * A channel through which Loop tells a human that a run needs them: the terminal in core (m4-30), later Telegram,
 * Slack or HTTP as plugins. See PLAN section 12, Plugins. [HumanChannelContract] is its contract. Like [EventSink],
 * implementations return a failed [Result] instead of throwing.
 */
public interface HumanChannel {
    /** Tells the human about [notice], as one message. */
    public fun notify(notice: HumanNotice): Result<Unit>

    public companion object {
        /** Tells nobody: every notice succeeds and goes nowhere. */
        public val NONE: HumanChannel =
            object : HumanChannel {
                override fun notify(notice: HumanNotice): Result<Unit> = Result.success(Unit)
            }
    }
}

/**
 * One notice for a human (m4-30): the issue, by its core [issueId] and its [identifier] as Loop shows it, which is the
 * form Loop's commands take, the [event], why ([reason]), the [url] of the pull request when there is one, and when it
 * happened ([at]). Since m5-30 [request] is the id of the mid run approval request an [HumanEvent.ApprovalRequestWaiting]
 * is about, which its next command names. A [HumanEvent.TrackerUnavailable] is about no issue: its [issueId] is the id of
 * the tracker and its [identifier] names it, as `tracker gh`.
 */
public data class HumanNotice(
    public val issueId: String,
    public val identifier: String,
    public val event: HumanEvent,
    public val reason: String,
    public val url: String? = null,
    public val at: Instant,
    public val request: String? = null,
) {
    init {
        require(issueId.isNotBlank()) { "A human notice needs an issue id" }
        require(identifier.isNotBlank()) { "A human notice needs an identifier" }
    }

    /**
     * The command the human types next, such as `loop approve m4-30`, `loop answer m4-30 "<text>"` or
     * `loop approve m5-30 --request 3f9a1c2e`, null for an event this Loop does not know.
     */
    public val nextCommand: String?
        get() =
            event.command?.let {
                if (event == HumanEvent.TrackerUnavailable) return it
                val request = request?.takeIf { event == HumanEvent.ApprovalRequestWaiting }?.let { id -> "--request $id" }
                listOfNotNull(it, identifier, request, event.argument).joinToString(" ")
            }
}

/** What a [HumanNotice] is about, as the wire string recorded and shown. */
@JvmInline
public value class HumanEvent(
    public val wire: String,
) {
    /**
     * The command, without its issue, that answers this event, null for an event this Loop does not know and for
     * [ChangesRequested], which the human answers on the pull request. [ApprovedGreen] is answered by `loop approve`,
     * which merges the pull request after a new merge check, or by a merge on the provider. [ApprovalRequestWaiting] is
     * answered by `loop approve --request`, or `loop deny --request`, with the notice's request id. The one of
     * [TrackerUnavailable] takes no issue.
     */
    public val command: String?
        get() =
            when (this) {
                Parked, AuditViolation -> "loop resume"
                ApprovalWaiting, DeliveryFailed, ApprovedGreen, ApprovalRequestWaiting -> "loop approve"
                Question -> "loop answer"
                TrackerUnavailable -> "loop doctor"
                else -> null
            }

    /** What the [command] takes after the issue, as a placeholder: the text of `loop answer` (bl-221), null for the others. */
    public val argument: String?
        get() = if (this == Question) "\"<text>\"" else null

    public companion object {
        /** The issue was parked: nothing dispatches it until `loop resume` or a change in its tracker. */
        public val Parked: HumanEvent = HumanEvent("parked")

        /** A verified result waits for `loop approve`, fresh or after an auto merge fell back to the human policy. */
        public val ApprovalWaiting: HumanEvent = HumanEvent("approval_waiting")

        /** A delivery was refused for good (`delivery_failed`), and the result waits for a new `loop approve`. */
        public val DeliveryFailed: HumanEvent = HumanEvent("delivery_failed")

        /** An agent asked the human a question with `ask` (m4-31), answered with `loop answer` (m4-52). */
        public val Question: HumanEvent = HumanEvent("question")

        /**
         * Changes are still requested on a pull request Loop sent back to its agent, `escalate_after` after the
         * `changes_requested` reaction (m4-36): Loop stops sending, the human reads the pull request. No command answers it.
         */
        public val ChangesRequested: HumanEvent = HumanEvent("changes_requested")

        /**
         * A pull request that waits for a new approval is approved on its head and green there, by its Actions runs or
         * by the merge check (m4-37): it is ready to merge.
         */
        public val ApprovedGreen: HumanEvent = HumanEvent("approved_green")

        /**
         * An agent asked for an approval in the middle of its run with `request_approval` (m5-30), answered with
         * `loop approve <issue> --request <id>` or `loop deny <issue> --request <id>`. Named apart from the delivery's
         * [ApprovalWaiting].
         */
        public val ApprovalRequestWaiting: HumanEvent = HumanEvent("approval_request_waiting")

        /**
         * The audit after an attempt found a violation (m5-27), and the issue is parked at once, with no retry: the notice
         * of that park, in place of [Parked], answered by `loop resume` once a human looked.
         */
        public val AuditViolation: HumanEvent = HumanEvent("audit_violation")

        /**
         * A tracker has not answered the polls of the run for a while, such as with an expired token or no network: none of
         * its issues starts or moves until it does. `loop doctor` checks it. One notice for each outage.
         */
        public val TrackerUnavailable: HumanEvent = HumanEvent("tracker_unavailable")

        /** Every event this Loop knows, in this order. */
        public val KNOWN: List<HumanEvent> =
            listOf(
                Parked,
                ApprovalWaiting,
                DeliveryFailed,
                Question,
                ChangesRequested,
                ApprovedGreen,
                ApprovalRequestWaiting,
                AuditViolation,
                TrackerUnavailable,
            )
    }
}
