package loop.core.approvals

import loop.api.AttemptId
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.RunId
import loop.core.events.ApprovalRequestAnswered
import loop.core.events.ApprovalRequestedMidRun
import loop.core.sandbox.HostPattern
import kotlin.time.Instant

/** What a mid run approval request asks for (m5-30): a network host, or a command of `approvals.commands`. */
enum class ApprovalKind(
    val wire: String,
) {
    Host(ApprovalRequestedMidRun.HOST),
    Command(ApprovalRequestedMidRun.COMMAND),
    ;

    companion object {
        fun of(wire: String?): ApprovalKind? = entries.firstOrNull { it.wire == wire }
    }
}

/** The answer an operator gave a request (m5-30): [approved] or denied, by [by], with the [reason] of a denial. */
data class ApprovalAnswer(
    val approved: Boolean,
    val by: String,
    val reason: String?,
    val at: Instant,
)

/**
 * One mid run approval request (m5-30), as the store keeps it: its [id], the attempt that asked, the [action] of
 * [kind] and the agent's [reason], when it was asked ([at]), and its [answer], null while it is pending.
 */
data class ApprovalRequest(
    val id: String,
    val projectId: ProjectId,
    val runId: RunId?,
    val issueId: String,
    val identifier: String,
    val attemptId: AttemptId,
    val kind: ApprovalKind,
    val action: String,
    val reason: String,
    val at: Instant,
    val answer: ApprovalAnswer? = null,
) {
    val pending: Boolean get() = answer == null

    /**
     * The [action] as a human reads it: a host asked with no port says the ports it covers, 443 and 80 (review round 1 of
     * #277), so whoever approves it knows what opens.
     */
    val shownAction: String
        get() =
            if (kind == ApprovalKind.Host && HostPattern.normalize(action)?.let { it.second == null } == true) {
                "$action (ports ${HostPattern.DEFAULT_PORTS.joinToString(" and ")})"
            } else {
                action
            }
}

/**
 * The mid run approval requests folded from the store's events (m5-30): each `approval_requested_mid_run` is a
 * request, and its first `approval_request_answered` its answer, so a restart keeps both and no table is needed. An
 * answer to no known request, and every answer after the first, are left out.
 */
object ApprovalLog {
    /** The event kinds the fold reads, which a caller asks the store for. */
    val KINDS: Set<String> = setOf(ApprovalRequestedMidRun.name, ApprovalRequestAnswered.name)

    /** Every request of [events], in the order asked, each with its first answer. */
    fun requests(events: List<RecordedEvent>): List<ApprovalRequest> {
        val requests = linkedMapOf<String, ApprovalRequest>()
        for (event in events) {
            val id = event.data[ApprovalRequestedMidRun.REQUEST] ?: continue
            when (event.kind) {
                ApprovalRequestedMidRun.name -> if (id !in requests) request(event, id)?.let { requests[id] = it }
                ApprovalRequestAnswered.name -> {
                    val request = requests[id] ?: continue
                    if (request.answer == null) answer(event)?.let { requests[id] = request.copy(answer = it) }
                }
            }
        }
        return requests.values.toList()
    }

    /** The requests of [events] nobody answered yet. */
    fun pending(events: List<RecordedEvent>): List<ApprovalRequest> = requests(events).filter { it.pending }

    private fun request(
        event: RecordedEvent,
        id: String,
    ): ApprovalRequest? {
        val kind = ApprovalKind.of(event.data[ApprovalRequestedMidRun.ACTION_KIND]) ?: return null
        return ApprovalRequest(
            id = id,
            projectId = event.projectId,
            runId = event.runId,
            issueId = event.issueId ?: return null,
            identifier = event.issueIdentifier ?: event.issueId ?: return null,
            attemptId = event.attemptId ?: return null,
            kind = kind,
            action = event.data[ApprovalRequestedMidRun.ACTION] ?: return null,
            reason = event.data[ApprovalRequestedMidRun.REASON].orEmpty(),
            at = event.ts,
        )
    }

    private fun answer(event: RecordedEvent): ApprovalAnswer? {
        val approved =
            when (event.data[ApprovalRequestAnswered.ANSWER]) {
                ApprovalRequestAnswered.APPROVED -> true
                ApprovalRequestAnswered.DENIED -> false
                else -> return null
            }
        return ApprovalAnswer(
            approved,
            event.data[ApprovalRequestAnswered.BY].orEmpty(),
            event.data[ApprovalRequestAnswered.REASON],
            event.ts,
        )
    }
}
