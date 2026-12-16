package loop.core.approvals

import loop.api.HumanTouch
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.core.events.ApprovalRequestAnswered
import loop.core.events.HumanTouched
import loop.core.events.PrintableText
import kotlin.time.Clock

/**
 * The store of the answers (m5-30): [run] reads the events of [ApprovalLog.KINDS] of a project and records the events
 * its `decide` returns from them, in one write transaction, so of two answers at once the second sees the first. A
 * failure is a store that could not be read or did not record; then nothing is recorded.
 */
fun interface ApprovalTransaction {
    suspend fun run(
        projectId: ProjectId,
        decide: (List<RecordedEvent>) -> List<RecordedEvent>,
    ): Result<Unit>
}

/** What an operator's answer did (m5-30). */
sealed interface ApprovalAnswerOutcome {
    /** The answer and its `human_touch` are recorded. */
    data class Answered(
        val request: ApprovalRequest,
    ) : ApprovalAnswerOutcome

    /** The request was answered before, and that first answer stands: nothing changed. */
    data class AlreadyAnswered(
        val request: ApprovalRequest,
    ) : ApprovalAnswerOutcome

    /**
     * The request had timed out with no answer (m5-31): the late answer cleared its notice and its `loop status` entry
     * and changed nothing else. The request stays denied, no host is added and no command runs.
     */
    data class Dismissed(
        val request: ApprovalRequest,
    ) : ApprovalAnswerOutcome

    /** No request of that id for that issue: nothing changed. */
    data object Unknown : ApprovalAnswerOutcome
}

/** What the store did with the guard's answer to a request ([RequestAnswers.answerAsGuard], m5-36, Loop-361). */
enum class GuardAnswerKept {
    /** The answer is recorded. */
    Recorded,

    /** Nothing is recorded: the request was answered before, or no request has that id. */
    Answered,

    /** Nothing is recorded: nobody answered the request, and its deadline passed while the guard ran. */
    TimedOut,
}

/**
 * The human side of a mid run approval request (m5-30): `loop approve <issue> --request <id>` and
 * `loop deny <issue> --request <id> [reason]`. An answer records `approval_request_answered` then a `human_touch` of
 * `approve` or `deny`, both in one [transaction] with the check that the request is still pending, so of two answers at
 * once, an approval and a denial from two shells, exactly one is recorded and the other is told the request was
 * already answered. A request is not a human touch until it is answered.
 *
 * Since m5-31 an answer to a request whose deadline passed with no answer, read on [clock] inside the transaction, is a
 * dismissal: it records `approval_request_answered` marked dismissed and no `human_touch`, since it changes nothing for
 * the issue, and the request stays denied. It is the only way to clear a timed out request's notice.
 */
