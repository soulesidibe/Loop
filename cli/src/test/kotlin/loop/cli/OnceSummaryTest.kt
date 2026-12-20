package loop.cli

import loop.api.Issue
import loop.core.orchestrator.AttemptOutcome
import loop.core.orchestrator.AttemptSummary
import loop.core.orchestrator.LeftOut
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

    private fun issue(
        state: String,
        url: String? = null,
    ) = Issue("t-1", "t-1", "Title", state, null, emptyList(), emptyList(), null, null, nativeRef = url?.let { mapOf("url" to it) })

    private fun attempt(
        stateAfter: String,
        outcome: AttemptOutcome = AttemptOutcome.Succeeded,
        exitReason: String? = "max_turns",
        handedOff: Boolean = false,
        movedTo: String? = null,
        url: String? = null,
    ) = AttemptSummary(
        issueIdentifier = "t-1",
        dispatchedIssue = issue("todo", url),
        outcome = outcome,
        issueState = stateAfter,
        duration = 3.seconds,
        refreshedIssue = issue(stateAfter),
        exitReason = exitReason,
        handedOff = handedOff,
        movedTo = movedTo,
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
    fun `Loop-535 an attempt that moved its issue to needs_info on a label tracker asked a question, with its URL and what to do next`() {
        assertEquals(
            listOf(
                "t-1  asked  todo  3s  the agent asked a question at https://github.com/o/r/issues/1, " +
                    "answer it there, then move the issue back to an active state",
                "1 attempt, 0 succeeded, 1 asked a question, 0 failed.",
            ),
            lines(attempt("todo", handedOff = true, movedTo = "needs_info", url = "https://github.com/o/r/issues/1")),
        )
    }

    @Test
    fun `Loop-535 an asked attempt of an issue with no URL names its issue and tracker`() {
        assertEquals(
            "t-1  asked  needs_info  3s  the agent asked a question in issue t-1 of the files tracker, " +
                "answer it there, then move the issue back to an active state",
            lines(attempt("needs_info", handedOff = true, movedTo = "needs_info")).first(),
        )
    }

    @Test
    fun `Loop-535 the totals count each kind with an asked attempt`() {
        assertEquals(
            "4 attempts, 1 succeeded, 1 with no handoff, 1 asked a question, 1 failed.",
            lines(
                attempt("todo", outcome = AttemptOutcome.Failed, exitReason = null),
                attempt("todo"),
                attempt("review", handedOff = true, movedTo = "review"),
                attempt("todo", handedOff = true, movedTo = "Needs_Info"),
            ).last(),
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

    private fun idle(
        candidates: Int,
        leftOut: Map<String, Int>?,
    ) = onceSummaryLines(TickResult(candidates = candidates, attempts = emptyList(), leftOut = leftOut), trackers, null) { it }

    @Test
    fun `a poll with no issue in the tracker says the tracker returned none`() {
        assertEquals(listOf("No eligible issue: the tracker returned no issue in its active states."), idle(0, emptyMap()))
    }

    @Test
    fun `a poll that left issues out counts each reason and names the missing label`() {
        assertEquals(
            listOf(
                "No eligible issue: the tracker returned 3 issues in its active states, " +
                    "left out: 2 without the required label ready-for-agent, 1 blocked.",
            ),
            idle(3, linkedMapOf(LeftOut.missingLabel(listOf("ready-for-agent")) to 2, LeftOut.BLOCKED to 1)),
        )
    }

    @Test
    fun `a poll with no left out reasons keeps the plain line`() {
        assertEquals(listOf("No eligible issue."), idle(0, null))
    }
}
