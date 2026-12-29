package loop.cli

import loop.api.Issue
import loop.core.orchestrator.AttemptOutcome
import loop.core.orchestrator.AttemptSummary
import loop.core.orchestrator.LeftOut
import loop.core.orchestrator.LeftOutIssue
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
                "Next: loop trace t-1",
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
        assertEquals(
            listOf("t-1  succeeded  review  3s", "1 attempt, 1 succeeded, 0 failed.", "Next: loop trace t-1"),
            lines(attempt("review")),
        )
    }

    @Test
    fun `an attempt that handed off on a label tracker, its issue still active, prints as succeeded`() {
        assertEquals(
            listOf("t-1  succeeded  todo  3s", "1 attempt, 1 succeeded, 0 failed.", "Next: loop trace t-1"),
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
                "Next: loop trace t-1",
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
            ).dropLast(1).last(),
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
                "Next: loop trace t-1",
            ),
            lines(attempt("todo", outcome = AttemptOutcome.Failed, exitReason = null), attempt("todo"), attempt("review")),
        )
    }

    @Test
    fun `an attempt waiting for approval is followed by the approve command, one waiting for an answer by the trace command`() {
        assertEquals("Next: loop approve t-1", lines(attempt("todo", exitReason = "waiting_approval")).last())
        assertEquals("Next: loop trace t-1", lines(attempt("todo", exitReason = "waiting_ask")).last())
    }

    @Test
    fun `each issue of the run gets one next line after the totals, in the order of its attempts`() {
        val waiting =
            attempt("todo", exitReason = "waiting_approval").copy(issueIdentifier = "t-2", dispatchedIssue = issue("todo").copy(id = "t-2"))
        assertEquals(
            listOf("2 attempts, 2 succeeded, 0 failed.", "Next: loop trace t-1", "Next: loop approve t-2"),
            lines(attempt("review"), waiting).takeLast(3),
        )
    }

    @Test
    fun `a next line names the workflow file when the run was given another one`() {
        val summary = onceSummaryLines(TickResult(1, listOf(attempt("review"))), trackers, emptySet(), "ops/WORKFLOW.md") { it }
        assertEquals("Next: loop trace t-1 --workflow ops/WORKFLOW.md", summary.last())
    }

    @Test
    fun `a next line names an issue of a project with extra trackers with its tracker id`() {
        val extra = TrackerEntry("gh", "github", Path("."), null, listOf("todo"), listOf("done"), emptyList())
        val summary =
            onceSummaryLines(TickResult(1, listOf(attempt("review"))), TrackersConfig(trackers.primary, listOf(extra)), emptySet()) { it }
        assertEquals("Next: loop trace default:t-1", summary.last())
    }

    @Test
    fun `a next line goes through the redactor`() {
        val summary = onceSummaryLines(TickResult(1, listOf(attempt("review"))), trackers, emptySet()) { it.replace("t-1", "[redacted]") }
        assertEquals("Next: loop trace [redacted]", summary.last())
    }

    private fun idle(
        candidates: Int,
        leftOut: Map<String, List<LeftOutIssue>>?,
    ) = onceSummaryLines(TickResult(candidates = candidates, attempts = emptyList(), leftOut = leftOut), trackers, null) { it }

    /** Issues left out, each with [identifiers] as its core id and its identifier. */
    private fun left(vararg identifiers: String) = identifiers.map { LeftOutIssue(it, it) }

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
            idle(3, linkedMapOf(LeftOut.missingLabel(listOf("ready-for-agent")) to left("t-1", "t-2"), LeftOut.BLOCKED to left("t-3"))),
        )
    }

    @Test
    fun `Loop-538 an issue that waits in needs-info is counted apart from a missing label, with its id`() {
        assertEquals(
            listOf(
                "No eligible issue: the tracker returned 2 issues in its active states, left out: " +
                    "1 waiting for your answer in needs-info (demo-1), 1 waiting for your review in needs-review (demo-2).",
            ),
            idle(2, linkedMapOf(LeftOut.needsInfo("needs-info") to left("demo-1"), LeftOut.inReview("needs-review") to left("demo-2"))),
        )
    }

    @Test
    fun `Loop-538 a busy issue is counted by what it waits for, with its ids`() {
        assertEquals(
            listOf(
                "No eligible issue: the tracker returned 9 issues in its active states, left out: " +
                    "2 running (demo-1, demo-2), 1 being verified (demo-3), 1 waiting for approval (demo-4), " +
                    "1 waiting for its merge (demo-5), 1 waiting for CI (demo-6), 1 waiting for your answer (demo-7), " +
                    "1 waiting for a retry (demo-8), 1 already running, waiting or retrying.",
            ),
            idle(
                9,
                linkedMapOf(
                    LeftOut.RUNNING to left("demo-1", "demo-2"),
                    LeftOut.VERIFYING to left("demo-3"),
                    LeftOut.WAITING_APPROVAL to left("demo-4"),
                    LeftOut.WAITING_MERGE to left("demo-5"),
                    LeftOut.WAITING_CI to left("demo-6"),
                    LeftOut.WAITING_ANSWER to left("demo-7"),
                    LeftOut.RETRYING to left("demo-8"),
                    LeftOut.BUSY to left("demo-9"),
                ),
            ),
        )
    }

    @Test
    fun `Loop-538 two issues waiting for their merge read in the plural`() {
        assertEquals(
            listOf(
                "No eligible issue: the tracker returned 2 issues in its active states, " +
                    "left out: 2 waiting for their merge (demo-1, demo-2).",
            ),
            idle(2, linkedMapOf(LeftOut.WAITING_MERGE to left("demo-1", "demo-2"))),
        )
    }

    @Test
    fun `Loop-538 a left out issue is named as the commands read it, through the redactor`() {
        val extra = TrackerEntry("gh", "github", Path("."), null, listOf("open"), listOf("closed"), emptyList())
        val summary =
            onceSummaryLines(
                TickResult(1, emptyList(), leftOut = linkedMapOf(LeftOut.WAITING_MERGE to listOf(LeftOutIssue("gh:9", "demo-9")))),
                TrackersConfig(trackers.primary, listOf(extra)),
                null,
            ) { it.replace("demo-9", "[redacted]") }
        assertEquals(
            listOf(
                "No eligible issue: the tracker returned 1 issue in its active states, " +
                    "left out: 1 waiting for its merge (gh:[redacted]).",
            ),
            summary,
        )
    }

    @Test
    fun `a poll with no left out reasons keeps the plain line`() {
        assertEquals(listOf("No eligible issue."), idle(0, null))
    }

    @Test
    fun `a tracker that did not answer is named with its reason, and with no answer at all no issue is said to be missing`() {
        val refused = mapOf("gh" to "The tracker answered 401: Bad credentials")
        val one = TickResult(candidates = 0, attempts = emptyList(), leftOut = emptyMap(), silentTrackers = refused)

        assertEquals(
            listOf(
                "Tracker gh does not answer: The tracker answered 401: Bad credentials.",
                "No eligible issue: the tracker returned no issue in its active states.",
            ),
            onceSummaryLines(one, trackers, null) { it },
        )
        assertEquals(
            listOf(
                "Tracker gh does not answer: The tracker answered 401: Bad credentials.",
                "No issue was read. Run loop doctor to check the tracker.",
            ),
            onceSummaryLines(one.copy(leftOut = null, noTrackerAnswered = true), trackers, null) { it },
        )
    }
}
