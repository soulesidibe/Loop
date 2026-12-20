package loop.cli

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import kotlinx.coroutines.runBlocking
import loop.api.Issue
import loop.api.IssueComment
import loop.api.TrackerAdapter
import loop.core.waiting.SendBacks
import loop.core.waiting.Wait
import loop.core.waiting.Waits
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock

/**
 * `loop send-back <issue> --reason "<text>" [--workflow WORKFLOW.md]`: sends back an issue waiting as
 * `Waiting(approval)`, approved or not (m4-32, story 129, bl-89's `loop reject`, bl-99), or as `Waiting(merge)` until
 * Loop calls the merge (Loop-560). It marks the wait sent back in the store, which drops its approval and makes a merge
 * wait an approval wait, records `sent_back` and a `human_touch` `send_back`, then comments the reason on the issue.
 * A merge check that runs meanwhile stops before the merge call. Removing one of the tracker's `required_labels` from
 * the issue holds a queued merge too, and ends its wait. The running Loop, or the next one to start, dispatches the
 * issue again in its kept workspace with no `max_attempts` slot, and that attempt's prompt carries the reason as
 * `loop.verify_findings` with `loop.retry_kind` = `sent_back`. An open pull request stays open, and the next delivery
 * updates it. The project and the issue are resolved like `loop approve`: a bare id is the primary tracker's, a
 * namespaced one names its tracker. It refuses to run inside an attempt, see [insideAttempt]. Exit codes: 1 startup,
 * 2 unknown issue, 3 store, 4 not waiting for approval, 5 inside an attempt, 6 empty reason, 7 waiting for a merge
 * already called, 8 waiting for an answer.
 */
