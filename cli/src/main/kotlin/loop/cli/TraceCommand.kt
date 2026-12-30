package loop.cli

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import kotlinx.coroutines.runBlocking
import loop.api.AttemptId
import loop.api.Issue
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.TrackerAdapter
import loop.core.events.RunDrained
import loop.core.events.RunDraining
import loop.core.events.TraceText
import loop.core.operator.storedIssueId
import loop.core.trackers.NamespacedId
import loop.store.StoreError
import loop.store.StoredEvent
import java.nio.file.Path

/**
 * `loop trace <issue> [--full-ids]`: the recorded timeline of an issue (plan U1). The issue is read from the tracker by
 * its id, or by the identifier the store recorded for it (Loop-669). When the tracker's secret is unset in this shell
 * (bl-70), it is looked up in the store alone by its id or its identifier (Loop-498), without its title.
 */
class TraceCommand(
    private val host: Host,
) : GuardedCommand("trace", host) {
    private val issue by argument(name = "issue", help = "The issue identifier")
    private val fullIds by option("--full-ids", help = "Print ids in full").flag()
    private val workflowPath by option("--workflow", help = "The workflow file, default ./WORKFLOW.md").default("WORKFLOW.md")

    override fun help(context: Context): String = "Print the recorded attempts of an issue"

    override fun body(scope: RedactorScope) {
        // m1-26: the store is read only and keeps Redactor.NONE. bl-05: what the command prints goes through the project's
        // redactor, the messages and the whole rendered trace, so the tracker's identifier and title are covered too.
        val project = host.openProject(workflowPath, Access.READ, scope)
        val workflow = project.workflow
        val ids = project.ids
        // m4-47: a bare id is the primary tracker's, a namespaced one names a tracker of the project.
        val typed = ids.typed(issue).getOrElse { fail(it.message.orEmpty(), EXIT_ISSUE) }
        // bl-70: without the secret of its tracker, the issue is looked up in the store, by its id or since Loop-498 its
        // identifier, and has no title.
        // m4-47: so is an extra tracker's issue, since a command reads only the primary tracker until the routed reads of m4-14.
        val secret = project.trackerSecret
        val found =
            if (typed.tracker == workflow.trackerId && secret == null) fetch(project, typed) else null
        // Loop-537: why the tracker was not read, said only when the store has nothing for the issue either.
        // The secret is the token, or the private key of a GitHub App.
        val what = if (secret?.keyPath?.endsWith("token") == false) "key" else "token"
        val storeOnly =
            when {
                typed.tracker != workflow.trackerId -> "loop trace reads only the primary tracker, ${workflow.trackerId}"
                secret?.keychainService != null ->
                    "its $what is in the Keychain item ${secret.keychainService}, which loop trace does not read"
                secret != null -> "its $what variable \$${secret.name} is ${if (secret.empty) "empty" else "not set"}"
                else -> null
            }
        val projectId = project.projectId
        val storeFile = project.storeFile
        // op-17: a reader creates no Loop home and no store, so before any run there is nothing to read.
        val store =
            project.readOnlyStore().getOrElse {
                if (it.cause !is StoreError.NotCreated) fail(it.sentence(), EXIT_STORE)
                echo(redact("No runs yet, there is no store at $storeFile."))
                return
            }
        val unreadable = { error: Throwable -> fail("cannot read the store at $storeFile: ${error.sentence()}", EXIT_STORE) }
        val events =
            store.use {
                runBlocking {
                    // Loop-498: without the tracker, the id or the identifier the store recorded, so both trace the issue.
                    val issueId =
                        found?.id
                            ?: StoreReads(store).storedIssueId(projectId, ids, typed).getOrElse(unreadable)
                            ?: return@runBlocking null
                    val ofIssue = store.eventsForIssue(projectId, issueId).getOrElse(unreadable)
                    // m4-10: the drain of a run the issue took part in is run level, it prints among the issue's lines.
                    val runs = ofIssue.mapNotNull { it.event.runId }.toSet()
                    val drains =
                        store
                            .eventsOfKinds(projectId, DRAIN_KINDS)
                            .getOrElse(unreadable)
                            .filter { it.event.issueId == null && it.event.runId in runs }
                    (ofIssue + drains).sortedBy { it.seq }
                }
            }
        // Loop-498: the store recorded nothing for the issue, by its id or its identifier.
        if (events == null) {
            runIdGiven(project)?.let { fail(it, EXIT_ISSUE) }
            val form = "read as an issue id or as an issue identifier"
            val why = storeOnly?.let { " Only the store was searched, not the tracker: $it." }.orEmpty()
            echo(redact("No attempt recorded for \"$issue\" in project ${projectId.value}, $form.$why"))
            return
        }
        val blocks = blocksOf(events)
        // m1-09: a blocked issue has no attempt but its candidate_skipped lines say why, so it still prints.
        if (blocks.isEmpty()) {
            echo("No attempt recorded for this issue in project ${projectId.value}.")
            return
        }
        val named = events.lastOrNull { it.event.issueIdentifier != null }?.event
        val heading =
            found?.let { "Issue ${ids.name(it.id, it.identifier)} \"${it.title}\"" }
                ?: "Issue ${named?.let { ids.name(it.issueId, it.issueIdentifier.orEmpty()) } ?: ids.id(typed.value)}"
        // bl-05: redacted once, as a whole, right before the echo. Store events were redacted when recorded, and a
        // marker holds no secret, so this second pass leaves them as they are.
        echo(redact(render(heading, projectId, workflow.path, blocks)))
    }

    /**
     * The issue from the project's tracker, by the id [typed] or, since a tracker reads by id only, by the id the store
     * recorded for the identifier [typed] (Loop-669). Fails with [EXIT_ISSUE] when it cannot be read or is not there.
     */
    private fun fetch(
        project: OpenedProject,
        typed: NamespacedId,
    ): Issue {
        val unknown = "no issue \"$issue\" in ${trackerLocation(project.workflow)}"
        val tracker = project.tracker()
        return read(tracker, project, typed.value)
            ?: read(tracker, project, storedId(project, typed, unknown))
            ?: fail(unknown, EXIT_ISSUE)
    }

    /** The issue [id] as the tracker returns it, null when it returns none. */
    private fun read(
        tracker: TrackerAdapter,
        project: OpenedProject,
        id: String,
    ): Issue? =
        runBlocking { tracker.fetchIssuesByIds(listOf(id)) }
            .getOrElse { fail("cannot read \"$issue\" in ${trackerLocation(project.workflow)}: ${it.sentence()}", EXIT_ISSUE) }
            .firstOrNull()

    /**
     * The id the store recorded for the identifier [typed], which the tracker did not find as an id. Fails with
     * [EXIT_ISSUE] when there is no other id to read, so with [unknown], or with the sentence of [runIdGiven] for a run
     * id of the project (Loop-536), and with [EXIT_STORE] when the store cannot be read.
     */
    private fun storedId(
        project: OpenedProject,
        typed: NamespacedId,
        unknown: String,
    ): String {
        val store =
            project.readOnlyStore().getOrElse {
                if (it.cause is StoreError.NotCreated) fail(unknown, EXIT_ISSUE)
                fail(it.sentence(), EXIT_STORE)
            }
        return store.use {
            val id =
                runBlocking { StoreReads(store).storedIssueId(project.projectId, project.ids, typed) }
                    .getOrElse { fail("cannot read the store at ${project.storeFile}: ${it.sentence()}", EXIT_STORE) }
            when (id) {
                null ->
                    fail(
                        runIdGiven(store, project.projectId, project.ids, issue, "trace")
                            ?: "$unknown, and the store recorded no issue with that identifier",
                        EXIT_ISSUE,
                    )
                typed.value -> fail(unknown, EXIT_ISSUE)
                else -> id
            }
        }
    }

    /** Loop-536: the sentence of [runIdGiven] when the issue given is a run id of the project, read from its store. */
    private fun runIdGiven(project: OpenedProject): String? =
        project.readOnlyStore().getOrNull()?.use { store -> runIdGiven(store, project.projectId, project.ids, issue, "trace") }

    private fun render(
        heading: String,
        projectId: ProjectId,
        workflowFile: Path,
        blocks: List<Block>,
    ): String =
        buildString {
            appendLine(heading)
            appendLine("Project ${projectId.value}   $workflowFile")
            var number = 0
            blocks.forEach { block ->
                appendLine()
                when (block) {
                    is Block.Attempt -> {
                        appendLine(TraceLines.header(++number, block.events, fullIds))
                        TraceLines.timeline(block.events, fullIds).forEach { appendLine("  $it".trimEnd()) }
                    }
                    is Block.IssueLevel -> TraceLines.issueLevelLines(block.event, fullIds).forEach { appendLine(it) }
                }
            }
        }.trimEnd()

    /**
     * Events grouped by attempt, attempts in the order they started, with the issue
     * level events (no attempt id) as their own blocks in seq order between them.
     */
    private fun blocksOf(events: List<StoredEvent>): List<Block> {
        val sorted = events.sortedBy { it.seq }.map { it.event }
        val byAttempt = sorted.filter { it.attemptId != null }.groupBy { it.attemptId }
        val seen = mutableSetOf<AttemptId>()
        return sorted.mapNotNull { event ->
            val attemptId = event.attemptId
            when {
                attemptId == null -> if (TraceLines.issueLevel(event.kind)) Block.IssueLevel(event) else null
                seen.add(attemptId) -> Block.Attempt(byAttempt.getValue(attemptId))
                else -> null
            }
        }
    }

    /** An attempt and its events, or an issue level event recorded outside any attempt. */
    private sealed interface Block {
        data class Attempt(
            val events: List<RecordedEvent>,
        ) : Block

        data class IssueLevel(
            val event: RecordedEvent,
        ) : Block
    }

    private fun fail(
        message: String,
        code: Int,
    ): Nothing {
        echo(redact("loop trace: $message."), err = true)
        throw ProgramResult(code)
    }

    private companion object {
        const val EXIT_ISSUE = 2
        const val EXIT_STORE = 3

        /** The run level events `loop trace` prints for each run of the issue (m4-10). */
        val DRAIN_KINDS = setOf(RunDraining.name, RunDrained.name)
    }
}

/** [value] as is when it is one plain word, else in double quotes with `\` and `"` escaped (shared with `loop status`). */
internal fun quoteValue(value: String): String = TraceText.quote(value)
