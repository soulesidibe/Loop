package loop.core.operator

import loop.api.AttemptId
import loop.api.Issue
import loop.api.ParkedIssue
import loop.api.RecordedEvent
import loop.api.RunId
import loop.core.delivery.IssueBase
import loop.core.delivery.UnprovedCriteria
import loop.core.events.AttemptFinished
import loop.core.events.AttemptStarted
import loop.core.events.CandidateSkipEnded
import loop.core.events.CandidateSkipped
import loop.core.events.ContextUsage
import loop.core.events.ContextWindowUnknown
import loop.core.events.Delivery
import loop.core.events.DeliveryQueuePaused
import loop.core.events.HumanTouched
import loop.core.events.IssueMoved
import loop.core.events.IssueParked
import loop.core.events.RetryDropped
import loop.core.events.RetryScheduled
import loop.core.events.RunDraining
import loop.core.events.RunnerHoldLifted
import loop.core.events.RunnerHoldStarted
import loop.core.events.Tracker
import loop.core.events.TrackerAvailable
import loop.core.events.TrackerUnavailable
import loop.core.events.TurnStarted
import loop.core.events.Usage
import loop.core.orchestrator.holdsDrain
import loop.core.trackers.TrackerEntry
import loop.core.waiting.MergeQueue
import loop.core.waiting.Wait
import kotlin.time.Instant

/**
 * What `loop status` prints (m1-14, spec 13.3): the issues the live run is working on or will retry, and the
 * waiting (m2-04) and parked issues of the project. Built from the store only, so it works from any terminal. Since op-05
 * it lives in the core, the status part of the read model [OperatorView] serves to `loop operator mcp` too.
 */
data class RuntimeSnapshot(
    val running: List<RunningRow>,
    val retrying: List<RetryingRow>,
    val parked: List<ParkedRow>,
    val waiting: List<WaitingRow> = emptyList(),
    /** The runner hold of the live run (bl-39), null when none holds it. */
    val hold: HoldRow? = null,
    /** The pause of the delivery queue by the live run (bl-175), null when the queue runs. */
    val queuePause: QueuePauseRow? = null,
    /** The drain of the live run (m4-10), null while it dispatches. */
    val drain: DrainRow? = null,
    /** The issues the live run does not dispatch for their base (Loop-221), such as a missing release branch. */
    val skipped: List<SkippedRow> = emptyList(),
    /** The issues whose agent asked a question by moving them to `needs_info` (Loop-535), oldest move first. */
    val asked: List<AskedRow> = emptyList(),
    /** The trackers that do not answer the polls of the live run, the longest outage first. */
    val silentTrackers: List<SilentTrackerRow> = emptyList(),
)

/** The latest `tracker_unavailable` of a tracker in the live run with no `tracker_available` after it. */
data class SilentTrackerRow(
    /** The tracker's id in `WORKFLOW.md`. */
    val tracker: String,
    /** The first failed poll of the outage. */
    val since: Instant,
    /** Why the last poll failed, one redacted line. */
    val reason: String,
)

/**
 * An issue the live run skips for its base (Loop-221): its latest `candidate_skipped` gives a reason of
 * [IssueBase.SKIP_REASONS], such as `base_missing release/m5`, and no attempt of it started after that skip, nor did the
 * skip end, `candidate_skip_ended`, as when the issue left the candidates.
 */
data class SkippedRow(
    val identifier: String,
    val reason: String,
    val since: Instant,
    /** The core id of the issue, which `loop status` shows the identifier by. */
    val issueId: String? = null,
)

/**
 * The drain of the live run (m4-10): asked by `loop drain`, begun at the run's latest `run_draining`. What still runs is
 * every running attempt, every queued retry of an issue whose attempt ran when the drain began, and every wait that
 * needs no human, by identifier in name order.
 */
data class DrainRow(
    /** When the run noticed the drain, null while it has not yet: it does at its next poll. */
    val since: Instant?,
    val still: List<String>,
)

/** The latest `delivery_queue_paused` of the live run with no `delivery_queue_resumed` after it (bl-175). */
data class QueuePauseRow(
    /** The issue whose CI wait timed out. */
    val issue: String?,
    val reason: String?,
    val since: Instant,
)

/** The latest `runner_hold_started` of the live run with no `runner_hold_lifted` after it (bl-39). */
data class HoldRow(
    /** The hold period's number, 1 for the first. */
    val hold: String?,
    val probeAt: String?,
    val reason: String?,
)

