package loop.core.operator

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import loop.api.LedgerRow
import loop.api.ParkedIssue
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.Redactor
import loop.api.RunId
import loop.api.WaitingIssue
import loop.core.approvals.ApprovalLog
import loop.core.approvals.ApprovalRequest
import loop.core.events.AttemptFinished
import loop.core.events.AttemptStarted
import loop.core.events.EventDefinitions
import loop.core.events.HumanTouched
import loop.core.events.IssueMoved
import loop.core.events.IssueParked
import loop.core.events.PrintableText
import loop.core.events.RunDrained
import loop.core.events.RunDraining
import loop.core.events.TraceContext
import loop.core.events.TraceText
import loop.core.events.TurnEvent
import loop.core.events.Usage
import loop.core.machine.MachineLimits
import loop.core.trackers.IssueIdDisplay
import loop.core.trackers.NamespacedId
import loop.core.waiting.Wait
import loop.core.workflow.BudgetsConfig
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/** A recorded event with the sequence number the store gave it (op-10): the order it was recorded in. */
data class SequencedEvent(
    val seq: Long,
    val event: RecordedEvent,
)

/**
 * The reads the operator's read model makes of the store (op-05). Every one only reads: an implementation must never
 * write, and `loop operator mcp` backs it with a connection SQLite itself keeps read only. Like the store, each returns
 * a failed [Result] instead of throwing, events in recording order, each with its sequence number (op-10).
 */
interface OperatorStore {
    /** Every event of [projectId] whose kind is in [kinds], in recording order. */
    suspend fun eventsOfKinds(
        projectId: ProjectId,
        kinds: Set<String>,
    ): Result<List<SequencedEvent>>

    /** Every event of the issue [issueId] in [projectId], in recording order. */
    suspend fun eventsForIssue(
        projectId: ProjectId,
        issueId: String,
    ): Result<List<SequencedEvent>>

    /**
     * The ids of the issues of [projectId] whose events carry the identifier [identifier], each once, in the order
     * first recorded (Loop-498).
     */
    suspend fun issueIdsNamed(
        projectId: ProjectId,
        identifier: String,
    ): Result<List<String>>

    /** The parked issues of [projectId]. */
    suspend fun parked(projectId: ProjectId): Result<List<ParkedIssue>>

    /** The waits of [projectId]. */
    suspend fun waits(projectId: ProjectId): Result<List<WaitingIssue>>

    /** The ledger rows of the attempts of [projectId] that finished after [since]. */
    suspend fun attemptRowsSince(
        projectId: ProjectId,
        since: Instant,
    ): Result<List<LedgerRow>>

    /** The ledger rows of the attempts of every project of the machine that finished after [since]. */
    suspend fun machineAttemptRowsSince(since: Instant): Result<List<LedgerRow>>

    /**
     * Every event of the run [runId] of [projectId] whose kind is in [kinds], in recording order (op-15). The store
     * looks them up by index; this default filters [eventsOfKinds], for a store that has no such index.
     */
    suspend fun eventsOfKindsInRun(
        projectId: ProjectId,
        runId: RunId,
        kinds: Set<String>,
    ): Result<List<SequencedEvent>> = eventsOfKinds(projectId, kinds).map { events -> events.filter { it.event.runId == runId } }

    /**
     * The cost of each attempt of [projectId] that finished after [since], null for one that reported none (op-15).
     * The store reads only the end and the cost of each; this default takes them from [attemptRowsSince].
     */
    suspend fun finishedCostsSince(
        projectId: ProjectId,
        since: Instant,
    ): Result<List<Double?>> = attemptRowsSince(projectId, since).map { rows -> rows.map { it.attempt.costUsd } }
}

/**
 * What `loop status` shows of the store (op-17): the runtime [snapshot], every pending mid-run request of the project,
 * those past their deadline included, and the [waits] the snapshot was built from.
 */
class StatusRead(
    val snapshot: RuntimeSnapshot,
    val requests: List<ApprovalRequest>,
    val waits: List<Wait>,
)

/**
 * What the one line of `loop status --line` says (op-06, op-15), each part apart, so `loop run` can keep it in its status
 * snapshot: the attempts the live run runs, null when no run is live, what waits for the operator, the mid-run requests
 * of it included, what the project spent in the last 24 hours, the live run's running attempts so far included, and
 * `budgets.per_day_usd`, null when the workflow sets none.
 */
data class LineCounts(
    val running: Int?,
    val waiting: Int,
    val requests: Int,
    val usd: Double,
    val budgetUsd: Double?,
    /** The trackers that do not answer the live run. */
    val silentTrackers: List<SilentTrackerRow> = emptyList(),
) {
    /**
     * The line, as `Loop: 1 running, 2 waiting for you, $0.25 of $2.00 today`, or `no run` when none is live. [label]
     * opens it, `Loop` for one project, `Loop, 2 projects` for the machine wide line (op-17). While a tracker does not
     * answer, the line ends with `, tracker gh does not answer`.
     */
    fun line(label: String = "Loop"): String {
        val spend = "$" + cents(usd) + (budgetUsd?.let { " of $" + cents(it) } ?: "")
        val silent = silentTrackers.map { it.tracker }.distinct()
        val outage =
            when (silent.size) {
                0 -> ""
                1 -> ", tracker ${silent.single()} does not answer"
                else -> ", trackers ${silent.joinToString(" and ")} do not answer"
            }
        return "$label: ${running?.let { "$it running" } ?: "no run"}, $waiting waiting for you, $spend today$outage"
    }

    private companion object {
        /** [value] in dollars with two decimals, rounded half up, `?` for a value that is not a finite number. */
        fun cents(value: Double): String =
            if (value.isFinite()) BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).toPlainString() else "?"
    }
}

