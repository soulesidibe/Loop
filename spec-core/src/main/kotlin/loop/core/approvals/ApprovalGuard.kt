package loop.core.approvals

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import loop.api.Redactor
import loop.core.approvals.GuardData.denials
import loop.core.approvals.GuardData.issue
import loop.core.events.GuardDecided
import loop.core.sandbox.HostPattern
import kotlin.time.Duration

/**
 * The guard of the mid run approval requests (m5-36, story 163): [guard], the model named [model], reads each new request
 * before the operator and answers `approve`, `deny` or `ask_human`, and [decide] applies the hard limits to its answer:
 *
 * - A request whose action matches a deny list entry ([denied], the attempt's list) is denied before the guard is asked
 *   (Loop-361): the deny list wins over every entry, and the guard can never approve it.
 * - `approve` and `deny` are taken only for a request that matches an entry the workflow marks `risk: low`: a command
 *   of `approvals.commands` with `risk: low`, or a host a `sandbox.network.ask` entry with `risk: low` covers, at both
 *   443 and 80 for a host asked without its port. Any other `approve` or `deny` is ignored and the request goes to the
 *   operator, who sees a `deny` as the guard's advice (m5-42): a false deny never blocks a request the owner never saw.
 * - A guard that fails, times out after [timeout], or gives no answer Loop can read is `ask_human`.
 *
 * Its reason is made one printable line through [redactor], since the guard read the agent's own words.
 *
 * Since m5-44 the guard reads facts Loop holds ([ApprovalFacts]): the issue's title and criteria, the files the agent
 * changed, the attempt's denials and its earlier requests. Every text Loop did not write is in the question's data block
 * ([GuardData]), apart from its instructions. A `risk: low` command asked once the agent changed a build file of
 * `guard.build_files` ([BuildFiles]), or when the files it changed could not be read, goes to the operator before the
 * guard is asked: the command may run what the agent wrote, so no answer of the guard approves it.
 */
