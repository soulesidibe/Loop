package loop.core.approvals

import loop.api.AttemptId
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.RunId
import loop.core.events.ApprovalRequestAnswered
import loop.core.events.ApprovalRequestedMidRun
import loop.core.events.ApprovedCommandRan
import loop.core.events.ApprovedCommandRefused
import loop.core.events.GuardDecided
import loop.core.sandbox.HostPattern
import kotlin.time.Duration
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

/**
 * The answer an operator gave a request (m5-30): [approved] or denied, by [by], with the [reason] of a denial. Since m5-36
 * [guard] is true for an answer of the guard model, which no human gave.
 */
data class ApprovalAnswer(
    val approved: Boolean,
    val by: String,
    val reason: String?,
    val at: Instant,
    val guard: Boolean = false,
)

/**
 * What Loop recorded of its run of an approved command (m5-31): its [exitCode] when it ended by itself, [timedOut] when
 * Loop stopped it at its timeout, and [stopped], the wire name of a [RunStop], when Loop stopped it before its end.
 */
data class CommandRan(
    val exitCode: Int?,
    val timedOut: Boolean,
    val stopped: String? = null,
)

/**
 * One mid run approval request (m5-30), as the store keeps it: its [id], the attempt that asked, the [action] of
 * [kind] and the agent's [reason], when it was asked ([at]), and its [answer], null while it is pending.
 *
 * Since m5-31 a request nobody answered is denied at its [deadline], on Loop's clock ([timedOut]). Its notice and its
 * `loop status` entry stay until an operator answers it late: that answer is its [dismissal], which clears both and
 * changes nothing else, so the request stays denied. [ran] is what Loop recorded of its run of an approved command, and
 * [refused] why Loop did not start it: a request so refused is over, and the same action asked again is a new request.
 *
 * Since m5-43 [guard] is the guard model that judges it, recorded with it, null for a request no guard judges or one
 * recorded before m5-43, and [guardDecision] the guard's first `guard_decided` for it, null while the guard runs.
 * Since m5-42 [advice] is what the guard advised for a request it could not settle, `the guard advises deny: <reason>`,
 * shown with its notice and its `loop status` entry; null when the guard advised nothing Loop shows.
 *
 * Since Loop-499 [reuses] is the earlier request of the issue whose approval of the host this one reuses: Loop approved
 * it at once and told no one. Null for a request a human or the guard was asked. [issueScoped] is true for a host request
 * recorded since Loop-499, with `scope=issue`: its approval holds for the issue until it is delivered or closed. An older
 * one opened the host to its own attempt only, and still does.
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
    val deadline: Instant = at + DEFAULT_TIMEOUT,
    val dismissal: ApprovalAnswer? = null,
    val ran: CommandRan? = null,
    val refused: String? = null,
    val guard: String? = null,
    val guardDecision: GuardRuling? = null,
    val advice: String? = null,
    val reuses: String? = null,
    val issueScoped: Boolean = false,
) {
    /** Nobody answered it and nobody dismissed it: its notice stands and `loop status` lists it, timed out or not. */
    val pending: Boolean get() = answer == null && dismissal == null

    /** A guard judges it and has not decided yet (m5-43): the operator is not told yet, though they may answer. */
    val guardChecking: Boolean get() = guard != null && guardDecision == null

    /** Nobody answered it before its deadline, which [now] reached: it is denied for want of an answer. */
    fun timedOut(now: Instant): Boolean = answer == null && (dismissal != null || now >= deadline)

    /** The minutes it waited for an answer, as the agent and the operator are told. */
    val timeoutMinutes: Long get() = (deadline - at).inWholeMinutes.coerceAtLeast(0)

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

    companion object {
        /** The wait of a request recorded before m5-31, which carries no deadline: the default `timeout_minutes`. */
        val DEFAULT_TIMEOUT: Duration = ApprovalsConfig().timeout

        /** The [advice] of a guard that answered `deny` for [reason] a request it could not settle (m5-42). */
        fun deniedAdvice(reason: String): String = "the guard advises deny: $reason"
    }
}

/**
 * What the guard model decided for a mid run approval request (m5-36), as its `guard_decided` recorded it (m5-43): the
 * [model], its own [answer], null when it gave none Loop could read, the [decision] Loop took, its [reason], already
 * one printable line, redacted and cut, and why its answer was [ignored].
 */
data class GuardRuling(
    val model: String,
    val answer: String?,
    val decision: String,
    val reason: String,
    val ignored: String? = null,
)

