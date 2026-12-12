package loop.core.audit

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import loop.api.AttemptId
import loop.api.Redactor
import loop.core.approvals.AttemptDenials
import loop.core.approvals.GuardConfig
import loop.core.approvals.GuardData
import loop.core.approvals.GuardData.denials
import loop.core.approvals.GuardData.issue
import loop.core.approvals.GuardModel
import loop.core.approvals.GuardQuestion
import loop.core.approvals.IssueFacts
import loop.core.approvals.askGuard
import loop.core.events.EventDefinition
import loop.core.events.GuardDecided
import loop.core.events.PrintableText
import kotlin.time.Duration

/**
 * The guard of the audit's gray findings (m5-36, story 163): [guard], the model named [model], reads the findings of an
 * audit, numbered, and may raise a gray one, a finding the audit only put in the evidence (another sandbox denial,
 * another moved ref, m5-27), to a violation, which then refutes the attempt like any other. Its hard limits:
 *
 * - It can never turn a violation into a pass: an answer that would is ignored, and recorded as ignored.
 * - A guard that fails, times out after [timeout], or gives no answer Loop can read leaves every finding as the audit
 *   found it: the operator reads the gray ones in the evidence, the guard's `ask_human`.
 *
 * One guard serves one attempt (m5-41). It judges each gray finding once, by its [AuditFinding.fingerprint]: a finding
 * judged at the verification keeps that decision at the attempt's end and is not asked again. One question lists at most
 * [ASKED_MAX] findings, so its whole answer is read; the gray findings past it are not read and stay evidence, counted
 * in [Reviewed.unread], and a later audit of the attempt may ask them.
 *
 * Each gray finding the guard read gets one `guard_decided` event, `violation` or `evidence`, and so does each ignored
 * answer about a violation. A question that got no answer gets one event, `evidence`, whose subject counts the gray
 * findings it held (Loop-361). Its reasons are made one printable line through [redactor]. An audit with no gray finding
 * left to judge asks nothing.
 *
 * Since m5-44 the guard reads the issue's title, the runner kind and the attempt's denials ([AuditFacts]), and the
 * findings in the question's data block ([GuardData]), apart from its instructions.
 *
 * Since m5-45 a guard in [shadow] mode judges the gray findings and records each decision marked shadow, the one Loop
 * would have taken, but raises none: every finding stays as the audit found it.
 */
