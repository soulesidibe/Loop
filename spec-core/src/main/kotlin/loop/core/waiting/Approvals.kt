package loop.core.waiting

import loop.api.HumanTouch
import loop.api.ReadComment
import loop.core.events.ApprovalGiven
import loop.core.events.Delivery
import loop.core.events.EventDefinition
import loop.core.events.HumanTouched
import kotlin.time.Instant

/**
 * The core of `loop approve` (m2-24), which the comment channel goes through too (op-03): what it refuses, and the one
 * store write and the records of an approval.
 */
object Approvals {
    /** Why an approval was refused: its [kind], which `loop approve` maps to an exit code, and the [reason] in words. */
    data class Refusal(
        val kind: Kind,
        val reason: String,
    ) {
        enum class Kind {
            /** The issue waits for something else, or for nothing. */
            NOT_WAITING,

            /** The wait was sent back (bl-221): it waits for its next dispatch. */
            SENT_BACK,

            /** A human moved the issue since the wait started (bl-252): the result is rejected. */
            MOVED,

            /** The wait is approved already, by this approval or another. */
            APPROVED,
        }
    }

    /** What [give] did: [Approved] the wait, or [Refused] it with nothing changed. */
    sealed interface Given {
        data class Approved(
            val wait: Wait.Approval,
        ) : Given

        /**
         * [lost] is true when the store refused the write (op-11): another decision won since [wait] was read, or the
         * issue no longer waits for approval. False for a refusal [refusal] gave before any write.
         */
        data class Refused(
            val refusal: Refusal,
            val lost: Boolean = false,
        ) : Given
    }

    /**
     * Why [wait] cannot be approved, null when it can: only an approval wait not sent back and not approved yet, whose
     * issue, in [state] as the tracker shows it, null when it could not be read, is still in the state the wait started in.
     */
    fun refusal(
        wait: Wait,
        state: String?,
    ): Refusal? {
        val approval =
            wait as? Wait.Approval
                ?: return Refusal(Refusal.Kind.NOT_WAITING, "is waiting for ${wait.reason.wire}, not for approval")
        return when {
            approval.sentBack ->
                Refusal(
                    Refusal.Kind.SENT_BACK,
                    "was sent back and is not waiting for approval, Loop dispatches it again with the reason",
                )
            state != null && approval.humanMoved(state) ->
                Refusal(
                    Refusal.Kind.MOVED,
                    "was moved by a human from ${approval.state} to $state since it waited for approval, Loop dispatches it again",
                )
            approval.approved -> Refusal(Refusal.Kind.APPROVED, "is already approved")
            else -> null
        }
    }

    /**
     * Approves [wait], as read, by [by] at [at] in one store write through [waits], then records `approval_given`
     * with the state [to] gives for the approved wait and [via] added to its data, and the `human_touch` of the approval,
     * through [record], under the attempt that asked. A wait [refusal] refuses, with the issue in [state], is refused with
     * nothing changed, checked before the write, and so is one another approval or a send back won since. A store that cannot be written is a
     * failure. [comment], the comment that approved it, read for [wait] (op-11), is read in the same store write, and only then.
     */
    suspend fun give(
        waits: Waits,
        wait: Wait.Approval,
        by: String,
        at: Instant,
        state: String?,
        to: (Wait.Approval) -> String,
        via: Map<String, String> = emptyMap(),
        comment: ReadComment? = null,
        record: suspend (Wait.Approval, EventDefinition, Map<String, String>) -> Unit,
    ): Result<Given> {
        refusal(wait, state)?.let { return Result.success(Given.Refused(it)) }
        val decision = waits.approve(wait.issueId, by, at, comment).getOrElse { return Result.failure(it) }
        val approved = (decision as? Waits.Decision.Written)?.wait as? Wait.Approval
        if (approved == null) {
            val refused =
                decision.wait?.let { refusal(it, state) ?: Refusal(Refusal.Kind.NOT_WAITING, EARLIER_WAIT) }
                    ?: Refusal(Refusal.Kind.NOT_WAITING, NOT_WAITING)
            return Result.success(Given.Refused(refused, lost = true))
        }
        record(approved, ApprovalGiven, mapOf(Delivery.BY to by, Delivery.TO to to(approved)) + via)
        // An approval is a human touch, counted by the next ledger row of the issue (m2-19).
        record(approved, HumanTouched, mapOf(HumanTouched.TOUCH to HumanTouch.APPROVE))
        return Result.success(Given.Approved(approved))
    }

    /** The refusal of an issue that does not wait for approval. */
    const val NOT_WAITING: String = "is not waiting for approval"
}