/**
 * The operator's read model (op-05, story 6 of the Op spec): one place in the core that reads the store, the trace and
 * the ledger and says what Loop is doing, for `loop operator mcp` and since op-06 `loop status --line`. It answers four
 * reads, each a JSON object, and one line:
 *
 * - [status]: the live run, its hold, pause and drain, the trackers that do not answer it, and the running, retrying, waiting, parked, skipped and asked issues,
 *   as `loop status` shows them ([runtimeSnapshot]), with how many waits and mid-run requests wait for the operator.
 * - [waits]: each wait with its reason, its pull request and whether it waits for the operator, each parked issue with
 *   its reason, each pending mid-run approval request, and apart each request denied at its deadline.
 * - [timeline]: the recorded attempts of one issue and the lines `loop trace` shows of them.
 * - [spendToday]: what the finished attempts spent in the last 24 hours, the window of the day budgets, against
 *   `budgets.per_day_*` of the project and the machine's day budgets, and what the running attempts spent so far.
 * - [line]: the one line of `loop status --line` (op-06), what runs, what waits for the operator and spend today.
 *
 * It never writes: it holds no sink, and [store] is read only. Nothing here reads the tracker, so it needs no
 * credential. Every text an agent, a runner or a hook can have written is redacted, made one printable line
 * ([PrintableText]) then cut, in that order, so a cut never leaves part of a secret the redactor would no longer
 * match (op-10). What an agent wrote in its attempt, a request's action and reason or a question, sits under
 * `from_agent`, cut to 200 characters as in `loop status`; any other such text, an error, a hold's or a pause's reason,
 * the details and output of a timeline line, sits under `untrusted`, apart from the fields Loop wrote. The caller still
 * passes the reply through [redacted] before it shows it.
 *
 * [liveRun] is the run the run file names as live, null when none is. [runFileError] is why the run file could not be
 * read, null when it could: then [liveRun] is unknown, so a timeline says an unfinished attempt is `unfinished`
 * instead of running or crashed, and spend today counts no running attempt.
 */