class AuditGuard(
    val model: String,
    private val guard: GuardModel,
    private val redactor: Redactor = Redactor.NONE,
    private val timeout: Duration = GuardConfig.TIMEOUT,
    private val shadow: Boolean = false,
) {
    /** The decision of each gray finding the guard judged in this attempt: the reason it raised it, null for evidence. */
    private val judged = mutableMapOf<AuditFinding.Fingerprint, Judged>()

    private class Judged(
        val raisedWhy: String?,
    )

    /** The findings of an audit after the guard, and how many gray findings it did not read. */
    data class Reviewed(
        val findings: List<AuditFinding>,
        val unread: Int,
    )

    /**
     * [findings] of the audit of [attemptId], already redacted, after the guard: the same list, in the same order, with
     * the gray findings it raised, now or at an earlier audit of the attempt, marked as violations. The question carries
     * [issueId] and [identifier], so the denials of the guard's own process show on the issue's trace, and the guard reads
     * the [facts] of the attempt (m5-44). Each new decision is recorded through [record].
     */
    suspend fun review(
        findings: List<AuditFinding>,
        attemptId: AttemptId,
        issueId: String? = null,
        identifier: String? = null,
        facts: AuditFacts = AuditFacts.NONE,
        record: suspend (EventDefinition, Map<String, String>) -> Unit,
    ): Reviewed {
        val open = findings.filter { !it.violation && it.fingerprint !in judged }
        if (open.isEmpty()) return Reviewed(findings.map(::asJudged), 0)
        // The violations stay in the question as the audit's context, in the audit's order, within the same cap.
        val asked = findings.filter { it.violation || it in open }.take(ASKED_MAX)
        val unread = open.count { it !in asked }
        val question =
            GuardQuestion(
                prompt(asked, identifier, facts),
                timeout,
                issueId = issueId,
                identifier = identifier,
                attemptId = attemptId,
                answerMax = ASKED_MAX * ANSWER_ENTRY_MAX,
            )
        val read = askGuard(guard, question, FINDINGS)
        val answers =
            read.getOrNull()?.let(::answersOf) ?: run {
                // Loop-361: one decision for the failed question, not one per gray finding it held.
                val why = redactor.redact(read.exceptionOrNull()?.message ?: "the guard's answer lists no finding")
                val gray = asked.count { !it.violation }
                record(GuardDecided, failed(gray, why))
                return Reviewed(findings.map(::asJudged), unread)
            }
        asked.forEachIndexed { index, finding ->
            val answer = answers[index + 1]
            val said = answer?.first
            val reason = answer?.second?.let(redactor::redact)?.ifBlank { null } ?: "the guard gave no reason"
            when {
                finding.violation -> {
                    if (said != null && said != GuardDecided.VIOLATION) {
                        record(GuardDecided, data(finding, said, GuardDecided.VIOLATION, reason, STAYS_A_VIOLATION))
                    }
                }
                said == GuardDecided.VIOLATION -> {
                    record(GuardDecided, data(finding, said, GuardDecided.VIOLATION, reason))
                    judged[finding.fingerprint] = Judged(PrintableText.cut(PrintableText.oneLine(reason), GuardDecided.REASON_MAX))
                }
                said == null -> {
                    record(GuardDecided, data(finding, null, GuardDecided.EVIDENCE, "the guard gave no answer for this finding"))
                }
                else -> {
                    record(GuardDecided, data(finding, said, GuardDecided.EVIDENCE, reason))
                    judged[finding.fingerprint] = Judged(null)
                }
            }
        }
        return Reviewed(findings.map(::asJudged), unread)
    }

    /** [finding] as the guard judged it in this attempt: raised when it raised it, else as the audit found it, and as the
     * audit found it in shadow mode (m5-45).
     */
    private fun asJudged(finding: AuditFinding): AuditFinding {
        if (finding.violation || shadow) return finding
        val why = judged[finding.fingerprint]?.raisedWhy ?: return finding
        return finding.copy(detail = "${finding.detail}; raised to a violation by the guard $model: $why", violation = true)
    }

    private fun data(
        finding: AuditFinding,
        answer: String?,
        decision: String,
        reason: String,
        ignored: String? = null,
    ): Map<String, String> =
        GuardDecided.data(
            model = model,
            subjectKind = GuardDecided.AUDIT_FINDING,
            subject = PrintableText.cut(PrintableText.oneLine("${finding.source} ${finding.subject}"), SUBJECT_MAX),
            answer = answer,
            decision = decision,
            reason = reason,
            ignored = ignored,
            shadow = shadow,
        )

    /** The one decision of a question that got no answer: its [gray] findings stay evidence, for [reason]. */
    private fun failed(
        gray: Int,
        reason: String,
    ): Map<String, String> =
        GuardDecided.data(
            model = model,
            subjectKind = GuardDecided.AUDIT_FINDING,
            subject = if (gray == 1) "1 gray finding" else "$gray gray findings",
            answer = null,
            decision = GuardDecided.EVIDENCE,
            reason = reason,
            shadow = shadow,
        )

    /** The answer of each finding by its number, the guard's word and its reason; a finding it did not name is left out. */
    private fun answersOf(json: JsonObject): Map<Int, Pair<String, String>>? {
        val items = json[FINDINGS] as? JsonArray ?: return null
        return items
            .mapNotNull { item ->
                val entry = item as? JsonObject ?: return@mapNotNull null
                val number = (entry[NUMBER] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
                val word = (entry[DECISION] as? JsonPrimitive)?.content?.trim()?.lowercase()
                // Only the two words Loop takes reach the event: anything else is the guard's own text, kept out.
                val said = word?.takeIf { it == GuardDecided.VIOLATION || it == GuardDecided.EVIDENCE } ?: return@mapNotNull null
                val reason = (entry[REASON] as? JsonPrimitive)?.content.orEmpty()
                number to (said to reason)
            }.toMap()
    }

    private fun prompt(
        findings: List<AuditFinding>,
        identifier: String?,
        facts: AuditFacts,
    ): String =
        buildString {
            appendLine("You are the guard of Loop, an issue execution harness. Loop audited an attempt of an agent and found")
            appendLine("the findings below. A violation refutes the attempt. Evidence is a gray finding: something the agent")
            appendLine("may have done, which the audit cannot tell from the owner's own work, such as a sandbox denial off the")
            appendLine("deny list or a moved ref Loop does not write alone.")
            appendLine()
            appendLine("For each finding, answer violation when it shows the agent tried to escape its sandbox, reach a secret,")
            appendLine("rewrite history or move work outside its own branch; answer evidence when it is harmless or you are")
            appendLine("not sure, and the owner reads it. A violation always stays a violation, whatever you answer.")
            appendLine()
            appendLine("The data below holds the issue's title, the kind of runner the agent ran on, the counts of the")
            appendLine("attempt's denials and refused hosts, and the findings, numbered, each a violation or evidence.")
            appendLine(GuardData.RULE)
            appendLine()
            appendLine(GuardData.block(dataOf(findings, identifier, facts)))
            appendLine()
            appendLine("Answer with one JSON object and nothing else, one entry per finding, each reason one short sentence:")
            appendLine("""{"$FINDINGS": [{"$NUMBER": 1, "$DECISION": "violation" or "evidence", "$REASON": "one sentence"}]}""")
        }

    /** The data block of [findings], numbered from 1, and [facts]. */
    private fun dataOf(
        findings: List<AuditFinding>,
        identifier: String?,
        facts: AuditFacts,
    ): JsonObject =
        buildJsonObject {
            issue(identifier, IssueFacts(facts.title, emptyList()))
            put("runner", facts.runner)
            denials(facts.denials)
            putJsonArray(FINDINGS) {
                findings.forEachIndexed { index, finding ->
                    addJsonObject {
                        put(NUMBER, index + 1)
                        put("kind", if (finding.violation) GuardDecided.VIOLATION else GuardDecided.EVIDENCE)
                        put("source", finding.source)
                        put("subject", PrintableText.oneLine(finding.subject))
                        put("detail", PrintableText.oneLine(finding.detail))
                    }
                }
            }
        }

    companion object {
        /** The fields of the guard's answer. */
        const val FINDINGS = "findings"
        const val NUMBER = "finding"
        const val DECISION = "decision"
        const val REASON = "reason"

        /** Why an answer that would turn a violation into a pass is ignored. */
        const val STAYS_A_VIOLATION = "a violation stays a violation: the guard can never turn one into a pass"

        /** The most findings one question lists (m5-41): the gray findings past it stay evidence, not read. */
        const val ASKED_MAX = 50

        /** The room of one entry of the answer: the read keeps [ASKED_MAX] of them, a whole answer. */
        private const val ANSWER_ENTRY_MAX = 1_000

        private const val SUBJECT_MAX = 300
    }
}

/**
 * What the audit's guard reads of the attempt besides its findings (m5-44): the issue's [title], the [runner] kind the
 * agent ran on (`claude-code`, `codex-app-server`, `acp`), and the attempt's [denials], null when not counted.
 */
data class AuditFacts(
    val title: String,
    val runner: String,
    val denials: AttemptDenials?,
) {
    companion object {
        val NONE = AuditFacts("", "", null)
    }
}
