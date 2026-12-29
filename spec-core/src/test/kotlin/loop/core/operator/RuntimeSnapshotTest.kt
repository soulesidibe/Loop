package loop.core.operator

import loop.api.AttemptId
import loop.api.Issue
import loop.api.ParkReason
import loop.api.ParkedIssue
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.RunId
import loop.api.WaitReason
import loop.api.WaitingIssue
import loop.core.trackers.TrackerEntry
import loop.core.waiting.Wait
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

/** The rules that turn stored events, waiting and parked records into `loop status` rows (m1-14, m2-04). */
class RuntimeSnapshotTest {
    private val project = ProjectId("aaaaaaaaaaaaaaaa")
    private val live = RunId("live-run")
    private val old = RunId("old-run")
    private var seq = 0L

    private fun event(
        kind: String,
        issue: String,
        attempt: String? = null,
        run: RunId = live,
        data: Map<String, String> = emptyMap(),
    ): RecordedEvent {
        seq++
        return RecordedEvent(
            ts = Instant.parse("2026-11-11T10:00:00Z").plus(kotlin.time.Duration.parse("${seq}s")),
            projectId = project,
            kind = kind,
            runId = run,
            issueId = issue,
            issueIdentifier = issue.uppercase(),
            attemptId = attempt?.let(::AttemptId),
            data = data,
        )
    }

    private fun parked(
        issue: String,
        reason: ParkReason = ParkReason.MaxAttempts,
    ) = ParkedIssue(
        projectId = project,
        issueId = issue,
        identifier = issue.uppercase(),
        reason = reason,
        state = "todo",
        labels = setOf("ready-for-agent"),
        parkedAt = Instant.parse("2026-11-11T09:00:00Z"),
        runId = old,
    )

    @Test
    fun `an attempt of the live run without its end is running, numbered across runs`() {
        val events =
            listOf(
                event("attempt_started", "a", "a-1", run = old),
                event("attempt_finished", "a", "a-1", run = old),
                event("attempt_started", "a", "a-2"),
                event("turn_started", "a", "a-2"),
                event("usage", "a", "a-2", data = mapOf("attempt_tokens" to "1200")),
                event("turn_started", "a", "a-2"),
                event("usage", "a", "a-2", data = mapOf("attempt_tokens" to "3400")),
            )

        val snapshot = runtimeSnapshot(events, live, emptyList())

        val row = snapshot.running.single()
        assertEquals("A", row.identifier)
        assertEquals(AttemptRef(2, AttemptId("a-2")), row.attempt)
        assertEquals("3400", row.tokens)
        assertEquals(2, row.turns)
        assertEquals(emptyList(), snapshot.retrying)
    }

    @Test
    fun `Loop-221 a live run's issue whose latest skip is base_missing is skipped until an attempt starts`() {
        val events =
            listOf(
                event("candidate_skipped", "a", data = mapOf("reason" to "base_missing release/m5")),
                event("candidate_skipped", "b", data = mapOf("reason" to "no_available_slots")),
                event("candidate_skipped", "c", data = mapOf("reason" to "base_unreadable release/m6: GitHub answered 502")),
                event("candidate_skipped", "d", data = mapOf("reason" to "base_missing release/m5")),
                event("attempt_started", "d", "d-1"),
                event("candidate_skipped", "e", run = old, data = mapOf("reason" to "base_missing release/m5")),
            )

        val snapshot = runtimeSnapshot(events, live, emptyList())

        assertEquals(listOf("A", "C"), snapshot.skipped.map { it.identifier })
        assertEquals("base_missing release/m5", snapshot.skipped.first().reason)
        assertEquals(Instant.parse("2026-11-11T10:00:01Z"), snapshot.skipped.first().since)
        assertEquals(emptyList(), runtimeSnapshot(events, null, emptyList()).skipped, "a dead run holds nothing back")
    }