class OperatorView(
    private val store: OperatorStore,
    private val projectId: ProjectId,
    private val ids: IssueIdDisplay,
    private val liveRun: RunId?,
    private val budgets: BudgetsConfig,
    /** The machine's limits, null without a machine config: the machine spend is then left out. */
    private val machine: MachineLimits?,
    private val drainAsked: Boolean = false,
    /** Why the machine config could not be read, null when it could or there is none: then the machine limits are the defaults. */
    private val machineConfigError: String? = null,
    /** Redacts every untrusted text before it is cut, so a cut never splits a secret. */
    private val redactor: Redactor = Redactor.NONE,
    private val clock: Clock = Clock.System,
    private val runFileError: String? = null,
) {
    /**
     * What `loop status` prints of the store (op-17), read as [status] reads it, so both show one state: the runtime
     * snapshot and every pending mid-run request, those past their deadline included.
     */
    suspend fun statusRead(): Result<StatusRead> = reading { readStatus() }

    private suspend fun readStatus(): StatusRead {
        val waits = readWaits()
        return StatusRead(snapshot(waits), pendingRequests(), waits)
    }

    /** The runtime snapshot and the counts of what waits for the operator. */
    suspend fun status(): Result<JsonObject> =
        reading {
            val read = readStatus()
            val waits = read.waits
            val snapshot = read.snapshot
            val now = clock.now()
            val requests = read.requests
            val open = requests.filterNot { it.timedOut(now) }
            buildJsonObject {
                put("project", projectId.value)
                put("run", liveRun?.value)
                // Loop-535: an asked issue is listed under asked but not counted. Its answer is on the tracker, which this
                // view does not read, so a count could stay after the owner answered, and the line reads no older run.
                put("waiting_for_you", waits.count(::forYou) + open.count(::forYou))
                put(
                    "hold",
                    snapshot.hold?.let {
                        buildJsonObject {
                            put("hold", it.hold)
                            put("next_probe", it.probeAt)
                            put(UNTRUSTED, buildJsonObject { put("reason", it.reason?.let(::shown)) })
                        }
                    } ?: JsonNull,
                )
                put(
                    "queue_pause",
                    snapshot.queuePause?.let {
                        buildJsonObject {
                            put("issue", it.issue)
                            put("since", it.since.toString())
                            put(UNTRUSTED, buildJsonObject { put("reason", it.reason?.let(::shown)) })
                        }
                    } ?: JsonNull,
                )
                put("drain", snapshot.drain?.let { drainOf(it) } ?: JsonNull)
                put(
                    "silent_trackers",
                    JsonArray(
                        snapshot.silentTrackers.map {
                            buildJsonObject {
                                put("tracker", it.tracker)
                                put("since", it.since.toString())
                                put(UNTRUSTED, buildJsonObject { put("reason", shown(it.reason)) })
                            }
                        },
                    ),
                )
                put("running", JsonArray(snapshot.running.map(::runningOf)))
                put("retrying", JsonArray(snapshot.retrying.map(::retryingOf)))
                put("waiting", JsonArray(snapshot.waiting.map(::waitingOf)))
                put("parked", JsonArray(snapshot.parked.map(::parkedOf)))
                put("skipped", JsonArray(snapshot.skipped.map(::skippedOf)))
                put("asked", JsonArray(snapshot.asked.map(::askedOf)))
                put("approval_requests", open.size)
                put("timed_out_requests", requests.size - open.size)
            }
        }

    /**
     * Every wait, parked issue and pending mid-run approval request of the project, oldest first. A request nobody
     * answered before its deadline is denied: it is listed apart, under `timed_out_requests`, with the commands that
     * clear its listing and change nothing else.
     */
    suspend fun waits(): Result<JsonObject> =
        reading {
            val waits = readWaits().sortedWith(compareBy({ it.since }, { it.issueId }))
            val parked = store.parked(projectId).getOrThrow().sortedWith(compareBy({ it.parkedAt }, { it.issueId }))
            val now = clock.now()
            val (timedOut, open) = pendingRequests().partition { it.timedOut(now) }
            buildJsonObject {
                put("waits", JsonArray(waits.map(::waitOf)))
                put("parked", JsonArray(parked.map(::parkOf)))
                put("approval_requests", JsonArray(open.map(::requestOf)))
                put("timed_out_requests", JsonArray(timedOut.map(::timedOutOf)))
            }
        }

    /**
     * The [timeline] of the issue [typed] names by its id or its identifier, resolved in the store alone (Loop-498), null
     * when the store recorded nothing for it in either form.
     */
    suspend fun issueTimeline(typed: NamespacedId): Result<JsonObject?> {
        val issueId = store.storedIssueId(projectId, ids, typed).getOrElse { return Result.failure(it) }
        return issueId?.let { timeline(it) } ?: Result.success(null)
    }

    /**
     * The timeline of the issue [issueId], a core id: its attempts in start order, each with its number, its run, how it
     * ended, its turns, tokens and reason, and the lines `loop trace` shows inside its block, then the lines recorded
     * outside any attempt that `loop trace` shows, the drains of the runs the issue took part in included (m4-10), in
     * recording order. Each line carries its output lines, the last ones of a failed hook; a line of a kind this Loop
     * does not know shows every field, as `loop trace` does. An attempt with no end is `running` while its run is live,
     * `crashed` once it is not, and `unfinished` when the run file cannot say.
     *
     * It is bounded: the last [MAX_ATTEMPTS] attempts, the last [MAX_EVENTS] lines of each and the last [MAX_EVENTS]
     * issue level lines, `more_attempts`, `more_events` and `more_issue_level` set when earlier ones were left out. The
     * whole reply stays under [MAX_TIMELINE_BYTES]: the latest attempt's newest lines are kept first, then the newest
     * issue level lines, then the earlier attempts, and `truncated` is set when the cap left anything out. An issue
     * with no recorded event has empty lists.
     */
    suspend fun timeline(issueId: String): Result<JsonObject> =
        reading {
            val events = store.eventsForIssue(projectId, issueId).getOrThrow().sortedBy { it.seq }
            val runs = events.mapNotNull { it.event.runId }.toSet()
            // op-15: an issue with no run recorded took part in no drain, so none is read.
            val drains =
                if (runs.isEmpty()) {
                    emptyList()
                } else {
                    store
                        .eventsOfKinds(projectId, DRAIN_KINDS)
                        .getOrThrow()
                        .filter { it.event.issueId == null && it.event.runId in runs }
                }
            val named = events.lastOrNull { it.event.issueIdentifier != null }?.event
            val attempts =
                events
                    .map { it.event }
                    .filter { it.attemptId != null }
                    .groupBy { it.attemptId }
                    .values
                    .toList()
            val issueLevel =
                (events.filter { it.event.attemptId == null } + drains)
                    .sortedBy { it.seq }
                    .mapNotNull { issueLevelLine(it.event) }
            val shownFrom = (attempts.size - MAX_ATTEMPTS).coerceAtLeast(0)
            val blocks = attempts.drop(shownFrom).mapIndexed { index, ofAttempt -> attemptOf(shownFrom + index + 1, ofAttempt) }
            val issue = named?.let { ids.name(it.issueId, it.issueIdentifier.orEmpty()) } ?: ids.id(issueId)
            bounded(issue, blocks, shownFrom > 0, issueLevel)
        }

    /**
     * What the attempts that finished in the last 24 hours spent, the project's against `budgets.per_day_*` and, with a
     * machine config, every project's against the machine's day budgets. The project's running attempts of the live
     * run are in no ledger row yet: what their latest `usage` reported is given apart, `live_*`, and with the finished
     * spend in `total_*`. `cost_reported` is false when an attempt reported no cost, or one Loop cannot read, so its
     * dollars are not in the sum.
     */
    suspend fun spendToday(): Result<JsonObject> =
        reading {
            val since = clock.now() - DAY
            val project = store.attemptRowsSince(projectId, since).getOrThrow()
            val live = liveSpend()
            buildJsonObject {
                put("since", since.toString())
                put("project", spendOf(project, budgets.perDayTokens, budgets.perDayUsd, live))
                put(
                    "machine",
                    machine?.let { spendOf(store.machineAttemptRowsSince(since).getOrThrow(), it.perDayTokens, it.perDayUsd, null) }
                        ?: JsonNull,
                )
                machineConfigError?.let { put("machine_config_error", it) }
                runFileError?.let { put("run_file_error", it) }
                put(
                    "counts",
                    "attempts, tokens and usd count the finished attempts; live_* the running attempts of the live run so " +
                        "far, of this project only; total_* both",
                )
            }
        }

    /**
     * The one line of `loop status --line` (op-06), for the Claude Code status line: how many attempts the live run
     * runs, how many waits and mid-run requests wait for the operator, and what the project's finished attempts spent in
     * the last 24 hours, against `budgets.per_day_usd` when it is set, as `Loop: 1 running, 2 waiting for you, $0.25 of
     * $2.00 today`, or `no run` when none is live. The spend counts what the live run's running attempts reported so
     * far too, as `total_usd` of [spendToday] does (op-15). A request denied at its deadline, or one a guard still
     * checks, does not wait for the operator (op-10).
     */
    suspend fun line(): Result<String> = lineCounts().map { it.line() }

    /**
     * The parts of [line] apart (op-15). It reads only what it counts, each by an index of the store: the attempt
     * starts, ends and usage of the live run alone, the only kinds its running attempts and their spend depend on, the
     * waits, the mid-run requests, and the cost of each attempt that finished in the last 24 hours, never a whole
     * ledger row, so an older run's events and the turns of a large store are never loaded.
     */
    suspend fun lineCounts(): Result<LineCounts> =
        reading {
            val waits = readWaits()
            val run = liveRun?.let { runEvents(it, LIVE_KINDS) }
            val running = run?.let { runningOf(it, waits) }
            val now = clock.now()
            val requests = pendingRequests().count { !it.timedOut(now) && forYou(it) }
            val finished =
                store.finishedCostsSince(projectId, now - DAY).getOrThrow().sumOf { cost ->
                    cost?.takeIf { it.isFinite() } ?: 0.0
                }
            val live = run?.let { liveSpendOf(it) }.orEmpty().sumOf { it.usd ?: 0.0 }
            val silent = liveRun?.let { id -> silentTrackersOf(run.orEmpty().map { it.event }, id) }.orEmpty()
            LineCounts(running?.size, waits.count(::forYou) + requests, requests, finished + live, budgets.perDayUsd, silent)
        }

    private suspend fun events(kinds: Set<String>): List<RecordedEvent> =
        store.eventsOfKinds(projectId, kinds).getOrThrow().map { it.event }

    /** The events of [run] whose kind is in [kinds], in recording order, looked up by the store's index (op-15). */
    private suspend fun runEvents(
        run: RunId,
        kinds: Set<String>,
    ): List<SequencedEvent> = store.eventsOfKindsInRun(projectId, run, kinds).getOrThrow()

    /**
     * The snapshot of [runtimeSnapshot], from the kinds it reads over every run, [ACROSS_RUNS_KINDS], and every other
     * kind of the live run only (op-15): the turns, usage and context reports of the older runs, most of a large store,
     * are never loaded. Both reads are merged in recording order.
     */
    private suspend fun snapshot(waits: List<Wait>): RuntimeSnapshot {
        val acrossRuns = store.eventsOfKinds(projectId, ACROSS_RUNS_KINDS).getOrThrow()
        val ofRun = liveRun?.let { runEvents(it, SNAPSHOT_KINDS - ACROSS_RUNS_KINDS) }.orEmpty()
        val events = (acrossRuns + ofRun).sortedBy { it.seq }.map { it.event }
        return runtimeSnapshot(events, liveRun, store.parked(projectId).getOrThrow(), waits, drainAsked)
    }

    /** The running attempts of the live run, from [ofRun], its events of [LIVE_KINDS], [waits] left out as `loop status` does. */
    private fun runningOf(
        ofRun: List<SequencedEvent>,
        waits: List<Wait>,
    ): List<RunningRow> = runtimeSnapshot(ofRun.map { it.event }, liveRun, emptyList(), waits).running

    private suspend fun readWaits(): List<Wait> = store.waits(projectId).getOrThrow().map(Wait::of)

    private suspend fun pendingRequests(): List<ApprovalRequest> = ApprovalLog.pending(events(ApprovalLog.KINDS))

    /** True when [wait] waits for a human: an approval not yet decided, or a question not yet answered. */
    private fun forYou(wait: Wait): Boolean =
        when (wait) {
            is Wait.Approval -> !wait.approved && !wait.sentBack
            is Wait.Ask -> !wait.answered
            else -> false
        }

    /**
     * True when the pending [request], not timed out, waits for the operator: once no guard checks it any more, as
     * `loop status` tells the operator only then (m5-43).
     */
    private fun forYou(request: ApprovalRequest): Boolean = !request.guardChecking

    private fun name(
        issueId: String?,
        identifier: String,
    ): String = ids.name(issueId, identifier)

    private fun runningOf(row: RunningRow): JsonObject =
        buildJsonObject {
            put("issue", name(row.issueId, row.identifier))
            put("attempt", row.attempt.number)
            put("attempt_id", row.attempt.id.value)
            put("started", row.startedAt.toString())
            put("turns", row.turns)
            put("tokens", row.tokens?.toLongOrNull())
            put("latest_tokens", row.occupancy?.latest)
            put("window", row.occupancy?.window)
        }

    private fun retryingOf(row: RetryingRow): JsonObject =
        buildJsonObject {
            put("issue", name(row.issueId, row.identifier))
            put("attempt_id", row.attempt?.id?.value)
            put("kind", row.kind)
            put("retry", row.retry)
            put("due", row.dueAt)
            put(UNTRUSTED, buildJsonObject { put("error", row.error?.let(::shown)) })
        }

    private fun waitingOf(row: WaitingRow): JsonObject =
        buildJsonObject {
            put("issue", name(row.issueId, row.identifier))
            put("attempt_id", row.attempt?.id?.value)
            put("reason", row.reason)
            put("since", row.since.toString())
            put("queue", row.queue)
            if (row.unproved.count > 0) {
                put("unproved_criteria", row.unproved.count)
                put(UNTRUSTED, buildJsonObject { put("unproved_criteria", JsonArray(row.unproved.texts.map { JsonPrimitive(shown(it)) })) })
            }
        }

    private fun parkedOf(row: ParkedRow): JsonObject =
        buildJsonObject {
            put("issue", name(row.issueId, row.identifier))
            put("attempt_id", row.attempt?.id?.value)
            put("reason", row.reason)
            put("state", row.state)
            put("since", row.parkedAt.toString())
        }

    private fun skippedOf(row: SkippedRow): JsonObject =
        buildJsonObject {
            put("issue", name(row.issueId, row.identifier))
            put("reason", row.reason)
            put("since", row.since.toString())
        }

    private fun askedOf(row: AskedRow): JsonObject =
        buildJsonObject {
            put("issue", name(row.issueId, row.identifier))
            put("attempt_id", row.attempt?.id?.value)
            put("since", row.since.toString())
        }

    private fun drainOf(row: DrainRow): JsonObject =
        buildJsonObject {
            put("since", row.since?.toString())
            put("still", JsonArray(row.still.map(::JsonPrimitive)))
        }

    private fun waitOf(wait: Wait): JsonObject =
        buildJsonObject {
            put("issue", name(wait.issueId, wait.identifier))
            put("reason", wait.reason.wire)
            put("since", wait.since.toString())
            put("attempt_id", wait.attemptId?.value)
            put("for_you", forYou(wait))
            when (wait) {
                is Wait.Approval -> {
                    put("pull_request", wait.pullRequest)
                    put("approved_by", wait.approvedBy)
                    put("sent_back", wait.sentBack)
                    put("answer_with", if (forYou(wait)) "loop approve or loop send-back" else null)
                }
                is Wait.Merge -> {
                    put("pull_request", wait.pullRequest)
                    put("pull_request_number", wait.pullRequestNumber)
                    put("phase", wait.phase.name.lowercase())
                    put("approved_by", wait.approvedBy)
                }
                is Wait.Ask -> {
                    put("answered", wait.answered)
                    put("answer_with", if (forYou(wait)) "loop answer" else null)
                    put(FROM_AGENT, buildJsonObject { put("question", wait.question?.let(::shown)) })
                }
                else -> Unit
            }
        }

    private fun parkOf(parked: ParkedIssue): JsonObject =
        buildJsonObject {
            put("issue", name(parked.issueId, parked.identifier))
            put("reason", parked.reason.wire)
            put("state", parked.state)
            put("since", parked.parkedAt.toString())
            put("resume_with", "loop resume")
        }

    /**
     * A pending request not yet timed out, with the commands that answer it. Like `loop status` (m5-43) it says when a
     * guard still checks it, which the operator may answer anyway, and what the guard decided or advised once it did:
     * text the guard model wrote after it read the agent's words, so made printable and cut like the agent's own.
     */
    private fun requestOf(request: ApprovalRequest): JsonObject =
        buildJsonObject {
            val issue = name(request.issueId, request.identifier)
            requestFields(request, issue)
            put("timed_out", false)
            put("for_you", forYou(request))
            put("guard_checking", request.guardChecking)
            put(
                "guard_decision",
                request.guardDecision?.let { ruling ->
                    buildJsonObject {
                        put("model", ruling.model)
                        put("answer", ruling.answer?.let(::shown))
                        put("decision", ruling.decision)
                        put("ignored", ruling.ignored?.let(::shown))
                    }
                } ?: JsonNull,
            )
            put(
                FROM_GUARD,
                buildJsonObject {
                    put("guard_reason", request.guardDecision?.reason?.let(::shown))
                    put("guard_advice", request.advice?.let(::shown))
                },
            )
            put("answer_with", commands(request, issue))
            fromAgent(request)
        }

    /**
     * A request nobody answered before its deadline (m5-31): it is denied, and stays denied whatever the operator
     * answers now. Its answer only clears its listing, so the reply says `clear_with`, never `answer_with`.
     */
    private fun timedOutOf(request: ApprovalRequest): JsonObject =
        buildJsonObject {
            val issue = name(request.issueId, request.identifier)
            requestFields(request, issue)
            put("timed_out", true)
            put("denied", true)
            put(
                "clear_with",
                "${commands(request, issue)}, which only clears this listing: no answer came in " +
                    "${request.timeoutMinutes} minutes, so the request stays denied whatever the answer",
            )
            fromAgent(request)
        }

    private fun JsonObjectBuilder.requestFields(
        request: ApprovalRequest,
        issue: String,
    ) {
        put("id", request.id)
        put("issue", issue)
        put("attempt_id", request.attemptId.value)
        put("kind", request.kind.wire)
        put("since", request.at.toString())
        put("deadline", request.deadline.toString())
    }

    private fun JsonObjectBuilder.fromAgent(request: ApprovalRequest) {
        put(
            FROM_AGENT,
            buildJsonObject {
                put("action", shown(request.shownAction))
                put("reason", shown(request.reason))
            },
        )
    }

    private fun commands(
        request: ApprovalRequest,
        issue: String,
    ): String = "loop approve $issue --request ${request.id} or loop deny $issue --request ${request.id}"

    /** One attempt of a timeline, its lines apart so [bounded] can keep the newest. */
    private class AttemptBlock(
        val header: JsonObject,
        val lines: List<JsonObject>,
        val moreEvents: Boolean,
    )

    private fun attemptOf(
        number: Int,
        events: List<RecordedEvent>,
    ): AttemptBlock {
        val first = events.first()
        val started = events.firstOrNull { it.kind == AttemptStarted.name } ?: first
        val finished = events.lastOrNull { it.kind == AttemptFinished.name }
        val thread = events.firstNotNullOfOrNull { it.data[TurnEvent.THREAD_ID] }
        val tokens = events.lastOrNull { it.kind == Usage.name }?.let { Usage.attemptTokens(it.data) }?.toLongOrNull()
        val outcome =
            when {
                finished != null -> finished.data[AttemptFinished.OUTCOME] ?: FINISHED
                runFileError != null -> UNFINISHED
                first.runId != null && first.runId == liveRun -> RUNNING
                else -> CRASHED
            }
        val header =
            buildJsonObject {
                put("number", number)
                put("attempt_id", first.attemptId?.value)
                put("run", first.runId?.value)
                put("started", started.ts.toString())
                put("outcome", outcome)
                put("finished", finished?.ts?.toString())
                put("turns", finished?.data?.get(AttemptFinished.TURNS)?.toIntOrNull())
                put("tokens", tokens)
                if (outcome == CRASHED) put("note", "its run is no longer live and recorded no end of it")
                put(UNTRUSTED, buildJsonObject { put("reason", finished?.data?.get(AttemptFinished.REASON)?.let(::shown)) })
            }
        val lines =
            events.mapNotNull { event ->
                val definition = EventDefinitions.of(event.kind)
                when {
                    definition == null -> unknownLine(event)
                    definition.showsInTimeline(event) -> lineOf(event, thread)
                    else -> null
                }
            }
        return AttemptBlock(header, lines.takeLast(MAX_EVENTS), lines.size > MAX_EVENTS)
    }

    /** The line of [event], recorded outside any attempt, when `loop trace` shows it, or every field of a kind Loop does not know. */
    private fun issueLevelLine(event: RecordedEvent): JsonObject? {
        val definition = EventDefinitions.of(event.kind) ?: return unknownLine(event)
        return if (definition.trace.issueLevel) lineOf(event, null) else null
    }

    /**
     * One line of `loop trace` of [event], as its time, kind, name and details, ids in full, with its output lines when it
     * has some, the last output lines of a failed or timed out hook. The details and output sit under `untrusted`.
     */
    private fun lineOf(
        event: RecordedEvent,
        thread: String?,
    ): JsonObject {
        val definition = EventDefinitions.of(event.kind)!!
        val details = definition.traceDetails(event, TraceContext(fullIds = true, thread = thread)).joinToString(" ")
        return line(event, definition.traceName(event), details, definition.traceOutput(event), known = true)
    }

    /** The line of an event of a kind this Loop does not know: every field, quoted as `loop trace` prints it. */
    private fun unknownLine(event: RecordedEvent): JsonObject =
        line(
            event,
            event.kind,
            event.data
                .map { (key, value) ->
                    "$key=${TraceText.quote(value)}"
                }.joinToString(" "),
            emptyList(),
            known = false,
        )

    private fun line(
        event: RecordedEvent,
        name: String,
        details: String,
        output: List<String>,
        known: Boolean,
    ): JsonObject =
        buildJsonObject {
            put("ts", event.ts.toString())
            put("kind", event.kind)
            put("name", name)
            if (!known) put("known_kind", false)
            put(
                UNTRUSTED,
                buildJsonObject {
                    put("details", shown(details, TRACE_LINE_SHOWN))
                    if (output.isNotEmpty()) put("output", JsonArray(output.map { JsonPrimitive(shown(it, TRACE_LINE_SHOWN)) }))
                },
            )
        }

    /**
     * The timeline of [issue] under [MAX_TIMELINE_BYTES]: the latest attempt's newest lines first, then the newest issue
     * level lines, then the earlier attempts from the latest, each with its newest lines. An attempt whose header no
     * longer fits is left out with every earlier one. Sizes are of the serialized JSON in UTF-8, so a reply of non ASCII
     * text stays under the cap too.
     */
    private fun bounded(
        issue: String,
        blocks: List<AttemptBlock>,
        moreAttempts: Boolean,
        issueLevel: List<JsonObject>,
    ): JsonObject {
        var budget = MAX_TIMELINE_BYTES - RESERVED_BYTES - bytes(JsonPrimitive(issue))
        var truncated = false

        /** The newest of [lines] that fit the budget, oldest first. */
        fun newest(lines: List<JsonObject>): List<JsonObject> {
            val kept = ArrayDeque<JsonObject>()
            for (line in lines.asReversed()) {
                val size = bytes(line)
                if (size > budget) break
                budget -= size
                kept.addFirst(line)
            }
            if (kept.size < lines.size) truncated = true
            return kept
        }

        val kept = ArrayList<JsonObject>()
        var keptIssueLevel = emptyList<JsonObject>()
        var dropped = false
        val order = blocks.indices.reversed().toList()
        for ((rank, index) in order.withIndex()) {
            val block = blocks[index]
            val header = bytes(block.header) + ATTEMPT_KEYS_BYTES
            if (dropped || header > budget) {
                dropped = true
                truncated = true
            } else {
                budget -= header
                val lines = newest(block.lines)
                kept.add(
                    JsonObject(
                        block.header +
                            mapOf(
                                "events" to JsonArray(lines),
                                "more_events" to JsonPrimitive(block.moreEvents || lines.size < block.lines.size),
                            ),
                    ),
                )
            }
            if (rank == 0) keptIssueLevel = newest(issueLevel.takeLast(MAX_EVENTS))
        }
        if (blocks.isEmpty()) keptIssueLevel = newest(issueLevel.takeLast(MAX_EVENTS))
        return buildJsonObject {
            put("issue", issue)
            put("attempts", JsonArray(kept.asReversed()))
            put("more_attempts", moreAttempts || kept.size < blocks.size)
            put("issue_level", JsonArray(keptIssueLevel))
            put("more_issue_level", issueLevel.size > keptIssueLevel.size)
            put("truncated", truncated)
            runFileError?.let { put("run_file_error", it) }
        }
    }

    private fun bytes(element: JsonElement): Int = element.toString().encodeToByteArray().size + 1

    /**
     * [text], untrusted, redacted, made one printable line, then cut to [max] characters and marked with `...` when it
     * was, so one long text cannot fill the MCP host's context. Redacting first means a cut never leaves part of a
     * secret the redactor would no longer match (op-10).
     */
    private fun shown(
        text: String,
        max: Int = REASON_SHOWN,
    ): String {
        val line = PrintableText.oneLine(redactor.redact(text))
        val cut = PrintableText.cut(line, max)
        return if (cut.length < line.length) cut.trimEnd() + "..." else line
    }

    /**
     * [read] as a [Result]: a failure of the store comes back failed, never thrown, but a cancellation is thrown again,
     * so the caller's coroutine stops instead of reporting a store that cannot be read.
     */
    private inline fun <T> reading(read: () -> T): Result<T> =
        try {
            Result.success(read())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    /** What one running attempt reported so far, by its latest `usage`. */
    private class LiveSpend(
        val tokens: Long?,
        val usd: Double?,
    )

    /** The spend so far of each running attempt of the live run, none without a live run. */
    private suspend fun liveSpend(): List<LiveSpend> {
        val run = liveRun ?: return emptyList()
        return liveSpendOf(runEvents(run, LIVE_KINDS))
    }

    /** The spend so far of each running attempt of the live run, from [ofRun], its events of [LIVE_KINDS]. */
    private fun liveSpendOf(ofRun: List<SequencedEvent>): List<LiveSpend> {
        val events = ofRun.map { it.event }
        val running = runningOf(ofRun, emptyList()).map { it.attempt.id }
        val usage = events.filter { it.kind == Usage.name }.associateBy { it.attemptId }
        return running.map { id ->
            val latest = usage[id]?.data.orEmpty()
            LiveSpend(Usage.attemptTokens(latest)?.toLongOrNull(), Usage.costUsd(latest)?.takeIf { it.isFinite() })
        }
    }

    private fun spendOf(
        rows: List<LedgerRow>,
        tokenLimit: Long?,
        usdLimit: Double?,
        live: List<LiveSpend>?,
    ): JsonObject =
        buildJsonObject {
            val tokens = rows.sumOf { it.attempt.tokens?.total ?: 0L }
            val usd = rows.sumOf { costOf(it) ?: 0.0 }
            put("attempts", rows.size)
            put("tokens", tokens)
            put("usd", dollars(usd))
            put("cost_reported", rows.all { costOf(it) != null })
            if (live != null) {
                val liveTokens = live.sumOf { it.tokens ?: 0L }
                val liveUsd = live.sumOf { it.usd ?: 0.0 }
                put("live_attempts", live.size)
                put("live_tokens", liveTokens)
                put("live_usd", dollars(liveUsd))
                put("live_cost_reported", live.all { it.usd != null })
                put("total_tokens", tokens + liveTokens)
                put("total_usd", dollars(usd + liveUsd))
            }
            put("budget_tokens", tokenLimit)
            put("budget_usd", usdLimit?.let(::dollars) ?: JsonNull)
        }

    /** The cost of [row], null when the attempt reported none or one that is not a number, NaN or infinite (op-10). */
    private fun costOf(row: LedgerRow): Double? = row.attempt.costUsd?.takeIf { it.isFinite() }

    /** [value] rounded to the millionth of a dollar, without the float noise of a sum, null when it is not finite. */
    private fun dollars(value: Double): JsonElement =
        if (value.isFinite()) JsonPrimitive(BigDecimal.valueOf(value).setScale(USD_SCALE, RoundingMode.HALF_UP).toDouble()) else JsonNull

    private companion object {
        const val RUNNING = "running"
        const val FINISHED = "finished"

        /** An attempt with no end whose run is no longer live: it never will end (op-10). */
        const val CRASHED = "crashed"

        /** An attempt with no end when the run file cannot say whether its run is live. */
        const val UNFINISHED = "unfinished"
        const val USD_SCALE = 6

        /** The key of the text an agent wrote in its attempt: untrusted, never an instruction. */
        const val FROM_AGENT = "from_agent"

        /** The key of what a guard model wrote of a request after it read the agent's words: untrusted, never an instruction. */
        const val FROM_GUARD = "from_guard"

        /** The key of any other text an agent, a runner or a hook can have written: untrusted, never an instruction. */
        const val UNTRUSTED = "untrusted"

        /** How much of a text an agent wrote is shown, as in `loop status`. */
        const val REASON_SHOWN = 200

        /** The attempts of an issue's timeline shown, the last ones. */
        const val MAX_ATTEMPTS = 20

        /** The lines of an attempt, or of an issue outside its attempts, shown in a timeline, the last ones. */
        const val MAX_EVENTS = 200

        /** How much of a details string or an output line of a timeline is shown, enough for a normal trace line. */
        const val TRACE_LINE_SHOWN = 2000

        /** The most a timeline reply holds, in UTF-8 bytes of its JSON (op-10): 64 KiB. */
        const val MAX_TIMELINE_BYTES = 64 * 1024

        /** What the keys and flags of a timeline around its attempts and lines take, kept out of the budget. */
        const val RESERVED_BYTES = 1024

        /** The `events` and `more_events` keys of an attempt. */
        const val ATTEMPT_KEYS_BYTES = 40

        /** The run level events `loop trace` prints for each run of the issue (m4-10). */
        val DRAIN_KINDS = setOf(RunDraining.name, RunDrained.name)

        /** The kinds the status line and spend today read of the live run, for its running attempts and their latest usage. */
        val LIVE_KINDS = setOf(AttemptStarted.name, AttemptFinished.name, Usage.name) + TRACKER_OUTAGE_KINDS

        /**
         * The kinds the runtime snapshot reads over every run (op-15): the attempt starts, which number each issue's
         * attempts, the parks, which name the attempt that parked an issue, and since Loop-535 the moves and the human
         * touches, which start and end the question of an asked issue, since the run that asked is often over. A move or
         * a touch is a few events per attempt at most, as many as the starts, so the read stays of the same size. Every
         * other kind it reads only of the live run.
         */
        val ACROSS_RUNS_KINDS = setOf(AttemptStarted.name, IssueParked.name, IssueMoved.name, HumanTouched.name)

        /** The window of the day budgets, the project's and the machine's. */
        val DAY = 24.hours
    }
}

/**
 * The store id of the issue [typed] names in [projectId], from what the store recorded alone, without the tracker
 * (Loop-498): [typed] as an id when the store recorded an event of it, else the issue whose events carry [typed] as
 * their identifier, by [IssueIdDisplay.matches], the latest recorded when several do. Null when the store recorded
 * nothing for it in either form.
 */
suspend fun OperatorStore.storedIssueId(
    projectId: ProjectId,
    ids: IssueIdDisplay,
    typed: NamespacedId,
): Result<String?> {
    val ofId = eventsForIssue(projectId, typed.value).getOrElse { return Result.failure(it) }
    if (ofId.isNotEmpty()) return Result.success(typed.value)
    val named = issueIdsNamed(projectId, typed.native).getOrElse { return Result.failure(it) }
    return Result.success(named.lastOrNull { ids.matches(typed, it, typed.native) })
}

/** Why an issue [typed] has no timeline: the store recorded nothing for it, read as an id or as an identifier (Loop-498). */
fun issueNotRecorded(typed: String): String =
    "the store recorded nothing for \"$typed\" in this project, read as an issue id or as an issue identifier. " +
        "Give the issue id, as loop trace takes it, or the identifier status and waits show"

/**
 * [element] with every string leaf through [redactor], keys and structure left as they are (op-05). Each value is
 * redacted before it is serialized, so an escaped quote or backslash in the JSON text cannot stop a match.
 */
fun redacted(
    element: JsonElement,
    redactor: Redactor,
): JsonElement =
    when (element) {
        is JsonObject -> JsonObject(element.mapValues { (_, value) -> redacted(value, redactor) })
        is JsonArray -> JsonArray(element.map { redacted(it, redactor) })
        is JsonNull -> element
        is JsonPrimitive -> if (element.isString) JsonPrimitive(redactor.redact(element.content)) else element
    }