class RequestAnswers(
    private val transaction: ApprovalTransaction,
    private val clock: Clock,
) {
    /**
     * Answers the request [requestId] of [projectId], [approved] or denied, as [by], with the [reason] of a denial,
     * already redacted, when [belongs] holds for it, the issue the operator named. A failure is a store that could not
     * be read or did not record the answer; then nothing is recorded. [via] names the surface the answer came through,
     * recorded with it: empty for a command, and since op-04 `via=comment` with the comment id for a reply on the issue.
     */
    suspend fun answer(
        projectId: ProjectId,
        requestId: String,
        approved: Boolean,
        by: String,
        reason: String?,
        via: Map<String, String> = emptyMap(),
        belongs: (ApprovalRequest) -> Boolean,
    ): Result<ApprovalAnswerOutcome> {
        val said = reason?.trim()?.takeIf { it.isNotEmpty() }?.take(ApprovalRequests.REASON_MAX)
        var outcome: ApprovalAnswerOutcome = ApprovalAnswerOutcome.Unknown
        transaction
            .run(projectId) { events ->
                // m5-31: read inside the transaction, so no answer lands before a deadline it was given after.
                val now = clock.now()
                val request = ApprovalLog.requests(events).firstOrNull { it.id == requestId && belongs(it) }
                val answer = ApprovalAnswer(approved, by, said, now)
                outcome =
                    when {
                        request == null -> ApprovalAnswerOutcome.Unknown
                        !request.pending -> ApprovalAnswerOutcome.AlreadyAnswered(request)
                        request.timedOut(now) -> ApprovalAnswerOutcome.Dismissed(request.copy(dismissal = answer))
                        else -> ApprovalAnswerOutcome.Answered(request.copy(answer = answer))
                    }
                when (val decided = outcome) {
                    is ApprovalAnswerOutcome.Answered -> answerEvents(decided.request, projectId, answer, via, dismissed = false)
                    is ApprovalAnswerOutcome.Dismissed -> answerEvents(decided.request, projectId, answer, via, dismissed = true)
                    else -> emptyList()
                }
            }.onFailure { return Result.failure(it) }
        return Result.success(outcome)
    }

    /**
     * Answers the request [requestId] of [projectId] as the guard model (m5-36), [approved] or denied with [reason], in
     * the same [transaction] as an operator's answer, so of the guard's answer and an operator's at once exactly one is
     * recorded: `approval_request_answered` by [ApprovalRequests.GUARD_BY] marked [ApprovalRequestAnswered.GUARD], with
     * no `human_touch`, since no human answered. [GuardAnswerKept.Recorded] when it was recorded; else nothing is
     * recorded, [GuardAnswerKept.TimedOut] when the request was still unanswered but its deadline passed (Loop-361), and
     * [GuardAnswerKept.Answered] when it was no longer pending. A failure is a store that could not be read or did not
     * record.
     */
    suspend fun answerAsGuard(
        projectId: ProjectId,
        requestId: String,
        approved: Boolean,
        reason: String,
    ): Result<GuardAnswerKept> {
        var kept = GuardAnswerKept.Answered
        transaction
            .run(projectId) { events ->
                val now = clock.now()
                val found = ApprovalLog.requests(events).firstOrNull { it.id == requestId }?.takeIf { it.pending }
                kept =
                    when {
                        found == null -> GuardAnswerKept.Answered
                        found.timedOut(now) -> GuardAnswerKept.TimedOut
                        else -> GuardAnswerKept.Recorded
                    }
                val request = found?.takeIf { kept == GuardAnswerKept.Recorded } ?: return@run emptyList()
                val data =
                    buildMap {
                        put(ApprovalRequestAnswered.REQUEST, request.id)
                        put(
                            ApprovalRequestAnswered.ANSWER,
                            if (approved) ApprovalRequestAnswered.APPROVED else ApprovalRequestAnswered.DENIED,
                        )
                        put(ApprovalRequestAnswered.BY, ApprovalRequests.GUARD_BY)
                        put(ApprovalRequestAnswered.GUARD, "true")
                        if (!approved) {
                            put(
                                ApprovalRequestAnswered.REASON,
                                PrintableText.cut(PrintableText.oneLine(reason), ApprovalRequests.REASON_MAX),
                            )
                        }
                    }
                listOf(ApprovalRequestAnswered.event(ts = now, projectId = projectId, data = data).of(request))
            }.onFailure { return Result.failure(it) }
        return Result.success(kept)
    }

    private fun answerEvents(
        request: ApprovalRequest,
        projectId: ProjectId,
        answer: ApprovalAnswer,
        via: Map<String, String>,
        dismissed: Boolean,
    ): List<RecordedEvent> {
        val now = answer.at
        val data =
            buildMap {
                put(ApprovalRequestAnswered.REQUEST, request.id)
                put(
                    ApprovalRequestAnswered.ANSWER,
                    if (answer.approved) ApprovalRequestAnswered.APPROVED else ApprovalRequestAnswered.DENIED,
                )
                put(ApprovalRequestAnswered.BY, answer.by)
                answer.reason?.let { put(ApprovalRequestAnswered.REASON, it) }
                if (dismissed) put(ApprovalRequestAnswered.DISMISSED, "true")
                putAll(via)
            }
        val answered = ApprovalRequestAnswered.event(ts = now, projectId = projectId, data = data)
        // A dismissal changes nothing for the issue, so it is no human touch (m5-31).
        if (dismissed) return listOf(answered.of(request))
        // An answer is a human touch, counted by the next ledger row of the issue (m2-19); the request was not.
        val touch = if (answer.approved) HumanTouch.APPROVE else HumanTouch.DENY
        return listOf(
            answered,
            HumanTouched.event(ts = now, projectId = projectId, data = mapOf(HumanTouched.TOUCH to touch)),
        ).map { it.of(request) }
    }
}

/** This event with the ids of [request]: its run, its issue and its attempt. */
internal fun RecordedEvent.of(request: ApprovalRequest): RecordedEvent =
    copy(runId = request.runId, issueId = request.issueId, issueIdentifier = request.identifier, attemptId = request.attemptId)