    @Test
    fun `Loop-221 a base skip row is dropped once the issue left the candidates`() {
        val events =
            listOf(
                event("candidate_skipped", "a", data = mapOf("reason" to "base_missing release/m5")),
                event("candidate_skipped", "b", data = mapOf("reason" to "base_missing release/m5")),
                // The issue was closed: the live run no longer skips it.
                event("candidate_skip_ended", "a", data = mapOf("reason" to "base_missing release/m5")),
            )

        assertEquals(listOf("B"), runtimeSnapshot(events, live, emptyList()).skipped.map { it.identifier })
    }

    @Test
    fun `an attempt left open by a dead run is not running`() {
        val events = listOf(event("attempt_started", "a", "a-1", run = old))

        assertEquals(emptyList(), runtimeSnapshot(events, live, emptyList()).running)
    }

    @Test
    fun `without a live run nothing runs or retries, parked issues still show`() {
        val events =
            listOf(
                event("attempt_started", "a", "a-1"),
                event("attempt_started", "b", "b-1"),
                event("attempt_finished", "b", "b-1"),
                event("retry_scheduled", "b", "b-1", data = mapOf("kind" to "error", "attempt" to "1")),
            )

        val snapshot = runtimeSnapshot(events, null, listOf(parked("c")))

        assertEquals(emptyList(), snapshot.running)
        assertEquals(emptyList(), snapshot.retrying)
        assertEquals(listOf("C"), snapshot.parked.map { it.identifier })
    }

    @Test
    fun `bl-39 the live run's latest runner hold without a lift after it is the hold, each new hold replacing the last`() {
        val first = mapOf("reason" to "turn_failed: API Error: 403", "hold" to "1", "probe_at" to "2026-11-11T10:01:00Z")
        val second = mapOf("reason" to "turn_failed: API Error: 429", "hold" to "2", "probe_at" to "2026-11-11T10:03:00Z")
        val events =
            listOf(
                event("runner_hold_started", "a", "a-1", run = old, data = first),
                event("runner_hold_started", "a", "a-1", data = first),
                event("runner_hold_started", "b", "b-1", data = second),
            )

        val hold = runtimeSnapshot(events, live, emptyList()).hold

        assertEquals(HoldRow(hold = "2", probeAt = "2026-11-11T10:03:00Z", reason = "turn_failed: API Error: 429"), hold)
        assertEquals(null, runtimeSnapshot(events.take(1), live, emptyList()).hold, "a hold of a dead run is no hold")
        assertEquals(null, runtimeSnapshot(events, null, emptyList()).hold, "no hold without a live run")
        val lifted = events + event("runner_hold_lifted", "c", "c-1", data = mapOf("holds" to "2", "held_ms" to "180000"))
        assertEquals(null, runtimeSnapshot(lifted, live, emptyList()).hold, "a lift ends the hold")
    }

    @Test
    fun `bl-175 the live run's latest delivery_queue_paused without a resume after it pauses the queue`() {
        val paused = mapOf("issue" to "A", "reason" to "ci_timeout")
        val events =
            listOf(
                event("delivery_queue_paused", "a", "a-1", run = old, data = paused),
                event("delivery_queue_paused", "a", "a-1", data = paused),
            )

        val pause = runtimeSnapshot(events, live, emptyList()).queuePause

        assertEquals(QueuePauseRow(issue = "A", reason = "ci_timeout", since = Instant.parse("2026-11-11T10:00:02Z")), pause)
        assertEquals(null, runtimeSnapshot(events.take(1), live, emptyList()).queuePause, "a pause of a dead run is no pause")
        assertEquals(null, runtimeSnapshot(events, null, emptyList()).queuePause, "no pause without a live run")
        val resumed = events + event("delivery_queue_resumed", "a", "a-1", data = mapOf("by" to "approve"))
        assertEquals(null, runtimeSnapshot(resumed, live, emptyList()).queuePause, "a resume ends the pause")
    }

