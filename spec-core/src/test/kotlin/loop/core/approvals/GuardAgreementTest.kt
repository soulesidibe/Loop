package loop.core.approvals

import loop.api.AttemptId
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.core.events.ApprovalRequestAnswered
import loop.core.events.ApprovalRequestedMidRun
import loop.core.events.GuardDecided
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * m5-45: how often the guard's answer matched the operator's, read from recorded events: for each request the operator
 * answered, the guard's own answer against the operator's, and for the gray findings how many the guard raised, shadow
 * and enforce apart.
 */
class GuardAgreementTest {
    private val project = ProjectId("project-1")
    private var at = Instant.parse("2026-12-12T10:00:00Z")

    private fun event(
        kind: String,
        data: Map<String, String>,
    ): RecordedEvent {
        at += 1.minutes
        return RecordedEvent(
            ts = at,
            projectId = project,
            kind = kind,
            issueId = "default:t-1",
            issueIdentifier = "t-1",
            attemptId = AttemptId("attempt-1"),
            data = data,
        )
    }

    private fun requested(id: String) =
        event(
            ApprovalRequestedMidRun.name,
            mapOf(
                ApprovalRequestedMidRun.REQUEST to id,
                ApprovalRequestedMidRun.ACTION_KIND to ApprovalRequestedMidRun.COMMAND,
                ApprovalRequestedMidRun.ACTION to "make $id",
                ApprovalRequestedMidRun.REASON to "to deliver",
            ),
        )

    private fun decided(
        id: String,
        answer: String?,
        shadow: Boolean,
        kind: String = GuardDecided.APPROVAL_REQUEST,
    ) = event(
        GuardDecided.name,
        GuardDecided.data(
            model = "claude-haiku-4-5",
            subjectKind = kind,
            subject = id,
            answer = answer,
            decision = answer ?: GuardDecided.ASK_HUMAN,
            reason = "a reason",
            shadow = shadow,
        ),
    )

    private fun answered(
        id: String,
        approved: Boolean,
        guard: Boolean = false,
        dismissed: Boolean = false,
    ) = event(
        ApprovalRequestAnswered.name,
        buildMap {
            put(ApprovalRequestAnswered.REQUEST, id)
            put(ApprovalRequestAnswered.ANSWER, if (approved) ApprovalRequestAnswered.APPROVED else ApprovalRequestAnswered.DENIED)
            put(ApprovalRequestAnswered.BY, if (guard) ApprovalRequests.GUARD_BY else "owner")
            if (guard) put(ApprovalRequestAnswered.GUARD, "true")
            if (dismissed) put(ApprovalRequestAnswered.DISMISSED, "true")
        },
    )

    /** A request [id] the guard answered [guard] in [shadow] or enforce, then the operator [approved] or denied. */
    private fun pair(
        id: String,
        guard: String?,
        approved: Boolean,
        shadow: Boolean,
    ) = listOf(requested(id), decided(id, guard, shadow), answered(id, approved))

    @Test
    fun `agreement counts the guard's answers against the operator's, shadow and enforce apart`() {
        val events =
            pair("s1", GuardDecided.APPROVE, approved = true, shadow = true) +
                pair("s2", GuardDecided.APPROVE, approved = false, shadow = true) +
                pair("s3", GuardDecided.DENY, approved = true, shadow = true) +
                pair("s4", GuardDecided.DENY, approved = false, shadow = true) +
                pair("s5", GuardDecided.ASK_HUMAN, approved = true, shadow = true) +
                pair("s6", null, approved = false, shadow = true) +
                pair("e1", GuardDecided.APPROVE, approved = false, shadow = false) +
                pair("e2", GuardDecided.DENY, approved = false, shadow = false) +
                // The guard answered it alone: no operator answer to compare.
                listOf(requested("e3"), answered("e3", approved = true, guard = true), decided("e3", GuardDecided.APPROVE, false)) +
                // Nobody answered in time, a dismissal: left out.
                listOf(requested("e4"), decided("e4", GuardDecided.DENY, false), answered("e4", approved = false, dismissed = true)) +
                // Still pending: left out.
                listOf(requested("e5"), decided("e5", GuardDecided.ASK_HUMAN, false)) +
                listOf(
                    decided("sandbox_denied /a", GuardDecided.VIOLATION, true, GuardDecided.AUDIT_FINDING),
                    decided("sandbox_denied /b", GuardDecided.EVIDENCE, true, GuardDecided.AUDIT_FINDING),
                    decided("refs refs/heads/x", GuardDecided.VIOLATION, false, GuardDecided.AUDIT_FINDING),
                    decided("refs refs/heads/y", GuardDecided.EVIDENCE, false, GuardDecided.AUDIT_FINDING),
                    // Loop-361: no answer judged nothing, a finding left out of the answer or a failed question.
                    decided("refs refs/heads/z", null, false, GuardDecided.AUDIT_FINDING),
                    decided("3 gray findings", null, true, GuardDecided.AUDIT_FINDING),
                )

        val agreement = GuardAgreement.of(events)

        assertEquals(
            GuardAgreement.Requests(answered = 6, agreed = 2, approvedDenied = 1, deniedApproved = 1, askedHuman = 2),
            agreement.requests.getValue(GuardMode.Shadow),
        )
        assertEquals(
            GuardAgreement.Requests(answered = 2, agreed = 1, approvedDenied = 1, deniedApproved = 0, askedHuman = 0),
            agreement.requests.getValue(GuardMode.Enforce),
        )
        assertEquals(GuardAgreement.Findings(judged = 2, raised = 1), agreement.findings.getValue(GuardMode.Shadow))
        assertEquals(GuardAgreement.Findings(judged = 2, raised = 1), agreement.findings.getValue(GuardMode.Enforce))
    }

    @Test
    fun `a guard_decided recorded before m5-45, with no mode, counts as enforce, and no decision is no agreement`() {
        val old =
            listOf(
                requested("r1"),
                event(
                    GuardDecided.name,
                    mapOf(
                        GuardDecided.MODEL to "claude-haiku-4-5",
                        GuardDecided.SUBJECT_KIND to GuardDecided.APPROVAL_REQUEST,
                        GuardDecided.SUBJECT to "r1",
                        GuardDecided.ANSWER to GuardDecided.DENY,
                        GuardDecided.DECISION to GuardDecided.ASK_HUMAN,
                        GuardDecided.REASON to "advice",
                    ),
                ),
                answered("r1", approved = true),
            )

        val agreement = GuardAgreement.of(old)

        assertEquals(1, agreement.requests.getValue(GuardMode.Enforce).deniedApproved)
        assertEquals(emptyMap(), agreement.requests.filterKeys { it == GuardMode.Shadow })
        assertEquals(true, GuardAgreement.of(listOf(requested("r2"), answered("r2", approved = true))).empty)
    }
}
