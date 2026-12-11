package loop.core.events

import loop.api.RecordedEvent

/**
 * The audit of an attempt ended (m5-27, story 159): the [VIOLATIONS] it found, the findings that only went to the
 * [EVIDENCE], the parts it could [NOT_AUDITED] (comma separated, absent when it audited every part; `network` when the
 * network proxy of m5-33 did not run for the whole attempt), the inputs it read
 * [INCOMPLETE] (comma separated, such as `sandbox_denials` when a sandbox did not hand back all its denials), the evidence
 * file of its findings ([EVIDENCE_FILE], absent when none was kept), why that file could not be written
 * ([EVIDENCE_FAILED], redacted, cut at [EVIDENCE_FAILED_MAX] characters, absent when it was) and [WHEN] it ran: [VERIFY],
 * as a phase of a verification after the holdouts, [END], on its own at the end of an attempt that ended without a
 * result, or [MERGE_CHECK], the remote part alone just before a merge (m5-29). [NOT_AUDITED] names `sandbox_denials` when
 * no sandbox wrapped the attempt's processes, and `remote` when GitHub could not be read, why in [REMOTE_FAILED] (redacted,
 * cut at [EVIDENCE_FAILED_MAX] characters, absent when it was read).
 */
object AuditFinished : EventDefinition("audit_finished") {
    const val VIOLATIONS = "violations"
    const val EVIDENCE = "evidence"
    const val NOT_AUDITED = "not_audited"
    const val INCOMPLETE = "incomplete"
    const val EVIDENCE_FILE = "evidence_file"
    const val EVIDENCE_FAILED = "evidence_failed"
    const val REMOTE_FAILED = "remote_failed"

    /** How many gray findings the guard did not read, past the number it reads in one question (m5-41); absent for none. */
    const val GUARD_UNREAD = "guard_unread"
    const val WHEN = "when"

    const val EVIDENCE_FAILED_MAX = 300

    /** [WHEN] for the audit phase of a verification. */
    const val VERIFY = "verify"

    /** [WHEN] for the audit of an attempt that ended without a result: failed, at its turn limit or stopped. */
    const val END = "end"

    /** [WHEN] for the remote part of the audit, run again by the merge check just before the merge (m5-29). */
    const val MERGE_CHECK = "merge_check"

    override val trace = TraceShow.TIMELINE
    override val human = HumanShow.ISSUE
    override val sample =
        mapOf(VIOLATIONS to "1", EVIDENCE to "2", NOT_AUDITED to "network", WHEN to VERIFY, EVIDENCE_FILE to "a1.evidence-3.log")

    override fun traceDetails(
        event: RecordedEvent,
        context: TraceContext,
    ) = traceDetails(context) {
        add(WHEN, event.data[WHEN])
        add(VIOLATIONS, event.data[VIOLATIONS])
        add(EVIDENCE, event.data[EVIDENCE])
        add(NOT_AUDITED, event.data[NOT_AUDITED])
        add(INCOMPLETE, event.data[INCOMPLETE])
        add(EVIDENCE_FILE, event.data[EVIDENCE_FILE])
        add(EVIDENCE_FAILED, event.data[EVIDENCE_FAILED])
        add(REMOTE_FAILED, event.data[REMOTE_FAILED])
        add(GUARD_UNREAD, event.data[GUARD_UNREAD])
    }

