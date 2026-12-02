package loop.core.approvals

import loop.api.HumanTouch
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.core.events.ApprovalRequestAnswered
import loop.core.events.HumanTouched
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

    /** No request of that id for that issue: nothing changed. */
    data object Unknown : ApprovalAnswerOutcome
}

/**
 * The human side of a mid run approval request (m5-30): `loop approve <issue> --request <id>` and
 * `loop deny <issue> --request <id> [reason]`. An answer records `approval_request_answered` then a `human_touch` of
 * `approve` or `deny`, both in one [transaction] with the check that the request is still pending, so of two answers at
 * once, an approval and a denial from two shells, exactly one is recorded and the other is told the request was
 * already answered. A request is not a human touch until it is answered.
 */
class RequestAnswers(
    private val transaction: ApprovalTransaction,
    private val clock: Clock,
) {
    /**
     * Answers the request [requestId] of [projectId], [approved] or denied, as [by], with the [reason] of a denial,
     * already redacted, when [belongs] holds for it, the issue the operator named. A failure is a store that could not
     * be read or did not record the answer; then nothing is recorded.
     */
    suspend fun answer(
        projectId: ProjectId,
        requestId: String,
        approved: Boolean,
        by: String,
        reason: String?,
        belongs: (ApprovalRequest) -> Boolean,
    ): Result<ApprovalAnswerOutcome> {
        val now = clock.now()
        val said = reason?.trim()?.takeIf { it.isNotEmpty() }?.take(ApprovalRequests.REASON_MAX)
        var outcome: ApprovalAnswerOutcome = ApprovalAnswerOutcome.Unknown
        transaction
            .run(projectId) { events ->
                val request = ApprovalLog.requests(events).firstOrNull { it.id == requestId && belongs(it) }
                outcome =
                    when {
                        request == null -> ApprovalAnswerOutcome.Unknown
                        !request.pending -> ApprovalAnswerOutcome.AlreadyAnswered(request)
                        else -> ApprovalAnswerOutcome.Answered(request.copy(answer = ApprovalAnswer(approved, by, said, now)))
                    }
                val answered = outcome as? ApprovalAnswerOutcome.Answered ?: return@run emptyList()
                answerEvents(answered.request, projectId, approved, by, said)
            }.onFailure { return Result.failure(it) }
        return Result.success(outcome)
    }

    private fun answerEvents(
        request: ApprovalRequest,
        projectId: ProjectId,
        approved: Boolean,
        by: String,
        said: String?,
    ): List<RecordedEvent> {
        val now = request.answer?.at ?: clock.now()
        val data =
            buildMap {
                put(ApprovalRequestAnswered.REQUEST, request.id)
                put(ApprovalRequestAnswered.ANSWER, if (approved) ApprovalRequestAnswered.APPROVED else ApprovalRequestAnswered.DENIED)
                put(ApprovalRequestAnswered.BY, by)
                said?.let { put(ApprovalRequestAnswered.REASON, it) }
            }
        // An answer is a human touch, counted by the next ledger row of the issue (m2-19); the request was not.
        val touch = if (approved) HumanTouch.APPROVE else HumanTouch.DENY
        return listOf(
            ApprovalRequestAnswered.event(ts = now, projectId = projectId, data = data),
            HumanTouched.event(ts = now, projectId = projectId, data = mapOf(HumanTouched.TOUCH to touch)),
        ).map { it.of(request) }
    }
}

/** This event with the ids of [request]: its run, its issue and its attempt. */
internal fun RecordedEvent.of(request: ApprovalRequest): RecordedEvent =
    copy(runId = request.runId, issueId = request.issueId, issueIdentifier = request.identifier, attemptId = request.attemptId)
