package loop.core.approvals

import loop.api.RecordedEvent
import loop.core.events.GuardDecided

/**
 * How often the guard agreed with the operator (m5-45), folded from recorded events, each count by the [GuardMode] of
 * the decisions it rests on, a `guard_decided` with no `mode` being enforce:
 *
 * - [requests]: the mid run approval requests the guard judged and an operator then answered, never the guard itself
 *   and never a dismissal. The guard's own answer, before any hard limit, is compared with the operator's: the same
 *   word agrees, an `approve` the operator denied and a `deny` the operator approved disagree, and an `ask_human`, or no
 *   answer at all, is counted apart.
 * - [findings]: the gray findings of the audit the guard judged, and how many of them it raised to a violation. An
 *   answer about a finding that already was a violation is not a gray finding and is left out, and so is a decision
 *   with no answer, a finding the guard did not answer or the one event of a question that failed (Loop-361).
 *
 * A mode with no decision has no entry.
 */
data class GuardAgreement(
    val requests: Map<GuardMode, Requests>,
    val findings: Map<GuardMode, Findings>,
) {
    /** True when the events hold no guard decision to count. */
    val empty: Boolean get() = requests.isEmpty() && findings.isEmpty()

    /** The requests an operator answered after the guard, [answered] of them, split by how the two answers compare. */
    data class Requests(
        val answered: Int,
        val agreed: Int,
        val approvedDenied: Int,
        val deniedApproved: Int,
        val askedHuman: Int,
    )

    /** The gray findings the guard [judged], and how many it [raised] to a violation. */
    data class Findings(
        val judged: Int,
        val raised: Int,
    )

    companion object {
        /** The event kinds the fold reads. */
        val KINDS: Set<String> = ApprovalLog.KINDS

        fun of(events: List<RecordedEvent>): GuardAgreement {
            val decided = events.filter { it.kind == GuardDecided.name }
            // The first decision of each request, as ApprovalLog takes it, shadow ones included.
            val ofRequest =
                decided
                    .filter { it.data[GuardDecided.SUBJECT_KIND] == GuardDecided.APPROVAL_REQUEST }
                    .mapNotNull { event -> event.data[GuardDecided.SUBJECT]?.let { it to event.data } }
                    .distinctBy { it.first }
                    .toMap()
            val requests =
                ApprovalLog
                    .requests(events)
                    .mapNotNull { request ->
                        val answer = request.answer?.takeIf { !it.guard } ?: return@mapNotNull null
                        val data = ofRequest[request.id] ?: return@mapNotNull null
                        modeOf(data) to compare(data[GuardDecided.ANSWER], answer.approved)
                    }.groupBy({ it.first }, { it.second })
                    .mapValues { (_, outcomes) ->
                        Requests(
                            answered = outcomes.size,
                            agreed = outcomes.count { it == Outcome.Agreed },
                            approvedDenied = outcomes.count { it == Outcome.ApprovedDenied },
                            deniedApproved = outcomes.count { it == Outcome.DeniedApproved },
                            askedHuman = outcomes.count { it == Outcome.AskedHuman },
                        )
                    }
            val findings =
                decided
                    .map { it.data }
                    // Loop-361: a decision with no answer judged nothing, such as the one event of a question that failed.
                    .filter { it[GuardDecided.SUBJECT_KIND] == GuardDecided.AUDIT_FINDING && it[GuardDecided.IGNORED] == null }
                    .filter { it[GuardDecided.ANSWER] != null }
                    .groupBy(::modeOf)
                    .mapValues { (_, judged) ->
                        Findings(judged.size, judged.count { it[GuardDecided.ANSWER] == GuardDecided.VIOLATION })
                    }
            return GuardAgreement(requests, findings)
        }

        private fun modeOf(data: Map<String, String>): GuardMode =
            if (data[GuardDecided.MODE] == GuardDecided.SHADOW) GuardMode.Shadow else GuardMode.Enforce

        private fun compare(
            guard: String?,
            approved: Boolean,
        ): Outcome =
            when (guard) {
                GuardDecided.APPROVE -> if (approved) Outcome.Agreed else Outcome.ApprovedDenied
                GuardDecided.DENY -> if (approved) Outcome.DeniedApproved else Outcome.Agreed
                else -> Outcome.AskedHuman
            }
    }

    private enum class Outcome { Agreed, ApprovedDenied, DeniedApproved, AskedHuman }
}
