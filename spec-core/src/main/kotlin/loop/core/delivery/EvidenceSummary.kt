package loop.core.delivery

import loop.core.sandbox.SandboxConfig
import loop.core.trackers.IssueIdDisplay
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds

/**
 * The evidence summary Loop posts on an issue whose verified result waits for approval (m2-24, plan 6.5
 * `comment: evidence_summary`): the attempt, the workspace fingerprint, each check that passed with its exit
 * code, duration and evidence file, and that an operator approves it. A holdout check (m2-14) says only that it passed. Built
 * from the verification's facts, never from the agent's words. The caller redacts the text before it writes it.
 */
object EvidenceSummary {
    private const val HUMAN = "human"

    /** A command is shown by its first line, cut to this many characters. */
    const val COMMAND_MAX = 200

    /**
     * One check run that passed: its [index], [command], [exitCode], duration, whether it passed on its [rerun],
     * its [evidence] file, and whether it is a [holdout].
     */
    data class Check(
        val index: Int,
        val command: String,
        val exitCode: Int?,
        val durationMs: Long,
        val rerun: Boolean,
        val evidence: String?,
        val holdout: Boolean = false,
    )

    /**
     * The summary of the verified result of [attemptId] on [identifier], waiting to move to [to]. [notes] are lines on
     * the delivery shown before the approval line (m4-22), and [policy] names the delivery policy that waits, `auto`
     * when an attach delivery fell back to the approval. [location], built by the other [location], says where the result is
     * (Loop-513). [approveAs], from the other [approveAs], is the issue in the command that approves it, null to name none.
     * [unproved] are the acceptance criteria that no check proves, named for the operator to judge.
     */
    fun text(
        identifier: String,
        attemptId: String,
        to: String,
        fingerprint: String,
        checks: List<Check>,
        notes: List<String> = emptyList(),
        policy: String = HUMAN,
        location: String? = null,
        approveAs: String? = null,
        unproved: UnprovedCriteria = UnprovedCriteria.NONE,
    ): String =
        buildString {
            appendLine("Loop verified the result of attempt ${attemptId.take(SHORT_ID)}: ${unproved.checksPassed}.")
            appendLine()
            appendLine("Fingerprint: $fingerprint")
            appendLine("Checks:")
            lines(checks).forEach { appendLine(it) }
            appendLine()
            unproved.comment().takeIf { it.isNotEmpty() }?.let { criteria ->
                appendLine("For you to judge:")
                criteria.forEach { appendLine(it) }
                appendLine()
            }
            notes.forEach { appendLine(it) }
            location?.let { appendLine(it) }
            appendLine("The delivery policy is $policy: $identifier moves to $to once an operator approves it.")
            approveAs?.let { appendLine(approveLine(it)) }
            append("`loop show $attemptId --evidence --check <n>` prints the evidence of check n.")
        }

    /** How an operator approves the issue [approveAs], in a comment on it. */
    fun approveLine(approveAs: String): String =
        "To approve it, run `loop approve $approveAs` in the project folder on the machine where Loop runs."

    /**
     * The issue as `loop approve` takes it, as [display] shows it, for a comment that names the command. Null without a
     * [sandbox]: an agent reads the comments of its issue (m2-24), and only the sandbox, which closes `LOOP_HOME` and its
     * store to it, stops one that unsets `LOOP_ATTEMPT_ID` to approve its own result.
     */
    fun approveAs(
        sandbox: SandboxConfig?,
        display: IssueIdDisplay,
        issueId: String,
        identifier: String,
    ): String? = if (sandbox == null || sandbox.none) null else display.name(issueId, identifier)

    /**
     * Where the verified result of the workspace [key] under [root] is (Loop-513): the branch `loop/<key>` and the
     * workspace, only the workspace for a [plain] kind, which has no git. Null under [pullRequest] delivery, whose pull
     * request shows the work. The human delivery leaves the branch unpushed, so this sentence is all that says where it is.
     */
    fun location(
        root: Path,
        key: String,
        plain: Boolean,
        pullRequest: Boolean,
    ): String? {
        if (pullRequest) return null
        return location(root.resolve(key), PullRequestDelivery.branch(key).takeUnless { plain })
    }

    /** The sentence that names the [workspace] of a result, and its [branch] when it has one. */
    fun location(
        workspace: Path,
        branch: String?,
    ): String =
        if (branch == null) {
            "The result is in the workspace $workspace."
        } else {
            "The result is on the branch $branch in the workspace $workspace."
        }

    /** One line per check, as the summary and the pull request body show them (m2-25), stored with an approval wait. */
    fun lines(checks: List<Check>): List<String> = checks.map(::line)

    /**
     * The body of the pull request that delivers the verified result of [attemptId] on [identifier] (m2-25): the
     * verdict, the [fingerprint], each check line as [lines] wrote it, the judgment calls left to a human, [unproved],
     * and the issue [link]. Built from the verification's facts, never from the agent's result file or words. The
     * caller redacts it.
     */
    fun pullRequestBody(
        identifier: String,
        attemptId: String?,
        fingerprint: String,
        checks: List<String>,
        unproved: UnprovedCriteria,
        link: String,
    ): String =
        buildString {
            val attempt = attemptId?.let { " of attempt ${it.take(SHORT_ID)}" }.orEmpty()
            appendLine("Loop verified the result$attempt for $identifier: ${unproved.checksPassed}.")
            appendLine()
            appendLine("Verdict: verified")
            appendLine("Fingerprint: $fingerprint")
            appendLine("Checks:")
            checks.forEach { appendLine(it) }
            judgmentCalls(unproved).forEach { appendLine(it) }
            appendLine()
            append(link)
        }

    /**
     * The number of the judgment calls left to a human, then each of [unproved]. A blank line comes before a list of them, or
     * Markdown would add them to the list of the checks that passed.
     */
    internal fun judgmentCalls(unproved: UnprovedCriteria): List<String> {
        val criteria = unproved.comment()
        return listOfNotNull("".takeIf { criteria.isNotEmpty() }, "Judgment calls left to a human: ${unproved.count}") + criteria
    }

    private fun line(check: Check): String {
        if (check.holdout) return "- hidden check ${check.index}: passed"
        val command =
            check.command
                .lineSequence()
                .first()
                .take(COMMAND_MAX)
        val how = if (check.rerun) "passed on its rerun" else "passed"
        val exit = check.exitCode?.let { " with exit code $it" }.orEmpty()
        val evidence = check.evidence?.let { "evidence $it" } ?: "no evidence saved"
        return "- check ${check.index}, $command: $how$exit in ${check.durationMs.milliseconds}, $evidence"
    }

    private const val SHORT_ID = 8
}
