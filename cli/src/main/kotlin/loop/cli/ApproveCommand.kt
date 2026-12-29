package loop.cli

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import kotlinx.coroutines.runBlocking
import loop.api.Issue
import loop.core.delivery.EvidenceSummary
import loop.core.kinds.KindLookup
import loop.core.kinds.KindWorkspaces
import loop.core.kinds.PinnedKind
import loop.core.trackers.NamespacedId
import loop.core.waiting.Approvals
import loop.core.waiting.Wait
import loop.core.waiting.Waits
import loop.core.workflow.WorkflowFile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock

/**
 * `loop approve <issue> [--workflow WORKFLOW.md]`: approves the delivery of a verified result that waits as
 * `Waiting(approval)` under the `human` delivery policy (m2-24, story 78). It marks the wait approved in the store
 * and records `approval_given` with the approver, then a `human_touch`; the running Loop, or the next one to start,
 * delivers it on its next tick, so the approval survives a restart. Under `delivery.pull_request.merge` the messages and
 * `approval_given` name `on_delivered.move_to`, where the merged issue ends (bl-69). The project and the issue are resolved like
 * `loop resume`. It refuses to run inside an attempt, see [insideAttempt]. Exit codes: 1 startup, 2 unknown issue,
 * 3 store, 4 not waiting for approval, sent back (bl-221) or moved by a human since it waited (bl-252), 5 inside an attempt.
 *
 * Since m5-30 `loop approve <issue> --request <id>` approves instead the mid run approval request `<id>` an agent of the
 * issue made with `request_approval`, which `loop status` lists, see [answerApprovalRequest]: exit 2 for no such request
 * of the issue, 4 for a request already answered.
 */
