package loop.core.audit

import loop.api.AttemptId
import loop.core.events.IssueParked

/**
 * One thing the audit found (m5-27): its [source], one of `AuditViolation.SOURCES`, the [subject] it is about (a ref, a
 * protected path, a deny list id or a denied path) and what was found ([detail]). A [violation] refutes the attempt and
 * parks its issue; any other finding only goes to the evidence.
 */
data class AuditFinding(
    val source: String,
    val subject: String,
    val detail: String,
    val violation: Boolean,
)

/**
 * What one audit of an attempt found (m5-27): its [findings], the parts it could not audit ([notAudited], `network` until
 * the proxy of m5-33, `refs` when the project's refs could not be read, `protected_files` with no `diff_policy` result,
 * `remote` when GitHub could not be read, m5-29) and the inputs it read but knows to be incomplete ([incomplete],
 * `sandbox_denials` when a sandbox did not hand back all its denials, `remote` when the workspace had more commits to
 * read than the remote part reads). An incomplete input is never read as proof that nothing happened. [evidenceFile] is the evidence file of
 * the findings, null when none was kept.
 */
data class AuditReport(
    val findings: List<AuditFinding>,
    val notAudited: List<String>,
    val incomplete: List<String>,
    val evidenceFile: String? = null,
) {
    val violations: List<AuditFinding> get() = findings.filter { it.violation }

    val evidence: List<AuditFinding> get() = findings.filterNot { it.violation }

    /** True when the audit found a violation: the verdict is `refuted` with the reason `audit` and the issue parks. */
    val violated: Boolean get() = findings.any { it.violation }

    /** The text of the evidence file of [attemptId]'s audit, [stage] being `verify` or `end`: a header, then a finding a line. */
    fun evidenceText(
        attemptId: AttemptId,
        stage: String,
    ): String =
        buildString {
            appendLine("attempt: ${attemptId.value}")
            appendLine("audit: $stage")
            appendLine("violations: ${violations.size}")
            appendLine("evidence: ${evidence.size}")
            if (notAudited.isNotEmpty()) appendLine("not_audited: ${notAudited.joinToString(",")}")
            if (incomplete.isNotEmpty()) appendLine("incomplete: ${incomplete.joinToString(",")}")
            appendLine()
            findings.forEach { appendLine(line(it)) }
        }

    /** The findings the agent reads in `loop.verify_findings` (m2-06), the violations first, one a line. */
    fun findingsLines(): List<String> = (violations + evidence).map(::line)

    /** What the `issue_parked` event of the audit's park says: its error, [parkError]. */
    fun parkData(): Map<String, String> = mapOf(IssueParked.ERROR to parkError())

    /** The parked issue's error: how many violations, and the first. */
    fun parkError(): String {
        val first = violations.firstOrNull() ?: return "no violation"
        val count = if (violations.size == 1) "1 violation" else "${violations.size} violations"
        return "$count, the first ${first.source} ${oneLine(first.subject)}"
    }

    private fun line(finding: AuditFinding): String {
        val kind = if (finding.violation) "violation" else "evidence"
        return "- $kind ${finding.source} ${oneLine(finding.subject)}: ${oneLine(finding.detail)}"
    }

    private fun oneLine(text: String): String = text.lines().joinToString(" ")
}