class SendBackCommand(
    private val host: Host,
) : GuardedCommand("send-back", host) {
    private val issue by argument(name = "issue", help = "The issue identifier")
    private val text by option("--reason", help = "Why the work goes back, shown to the next attempt").default("")
    private val workflowPath by option("--workflow", help = "The workflow file, default ./WORKFLOW.md").default("WORKFLOW.md")

    override fun help(context: Context): String =
        "Send back an issue waiting for approval, or for its merge until Loop calls the merge, with a reason for the next " +
            "attempt. Removing a required label from the issue also holds a queued merge"

    override fun body(scope: RedactorScope) {
        // Before anything is read: an agent must not send its own work back, whatever path reached this command.
        if (insideAttempt(host.rawEnv)) {
            fail(
                "refused inside a Loop attempt, only an operator sends an issue back, " +
                    "an agent hands its issue off with loop tool move. Nothing changed",
                EXIT_IN_ATTEMPT,
            )
        }
        // op-11: the reason goes into the next prompt, so its size is capped like an answer's.
        SendBacks.check(text)?.let { fail("${it.message}. Nothing changed", exitOf(it)) }
        val reason = text.trim()
        val project = host.openProject(workflowPath, Access.WRITE, scope)
        val ids = project.ids
        // m4-47: a bare id is the primary tracker's, a namespaced one names a tracker of the project.
        val typed = ids.typed(issue).getOrElse { fail("${it.message}. Nothing changed", EXIT_ISSUE) }
        val workflow = project.workflow
        // bl-221: every tracker of the project, so the reason is commented on the tracker the issue belongs to.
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
                    "loop send-back: cannot read \"$issue\" in ${trackerLocation(workflow)}: ${error.sentence()}. " +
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
                        ?: fail("no issue \"$issue\" in ${trackerLocation(workflow)}", EXIT_ISSUE)
                }
            val identifier = found?.let { ids.name(it.id, it.identifier) } ?: issue
            val waiting = record ?: fail("$identifier ${SendBacks.NOT_WAITING}. Nothing changed", EXIT_NOT_WAITING)
            checkSendBack(identifier, waiting)
            val by = operator()
            val now = Clock.System.now()
            var unrecorded: Throwable? = null
            // op-03: the core of a send back, which the comment channel goes through too. It refuses a wait the running
            // Loop ended or another send back decided in between, for example after it delivered it.
            val given =
                runBlocking {
                    SendBacks.give(waits, waiting.issueId, by, reason, now) { wait, definition, data ->
                        if (unrecorded != null) return@give
                        val event =
                            definition.event(
                                ts = now,
                                projectId = wait.projectId,
                                data = data,
                                issueId = wait.issueId,
                                issueIdentifier = wait.identifier,
                                attemptId = wait.attemptId,
                            )
                        unrecorded = store.record(event).exceptionOrNull()
                    }
                }.getOrElse { fail("cannot write the store at $storeFile: ${it.sentence()}", EXIT_STORE) }
            val sent =
                when (given) {
                    is SendBacks.Given.Sent -> given.wait
                    is SendBacks.Given.Refused -> fail("$identifier ${given.refusal.message}. Nothing changed", exitOf(given.refusal))
                }
            val name = ids.name(sent.issueId, sent.identifier)
            unrecorded?.let { error ->
                echo(redact("loop send-back: the send back was not recorded in the store at $storeFile: ${error.sentence()}."), err = true)
            }
            // The reason is in the store, so it reaches the agent even when the comment cannot be posted.
            val comment = IssueComment(by, now, redact(SendBacks.comment(by, reason)))
            postComment(tracker, sent.issueId, found, comment)?.let { error ->
                echo(redact("loop send-back: the reason was not commented on $name: ${error.sentence()}."), err = true)
            }
            echo("Sent back $name. Loop dispatches it again with the reason on its next tick.")
        }
    }

    /**
     * Posts [comment] on [issueId] through [tracker], on [found], the issue as the tracker gave it, when it is that issue
     * (op-11): a tracker that writes by a provider id of its own reads it from [Issue.nativeRef]. The failure, null once
     * it is posted.
     */
    private fun postComment(
        tracker: TrackerAdapter,
        issueId: String,
        found: Issue?,
        comment: IssueComment,
    ): Throwable? =
        try {
            val issue = found?.takeIf { it.id == issueId }
            runBlocking { if (issue != null) tracker.addComment(issue, comment) else tracker.addComment(issueId, comment) }
                .exceptionOrNull()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e
        }

    /** Who sends it back: the OS user of the environment, or [UNKNOWN_HUMAN] when it names none. */
    private fun operator(): String =
        listOf("USER", "LOGNAME")
            .firstNotNullOfOrNull { name -> host.rawEnv[name]?.takeIf { it.isNotBlank() } }
            ?: UNKNOWN_HUMAN

    /**
     * Fails unless [wait] can be sent back, an approval wait not sent back yet or a merge wait whose merge Loop has not
     * called, with the exit code of its refusal.
     */
    private fun checkSendBack(
        identifier: String,
        wait: Wait,
    ) {
        SendBacks.refusal(wait)?.let { fail("$identifier ${it.message}. Nothing changed", exitOf(it)) }
    }

    /** The exit code of [refusal]. */
    private fun exitOf(refusal: SendBacks.Refusal): Int =
        when (refusal.kind) {
            SendBacks.Kind.NotWaiting -> EXIT_NOT_WAITING
            SendBacks.Kind.Merge -> EXIT_MERGE
            SendBacks.Kind.Ask -> EXIT_ASK
            SendBacks.Kind.Empty -> EXIT_EMPTY
            SendBacks.Kind.TooLong -> EXIT_TOO_LONG
        }

    private fun fail(
        message: String,
        code: Int,
    ): Nothing {
        echo(redact("loop send-back: $message."), err = true)
        throw ProgramResult(code)
    }

    private companion object {
        /** The operator when the environment names no user. */
        const val UNKNOWN_HUMAN = "human"
        const val EXIT_ISSUE = 2
        const val EXIT_STORE = 3
        const val EXIT_NOT_WAITING = 4
        const val EXIT_IN_ATTEMPT = 5
        const val EXIT_EMPTY = 6
        const val EXIT_MERGE = 7
        const val EXIT_ASK = 8
        const val EXIT_TOO_LONG = 9
    }
}