    @Test
    fun `a scheduled retry is retrying until an attempt starts, the retry is dropped or the issue parks`() {
        val retry = mapOf("kind" to "error", "attempt" to "2", "due_at" to "2026-11-11T10:05:00Z", "error" to "boom")
        val events =
            listOf(
                event("attempt_started", "b", "b-1"),
                event("attempt_finished", "b", "b-1"),
                event("retry_scheduled", "b", "b-1", data = retry),
                event("attempt_started", "c", "c-1"),
                event("attempt_finished", "c", "c-1"),
                event("retry_scheduled", "c", "c-1", data = retry),
                event("attempt_started", "c", "c-2"),
                event("attempt_finished", "c", "c-2"),
                event("retry_scheduled", "d", null, data = retry),
                event("retry_dropped", "d", null, data = mapOf("reason" to "terminal")),
                event("retry_scheduled", "e", null, data = retry),
                event("issue_parked", "e", null, data = mapOf("reason" to "max_attempts")),
            )

        val retrying = runtimeSnapshot(events, live, emptyList()).retrying

        assertEquals(listOf("B"), retrying.map { it.identifier })
        val row = retrying.single()
        assertEquals(AttemptRef(1, AttemptId("b-1")), row.attempt)
        assertEquals("error", row.kind)
        assertEquals("2", row.retry)
        assertEquals("2026-11-11T10:05:00Z", row.dueAt)
        assertEquals("boom", row.error)
    }

    @Test
    fun `a dispatched retry whose attempt is still open shows as running only`() {
        val events =
            listOf(
                event("attempt_started", "b", "b-1"),
                event("retry_scheduled", "b", "b-1", data = mapOf("kind" to "error", "attempt" to "1")),
                event("attempt_finished", "b", "b-1"),
                event("attempt_started", "b", "b-2"),
            )

        val snapshot = runtimeSnapshot(events, live, emptyList())

        assertEquals(listOf(AttemptRef(2, AttemptId("b-2"))), snapshot.running.map { it.attempt })
        assertEquals(emptyList(), snapshot.retrying)
    }

    @Test
    fun `a parked issue shows the attempt that parked it, its reason and tracker state`() {
        val events =
            listOf(
                event("attempt_started", "p", "p-1", run = old),
                event("attempt_finished", "p", "p-1", run = old),
                event("attempt_started", "p", "p-2", run = old),
                event("attempt_finished", "p", "p-2", run = old),
                event("issue_parked", "p", "p-2", run = old, data = mapOf("reason" to "max_attempts")),
                event("attempt_started", "q", "q-1", run = old),
            )

        val rows = runtimeSnapshot(events, live, listOf(parked("p", ParkReason.MaxContinuations), parked("q"))).parked

        assertEquals(listOf("P", "Q"), rows.map { it.identifier })
        assertEquals(AttemptRef(2, AttemptId("p-2")), rows[0].attempt)
        assertEquals("max_continuations", rows[0].reason)
        assertEquals("todo", rows[0].state)
        // No issue_parked event names an attempt: the latest attempt of the issue.
        assertEquals(AttemptRef(1, AttemptId("q-1")), rows[1].attempt)
    }

    @Test
    fun `a parked issue with no recorded attempt has none`() {
        val rows = runtimeSnapshot(emptyList(), live, listOf(parked("p"))).parked

        assertEquals(null, rows.single().attempt)
    }

    private fun waiting(
        issue: String,
        attempt: String?,
        reason: WaitReason = WaitReason.Verify,
        since: String = "2026-11-11T10:06:00Z",
    ) = Wait.of(
        WaitingIssue(
            projectId = project,
            issueId = issue,
            identifier = issue.uppercase(),
            reason = reason,
            attemptId = attempt?.let(::AttemptId),
            runId = live,
            since = Instant.parse(since),
            data = mapOf("to" to "review"),
        ),
    )

