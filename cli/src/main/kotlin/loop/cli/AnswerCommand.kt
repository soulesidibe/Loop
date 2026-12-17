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
import loop.core.events.EventDefinition
import loop.core.waiting.Answers
import loop.core.waiting.Wait
import loop.core.waiting.Waits
import loop.store.SqliteEventStore
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * `loop answer <issue> "<text>" [--workflow WORKFLOW.md]`: answers the question of an issue waiting as `Waiting(ask)`
 * (m4-52, story 128). It marks the wait answered in the store, records `question_answered` and a `human_touch`, then
 * comments the answer on the issue. The running Loop, or the next one to start, dispatches the issue again in its kept
 * workspace, and that attempt's first prompt carries the question and the answer as `loop.answer` with
 * `loop.retry_kind` = `answer`. The project and the issue are resolved like `loop approve`: a bare id is the primary
 * tracker's, a namespaced one names its tracker, and the answer is commented on the issue's own tracker (bl-221). It
 * refuses to run inside an attempt, see [insideAttempt]. An answer that starts with `-` goes after `--`, or clikt reads it
 * as an option. Exit codes: 1 startup, 2 unknown issue, 3 store, 4 not waiting for an answer, 5 inside an attempt,
 * 6 empty answer, 7 an answer over [Answers.MAX_CHARS] characters (bl-221).
 */
class AnswerCommand(
    private val host: Host,
) : GuardedCommand("answer", host) {
    private val issue by argument(name = "issue", help = "The issue identifier")
    private val text by argument(name = "answer", help = "The answer to the agent's question")
    private val workflowPath by option("--workflow", help = "The workflow file, default ./WORKFLOW.md").default("WORKFLOW.md")

    override fun help(context: Context): String = "Answer the question of an issue waiting for an answer"

    override fun body(scope: RedactorScope) {
        // Before anything is read: an agent must not answer its own question, whatever path reached this command.
        if (insideAttempt(host.rawEnv)) {
            fail("refused inside a Loop attempt, only an operator answers a question. Nothing changed", EXIT_IN_ATTEMPT)
        }
        // bl-221: the prompt fill never cuts loop.answer, so its size is capped here, by the check the comment channel shares.
        Answers.check(text)?.let { fail("${it.reason}. Nothing changed", exitOf(it)) }
        val answer = text.trim()
        val project = host.openProject(workflowPath, Access.WRITE, scope)
        val ids = project.ids
        // m4-47: a bare id is the primary tracker's, a namespaced one names a tracker of the project.
        val typed = ids.typed(issue).getOrElse { fail("${it.message}. Nothing changed", EXIT_ISSUE) }
        val workflow = project.workflow
        // bl-221: every tracker of the project, so the answer is commented on the tracker the issue belongs to.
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
                    "loop answer: cannot read \"$issue\" in ${trackerLocation(workflow)}: ${error.sentence()}. " +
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
            val waiting = record ?: fail("$identifier is not waiting for an answer. Nothing changed", EXIT_NOT_WAITING)
            checkAsk(identifier, waiting)
            val by = operator()
            val now = Clock.System.now()
            // op-01: the core the comment channel goes through too. Refused when the running Loop ended the wait in
            // between, for example after a human moved the issue, or when another answer won.
            var unrecorded: Throwable? = null
            val given =
                runBlocking {
                    Answers.give(waits, waiting.issueId, by, answer, now) { wait, definition, data ->
                        if (unrecorded == null) unrecorded = record(store, wait, definition, data, now)
                    }
                }.getOrElse { fail("cannot write the store at $storeFile: ${it.sentence()}", EXIT_STORE) }
            val answered =
                when (given) {
                    is Answers.Given.Answered -> given.wait
                    is Answers.Given.Refused -> fail("$identifier ${given.refusal.reason}. Nothing changed", exitOf(given.refusal))
                }
            val name = ids.name(answered.issueId, answered.identifier)
            unrecorded?.let { error ->
                echo(redact("loop answer: the answer was not recorded in the store at $storeFile: ${error.sentence()}."), err = true)
            }
            // The answer is in the store, so it reaches the agent even when the comment cannot be posted.
            val comment = IssueComment(by, now, redact(Answers.comment(by, answer)))
            postComment(tracker, answered.issueId, found, comment)?.let { error ->
                echo(redact("loop answer: the answer was not commented on $name: ${error.sentence()}."), err = true)
            }
            echo("Answered $name. Loop dispatches it again with the answer on its next tick.")
        }
    }

    /** Records one event [Answers.give] asks for, under the attempt that asked. The failure, null once it is in. */
    private suspend fun record(
        store: SqliteEventStore,
        wait: Wait.Ask,
        definition: EventDefinition,
        data: Map<String, String>,
        now: Instant,
    ): Throwable? {
        val event =
            definition.event(
                ts = now,
                projectId = wait.projectId,
                data = data,
                issueId = wait.issueId,
                issueIdentifier = wait.identifier,
                attemptId = wait.attemptId,
            )
        return store.record(event).exceptionOrNull()
    }

    /** The exit code of a [refusal] of the answer. */
    private fun exitOf(refusal: Answers.Refusal): Int =
        when (refusal.kind) {
            Answers.Refusal.Kind.EMPTY -> EXIT_EMPTY
            Answers.Refusal.Kind.TOO_LONG -> EXIT_TOO_LONG
            Answers.Refusal.Kind.NOT_WAITING -> EXIT_NOT_WAITING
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

    /** Who answers: the OS user of the environment, or [UNKNOWN_HUMAN] when it names none. */
    private fun operator(): String =
        listOf("USER", "LOGNAME")
            .firstNotNullOfOrNull { name -> host.rawEnv[name]?.takeIf { it.isNotBlank() } }
            ?: UNKNOWN_HUMAN

    /** Fails unless [wait] is an ask wait not answered yet. [Answers.give] checks it again in its store write. */
    private fun checkAsk(
        identifier: String,
        wait: Wait,
    ) {
        Answers.refusal(wait)?.let { fail("$identifier $it. Nothing changed", EXIT_NOT_WAITING) }
    }

    private fun fail(
        message: String,
        code: Int,
    ): Nothing {
        echo(redact("loop answer: $message."), err = true)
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
        const val EXIT_TOO_LONG = 7
    }
}
