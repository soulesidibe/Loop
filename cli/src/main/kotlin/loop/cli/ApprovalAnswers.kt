package loop.cli

import kotlinx.coroutines.runBlocking
import loop.core.approvals.ApprovalAnswerOutcome
import loop.core.approvals.ApprovalKind
import loop.core.approvals.ApprovalLog
import loop.core.approvals.ApprovalRequests
import kotlin.time.Clock

/** What an operator's answer to a mid run approval request printed (m5-30): the [line] and the exit [code]. */
internal data class RequestAnswerLine(
    val line: String,
    val code: Int,
    val err: Boolean,
    /** A warning to print on stderr before [line], when the store did not record the human touch. */
    val warning: String? = null,
)

/**
 * Answers the mid run approval request [requestId] of [issue] in [project] (m5-30), [approved] or denied, as [by], with
 * the [reason] of a denial: the `--request` of `loop approve` and `loop deny`. The request must belong to the issue the
 * operator named. The answer is recorded in the store, where the broker of the running `loop run` reads it the next
 * time the agent calls `request_approval` with the same action, so it survives a restart. Exit codes: 0 answered, 2 no
 * such request for that issue, 3 store, 4 answered before.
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
            ApprovalRequests(
                history = { projectId -> store.eventsOfKinds(projectId, ApprovalLog.KINDS).map { stored -> stored.map { it.event } } },
                sink = store,
                clock = Clock.System,
                // An answer matches nothing against the deny list: a request on it was refused when it was asked.
                denied = { _, _ -> null },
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
            is ApprovalAnswerOutcome.Answered -> {
                val request = outcome.request
                val name = ids.name(request.issueId, request.identifier)
                val what = "${request.kind.wire} ${request.action}"
                val line =
                    if (approved) {
                        "Approved $what for $name, request ${request.id}. The agent gets the answer the next time it asks. " +
                            notActedOn(request.kind)
                    } else {
                        "Denied $what for $name, request ${request.id}. The agent gets the answer the next time it asks."
                    }
                val warning =
                    outcome.touchFailure?.let {
                        "loop $verb: the human touch was not recorded in the store at ${project.storeFile}: ${it.sentence()}."
                    }
                RequestAnswerLine(line, 0, err = false, warning = warning)
            }
        }
    }
}

/** What Loop does with an approval in this version, the same as the agent is told. */
private fun notActedOn(kind: ApprovalKind): String =
    when (kind) {
        ApprovalKind.Host -> "Loop does not open the host to the attempt yet."
        ApprovalKind.Command -> "Loop does not run the command yet."
    }

/** Who answers: the OS user of [env], or `human` when it names none. */
internal fun operatorOf(env: Map<String, String>): String =
    listOf("USER", "LOGNAME").firstNotNullOfOrNull { name -> env[name]?.takeIf { it.isNotBlank() } } ?: "human"

internal const val EXIT_REQUEST_UNKNOWN = 2
internal const val EXIT_REQUEST_STORE = 3
internal const val EXIT_REQUEST_ANSWERED = 4
