package loop.cli

import loop.core.orchestrator.AttemptOutcome
import loop.core.orchestrator.AttemptSummary
import loop.core.orchestrator.LeftOut
import loop.core.orchestrator.TickResult
import loop.core.trackers.IssueIdDisplay
import loop.core.trackers.TrackersConfig

/** Loop-512: the `--once` summary's word for an attempt that ended cleanly with no handoff. */
internal const val NO_HANDOFF = "no handoff"

/** Loop-535: the `--once` summary's word for an attempt that ended with a question, a move to `needs_info`. */
internal const val ASKED = "asked"

/** Loop-535: what the owner does once they answered a question, the end of an asked line in `--once` and `loop status`. */
internal const val AFTER_ANSWER = "answer it there, then move the issue back to an active state"

/** The state an agent moves its issue to when it asks a question. */
private const val NEEDS_INFO = "needs_info"

/** The `nativeRef` key of the issue's web address, as a tracker like GitHub's sets it. */
internal const val ISSUE_URL = "url"

/** The exit reasons of an attempt that waits for a human, as spec-core's internal `ExitReason` writes them. */
private const val WAITING_APPROVAL = "waiting_approval"
private const val WAITING_ASK = "waiting_ask"

/**
 * The lines of the `--once` summary of [result]; the identifier and the state come from the tracker, so they go through
 * [redact].
 *
 * Loop-512: an attempt that ended cleanly with no handoff is not counted as succeeded. Its line says that no result was
 * handed off and what Loop does next, read from [parked], the ids of the parked issues (null when they could not be read).
 * Loop-535: an attempt that moved its issue to `needs_info` asked a question. It is not counted as succeeded either, and
 * its line says where the question is and what to do once it is answered.
 *
 * A tracker that did not answer is named first, with the reason. When none answered, no line says that no issue is
 * eligible, since Loop read none.
 */
internal fun onceSummaryLines(
    result: TickResult,
    trackers: TrackersConfig,
    parked: Set<String>?,
    workflow: String? = null,
    redact: (String) -> String,
): List<String> {
    val attempts = result.attempts
    val broken = result.brokenAttempts
    val lines = mutableListOf<String>()
    result.silentTrackers.forEach { (tracker, reason) -> lines += redact("Tracker $tracker does not answer: $reason.") }
    if (result.noTrackerAnswered) {
        lines += "No issue was read. Run loop doctor to check ${if (result.silentTrackers.size == 1) "the tracker" else "the trackers"}."
        return lines
    }
    if (broken > 0) {
        lines += "$broken ${if (broken == 1) "attempt" else "attempts"} broke on an internal error, see the log above."
    }
    if (attempts.isEmpty()) {
        if (broken == 0) lines += noEligibleIssue(result, trackers, redact)
        return lines
    }
    var noHandoff = 0
    var asked = 0
    attempts.forEach { attempt ->
        val state = attempt.issueState?.let(redact) ?: "unknown"
        val duration = "${attempt.duration.inWholeSeconds}s"
        val identifier = redact(attempt.issueIdentifier)
        lines +=
            if (askedQuestion(attempt)) {
                asked++
                "$identifier  $ASKED  $state  $duration  the agent asked a question ${questionAt(attempt, trackers, redact)}, $AFTER_ANSWER"
            } else if (endedWithNoHandoff(attempt, trackers)) {
                noHandoff++
                "$identifier  $NO_HANDOFF  $state  $duration  ${noHandoffNext(attempt, parked)}"
            } else {
                "$identifier  ${attempt.outcome.name.lowercase()}  $state  $duration"
            }
    }
    val succeeded = attempts.count { it.outcome == AttemptOutcome.Succeeded } - noHandoff - asked
    val failed = attempts.count { it.outcome == AttemptOutcome.Failed }
    val noun = if (attempts.size == 1) "attempt" else "attempts"
    val withNoHandoff = if (noHandoff == 0) "" else " $noHandoff with $NO_HANDOFF,"
    val withAsked = if (asked == 0) "" else " $asked asked a question,"
    lines += "${attempts.size} $noun, $succeeded succeeded,$withNoHandoff$withAsked $failed failed."
    lines += nextLines(attempts, trackers, workflow, redact)
    return lines
}

/**
 * Loop-536: one `Next:` line per issue of [attempts], in the order of their first attempt, with the command to run on it:
 * `loop approve` when its last attempt waits for approval, else `loop trace`. The issue is named as the commands read it,
 * with its tracker id in a project with extra trackers, and the command carries `--workflow` when the run was given
 * another [workflow] file than the default.
 */
private fun nextLines(
    attempts: List<AttemptSummary>,
    trackers: TrackersConfig,
    workflow: String?,
    redact: (String) -> String,
): List<String> {
    val ids = IssueIdDisplay.of(trackers)
    val option = workflow?.let { " --workflow $it" }.orEmpty()
    return attempts
        .groupBy { it.dispatchedIssue.id }
        .values
        .map { ofIssue ->
            val last = ofIssue.last()
            val command = if (last.exitReason == WAITING_APPROVAL) "approve" else "trace"
            redact("Next: loop $command ${ids.name(last.dispatchedIssue.id, last.issueIdentifier)}$option")
        }
}