/**
 * The mid run approval requests folded from the store's events (m5-30): each `approval_requested_mid_run` is a
 * request, and its first `approval_request_answered` its answer, so a restart keeps both and no table is needed. An
 * answer to no known request, and every answer after the first, are left out. Since m5-31 a first answer marked
 * dismissed is the request's [ApprovalRequest.dismissal], never its answer, its first `approved_command_ran` is what
 * Loop recorded of the command's run, and its first `approved_command_refused` why Loop did not start it. Since m5-43
 * its first `guard_decided` is its [ApprovalRequest.guardDecision], and the m5-42 [ApprovalRequest.advice] it holds,
 * a `guard_decided` of a guard in shadow mode (m5-45) left out.
 */
object ApprovalLog {
    /** The event kinds the fold reads, which a caller asks the store for. */
    val KINDS: Set<String> =
        setOf(
            ApprovalRequestedMidRun.name,
            ApprovalRequestAnswered.name,
            ApprovedCommandRan.name,
            ApprovedCommandRefused.name,
            GuardDecided.name,
        )

    /** Every request of [events], in the order asked, each with its first answer. */
    fun requests(events: List<RecordedEvent>): List<ApprovalRequest> {
        val requests = linkedMapOf<String, ApprovalRequest>()
        for (event in events) {
            if (event.kind == GuardDecided.name) {
                if (event.data[GuardDecided.SUBJECT_KIND] != GuardDecided.APPROVAL_REQUEST) continue
                // m5-45: a guard in shadow mode decided nothing, so the request reads as if there were no guard.
                if (event.data[GuardDecided.MODE] == GuardDecided.SHADOW) continue
                val request = requests[event.data[GuardDecided.SUBJECT] ?: continue] ?: continue
                if (request.guardDecision == null) {
                    requests[request.id] = request.copy(guardDecision = ruling(event.data), advice = advice(event.data))
                }
                continue
            }
            val id = event.data[ApprovalRequestedMidRun.REQUEST] ?: continue
            when (event.kind) {
                ApprovalRequestedMidRun.name -> if (id !in requests) request(event, id)?.let { requests[id] = it }
                ApprovalRequestAnswered.name -> {
                    val request = requests[id] ?: continue
                    if (!request.pending) continue
                    val answer = answer(event) ?: continue
                    val dismissed = event.data[ApprovalRequestAnswered.DISMISSED] == "true"
                    requests[id] = if (dismissed) request.copy(dismissal = answer) else request.copy(answer = answer)
                }
                ApprovedCommandRan.name -> {
                    val request = requests[id] ?: continue
                    if (request.ran == null) requests[id] = request.copy(ran = ran(event))
                }
                ApprovedCommandRefused.name -> {
                    val request = requests[id] ?: continue
                    if (request.refused == null) requests[id] = request.copy(refused = event.data[ApprovedCommandRefused.REASON].orEmpty())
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
            deadline =
                event.data[ApprovalRequestedMidRun.DEADLINE]?.let { runCatching { Instant.parse(it) }.getOrNull() }
                    ?: (event.ts + ApprovalRequest.DEFAULT_TIMEOUT),
            guard = event.data[ApprovalRequestedMidRun.GUARD]?.takeIf { it.isNotBlank() },
            reuses = event.data[ApprovalRequestedMidRun.REUSES]?.takeIf { it.isNotBlank() },
            issueScoped = event.data[ApprovalRequestedMidRun.SCOPE] == ApprovalRequestedMidRun.SCOPE_ISSUE,
        )
    }

    /** The guard's decision that the fields [data] of a `guard_decided` say (m5-43). */
    fun ruling(data: Map<String, String>): GuardRuling =
        GuardRuling(
            model = data[GuardDecided.MODEL].orEmpty(),
            answer = data[GuardDecided.ANSWER],
            decision = data[GuardDecided.DECISION].orEmpty(),
            reason = data[GuardDecided.REASON].orEmpty(),
            ignored = data[GuardDecided.IGNORED],
        )

    /**
     * The advice of a `guard_decided` of a request (m5-42): the guard answered `deny` and Loop asked the human, so the
     * human reads the guard's reason. Its reason was redacted and made one line before it was recorded.
     */
    fun advice(data: Map<String, String>): String? {
        val denied = data[GuardDecided.ANSWER] == GuardDecided.DENY
        val asked = data[GuardDecided.DECISION] == GuardDecided.ASK_HUMAN
        return data[GuardDecided.REASON]?.takeIf { denied && asked }?.let(ApprovalRequest::deniedAdvice)
    }

    private fun ran(event: RecordedEvent): CommandRan =
        CommandRan(
            exitCode = event.data[ApprovedCommandRan.EXIT_CODE]?.toIntOrNull(),
            timedOut = event.data[ApprovedCommandRan.TIMED_OUT] == "true",
            stopped = event.data[ApprovedCommandRan.STOPPED],
        )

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
            guard = event.data[ApprovalRequestAnswered.GUARD] == "true",
        )
    }
}