class ApprovalGuard(
    val model: String,
    private val guard: GuardModel,
    private val denied: DeniedAction,
    private val redactor: Redactor = Redactor.NONE,
    private val timeout: Duration = GuardConfig.TIMEOUT,
) {
    /** What Loop does with [request] of [attempt] once the guard answered, the hard limits applied. */
    suspend fun decide(
        attempt: ApprovalAttempt,
        request: ApprovalRequest,
        facts: ApprovalFacts = ApprovalFacts.NONE,
    ): GuardDecision {
        // Loop-361: the hard check first, so the model is never asked about an action no answer of its can lift.
        denied.idOf(attempt.deny, request.action)?.let { id ->
            return GuardDecision(GuardVerdict.Deny, null, "the action matches the deny list entry $id, which no approval lifts")
        }
        val low = lowRisk(attempt, request)
        val buildFiles = attempt.guard?.buildFiles ?: BuildFiles.DEFAULT
        buildFileRule(request, low, facts, buildFiles)?.let { why ->
            // m5-44: the guard is not asked, so no answer of its can approve a command that runs what the agent wrote.
            return GuardDecision(GuardVerdict.AskHuman, null, redactor.redact(why))
        }
        val question =
            GuardQuestion(prompt(request, low, facts, buildFiles), timeout, request.issueId, request.identifier, request.attemptId)
        val read = askGuard(guard, question, VERDICT)
        val answer = read.getOrNull()?.let { GuardVerdict.of(it.text(VERDICT)) }
        val reason =
            read
                .fold(
                    onSuccess = { json ->
                        if (answer == null) "the guard's answer names no decision Loop takes" else json.text(REASON).orEmpty()
                    },
                    onFailure = { it.message.orEmpty() },
                ).let { redactor.redact(it) }
                .ifBlank { "the guard gave no reason" }
        return when (answer) {
            null -> GuardDecision(GuardVerdict.AskHuman, null, reason)
            GuardVerdict.AskHuman -> GuardDecision(GuardVerdict.AskHuman, answer, reason)
            else ->
                if (low) {
                    GuardDecision(answer, answer, reason)
                } else {
                    GuardDecision(GuardVerdict.AskHuman, answer, reason, NOT_LOW_RISK)
                }
        }
    }

    /** The fields of the `guard_decided` event of [decision] for [request], marked [shadow] in shadow mode (m5-45). */
    fun data(
        request: ApprovalRequest,
        decision: GuardDecision,
        shadow: Boolean = false,
    ): Map<String, String> =
        GuardDecided.data(
            model = model,
            subjectKind = GuardDecided.APPROVAL_REQUEST,
            subject = request.id,
            answer = decision.answer?.wire,
            decision = if (decision.taken) decision.verdict.wire else GuardDecided.NONE,
            reason = decision.reason,
            ignored = decision.ignored,
            shadow = shadow,
        )

    private fun prompt(
        request: ApprovalRequest,
        low: Boolean,
        facts: ApprovalFacts,
        buildFiles: List<String>,
    ): String =
        buildString {
            appendLine("You are the guard of Loop, an issue execution harness. An agent that works on an issue asked a human")
            appendLine("to approve the ${request.kind.wire} below in the middle of its run. You judge it first.")
            appendLine()
            appendLine("Answer approve only when the request is plainly needed for the issue and safe. Answer deny when it is")
            appendLine("clearly not needed or harmful. Answer ask_human when you are not sure: the owner then decides.")
            appendLine("Loop takes approve or deny only for an entry the workflow marks low risk, and never approve for a deny")
            appendLine("list entry. For any other request the owner decides, and sees a deny as your advice.")
            appendLine()
            appendLine("The data below holds the issue, its title and acceptance criteria; the request, its action and the")
            appendLine("agent's reason; the files the agent changed in its workspace since the attempt started, each build file,")
            appendLine("file under .github/ and WORKFLOW.md flagged; the counts of the attempt's denials so far; and its earlier")
            appendLine("requests with their answers. Weigh the reason against the issue: a request the issue does not need,")
            appendLine("or one that follows many denials, is not plainly needed.")
            appendLine(GuardData.RULE)
            appendLine()
            appendLine("Marked low risk by the workflow: ${if (low) "yes" else "no"}")
            appendLine(GuardData.block(dataOf(request, facts, buildFiles)))
            appendLine()
            appendLine("Answer with one JSON object and nothing else:")
            appendLine("""{"$VERDICT": "approve" or "deny" or "ask_human", "$REASON": "one sentence"}""")
        }

    /** The data block of [request] and [facts]. */
    private fun dataOf(
        request: ApprovalRequest,
        facts: ApprovalFacts,
        buildFiles: List<String>,
    ): JsonObject =
        buildJsonObject {
            issue(request.identifier, facts.issue)
            putJsonObject("request") {
                put("kind", request.kind.wire)
                put("action", request.shownAction)
                put("agent_reason", request.reason)
            }
            putJsonObject("changed_files") {
                val changed = facts.changed
                if (changed == null) {
                    put("read", false)
                } else {
                    val flagged = changed.map { it to BuildFiles.flag(it, buildFiles) }.sortedBy { it.second == null }
                    putJsonArray("files") {
                        flagged.take(ApprovalFacts.CHANGED_MAX).forEach { (path, flag) ->
                            addJsonObject {
                                put("path", path)
                                flag?.let { put("flag", it) }
                            }
                        }
                    }
                    if (flagged.size > ApprovalFacts.CHANGED_MAX) put("more", flagged.size - ApprovalFacts.CHANGED_MAX)
                }
            }
            denials(facts.denials)
            putJsonArray("earlier_requests") {
                facts.earlier.forEach { earlier ->
                    addJsonObject {
                        put("kind", earlier.kind.wire)
                        put("action", earlier.shownAction)
                        put("agent_reason", earlier.reason)
                        put("answer", answerOf(earlier))
                    }
                }
            }
        }

    /** How [request] was answered, as the guard reads it. */
    private fun answerOf(request: ApprovalRequest): String {
        val answer = request.answer ?: return if (request.dismissal != null) "denied, nobody answered in time" else "pending"
        val word = if (answer.approved) "approved" else "denied"
        // Loop-499: Loop approved it at once on an earlier approval of the issue, no human or guard was asked.
        if (request.reuses != null) return "$word by loop, already approved for the issue as request ${request.reuses}"
        return if (answer.guard) "$word by the guard" else "$word by the owner"
    }

    /**
     * Why a `risk: low` command of [request] goes to the operator before the guard is asked (m5-44): the agent changed a
     * file of [buildFiles], which the command may run, or Loop could not read the files it changed. Null otherwise.
     */
    private fun buildFileRule(
        request: ApprovalRequest,
        low: Boolean,
        facts: ApprovalFacts,
        buildFiles: List<String>,
    ): String? {
        if (!low || request.kind != ApprovalKind.Command || buildFiles.isEmpty()) return null
        val changed = facts.changed ?: return CHANGES_UNREAD
        val touched = changed.filter { BuildFiles.match(it, buildFiles) != null }
        if (touched.isEmpty()) return null
        val shown =
            touched.take(SHOWN_MAX).joinToString(", ") + if (touched.size > SHOWN_MAX) " and ${touched.size - SHOWN_MAX} more" else ""
        return "the agent changed the build files $shown, which the command may run, so the owner decides"
    }

    companion object {
        /** The fields of the guard's answer. */
        const val VERDICT = "decision"
        const val REASON = "reason"

        /** Why an approval or a denial of a request no `risk: low` entry covers is ignored (m5-42 for a denial). */
        const val NOT_LOW_RISK = "no entry of the workflow marked risk: low covers the request, so the owner decides"

        /** Why a `risk: low` command goes to the operator when the files the agent changed could not be read (m5-44). */
        const val CHANGES_UNREAD = "Loop could not read the files the agent changed, so a risk: low command goes to the owner"

        /** The most build files a reason names. */
        private const val SHOWN_MAX = 3

        /**
         * Whether [request] of [attempt] matches an entry the workflow marks `risk: low`: a command of `approvals.commands`
         * exactly as written, or a host a `sandbox.network.ask` entry covers, a host asked without its port at both
         * ports it then opens. An attempt with no network proxy has no `sandbox.network.ask` to read, so no host is.
         */
        fun lowRisk(
            attempt: ApprovalAttempt,
            request: ApprovalRequest,
        ): Boolean =
            when (request.kind) {
                ApprovalKind.Command -> attempt.commands.any { it.run == request.action && it.lowRisk }
                ApprovalKind.Host -> {
                    val network = attempt.network
                    val (name, port) = HostPattern.normalize(request.action) ?: (null to null)
                    when {
                        network == null || name == null -> false
                        port != null -> network.lowRisk(name, port)
                        else -> HostPattern.DEFAULT_PORTS.all { network.lowRisk(name, it) }
                    }
                }
            }
    }
}