    @Test
    fun `a waiting issue shows its reason and attempt, and is not also running or retrying`() {
        val events =
            listOf(
                event("attempt_started", "w", "w-1", run = old),
                event("attempt_finished", "w", "w-1", run = old),
                event("attempt_started", "w", "w-2"),
                event("retry_scheduled", "x", null, data = mapOf("kind" to "continuation", "attempt" to "1")),
            )

        val snapshot = runtimeSnapshot(events, live, emptyList(), listOf(waiting("w", "w-2"), waiting("x", null)))

        assertEquals(emptyList(), snapshot.running)
        assertEquals(emptyList(), snapshot.retrying)
        assertEquals(listOf("W", "X"), snapshot.waiting.map { it.identifier })
        val row = snapshot.waiting.first()
        assertEquals(AttemptRef(2, AttemptId("w-2")), row.attempt)
        assertEquals("verify", row.reason)
        assertEquals(Instant.parse("2026-11-11T10:06:00Z"), row.since)
        assertEquals(null, snapshot.waiting.last().attempt)
    }

    @Test
    fun `a waiting issue still shows without a live run, its wait survives the restart`() {
        val events = listOf(event("attempt_started", "w", "w-1", run = old))

        val snapshot = runtimeSnapshot(events, null, emptyList(), listOf(waiting("w", "w-1")))

        assertEquals(listOf(AttemptRef(1, AttemptId("w-1"))), snapshot.waiting.map { it.attempt })
    }

    @Test
    fun `bl-172 each merge wait has its place in the delivery queue, the oldest since first, ties by issue id`() {
        val waits =
            listOf(
                waiting("b", null, WaitReason.Merge, "2026-11-11T10:05:00Z"),
                waiting("v", null, WaitReason.Verify, "2026-11-11T10:00:00Z"),
                waiting("a", null, WaitReason.Merge, "2026-11-11T10:05:00Z"),
                waiting("c", null, WaitReason.Merge, "2026-11-11T10:01:00Z"),
            )

        val snapshot = runtimeSnapshot(emptyList(), null, emptyList(), waits)

        assertEquals(listOf("V" to null, "C" to 1, "A" to 2, "B" to 3), snapshot.waiting.map { it.identifier to it.queue })
    }

    @Test
    fun `Loop-535 an issue whose latest attempt moved it to needs_info asked a question, in any run`() {
        val moved = event("issue_moved", "q", "q-1", run = old, data = mapOf("from" to "open", "to" to "needs_info", "by" to "agent"))
        val events =
            listOf(
                event("attempt_started", "q", "q-1", run = old),
                moved,
                event("attempt_finished", "q", "q-1", run = old),
            )

        val snapshot = runtimeSnapshot(events, live, emptyList())

        val row = snapshot.asked.single()
        assertEquals("Q", row.identifier)
        assertEquals("q", row.issueId)
        assertEquals(AttemptRef(1, AttemptId("q-1")), row.attempt)
        assertEquals(moved.ts, row.since)
        assertEquals(emptyList(), snapshot.running)
    }

    @Test
    fun `Loop-535 an asked issue dispatched again, moved on, running, waiting or parked is not listed as asked`() {
        fun asked(
            issue: String,
            run: RunId = old,
        ) = listOf(
            event("attempt_started", issue, "$issue-1", run = run),
            event("issue_moved", issue, "$issue-1", run = run, data = mapOf("to" to "needs_info")),
        )
        val events =
            asked("again") + event("attempt_finished", "again", "again-1", run = old) + event("attempt_started", "again", "again-2") +
                asked("on") + event("issue_moved", "on", "on-1", run = old, data = mapOf("to" to "review")) +
                asked("run", run = live) +
                asked("wait") + event("attempt_finished", "wait", "wait-1", run = old) +
                asked("park") + event("attempt_finished", "park", "park-1", run = old) +
                asked("review").map { if (it.kind == "issue_moved") it.copy(data = mapOf("to" to "review")) else it }

        val snapshot = runtimeSnapshot(events, live, listOf(parked("park")), listOf(waiting("wait", "wait-1")))

        assertEquals(emptyList(), snapshot.asked)
        assertEquals(listOf("AGAIN", "RUN"), snapshot.running.map { it.identifier }.sorted())
    }

