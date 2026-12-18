package loop.cli

import kotlinx.coroutines.runBlocking
import loop.api.DenyEntry
import loop.core.approvals.ApprovalAnswerOutcome
import loop.core.approvals.ApprovalKind
import loop.core.approvals.ApprovalLog
import loop.core.approvals.DeniedAction
import loop.core.approvals.RequestAnswers
import loop.core.workflow.WorkflowConfig
import kotlin.time.Clock

/** What an operator's answer to a mid run approval request printed (m5-30): the [line] and the exit [code]. */
internal data class RequestAnswerLine(
    val line: String,
    val code: Int,
    val err: Boolean,
)

/**
 * Answers the mid run approval request [requestId] of [issue] in [project] (m5-30), [approved] or denied, as [by], with
 * the [reason] of a denial, already redacted: the `--request` of `loop approve` and `loop deny`. The request must belong
 * to the issue the operator named. The answer and its human touch are recorded in the store in one write transaction
 * with the check that the request is still pending (`SqliteEventStore.recordDecided`), so of an approval and a denial at
 * once only one is recorded. The broker of the running `loop run` reads it the next time the agent calls
 * `request_approval` with the same action, so it survives a restart. Exit codes: 0 answered, 2 no such request for that
 * issue, 3 store, 4 answered before.
 *
 * Since m5-31 an answer to a request that timed out with no answer is a dismissal, exit 0: it clears the notice and the
 * `loop status` entry, and the request stays denied, with no host added and no command run, which the line says.
 */
internal fun answerApprovalRequest(
    project: OpenedProject,
    issue: String,
    requestId: String,
    approved: Boolean,
    by: String,
    reason: String?,
): RequestAnswerLine {
    val verb = if (approved) "approve" else "deny"
    val ids = project.ids
    val typed =
        ids.typed(issue).getOrElse {
            return RequestAnswerLine("loop $verb: ${it.message}. Nothing changed.", EXIT_REQUEST_UNKNOWN, err = true)
        }
    val store =
        project.store().getOrElse { return RequestAnswerLine("loop $verb: ${it.sentence()}.", EXIT_REQUEST_STORE, err = true) }
    return store.use {
        val requests =
            RequestAnswers(
                transaction = { projectId, decide -> store.recordDecided(projectId, ApprovalLog.KINDS, decide) },
                clock = Clock.System,
            )
        val outcome =
            runBlocking {
                requests.answer(project.projectId, requestId.trim(), approved, by, reason) { ids.matches(typed, it.issueId, it.identifier) }
            }.getOrElse { error ->
                return@use RequestAnswerLine(
                    "loop $verb: cannot answer the request in the store at ${project.storeFile}: ${error.sentence()}. Nothing changed.",
                    EXIT_REQUEST_STORE,
                    err = true,
                )
            }
        when (outcome) {
            ApprovalAnswerOutcome.Unknown ->
                RequestAnswerLine(
                    "loop $verb: $issue has no approval request $requestId, loop status lists the pending ones. Nothing changed.",
                    EXIT_REQUEST_UNKNOWN,
                    err = true,
                )
            is ApprovalAnswerOutcome.AlreadyAnswered -> {
                val answer = outcome.request.answer
                val was = if (answer?.approved == true) "approved" else "denied"
                RequestAnswerLine(
                    "loop $verb: approval request $requestId of $issue was already $was by ${answer?.by.orEmpty()}. Nothing changed.",
                    EXIT_REQUEST_ANSWERED,
                    err = true,
                )
            }
            is ApprovalAnswerOutcome.Dismissed -> {
                val request = outcome.request
                val name = ids.name(request.issueId, request.identifier)
                RequestAnswerLine(
                    "Approval request ${request.id} of $name had no answer in ${request.timeoutMinutes} minutes, so it was " +
                        "denied and stays denied: ${nothingDone(request.kind)} Its notice and its loop status entry are cleared.",
                    0,
                    err = false,
                )
            }
            is ApprovalAnswerOutcome.Answered -> {
                val request = outcome.request
                val name = ids.name(request.issueId, request.identifier)
                val what = "${request.kind.wire} ${request.shownAction}"
                val line =
                    if (approved) {
                        "Approved $what for $name, request ${request.id}. The agent gets the answer the next time it asks. " +
                            actedOn(request.kind)
                    } else {
                        "Denied $what for $name, request ${request.id}. The agent gets the answer the next time it asks."
                    }
                RequestAnswerLine(line, 0, err = false)
            }
        }
    }
}

/** What Loop does with an approval in this version, as the agent is told it. */
private fun actedOn(kind: ApprovalKind): String =
    when (kind) {
        ApprovalKind.Host ->
            "When an attempt runs in the sandbox, its network proxy lets it reach the host. " +
                "The host stays approved for this issue until it is delivered or closed."
        ApprovalKind.Command -> "Loop runs the command in the attempt's workspace when the agent asks again."
    }

/** What a dismissal of a timed out request of [kind] leaves undone (m5-31). */
private fun nothingDone(kind: ApprovalKind): String =
    when (kind) {
        ApprovalKind.Host -> "no host is added."
        ApprovalKind.Command -> "no command runs."
    }

/**
 * The startup warnings of `loop run` about `approvals.commands` (m5-30): one per listed command that is itself on the
 * [deny] list as [denied] matches it: an agent's request for it is refused at once with a `policy_denied`, so no human
 * is ever asked. Each a sentence without its final period.
 */
internal fun approvalCommandWarnings(
    commands: List<String>,
    deny: List<DenyEntry>,
    denied: DeniedAction,
): List<String> =
    commands.mapNotNull { command ->
        denied.idOf(deny, command)?.let { id ->
            "approvals.commands lists \"$command\", which matches the deny list entry $id, so an agent asking for it is " +
                "refused at once and no human is asked, remove it from approvals.commands"
        }
    }

/**
 * The warnings of a reload of `loop run` about `approvals.commands` (Loop-179): those of [approvalCommandWarnings] for
 * the [reloaded] config that the [previous] one did not give, so a command a reload adds to both the list and the deny
 * list is warned about once, like at startup.
 */
internal fun approvalReloadWarnings(
    previous: WorkflowConfig,
    reloaded: WorkflowConfig,
    denied: DeniedAction,
): List<String> {
    val before = approvalCommandWarnings(previous.approvals.runs, previous.deny.entries, denied).toSet()
    return approvalCommandWarnings(reloaded.approvals.runs, reloaded.deny.entries, denied).filter { it !in before }
}

/** Who answers: the OS user of [env], or `human` when it names none. */
internal fun operatorOf(env: Map<String, String>): String =
    listOf("USER", "LOGNAME").firstNotNullOfOrNull { name -> env[name]?.takeIf { it.isNotBlank() } } ?: "human"

internal const val EXIT_REQUEST_UNKNOWN = 2
internal const val EXIT_REQUEST_STORE = 3
internal const val EXIT_REQUEST_ANSWERED = 4
