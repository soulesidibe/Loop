package loop.core.orchestrator

import loop.api.AttemptId
import loop.core.delivery.AutoMerge
import loop.core.events.DeliveryQueueResumed
import loop.core.waiting.Wait
import kotlin.time.Instant

/**
 * The pause of a project's delivery queue (bl-175), held in memory only, like the runner hold (bl-39). The head's CI
 * wait ending in `timeout` pauses it, so an Actions outage does not cost each queued delivery its own timeout in turn.
 * While it holds, no merge wait starts its merge check. `loop approve` or `loop send-back` (Loop-396) of any issue of
 * the project, given at or after the pause, ends it, and so does a restart, since a new process starts without it.
 */
internal class DeliveryQueuePause {
    /** The issue whose CI wait timed out, and when the queue paused. */
    data class Paused(
        val issueId: String,
        val identifier: String,
        val attemptId: AttemptId?,
        val at: Instant,
    )

    /** The pause that ended, and [by], the `by` of its `delivery_queue_resumed`. */
    data class Resumed(
        val paused: Paused,
        val by: String,
    )

    /** The pause in effect, null while the queue runs. */
    var paused: Paused? = null
        private set

    /** Pauses the queue after the CI timeout of [wait] at [at]. False when it was already paused, which it stays. */
    fun pause(
        wait: Wait,
        at: Instant,
    ): Boolean {
        if (paused != null) return false
        paused = Paused(wait.issueId, wait.identifier, wait.attemptId, at)
        return true
    }

    /**
     * Ends the pause when one of [approvals] was decided by a human at or after it began: approved, not by
     * [AutoMerge.AUTO], or sent back (Loop-396). The pause that ended with the decision that ended it, an approval first,
     * null when the queue was not paused or stays paused. A decision from before the pause does not end it.
     */
    fun resumeOnDecision(approvals: List<Wait.Approval>): Resumed? {
        val current = paused ?: return null
        val approved =
            approvals.any { wait ->
                val at = wait.approvedAt
                wait.approved && wait.approvedBy != AutoMerge.AUTO && at != null && at >= current.at
            }
        val sentBack =
            approvals.any { wait ->
                val at = wait.sentBackAt
                wait.sentBack && at != null && at >= current.at
            }
        val by =
            when {
                approved -> DeliveryQueueResumed.APPROVE
                sentBack -> DeliveryQueueResumed.SEND_BACK
                else -> return null
            }
        paused = null
        return Resumed(current, by)
    }
}