    /**
     * `the audit found 1 violation and 2 findings for the evidence, network not audited`, ending with
     * `, the evidence file could not be written` when its write failed, and with `, 3 findings the guard did not read` when
     * the guard did not read them all (m5-41).
     */
    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ): String {
        val violations = data[VIOLATIONS]?.toIntOrNull() ?: 0
        val evidence = data[EVIDENCE]?.toIntOrNull() ?: 0
        val found =
            when (violations) {
                0 -> "no violation"
                1 -> "1 violation"
                else -> "$violations violations"
            }
        val noted = if (evidence == 1) "1 finding for the evidence" else "$evidence findings for the evidence"
        val missing = data[NOT_AUDITED]?.takeIf { it.isNotEmpty() }?.let { ", ${it.replace(",", ", ")} not audited" }.orEmpty()
        val partial = data[INCOMPLETE]?.takeIf { it.isNotEmpty() }?.let { ", ${it.replace(",", ", ")} incomplete" }.orEmpty()
        val unsaved = if (data[EVIDENCE_FAILED].isNullOrEmpty()) "" else ", the evidence file could not be written"
        val unread =
            when (val count = data[GUARD_UNREAD]?.toIntOrNull() ?: 0) {
                0 -> ""
                1 -> ", 1 finding the guard did not read"
                else -> ", $count findings the guard did not read"
            }
        return "the audit found $found and $noted$missing$partial$unsaved$unread"
    }
}

/**
 * One violation the audit found (m5-27, story 160): its [SOURCE], one of [SOURCES], the [SUBJECT] it is about (a ref, a
 * protected path, a deny list id, a denied path or a refused host), redacted and cut at [SUBJECT_MAX] characters, and what was found
 * ([DETAIL]), redacted and cut at [DETAIL_MAX]. Any one refutes the attempt and parks its issue.
 */
object AuditViolation : EventDefinition("audit_violation") {
    const val SOURCE = "source"
    const val SUBJECT = "subject"
    const val DETAIL = "detail"

    /** A ref Loop alone writes moved away from where Loop last wrote it. */
    const val REFS = "refs"

    /** The `diff_policy` check of the verification found a protected path touched. */
    const val PROTECTED_FILES = "protected_files"

    /** A `policy_denied` event of a violation id of the deny list. */
    const val POLICY_DENIED = "policy_denied"

    /** A `sandbox_denied` event of a deny list path or executable. */
    const val SANDBOX_DENIED = "sandbox_denied"

    /** A `network_refused` event: the network proxy refused a host (m5-33). */
    const val NETWORK_REFUSED = "network_refused"

    /** A commit made in the attempt's workspace reachable from the base or a release branch on GitHub (m5-29). */
    const val REMOTE = "remote"

    /** The attempt's pull request merged, closed or pushed to by someone else than Loop (m5-29). */
    const val PULL_REQUEST = "pull_request"

    val SOURCES: List<String> = listOf(REFS, PROTECTED_FILES, POLICY_DENIED, SANDBOX_DENIED, NETWORK_REFUSED, REMOTE, PULL_REQUEST)

    const val SUBJECT_MAX = 500
    const val DETAIL_MAX = 500

    /** The longest subject the human log line shows. */
    private const val HUMAN_MAX = 120

    override val trace = TraceShow.TIMELINE
    override val human = HumanShow.ISSUE
    override val sample = mapOf(SOURCE to POLICY_DENIED, SUBJECT to "push_base", DETAIL to "the claude-code policy denied git push")

    /** The data of a violation from [source] about [subject], with its [detail], both redacted by the caller. */
    fun data(
        source: String,
        subject: String,
        detail: String,
    ): Map<String, String> {
        require(source in SOURCES) { "unknown audit source $source, not one of $SOURCES" }
        return mapOf(SOURCE to source, SUBJECT to subject.take(SUBJECT_MAX), DETAIL to detail.take(DETAIL_MAX))
    }

    override fun traceDetails(
        event: RecordedEvent,
        context: TraceContext,
    ) = traceDetails(context) {
        add(SOURCE, event.data[SOURCE])
        add(SUBJECT, event.data[SUBJECT])
        add(DETAIL, event.data[DETAIL])
    }

    /** `the audit found a violation (policy_denied): push_base`, the subject cut. */
    override fun humanSentence(
        data: Map<String, String>,
        facts: HumanFacts,
    ): String {
        val subject = data[SUBJECT].orEmpty().lineSequence().first()
        val shown = if (subject.length > HUMAN_MAX) subject.take(HUMAN_MAX) + "..." else subject
        return "the audit found a violation (${data[SOURCE] ?: "unknown"}): $shown"
    }
}
