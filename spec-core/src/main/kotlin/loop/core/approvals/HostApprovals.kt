package loop.core.approvals

import loop.api.AttemptId
import loop.api.RecordedEvent
import loop.core.events.AttemptFinished
import loop.core.events.HumanTouched
import loop.core.events.IssueMoved
import loop.core.events.PullRequestMerged
import loop.core.events.RetryDropped
import loop.core.events.Tracker
import loop.core.orchestrator.ExitReason
import loop.core.sandbox.HostPattern
import loop.core.sandbox.NetworkConfig

/**
 * The host approvals of an issue (Loop-499): the host requests of any attempt of the issue that were approved since Loop
 * last let go of the issue, read from the store's events. They replace the m5-33 rule of one attempt: an approved host
 * stays open to every later attempt of the issue, after an answer, a send back, a merge check rework, a resume or a
 * retry, until the issue is delivered or closed. Another issue never gets them.
 *
 * Only a request recorded since Loop-499, marked [ApprovalRequest.issueScoped], counts for later attempts: an older one
 * was approved for its own attempt, so it opens the host to that attempt only, and an old history keeps its meaning.
 *
 * Their end fails closed: every event that says Loop let go of the issue ends them, not only a delivery or a closing.
 * - delivered: an `issue_moved` with `verified`, or a `pull_request_merged`;
 * - handed off: an `issue_moved` with `handoff`, the agent's own move out of the active states, as in a workflow with
 *   no kinds;
 * - left the active set: an `attempt_finished` whose reason or exit reason is `terminal`, `not_active`, `not_eligible` or
 *   `not_found`, a `retry_dropped` of one of those reasons, or a `human_touch` move marked [HumanTouched.RELEASED], a
 *   human's move that ended a wait or a park outside the active states.
 *
 * An ask, an approval wait, a send back, a merge check rework, a retry or a resume records none of them, so the approval
 * holds. A move to `needs_info` is a handoff, in Loop mode too, so it ends them, where an `ask` keeps them (Loop-504). A closing Loop never read, the issue closed and reopened while no attempt, wait, retry or park of it was
 * watched, records nothing, so it ends nothing.
 */
object HostApprovals {
    /** The event kinds the approvals and their ends are read from, which a caller asks the store for. */
    val KINDS: Set<String> =
        ApprovalLog.KINDS +
            setOf(IssueMoved.name, PullRequestMerged.name, AttemptFinished.name, RetryDropped.name, HumanTouched.name)

    /** The exit reasons of an attempt, or reasons of a dropped retry, that say Loop let go of the issue. */
    private val RELEASING = setOf(ExitReason.TERMINAL, ExitReason.NOT_ACTIVE, ExitReason.NOT_ELIGIBLE, ExitReason.NOT_FOUND)

    /**
     * The approved host requests of [issueId] in [events] since Loop last let go of it, in the order asked. A request
     * recorded before Loop-499 counts only for its own [attempt], when one is given.
     */
    fun of(
        events: List<RecordedEvent>,
        issueId: String,
        attempt: AttemptId? = null,
    ): List<ApprovalRequest> {
        val last = events.indexOfLast { it.issueId == issueId && ends(it) }
        val since = if (last < 0) events else events.subList(last + 1, events.size)
        return ApprovalLog
            .requests(since)
            .filter { it.issueId == issueId && it.kind == ApprovalKind.Host && it.answer?.approved == true }
            .filter { it.issueScoped || (attempt != null && it.attemptId == attempt) }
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
     * `loop.approved_hosts` (Loop-499): one line `- <host>` per host of [approvals] the attempt's network proxy would open,
     * a host without a port with the ports of 443 and 80 the proxy opens for it (Loop-504), each host once; null when
     * there is none. With no proxy, [network] null, there is none: Loop neither blocks nor opens a host. A host
     * `sandbox.network.ask` no longer covers at any of its ports is left out, since the proxy refuses it.
     */
    fun prompt(
        approvals: List<ApprovalRequest>,
        network: NetworkConfig?,
    ): String? {
        if (network == null) return null
        return approvals
            .mapNotNull { shown(it, network) }
            .map { "- $it" }
            .distinct()
            .takeIf { it.isNotEmpty() }
            ?.joinToString("\n")
    }

    /**
     * The host of [approval] as the prompt shows it, with the ports the proxy of [network] opens for it: its own port, or
     * those of 443 and 80 `sandbox.network.ask` still covers. Null when it opens none.
     */
    private fun shown(
        approval: ApprovalRequest,
        network: NetworkConfig,
    ): String? {
        val (name, port) = HostPattern.normalize(approval.action) ?: return null
        if (port != null) return approval.action.takeIf { network.askable(name, port) }
        val open = HostPattern.DEFAULT_PORTS.filter { network.askable(name, it) }
        return when (open.size) {
            0 -> null
            1 -> "${approval.action} (port ${open.single()})"
            else -> "${approval.action} (ports ${open.joinToString(" and ")})"
        }
    }

    /** Whether [event] says Loop let go of its issue: delivered, handed off, closed or out of the active set. */
    private fun ends(event: RecordedEvent): Boolean =
        when (event.kind) {
            IssueMoved.name -> event.data[Tracker.VERIFIED] == "true" || event.data[Tracker.HANDOFF] == "true"
            PullRequestMerged.name -> true
            AttemptFinished.name -> event.data[AttemptFinished.REASON] in RELEASING || event.data[AttemptFinished.EXIT_REASON] in RELEASING
            RetryDropped.name -> event.data[RetryDropped.REASON] in RELEASING
            HumanTouched.name -> event.data[HumanTouched.RELEASED] == "true"
            else -> false
        }
}