    @Test
    fun `Loop-535 a later move or human touch of an asked issue, by anyone, ends its asked row`() {
        fun asked(issue: String) =
            listOf(
                event("attempt_started", issue, "$issue-1", run = old),
                event("issue_moved", issue, "$issue-1", run = old, data = mapOf("to" to "needs_info")),
                event("attempt_finished", issue, "$issue-1", run = old),
            )
        val events =
            asked("moved") + event("issue_moved", "moved", run = old, data = mapOf("to" to "review", "by" to "host")) +
                asked("touched") + event("human_touch", "touched", data = mapOf("touch" to "move", "to_state" to "done")) +
                asked("still")

        val snapshot = runtimeSnapshot(events, live, emptyList())

        assertEquals(listOf("STILL"), snapshot.asked.map { it.identifier })
    }

    @Test
    fun `Loop-535 the latest attempt asked while an older attempt handed off a result, the row names the latest`() {
        val events =
            listOf(
                event("attempt_started", "q", "q-1", run = old),
                event("issue_moved", "q", "q-1", run = old, data = mapOf("to" to "review")),
                event("attempt_finished", "q", "q-1", run = old),
                event("attempt_started", "q", "q-2", run = old),
                event("issue_moved", "q", "q-2", run = old, data = mapOf("to" to "needs_info")),
                event("attempt_finished", "q", "q-2", run = old),
            )

        val row = runtimeSnapshot(events, live, emptyList()).asked.single()

        assertEquals(AttemptRef(2, AttemptId("q-2")), row.attempt)
        assertEquals(events[4].ts, row.since)
    }

    private val files =
        TrackerEntry(
            "default",
            "files",
            Path.of("."),
            null,
            listOf("todo"),
            listOf("done", "canceled"),
            listOf("ready-for-agent"),
        )
    private val github = files.copy(kind = "github", activeStates = listOf("open"), terminalStates = listOf("closed"))

    private fun tracked(
        state: String,
        vararg labels: String,
    ) = Issue("q", "Q", "Q", state, null, labels.toList(), emptyList(), null, null)

    @Test
    fun `Loop-535 an asked issue still asks while its tracker shows it in needs_info, by state or by label`() {
        assertTrue(stillAsks(tracked("needs_info"), files))
        assertTrue(stillAsks(tracked("open", "needs-info", "bug"), github))
    }

    @Test
    fun `Loop-535 an asked issue gone, closed, sent back or moved by hand to another state no longer asks`() {
        assertFalse(stillAsks(null, files), "gone")
        assertFalse(stillAsks(tracked("done"), files), "terminal")
        assertFalse(stillAsks(tracked("closed", "needs-info"), github), "closed")
        assertFalse(stillAsks(tracked("review"), files), "moved to review by hand")
        assertFalse(stillAsks(tracked("open", "needs-review"), github), "label moved to review by hand")
        assertFalse(stillAsks(tracked("todo", "ready-for-agent"), files), "sent back, Loop dispatches it again")
        assertFalse(stillAsks(tracked("open", "ready-for-agent", "needs-info"), github), "sent back with the label left")
    }

    @Test
    fun `a tracker does not answer while the live run's latest event of it is tracker_unavailable`() {
        fun outage(
            kind: String,
            tracker: String,
            reason: String = "refused",
            run: RunId = live,
        ) = event(kind, "-", run = run, data = mapOf("tracker" to tracker, "since" to "2026-11-11T09:00:00Z", "reason" to reason))
            .copy(issueId = null, issueIdentifier = null)

        val events =
            listOf(
                outage("tracker_unavailable", "old", run = old),
                outage("tracker_unavailable", "gh"),
                outage("tracker_unavailable", "files"),
                outage("tracker_unavailable", "gh", reason = "no network"),
                outage("tracker_available", "files"),
            )

        val since = Instant.parse("2026-11-11T09:00:00Z")
        assertEquals(
            listOf(SilentTrackerRow("gh", since, "no network")),
            runtimeSnapshot(events, live, emptyList()).silentTrackers,
        )
        assertEquals(emptyList(), runtimeSnapshot(events, null, emptyList()).silentTrackers, "no live run")
    }
}