/** An attempt as `loop trace` numbers it: its rank among the issue's attempts, in start order, and its id. */
data class AttemptRef(
    val number: Int,
    val id: AttemptId,
)

data class RunningRow(
    val identifier: String,
    val attempt: AttemptRef,
    val startedAt: Instant,
    /** The `turn_started` events of the attempt (spec 13.3 `turn_count`). */
    val turns: Int,
    /** `attempt_tokens` of the attempt's latest `usage` event, null before its first. */
    val tokens: String?,
    /**
     * The occupancy of the session of the attempt's latest turn (m3-09), null before that session's first report,
     * unless the session already has no window (m4-02).
     */
    val occupancy: SessionOccupancy? = null,
    /**
     * Whether the attempt's runner declares occupancy, from its `attempt_started` (m3-09); null for an attempt recorded
     * before m3-09, which said nothing about it.
     */
    val declaresOccupancy: Boolean? = null,
    /** The core id of the issue, which `loop status` shows the identifier by (m4-47); null in a row built without it. */
    val issueId: String? = null,
)

/** A retry the live run scheduled and has not fired yet; the fields are those of its `retry_scheduled` event. */
data class RetryingRow(
    val identifier: String,
    /** The attempt the retry follows, null when none was recorded. */
    val attempt: AttemptRef?,
    val kind: String?,
    /** The spec retry `attempt`, not the trace number. */
    val retry: String?,
    val dueAt: String?,
    val error: String?,
    /** The core id of the issue, which `loop status` shows the identifier by (m4-47); null in a row built without it. */
    val issueId: String? = null,
)

data class ParkedRow(
    val identifier: String,
    /** The attempt that parked the issue, else its latest attempt, null when none was recorded. */
    val attempt: AttemptRef?,
    val reason: String,
    val state: String,
    val parkedAt: Instant,
    /** The core id of the issue, which `loop status` shows the identifier by (m4-47); null in a row built without it. */
    val issueId: String? = null,
)

/** An issue Loop is waiting on (m2-04), from its record in the store. */
data class WaitingRow(
    val identifier: String,
    /** The attempt that started the wait, else the issue's latest attempt, null when none was recorded. */
    val attempt: AttemptRef?,
    val reason: String,
    val since: Instant,
    /** bl-172: the place of a merge wait in the delivery queue, from 1 for the head, null for any other wait. */
    val queue: Int? = null,
    /** The core id of the issue, which `loop status` shows the identifier by (m4-47); null in a row built without it. */
    val issueId: String? = null,
    /** The acceptance criteria that no check proves, of a result that waits for a person to approve it. */
    val unproved: UnprovedCriteria = UnprovedCriteria.NONE,
)

/**
 * An issue that waits on a human's answer (Loop-535): an attempt of the issue moved it to `needs_info`, and nothing
 * dispatched, moved, touched, waited for or parked it since, as the store recorded. The question is on the issue in its
 * tracker, which the store does not read: `loop status` reads the tracker and drops a row whose issue left `needs_info`
 * there ([stillAsks]).
 */
data class AskedRow(
    val identifier: String,
    val attempt: AttemptRef?,
    /** When the attempt moved the issue to `needs_info`. */
    val since: Instant,
    /** The core id of the issue, which `loop status` shows the identifier by. */
    val issueId: String? = null,
)

/** The kinds that start and end the outage of a tracker, see [silentTrackersOf]. */
internal val TRACKER_OUTAGE_KINDS: Set<String> = setOf(TrackerUnavailable.name, TrackerAvailable.name)

/** The event kinds [runtimeSnapshot] reads. */
val SNAPSHOT_KINDS: Set<String> =
    setOf(
        AttemptStarted.name,
        AttemptFinished.name,
        TurnStarted.name,
        Usage.name,
        ContextUsage.name,
        ContextWindowUnknown.name,
        RetryScheduled.name,
        RetryDropped.name,
        IssueParked.name,
        IssueMoved.name,
        HumanTouched.name,
        RunnerHoldStarted.name,
        RunnerHoldLifted.name,
        RunDraining.name,
        CandidateSkipped.name,
        CandidateSkipEnded.name,
    ) + DeliveryQueuePaused.QUEUE_KINDS + TRACKER_OUTAGE_KINDS

