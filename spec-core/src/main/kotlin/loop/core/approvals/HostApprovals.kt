package loop.core.approvals

import loop.api.RecordedEvent
import loop.core.events.AttemptFinished
import loop.core.events.HumanTouched
import loop.core.events.IssueMoved
import loop.core.events.PullRequestMerged
import loop.core.events.RetryDropped
import loop.core.events.Tracker
import loop.core.orchestrator.ExitReason
import loop.core.sandbox.HostPattern

/**
 * The host approvals of an issue (Loop-499): the host requests of any attempt of the issue that were approved since its
 * last delivery or closing, read from the store's events. They replace the m5-33 rule of one attempt: an approved host
 * stays open to every later attempt of the issue, after an answer, a send back, a merge check rework, a resume or a
 * retry, until the issue is delivered or closed. Another issue never gets them.
 *
 * The issue's end, recorded by Loop:
 * - delivered: an `issue_moved` with `verified` (every move of a delivery), or a `pull_request_merged`;
 * - closed: an `attempt_finished` whose reason or exit reason is `terminal`, a `retry_dropped` of reason `terminal`, or a
 *   `human_touched` move marked [HumanTouched.TERMINAL].
 *
 * A closing Loop never read, the issue closed and reopened while no attempt, wait, retry or park of it was watched,
 * records nothing, so it ends nothing.
 */
object HostApprovals {
    /** The event kinds the approvals and their ends are read from, which a caller asks the store for. */
    val KINDS: Set<String> =
        ApprovalLog.KINDS +
            setOf(IssueMoved.name, PullRequestMerged.name, AttemptFinished.name, RetryDropped.name, HumanTouched.name)

    /** The approved host requests of [issueId] in [events] since its last delivery or closing, in the order asked. */
    fun of(
        events: List<RecordedEvent>,
        issueId: String,
    ): List<ApprovalRequest> {
        val last = events.indexOfLast { it.issueId == issueId && ends(it) }
        val since = if (last < 0) events else events.subList(last + 1, events.size)
        return ApprovalLog
            .requests(since)
            .filter { it.issueId == issueId && it.kind == ApprovalKind.Host && it.answer?.approved == true }
    }

    /** The first of [approvals] that opens [host] at [port], null when none does. */
    fun covering(
        approvals: List<ApprovalRequest>,
        host: String,
        port: Int,
    ): ApprovalRequest? = approvals.firstOrNull { HostPattern.parse(it.action)?.matches(host, port) == true }

    /**
     * The first of [approvals] that opens everything the host request [action] asks for: its port, or both 443 and 80
     * for an action without one. Null when none does.
     */
    fun covering(
        approvals: List<ApprovalRequest>,
        action: String,
    ): ApprovalRequest? {
        val (name, port) = HostPattern.normalize(action) ?: return null
        val ports = port?.let(::setOf) ?: HostPattern.DEFAULT_PORTS
        return approvals.firstOrNull { approval ->
            val pattern = HostPattern.parse(approval.action) ?: return@firstOrNull false
            ports.all { pattern.matches(name, it) }
        }
    }

    /**
     * `loop.approved_hosts` (Loop-499): one line `- <host>` per host of [approvals], a host without a port with the ports
     * it covers, each host once; null when there is none.
     */
    fun prompt(approvals: List<ApprovalRequest>): String? =
        approvals
            .map { "- ${it.shownAction}" }
            .distinct()
            .takeIf { it.isNotEmpty() }
            ?.joinToString("\n")

    /** Whether [event] says its issue was delivered or closed. */
    private fun ends(event: RecordedEvent): Boolean =
        when (event.kind) {
            IssueMoved.name -> event.data[Tracker.VERIFIED] == "true"
            PullRequestMerged.name -> true
            AttemptFinished.name ->
                event.data[AttemptFinished.REASON] == ExitReason.TERMINAL || event.data[AttemptFinished.EXIT_REASON] == ExitReason.TERMINAL
            RetryDropped.name -> event.data[RetryDropped.REASON] == ExitReason.TERMINAL
            HumanTouched.name -> event.data[HumanTouched.TERMINAL] == "true"
            else -> false
        }
}
