package loop.core.events

import loop.api.RecordedEvent

/**
 * m5-36: the guard [MODEL] judged a [SUBJECT] of [SUBJECT_KIND], a mid run approval request ([APPROVAL_REQUEST], its
 * id) or a finding of the audit ([AUDIT_FINDING], its source and subject), and Loop took [DECISION] for [REASON].
 *
 * For a request [DECISION] is [APPROVE], [DENY] or [ASK_HUMAN], or [NONE] when the store kept nothing of the guard's
 * answer since an operator answered first, the request's deadline passed or its attempt ended (Loop-361). For a finding
 * it is [VIOLATION] or [EVIDENCE]; a question that got no answer is one event whose [SUBJECT] counts its gray findings.
 * [ANSWER] is what the guard answered, absent when it gave no answer, failed or timed out, which Loop takes as
 * [ASK_HUMAN] for a request and leaves a finding as the audit found it. [IGNORED] says why Loop did not take the guard's
 * answer: an approval or a denial of a request no `risk: low` entry covers (a denial since m5-42), an answer that would
 * turn a violation into a pass, or an answer that came too late. [REASON] is the guard's own reason, redacted and cut at
 * [REASON_MAX] characters, or why it gave none. One event per decision.
 */
object GuardDecided : EventDefinition("guard_decided") {
    const val MODEL = "model"
    const val SUBJECT_KIND = "subject_kind"
    const val SUBJECT = "subject"
    const val ANSWER = "answer"
    const val DECISION = "decision"
    const val REASON = "reason"
    const val IGNORED = "ignored"

    const val APPROVAL_REQUEST = "approval_request"
    const val AUDIT_FINDING = "audit_finding"

    const val APPROVE = "approve"
    const val DENY = "deny"
    const val ASK_HUMAN = "ask_human"
    const val NONE = "none"
    const val VIOLATION = "violation"
    const val EVIDENCE = "evidence"

    /** The longest reason kept. */
    const val REASON_MAX = 500

    override val trace = TraceShow.TIMELINE
    override val human = HumanShow.ISSUE
    override val sample =
        mapOf(
            MODEL to "claude-haiku-4-5",
            SUBJECT_KIND to APPROVAL_REQUEST,
            SUBJECT to "3f9a1c2e",
            ANSWER to APPROVE,
            DECISION to APPROVE,
            REASON to "the offline test run is low risk and the agent needs it",
        )

    /** The fields of a decision, [answer] and [ignored] left out when null, [reason] cut at [REASON_MAX]. */
    fun data(
        model: String,
        subjectKind: String,
        subject: String,
        answer: String?,
        decision: String,
        reason: String,
        ignored: String? = null,
    ): Map<String, String> =
        buildMap {
            put(MODEL, model)
            put(SUBJECT_KIND, subjectKind)
            put(SUBJECT, subject)
            answer?.let { put(ANSWER, it) }
            put(DECISION, decision)
            put(REASON, PrintableText.cut(PrintableText.oneLine(reason), REASON_MAX))
            ignored?.let { put(IGNORED, it) }
        }

    override fun traceDetails(
        event: RecordedEvent,
        context: TraceContext,
    ) = traceDetails(context) {
        add(MODEL, event.data[MODEL])
        add(SUBJECT_KIND, event.data[SUBJECT_KIND])
        add(SUBJECT, event.data[SUBJECT])
        add(ANSWER, event.data[ANSWER])
        add(DECISION, event.data[DECISION])
        add(IGNORED, event.data[IGNORED])
        add(REASON, event.data[REASON])
    }

    /**
     * `the guard claude-haiku-4-5 decided approve for approval request 3f9a1c2e`, with `, its answer ignored` when it was;
     * `the guard claude-haiku-4-5 answered approve for approval request 3f9a1c2e, nothing taken` for [NONE].
     */
    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ): String {
        val what = if (data[SUBJECT_KIND] == AUDIT_FINDING) "audit finding" else "approval request"
        val ignored = if (data[IGNORED].isNullOrEmpty()) "" else ", its answer ignored"
        val guard = "the guard ${data[MODEL] ?: "model"}"
        val subject = "$what ${data[SUBJECT].orEmpty()}"
        if (data[DECISION] == NONE) return "$guard answered ${data[ANSWER] ?: "nothing"} for $subject, nothing taken"
        return "$guard decided ${data[DECISION] ?: "nothing"} for $subject$ignored"
    }
}