class ApproveCommand(
    private val host: Host,
) : GuardedCommand("approve", host) {
    private val issue by argument(name = "issue", help = "The issue identifier")
    private val workflowPath by option("--workflow", help = "The workflow file, default ./WORKFLOW.md").default("WORKFLOW.md")
    private val request by option("--request", help = "The id of an agent's approval request to approve, as loop status lists it")

    override fun help(context: Context): String =
        "Approve the delivery of a verified result waiting for approval, or with --request an agent's approval request"

    override fun body(scope: RedactorScope) {
        // Before anything is read: an agent must not approve its own result, whatever path reached this command.
        if (insideAttempt(host.rawEnv)) {
            val what = if (request != null) "an approval request" else "a delivery"
            fail("refused inside a Loop attempt, only an operator approves $what. Nothing changed", EXIT_IN_ATTEMPT)
        }
        val project = host.openProject(workflowPath, Access.WRITE, scope)
        // m5-30: an agent's mid run approval request, not a delivery.
        request?.let { id ->
            val answered = answerApprovalRequest(project, issue, id, approved = true, by = approver(), reason = null)
            echo(redact(answered.line), err = answered.err)
            if (answered.code != 0) throw ProgramResult(answered.code)
            return
        }
        val ids = project.ids
        // m4-47: a bare id is the primary tracker's, a namespaced one names a tracker of the project.
        val typed = ids.typed(issue).getOrElse { fail("${it.message}. Nothing changed", EXIT_ISSUE) }
        val workflow = project.workflow
        // bl-273: every tracker of the project, so the issue is read from the tracker its id names, like loop answer.
        val tracker = project.trackerPoll()
        val lookup =
            try {
                runBlocking { tracker.fetchIssuesByIds(listOf(typed.value)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        // A tracker that cannot be read is not fatal: the waiting records can still name the issue.
        lookup.exceptionOrNull()?.let { error ->
            echo(
                redact(
                    "loop approve: cannot read \"$issue\" in ${trackerLocation(workflow)}: ${error.sentence()}. " +
                        "Looking for it among the waiting issues.",
                ),
                err = true,
            )
        }
        val found = lookup.getOrNull()?.firstOrNull()
        val projectId = project.projectId
        val storeFile = project.storeFile
        val store = project.store().getOrElse { fail(it.sentence(), EXIT_STORE) }
        store.use {
            val waits = Waits(store, projectId)
            val records =
                runBlocking { waits.read() }
                    .getOrElse { fail("cannot read the store at $storeFile: ${it.sentence()}", EXIT_STORE) }
            val record =
                if (found != null) {
                    records.firstOrNull { it.issueId == found.id }
                } else {
                    records.firstOrNull { ids.matches(typed, it.issueId, it.identifier) }
                        ?: fail(
                            // Loop-536: a run id given for the issue names the issues of that run.
                            runIdGiven(store, projectId, ids, issue, "approve")?.let { "$it. Nothing changed" }
                                ?: "no issue \"$issue\" in ${trackerLocation(workflow)}",
                            EXIT_ISSUE,
                        )
                }
            val identifier = found?.let { ids.name(it.id, it.identifier) } ?: issue
            val waiting = record ?: fail("$identifier is not waiting for approval. Nothing changed", EXIT_NOT_WAITING)
            val current = checkApproval(identifier, waiting, found)
            // bl-69: under `merge` the issue never stops at the wait's handoff state, it ends in `on_delivered.move_to`.
            val mergeTo = mergeMoveTo(workflow, waiting.kind, waiting.issueId, found)
            if (current.approved) {
                echo("$identifier is already approved, ${outcome(current.to.orEmpty(), mergeTo)}. Nothing changed.")
                return
            }
            val by = approver()
            val now = Clock.System.now()
            var unrecorded: Throwable? = null
            // op-03: the core of an approval, which the comment channel goes through too. It refuses a wait the running Loop
            // ended or another approval decided in between, for example after a human moved the issue.
            val given =
                runBlocking {
                    Approvals.give(waits, current, by, now, found?.state, to = { mergeTo ?: it.to.orEmpty() }) { wait, definition, data ->
                        if (unrecorded != null) return@give
                        val event =
                            definition.event(
                                ts = now,
                                projectId = projectId,
                                data = data,
                                issueId = wait.issueId,
                                issueIdentifier = wait.identifier,
                                attemptId = wait.attemptId,
                            )
                        unrecorded = store.record(event).exceptionOrNull()
                    }
                }.getOrElse { fail("cannot write the store at $storeFile: ${it.sentence()}", EXIT_STORE) }
            val approved =
                when (given) {
                    is Approvals.Given.Approved -> given.wait
                    is Approvals.Given.Refused ->
                        if (given.refusal.kind == Approvals.Refusal.Kind.APPROVED) {
                            echo("$identifier is already approved, ${outcome(current.to.orEmpty(), mergeTo)}. Nothing changed.")
                            return
                        } else {
                            fail("$identifier ${given.refusal.reason}. Nothing changed", EXIT_NOT_WAITING)
                        }
                }
            val to = mergeTo ?: approved.to.orEmpty()
            unrecorded?.let { error ->
                echo(redact("loop approve: the approval was not recorded in the store at $storeFile: ${error.sentence()}."), err = true)
            }
            val since = approved.since.toString().take(SECONDS_PREFIX) + "Z"
            echo("Approved ${ids.name(approved.issueId, approved.identifier)}, waiting since $since. ${outcome(to, mergeTo)}.")
            location(workflow, approved, found)?.let { echo(it) }
            approved.unproved.terminal().forEach { echo(redact(it)) }
        }
    }

    /**
     * Loop-513: where the approved result of [wait] is, its branch `loop/<key>` and its workspace, since the human
     * delivery pushes nothing, from [issue] as the tracker gave it. Null under pull request delivery, whose pull request shows the work. The kind is the one
     * the wait was dispatched under; one that left the workflow counts as a git kind.
     */
    private fun location(
        workflow: WorkflowFile,
        wait: Wait,
        issue: Issue?,
    ): String? {
        val kind = (KindLookup.pinned(workflow, wait.kind, issue) as? PinnedKind.Found)?.kind
        val key = NamespacedId.workspaceKey(wait.issueId, wait.identifier, workflow.trackerId).value
        return EvidenceSummary.location(
            workflow.workspaceRoot,
            key,
            plain = KindWorkspaces.isPlain(kind),
            pullRequest = kind?.config?.delivery?.pullRequest != null,
        )
    }

    /**
     * The state an approved issue ends in under `delivery.pull_request.merge` (bl-69): `delivery.on_delivered.move_to`,
     * which the loader requires with `merge`, the state for the tracker of [issueId] since bl-266. Null without `merge`,
     * where the delivery moves it to the wait's own state. Since m4-18 the delivery is that of the kind [pinned] the
     * issue was dispatched under, which the wait holds; for a wait stored without one, the kind [issue] matches now, the
     * code kind's when the tracker did not give the issue. A kind that left the workflow is warned about: Loop keeps the
     * wait until it is back.
     */
    private fun mergeMoveTo(
        workflow: WorkflowFile,
        pinned: String?,
        issueId: String,
        issue: Issue?,
    ): String? {
        val kind =
            when (val found = KindLookup.pinned(workflow, pinned, issue)) {
                is PinnedKind.Found -> found.kind
                is PinnedKind.Gone -> {
                    echo(
                        "loop approve: the kind ${found.name} the issue was dispatched under is no longer in the workflow, " +
                            "Loop delivers it once the kind is back.",
                        err = true,
                    )
                    null
                }
            }
        val delivery = kind?.config?.delivery ?: return null
        return delivery.onDeliveredMoveToOf(workflow.trackers.entryOf(issueId).id).takeIf { delivery.pullRequest?.merge != null }
    }

    /** What Loop does with the approved issue: the move to [to], or with [mergeTo] the pull request, merged, then that move. */
    private fun outcome(
        to: String,
        mergeTo: String?,
    ): String =
        if (mergeTo == null) {
            "Loop moves it to $to on its next tick"
        } else {
            "Loop delivers its pull request on its next tick, runs the merge check and merges it, then moves it to $mergeTo"
        }

    /** Who approves: the OS user of the environment, or `human` when it names none. */
    private fun approver(): String = operatorOf(host.rawEnv)

    /**
     * Fails unless [wait] waits for approval: a wait for its checks is not a result anyone can approve yet, and a sent
     * back wait (bl-221) waits for its next dispatch, which the store's approve leaves as it is. Nor does a wait whose
     * [issue], as the tracker shows it, is in another state than the one the wait started in (bl-252): a human moved it
     * to reject the result, and the next tick ends the wait.
     */
    private fun checkApproval(
        identifier: String,
        wait: Wait,
        issue: Issue?,
    ): Wait.Approval {
        val approval =
            wait as? Wait.Approval
                ?: fail("$identifier is waiting for ${wait.reason.wire}, not for approval. Nothing changed", EXIT_NOT_WAITING)
        if (approval.sentBack) {
            fail(
                "$identifier was sent back and is not waiting for approval, Loop dispatches it again with the reason. Nothing changed",
                EXIT_NOT_WAITING,
            )
        }
        // bl-252: a human who moved the issue since it waited rejected the result, so no approval delivers it.
        if (issue != null && approval.humanMoved(issue.state)) {
            fail(
                "$identifier was moved by a human from ${approval.state} to ${issue.state} since it waited for approval, " +
                    "Loop dispatches it again. Nothing changed",
                EXIT_NOT_WAITING,
            )
        }
        return approval
    }

    private fun fail(
        message: String,
        code: Int,
    ): Nothing {
        echo(redact("loop approve: $message."), err = true)
        throw ProgramResult(code)
    }

    private companion object {
        const val SECONDS_PREFIX = 19
        const val EXIT_ISSUE = 2
        const val EXIT_STORE = 3
        const val EXIT_NOT_WAITING = 4
        const val EXIT_IN_ATTEMPT = 5
    }
}
