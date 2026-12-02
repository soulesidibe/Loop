package loop.cli

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required

/**
 * `loop deny <issue> --request <id> [reason] [--workflow WORKFLOW.md]` (m5-30): denies the mid run approval request
 * `<id>` an agent of the issue made with `request_approval`, which `loop status` lists, with an optional [reason] the
 * agent reads in its answer. It records `approval_request_answered` then a `human_touch` of `deny`, see
 * [answerApprovalRequest]. Like `loop approve` it is an operator command: it refuses to run inside an attempt, and the
 * deny list's `operator` entry denies it to an agent. Exit codes: 1 startup, 2 no such request for the issue, 3 store,
 * 4 answered before, 5 inside an attempt.
 */
class DenyCommand(
    private val host: Host,
) : GuardedCommand("deny", host) {
    private val issue by argument(name = "issue", help = "The issue identifier")
    private val reason by argument(name = "reason", help = "Why, which the agent reads in its answer").optional()
    private val request by option("--request", help = "The id of the agent's approval request, as loop status lists it").required()
    private val workflowPath by option("--workflow", help = "The workflow file, default ./WORKFLOW.md").default("WORKFLOW.md")

    override fun help(context: Context): String = "Deny an agent's approval request"

    override fun body(scope: RedactorScope) {
        // Before anything is read: an agent must not answer its own request, whatever path reached this command.
        if (insideAttempt(host.rawEnv)) {
            echo("loop deny: refused inside a Loop attempt, only an operator denies an approval request. Nothing changed.", err = true)
            throw ProgramResult(EXIT_IN_ATTEMPT)
        }
        val project = host.openProject(workflowPath, Access.WRITE, scope)
        // The reason is redacted before it is recorded, and so before the agent reads it.
        val said = reason?.let(::redact)
        val answered = answerApprovalRequest(project, issue, request, approved = false, by = operatorOf(host.rawEnv), reason = said)
        echo(redact(answered.line), err = answered.err)
        if (answered.code != 0) throw ProgramResult(answered.code)
    }

    private companion object {
        const val EXIT_IN_ATTEMPT = 5
    }
}