/**
 * The snapshot of [events] (any kinds, every run of the project, in recording order as the store gives them), the
 * [parked] and the [waiting] records. Running and retrying only come from [liveRun]'s events: the retry queue lives in
 * the run's memory and dies with it, and an attempt a dead run left open is not running. Null [liveRun] means no run is
 * in progress. Per issue, in recording
 * order: a started attempt without its `attempt_finished` is running; a `retry_scheduled` is pending until a
 * later `attempt_started`, `retry_dropped` or `issue_parked`; running wins over a pending retry, because a
 * dispatched retry keeps its entry until the attempt ends. A waiting issue is listed as waiting only, whatever its
 * events: the attempt whose checks run is still open, and the wait outlives the run that started it. The runner hold
 * (bl-39) is the live run's latest `runner_hold_started` when no `runner_hold_lifted` follows it. Each merge wait has its
 * place in the delivery queue (bl-172), the order of [MergeQueue]. The queue is paused (bl-175) while the live run's
 * latest `delivery_queue_paused` has no `delivery_queue_resumed` after it. The live run drains (m4-10) once it recorded
 * `run_draining`, or while [drainAsked] says `loop drain` asked for it and the run has not noticed yet. An issue of the
 * live run is skipped (Loop-221) while its latest `candidate_skipped` names a base reason, and no attempt started and no
 * `candidate_skip_ended` was recorded since. A tracker of the live run does not answer while its latest
 * `tracker_unavailable` has no `tracker_available` after it.
 */
fun runtimeSnapshot(
    events: List<RecordedEvent>,
    liveRun: RunId?,
    parked: List<ParkedIssue>,
    waiting: List<Wait> = emptyList(),
    drainAsked: Boolean = false,
): RuntimeSnapshot {
    val numbers = attemptNumbers(events)
    val running = mutableListOf<RunningRow>()
    val retrying = mutableListOf<RetryingRow>()
    val waitingIds = waiting.map { it.issueId }.toSet()
    if (liveRun != null) {
        events
            .filter { it.runId == liveRun && it.issueId != null && it.issueId !in waitingIds }
            .groupBy { it.issueId }
            .forEach { (_, issueEvents) ->
                val open = openAttempt(issueEvents)
                if (open != null) {
                    val ref = numbers[open.attemptId] ?: return@forEach
                    val ofAttempt = issueEvents.filter { it.attemptId == open.attemptId }
                    val turns = ofAttempt.count { it.kind == TurnStarted.name }
                    val tokens = ofAttempt.lastOrNull { it.kind == Usage.name }?.data?.get(Usage.ATTEMPT_TOKENS)
                    running +=
                        RunningRow(
                            identifier = open.issueIdentifier ?: open.issueId.orEmpty(),
                            attempt = ref,
                            startedAt = open.ts,
                            turns = turns,
                            tokens = tokens,
                            occupancy = runningSession(ofAttempt)?.takeIf { it.latest != null || it.noWindow },
                            declaresOccupancy = open.data[AttemptStarted.OCCUPANCY]?.toBooleanStrictOrNull(),
                            issueId = open.issueId,
                        )
                    return@forEach
                }
                pendingRetry(issueEvents)?.let { retry ->
                    val latest = events.lastOrNull { it.kind == AttemptStarted.name && it.issueId == retry.issueId }
                    retrying +=
                        RetryingRow(
                            identifier = retry.issueIdentifier ?: retry.issueId.orEmpty(),
                            attempt = latest?.attemptId?.let(numbers::get),
                            kind = retry.data["kind"],
                            retry = retry.data["attempt"],
                            dueAt = retry.data["due_at"],
                            error = retry.data["error"],
                            issueId = retry.issueId,
                        )
                }
            }
    }
    val places = MergeQueue.of(waiting).withIndex().associate { (index, wait) -> wait.issueId to index + 1 }
    val waitingRows =
        waiting
            .sortedWith(compareBy({ it.since }, { it.issueId }))
            .map { record ->
                val latest = events.lastOrNull { it.kind == AttemptStarted.name && it.issueId == record.issueId }
                val attempt = (record.attemptId ?: latest?.attemptId)?.let(numbers::get)
                val approval = (record as? Wait.Approval)?.takeIf { !it.approved && !it.sentBack }
                val unproved = approval?.unproved ?: UnprovedCriteria.NONE
                WaitingRow(record.identifier, attempt, record.reason.wire, record.since, places[record.issueId], record.issueId, unproved)
            }
    val parkedRows =
        parked
            .sortedWith(compareBy({ it.parkedAt }, { it.issueId }))
            .map { record ->
                val parkedBy = events.lastOrNull { it.kind == IssueParked.name && it.issueId == record.issueId && it.attemptId != null }
                val latest = events.lastOrNull { it.kind == AttemptStarted.name && it.issueId == record.issueId }
                val attempt = (parkedBy?.attemptId ?: latest?.attemptId)?.let(numbers::get)
                ParkedRow(record.identifier, attempt, record.reason.wire, record.state, record.parkedAt, record.issueId)
            }
    val busy = running.map { it.issueId }.toSet() + waitingIds + parked.map { it.issueId }
    val askedRows = askedOf(events, numbers).filter { it.issueId !in busy }
    val queuePause = liveRun?.let { queuePauseOf(events, it) }
    return RuntimeSnapshot(
        running.sortedBy { it.startedAt },
        retrying.sortedBy { it.dueAt.orEmpty() },
        parkedRows,
        waitingRows,
        liveRun?.let { holdOf(events, it) },
        queuePause,
        liveRun?.let { drainOf(events, it, drainAsked, running, retrying, waiting, queuePause != null) },
        liveRun?.let { skippedOf(events, it) }.orEmpty(),
        askedRows,
        liveRun?.let { silentTrackersOf(events, it) }.orEmpty(),
    )
}

