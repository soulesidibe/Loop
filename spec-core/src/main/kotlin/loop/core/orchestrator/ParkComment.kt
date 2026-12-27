package loop.core.orchestrator

import loop.api.ParkReason
import loop.core.events.IssueParked
import loop.core.events.Spend as SpendKeys

/** The comment that tells the approvers on the issue why Loop parked it (Loop-640). */
internal object ParkComment {
    /**
     * The comment of a park for [reason] of the issue named [shown] in a command (Loop-640). It says the reason in
     * plain words from the counts and names of [data], never its `error`, which can hold a path of this machine, the
     * output of a command or a finding of the audit.
     */
    fun text(
        reason: ParkReason,
        data: Map<String, String>,
        shown: String,
    ): String {
        val why =
            when (reason) {
                ParkReason.MaxAttempts -> "${counted(data[IssueParked.FAILURES], "attempt")} in a row failed"
                ParkReason.Budget -> "it passed a spend budget" + data[SpendKeys.BUDGET]?.let { ", `$it`" }.orEmpty()
                ParkReason.MaxContinuations ->
                    "${counted(data[SpendKeys.NO_PROGRESS], "attempt")} in a row ended without progress on the issue"
                ParkReason.Unverified -> "Loop could not verify its result, so it delivered nothing"
                ParkReason.MaxRotations ->
                    "the agent's session was full again after ${counted(data[IssueParked.ROTATIONS], "rotation")}"
                ParkReason.BaseChanged -> "its base branch changed after its work started from another one"
                ParkReason.Audit -> "the audit found an action no agent may take, so look at it before you resume"
                else -> reason.wire
            }
        return "Loop parked this issue: $why.\n\n" +
            "Run `loop trace $shown` in the project folder on the machine where Loop runs to see what happened. " +
            next(reason, shown)
    }

    /** What to do after a look at the trace: two reasons park again when the issue is only resumed. */
    private fun next(
        reason: ParkReason,
        shown: String,
    ): String =
        when (reason) {
            ParkReason.Unverified ->
                "Then run `loop resume $shown`. If the acceptance commands of the issue changed, it shows them and how to accept them."
            ParkReason.BaseChanged ->
                "Retarget or close its open pull request, or remove the workspace and the branch it started, then run `loop resume $shown`."
            else -> "Then run `loop resume $shown`, or change the issue's state or labels in the tracker, so Loop can work on it again."
        }

    private fun counted(
        value: String?,
        noun: String,
    ): String {
        val count = value?.toIntOrNull() ?: return "several ${noun}s"
        return if (count == 1) "1 $noun" else "$count ${noun}s"
    }
}