/**
 * Loop-512: true when [attempt] ended cleanly but handed nothing off. It waits for no approval and no answer, did not move
 * its issue out of the active states, was not stopped by reconciliation, and its issue still reads active in its own
 * tracker. An attempt whose issue state is unknown counts as handed off, since nothing shows otherwise.
 */
private fun endedWithNoHandoff(
    attempt: AttemptSummary,
    trackers: TrackersConfig,
): Boolean {
    if (attempt.outcome != AttemptOutcome.Succeeded) return false
    if (attempt.exitReason == WAITING_APPROVAL || attempt.exitReason == WAITING_ASK) return false
    if (attempt.handedOff || attempt.reconciled != null) return false
    val state = attempt.refreshedIssue?.state ?: attempt.issueState ?: return false
    val own = trackers.entryOf(attempt.dispatchedIssue.id)
    return own.isActive(state) && !own.isTerminal(state)
}

/**
 * Loop-535: true when [attempt] ended by moving its issue to `needs_info`, a question for a human. On a label tracker
 * like GitHub's the issue still reads `open` then, so the move is read, not the state.
 */
private fun askedQuestion(attempt: AttemptSummary): Boolean =
    attempt.outcome == AttemptOutcome.Succeeded &&
        attempt.handedOff &&
        attempt.movedTo?.trim()?.lowercase() == NEEDS_INFO

/** Where the question of an asked attempt is: the issue's URL when its tracker gives one, else the issue in its tracker. */
private fun questionAt(
    attempt: AttemptSummary,
    trackers: TrackersConfig,
    redact: (String) -> String,
): String {
    val issue = attempt.dispatchedIssue
    val url = (attempt.refreshedIssue ?: issue).nativeRef?.get(ISSUE_URL) ?: issue.nativeRef?.get(ISSUE_URL)
    if (url != null) return "at ${redact(url)}"
    return "in issue ${redact(attempt.issueIdentifier)} of the ${trackers.entryOf(issue.id).kind} tracker"
}

/** What Loop does next with an attempt that ended with no handoff, as the end of its summary line. */
private fun noHandoffNext(
    attempt: AttemptSummary,
    parked: Set<String>?,
): String =
    when {
        parked == null -> "no result was handed off"
        attempt.dispatchedIssue.id in parked -> "no result was handed off, it is parked"
        else -> "no result was handed off, it is tried again on a later tick"
    }

/**
 * Loop-517: the line of a poll that ran no attempt, with how many issues the tracker returned and why each was left out,
 * so a missing issue and a missing label read apart. Loop-538: a reason a human acts on issue by issue, such as a
 * question in `needs_info` or a wait for a merge, names its issues as the commands read them.
 */
private fun noEligibleIssue(
    result: TickResult,
    trackers: TrackersConfig,
    redact: (String) -> String,
): String {
    val leftOut = result.leftOut ?: return "No eligible issue."
    if (result.candidates == 0) return "No eligible issue: the tracker returned no issue in its active states."
    val noun = if (result.candidates == 1) "issue" else "issues"
    val returned = "No eligible issue: the tracker returned ${result.candidates} $noun in its active states"
    if (leftOut.isEmpty()) return "$returned."
    val ids = IssueIdDisplay.of(trackers)
    val reasons =
        leftOut.entries.joinToString(", ") { (key, issues) ->
            val named =
                if (LeftOut.kindOf(key) !in LeftOut.NAMED) {
                    ""
                } else {
                    issues.joinToString(", ", " (", ")") { redact(ids.name(it.id, it.identifier)) }
                }
            "${issues.size} ${leftOutReason(redact(key), issues.size)}$named"
        }
    return "$returned, left out: $reasons."
}

/** How the `--once` summary says a [LeftOut] key or a `candidate_skipped` reason kind, for [count] issues. */
private fun leftOutReason(
    key: String,
    count: Int,
): String {
    val kind = LeftOut.kindOf(key)
    val named = key.removePrefix(kind).trim()
    return when (kind) {
        LeftOut.MISSING_LABEL -> {
            val noun = if (',' in named) "labels" else "label"
            "without the required $noun $named"
        }
        LeftOut.BLOCKED -> "blocked"
        LeftOut.NOT_ACTIVE -> "not in an active state"
        LeftOut.PARKED -> "parked"
        LeftOut.BUSY -> "already running, waiting or retrying"
        LeftOut.DRAINING -> "held by the drain"
        LeftOut.RUNNING -> "running"
        LeftOut.VERIFYING -> "being verified"
        LeftOut.WAITING_APPROVAL -> "waiting for approval"
        LeftOut.WAITING_MERGE -> "waiting for ${if (count == 1) "its" else "their"} merge"
        LeftOut.WAITING_CI -> "waiting for CI"
        LeftOut.WAITING_ANSWER -> "waiting for your answer"
        LeftOut.RETRYING -> "waiting for a retry"
        LeftOut.NEEDS_INFO -> "waiting for your answer in $named"
        LeftOut.IN_REVIEW -> "waiting for your review in $named"
        else -> kind.replace('_', ' ')
    }
}