/** The state an agent moves its issue to when it asks a question (Loop-535). */
private const val NEEDS_INFO = "needs_info"

/** The kinds that start or end the question of an issue (Loop-535): a dispatch, a move and a human's touch. */
private val ASKED_KINDS: Set<String> = setOf(AttemptStarted.name, IssueMoved.name, HumanTouched.name)

/**
 * The issues whose last dispatch, move or human touch, over every run, is an attempt's move to [NEEDS_INFO] (Loop-535),
 * oldest move first. Any later event of those kinds ends the question: a later attempt, a move by the attempt, by Loop or
 * by a human, and a human's touch Loop saw, such as a move it noticed while the issue waited.
 */
private fun askedOf(
    ordered: List<RecordedEvent>,
    numbers: Map<AttemptId, AttemptRef>,
): List<AskedRow> =
    ordered
        .filter { it.issueId != null && it.kind in ASKED_KINDS }
        .groupBy { it.issueId }
        .values
        .mapNotNull { events ->
            val move = events.last()
            if (move.kind != IssueMoved.name || move.attemptId == null || !isNeedsInfo(move.data[Tracker.TO])) return@mapNotNull null
            AskedRow(move.issueIdentifier ?: move.issueId.orEmpty(), numbers[move.attemptId], move.ts, move.issueId)
        }.sortedBy { it.since }

/** True when [name], a state or a label, reads `needs_info`, `needs-info` and `Needs info` included. */
private fun isNeedsInfo(name: String?): Boolean =
    name != null &&
        name
            .trim()
            .lowercase()
            .replace('-', '_')
            .replace(' ', '_') == NEEDS_INFO

/**
 * True when [issue], as its tracker [entry] reads it now, still waits on the answer to the question of an [AskedRow]
 * (Loop-535). It does not when the issue is gone (null), in a terminal state, back in an active state with every
 * required label, so Loop dispatches it again, or in another state out of the active ones, such as `review`. A tracker
 * that keeps the issue in an active state and tells the question by a label, like GitHub's, asks while a label reads
 * `needs-info`.
 */
fun stillAsks(
    issue: Issue?,
    entry: TrackerEntry,
): Boolean {
    if (issue == null || entry.isTerminal(issue.state)) return false
    if (!entry.isActive(issue.state)) return isNeedsInfo(issue.state)
    return !entry.hasRequiredLabels(issue.labels) && issue.labels.any(::isNeedsInfo)
}

/** The kinds that start or end a base skip of an issue (Loop-221). */
private val SKIP_KINDS: Set<String> = setOf(CandidateSkipped.name, CandidateSkipEnded.name, AttemptStarted.name)

/** The issues [liveRun] skips for their base (Loop-221), oldest skip first. */
private fun skippedOf(
    ordered: List<RecordedEvent>,
    liveRun: RunId,
): List<SkippedRow> =
    ordered
        .filter { it.runId == liveRun && it.issueId != null && it.kind in SKIP_KINDS }
        .groupBy { it.issueId }
        .values
        .mapNotNull { events ->
            val last = events.last()
            val reason = last.data[CandidateSkipped.REASON]
            if (last.kind != CandidateSkipped.name || reason == null) return@mapNotNull null
            if (reason.substringBefore(' ') !in IssueBase.SKIP_REASONS) return@mapNotNull null
            SkippedRow(last.issueIdentifier ?: last.issueId.orEmpty(), reason, last.ts, last.issueId)
        }.sortedBy { it.since }

/**
 * The drain of [liveRun] (m4-10), null when it has not begun and [drainAsked] is false. Before the run notices it, the
 * issues it would drain are those running now.
 */
