package loop.cli

import loop.api.Issue
import loop.core.events.PrintableText
import loop.core.kinds.KindLookup
import loop.core.kinds.Readiness
import loop.core.trackers.CrossTrackerBlockers
import loop.core.trackers.TrackerPoll
import loop.core.workflow.WorkflowFile

/**
 * Whether `loop run` can start an issue as its tracker shows it now, in words for the operator who resumed it. It reads
 * what the dispatch reads of an issue: the states and required labels of its own tracker, the blockers its tracker
 * reports, the ones of its `Blocked by` lines and the sections its kind requires. What only a run knows is left out: its
 * free slots, the area locks, a release branch missing on the remote, the budgets and the holds.
 */
internal object StartOutlook {
    const val STARTABLE = "Nothing in its tracker blocks it, loop run can start it when a slot is free."
    const val UNREADABLE = "Its tracker cannot be read, so Loop cannot tell whether it can start."
    const val NOT_RETURNED = "Its tracker does not return it, so Loop cannot tell whether it can start."

    private const val BLOCKED_BY = "blocked_by "

    /** [STARTABLE], or each cause that holds [issue] back under [workflow] with the change that lifts it, on one line. */
    suspend fun of(
        issue: Issue,
        workflow: WorkflowFile,
        poll: TrackerPoll,
    ): String {
        val causes =
            listOfNotNull(
                state(issue, workflow),
                labels(issue, workflow),
                blocker(poll.withCrossTrackerBlockers(listOf(issue), workflow.trackers).single()),
                sections(issue, workflow),
            )
        if (causes.isEmpty()) return STARTABLE
        return PrintableText.oneLine("It does not start yet. ${causes.joinToString(" ")}")
    }

    private fun state(
        issue: Issue,
        workflow: WorkflowFile,
    ): String? {
        val own = workflow.trackers.entryOf(issue.id)
        val terminal = own.isTerminal(issue.state)
        if (own.isActive(issue.state) && !terminal) return null
        val active = own.activeStates.filterNot(own::isTerminal)
        val move = if (active.isEmpty()) "" else ": move it to ${active.joinToString(" or ") { "\"$it\"" }}"
        return "Its state is \"${issue.state}\"${if (terminal) ", a terminal one" else ""}$move."
    }

    private fun labels(
        issue: Issue,
        workflow: WorkflowFile,
    ): String? {
        val missing = workflow.trackers.entryOf(issue.id).missingLabels(issue.labels)
        return when (missing.size) {
            0 -> null
            1 -> "It lacks the label \"${missing.single()}\": add it."
            else -> "It lacks the labels ${missing.joinToString { "\"$it\"" }}: add them."
        }
    }

    /** The [Issue.blockedReason] of [issue]; one that names no blocker, such as an untrusted author, is shown as it is. */
    private fun blocker(issue: Issue): String? {
        val reason = issue.blockedReason ?: return null
        val by =
            listOf(BLOCKED_BY, "${CrossTrackerBlockers.REASON} ")
                .firstOrNull(reason::startsWith)
                ?.let(reason::removePrefix)
                ?: return "Its tracker holds it back: $reason."
        return "It is blocked by $by: finish or remove that blocker."
    }

    private fun sections(
        issue: Issue,
        workflow: WorkflowFile,
    ): String? {
        val ready = KindLookup.of(workflow, issue)?.config?.ready ?: return null
        val missing = Readiness.missingSections(issue.description, ready)
        return when (missing.size) {
            0 -> null
            1 -> "Its description lacks the section \"${missing.single()}\", or has it empty: write it."
            else -> "Its description lacks the sections ${missing.joinToString { "\"$it\"" }}, or has them empty: write them."
        }
    }
}
