package loop.cli

import kotlinx.coroutines.runBlocking
import loop.api.ProjectId
import loop.api.RunId
import loop.core.trackers.IssueIdDisplay
import loop.store.SqliteEventStore

/**
 * Loop-536: when [typed], given to `loop <command>` for an issue, is the id of a run of [projectId], the sentence that says
 * the command takes an issue id and names the issues of that run, in the order the run first recorded them, without its
 * final period. Null when [typed] is no run id of the project or the store cannot be read: the caller then reports the
 * unknown issue as before.
 */
internal fun runIdGiven(
    store: SqliteEventStore,
    projectId: ProjectId,
    ids: IssueIdDisplay,
    typed: String,
    command: String,
): String? {
    val events = runBlocking { store.eventsForRun(projectId, RunId(typed)) }.getOrNull()
    if (events.isNullOrEmpty()) return null
    val issues =
        events
            .mapNotNull { stored -> stored.event.issueId?.let { it to stored.event.issueIdentifier } }
            .groupBy({ it.first }, { it.second })
            .map { (issueId, identifiers) ->
                identifiers.lastOrNull { it != null }?.let { ids.name(issueId, it) } ?: ids.id(issueId)
            }
    val named = if (issues.isEmpty()) "That run worked on no issue" else "The issues of that run: ${issues.joinToString(", ")}"
    return "\"$typed\" is the id of a run, loop $command takes an issue id. $named"
}