private fun drainOf(
    ordered: List<RecordedEvent>,
    liveRun: RunId,
    drainAsked: Boolean,
    running: List<RunningRow>,
    retrying: List<RetryingRow>,
    waiting: List<Wait>,
    queuePaused: Boolean,
): DrainRow? {
    val began = ordered.lastOrNull { it.runId == liveRun && it.kind == RunDraining.name }
    if (began == null && !drainAsked) return null
    val drained =
        began
            ?.data
            ?.get(RunDraining.ATTEMPTS)
            ?.split(",")
            ?.toSet()
            ?: running.map { it.identifier }.toSet()
    val still =
        running.map { it.identifier } +
            retrying.map { it.identifier }.filter { it in drained } +
            waiting.filter { holdsDrain(it, queuePaused) }.map { it.identifier }
    return DrainRow(began?.ts, still.distinct().sorted())
}

/** The pause of the delivery queue by [liveRun]: its latest pause with no resume after it, else null (bl-175). */
private fun queuePauseOf(
    ordered: List<RecordedEvent>,
    liveRun: RunId,
): QueuePauseRow? {
    val paused = DeliveryQueuePaused.openIn(ordered.filter { it.runId == liveRun }) ?: return null
    return QueuePauseRow(paused.data[DeliveryQueuePaused.ISSUE], paused.data[Delivery.REASON], paused.ts)
}

/** The hold of [liveRun]: its latest hold event when it started a hold, null when it lifted one or there is none. */
private fun holdOf(
    ordered: List<RecordedEvent>,
    liveRun: RunId,
): HoldRow? {
    val latest = ordered.lastOrNull { it.runId == liveRun && (it.kind == RunnerHoldStarted.name || it.kind == RunnerHoldLifted.name) }
    if (latest?.kind != RunnerHoldStarted.name) return null
    val data = latest.data
    return HoldRow(data[RunnerHoldStarted.HOLD], data[RunnerHoldStarted.PROBE_AT], data[RunnerHoldStarted.REASON])
}

/** The trackers that do not answer [liveRun]: those whose latest outage event of the run is a `tracker_unavailable`. */
internal fun silentTrackersOf(
    ordered: List<RecordedEvent>,
    liveRun: RunId,
): List<SilentTrackerRow> =
    ordered
        .filter { it.runId == liveRun && it.kind in TRACKER_OUTAGE_KINDS }
        .associateBy { it.data[TrackerUnavailable.TRACKER].orEmpty() }
        .filterValues { it.kind == TrackerUnavailable.name }
        .map { (tracker, event) ->
            val since = event.data[TrackerUnavailable.SINCE]?.let(Instant::parseOrNull) ?: event.ts
            SilentTrackerRow(tracker, since, event.data[TrackerUnavailable.REASON].orEmpty())
        }.sortedBy { it.since }

/** Each attempt id with its number among its issue's attempts, counted in `attempt_started` order over every run. */
private fun attemptNumbers(ordered: List<RecordedEvent>): Map<AttemptId, AttemptRef> {
    val counts = mutableMapOf<String?, Int>()
    return ordered
        .filter { it.kind == AttemptStarted.name && it.attemptId != null }
        .associate { event ->
            val id = checkNotNull(event.attemptId)
            val number = counts.merge(event.issueId, 1, Int::plus) ?: 1
            id to AttemptRef(number, id)
        }
}

/** The `attempt_started` of the issue's latest attempt when no `attempt_finished` followed it, else null. */
private fun openAttempt(issueEvents: List<RecordedEvent>): RecordedEvent? {
    val started = issueEvents.lastOrNull { it.kind == AttemptStarted.name && it.attemptId != null } ?: return null
    val finished = issueEvents.any { it.kind == AttemptFinished.name && it.attemptId == started.attemptId }
    return if (finished) null else started
}

/** The latest `retry_scheduled` of the issue when nothing after it fired, dropped or parked it, else null. */
private fun pendingRetry(issueEvents: List<RecordedEvent>): RecordedEvent? {
    val index = issueEvents.indexOfLast { it.kind == RetryScheduled.name }
    if (index < 0) return null
    val ended = issueEvents.drop(index + 1).any { it.kind in RETRY_ENDS }
    return if (ended) null else issueEvents[index]
}

/** What ends a pending retry: it fired and dispatched, it was dropped, or the issue was parked. */
private val RETRY_ENDS = setOf(AttemptStarted.name, RetryDropped.name, IssueParked.name)
