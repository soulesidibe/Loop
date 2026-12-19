package loop.cli

import loop.api.Issue
import loop.core.orchestrator.AttemptOutcome
import loop.core.orchestrator.AttemptSummary
import loop.core.orchestrator.TickResult
import loop.core.trackers.TrackerEntry
import loop.core.trackers.TrackersConfig
import kotlin.io.path.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

class OnceSummaryTest {
    private val trackers =
        TrackersConfig(TrackerEntry("default", "files", Path(".loop/issues"), null, listOf("todo"), listOf("done"), emptyList()))

    private fun issue(state: String) = Issue("t-1", "t-1", "Title", state, null, emptyList(), emptyList(), null, null)

    private fun attempt(
        stateAfter: String,
        outcome: AttemptOutcome = AttemptOutcome.Succeeded,
        exitReason: String? = "max_turns",
        handedOff: Boolean = false,
    ) = AttemptSummary(
        issueIdentifier = "t-1",
        dispatchedIssue = issue("todo"),
        outcome = outcome,
        issueState = stateAfter,
        duration = 3.seconds,
        refreshedIssue = issue(stateAfter),
        exitReason = exitReason,
        handedOff = handedOff,
    )

    private fun lines(
        vararg attempts: AttemptSummary,
        parked: Set<String>? = emptySet(),
    ) = onceSummaryLines(TickResult(candidates = attempts.size, attempts = attempts.toList()), trackers, parked) { it }

    @Test
    fun `an attempt whose issue stays active with no handoff is not succeeded, it is tried again on a later tick`() {
        assertEquals(
            listOf(
                "t-1  no handoff  todo  3s  no result was handed off, it is tried again on a later tick",
                "1 attempt, 0 succeeded, 1 with no handoff, 0 failed.",
            ),
            lines(attempt("todo")),
        )
    }

    @Test
    fun `an attempt with no handoff whose issue is parked says so`() {
        assertEquals(
            "t-1  no handoff  todo  3s  no result was handed off, it is parked",
            lines(attempt("todo"), parked = setOf("t-1")).first(),
        )
    }

    @Test
    fun `an attempt with no handoff says only that when the parked issues could not be read`() {
        assertEquals("t-1  no handoff  todo  3s  no result was handed off", lines(attempt("todo"), parked = null).first())
    }

    @Test
    fun `an attempt that moved its issue out of the active states prints as succeeded, as before`() {
        assertEquals(listOf("t-1  succeeded  review  3s", "1 attempt, 1 succeeded, 0 failed."), lines(attempt("review")))
    }

    @Test
    fun `an attempt that handed off on a label tracker, its issue still active, prints as succeeded`() {
        assertEquals(
            listOf("t-1  succeeded  todo  3s", "1 attempt, 1 succeeded, 0 failed."),
            lines(attempt("todo", handedOff = true)),
        )
    }

    @Test
    fun `an attempt waiting for approval or an answer prints as succeeded`() {
        assertEquals("t-1  succeeded  todo  3s", lines(attempt("todo", exitReason = "waiting_approval")).first())
        assertEquals("t-1  succeeded  todo  3s", lines(attempt("todo", exitReason = "waiting_ask")).first())
    }

    @Test
    fun `a failed attempt prints as failed and the totals count each kind`() {
        assertEquals(
            listOf(
                "t-1  failed  todo  3s",
                "t-1  no handoff  todo  3s  no result was handed off, it is tried again on a later tick",
                "t-1  succeeded  review  3s",
                "3 attempts, 1 succeeded, 1 with no handoff, 1 failed.",
            ),
            lines(attempt("todo", outcome = AttemptOutcome.Failed, exitReason = null), attempt("todo"), attempt("review")),
        )
    }
}
