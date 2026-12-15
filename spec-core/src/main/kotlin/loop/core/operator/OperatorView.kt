package loop.core.operator

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import loop.api.LedgerRow
import loop.api.ParkedIssue
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.RunId
import loop.api.WaitingIssue
import loop.core.approvals.ApprovalLog
import loop.core.approvals.ApprovalRequest
import loop.core.events.AttemptFinished
import loop.core.events.AttemptStarted
import loop.core.events.EventDefinitions
import loop.core.events.PrintableText
import loop.core.events.TraceContext
import loop.core.events.TurnEvent
import loop.core.machine.MachineLimits
import loop.core.trackers.IssueIdDisplay
import loop.core.waiting.Wait
import loop.core.workflow.BudgetsConfig
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * The reads the operator's read model makes of the store (op-05). Every one only reads: an implementation must never
 * write, and `loop operator mcp` backs it with a connection SQLite itself keeps read only. Like the store, each returns
 * a failed [Result] instead of throwing, events in recording order.
 */
interface OperatorStore {
    /** Every event of [projectId] whose kind is in [kinds], in recording order. */
    suspend fun eventsOfKinds(
        projectId: ProjectId,
        kinds: Set<String>,
    ): Result<List<RecordedEvent>>

    /** Every event of the issue [issueId] in [projectId], in recording order. */
    suspend fun eventsForIssue(
        projectId: ProjectId,
        issueId: String,
    ): Result<List<RecordedEvent>>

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
}

/**
 * The operator's read model (op-05, story 6 of the Op spec): one place in the core that reads the store, the trace and
 * the ledger and says what Loop is doing, for `loop operator mcp` and since op-06 `loop status --line`. It answers four
 * reads, each a JSON object:
 *
 * - [status]: the live run, its hold, pause and drain, and the running, retrying, waiting, parked and skipped issues,
 *   as `loop status` shows them ([runtimeSnapshot]), with how many waits and mid-run requests wait for the operator.
 * - [waits]: each wait with its reason, its pull request and whether it waits for the operator, each parked issue with
 *   its reason, and each pending mid-run approval request.
 * - [timeline]: the recorded attempts of one issue and the lines `loop trace` shows of them.
 * - [spendToday]: what the finished attempts spent in the last 24 hours, the window of the day budgets, against
 *   `budgets.per_day_*` of the project and the machine's day budgets.
 *
 * It never writes: it holds no sink, and [store] is read only. Nothing here reads the tracker, so it needs no
 * credential. What an agent supplied, a request's action and reason or a question, is one printable line
 * ([PrintableText]), whatever the store holds. [liveRun] is the run the run file names as live, null when none is.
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
    private val clock: Clock = Clock.System,
) {
    /** The runtime snapshot and the counts of what waits for the operator. */
    suspend fun status(): Result<JsonObject> =
        runCatching {
            val snapshot = snapshot()
            val waits = readWaits()
            val requests = pendingRequests()
            buildJsonObject {
                put("project", projectId.value)
                put("run", liveRun?.value)
                put("waiting_for_you", waits.count(::forYou) + requests.size)
                put("hold", snapshot.hold?.let { obj("hold" to it.hold, "next_probe" to it.probeAt, "reason" to it.reason) } ?: JsonNull)
                put(
                    "queue_pause",
                    snapshot.queuePause?.let {
                        obj(
                            "issue" to it.issue,
                            "reason" to it.reason,
                            "since" to it.since.toString(),
                        )
                    } ?: JsonNull,
                )
                put("drain", snapshot.drain?.let { drainOf(it) } ?: JsonNull)
                put("running", JsonArray(snapshot.running.map(::runningOf)))
                put("retrying", JsonArray(snapshot.retrying.map(::retryingOf)))
                put("waiting", JsonArray(snapshot.waiting.map(::waitingOf)))
                put("parked", JsonArray(snapshot.parked.map(::parkedOf)))
                put("skipped", JsonArray(snapshot.skipped.map(::skippedOf)))
                put("approval_requests", requests.size)
            }
        }

    /** Every wait, parked issue and pending mid-run approval request of the project, oldest first. */
    suspend fun waits(): Result<JsonObject> =
        runCatching {
            val waits = readWaits().sortedWith(compareBy({ it.since }, { it.issueId }))
            val parked = store.parked(projectId).getOrThrow().sortedWith(compareBy({ it.parkedAt }, { it.issueId }))
            val now = clock.now()
            buildJsonObject {
                put("waits", JsonArray(waits.map(::waitOf)))
                put("parked", JsonArray(parked.map(::parkOf)))
                put("approval_requests", JsonArray(pendingRequests().map { requestOf(it, now) }))
            }
        }

    /**
     * The timeline of the issue [issueId], a core id: its attempts in start order, each with its number, its run, how it
     * ended and the lines `loop trace` shows inside its block, then the lines recorded outside any attempt that `loop
     * trace` shows. An issue with no recorded event has empty lists.
     */
    suspend fun timeline(issueId: String): Result<JsonObject> =
        runCatching {
            val events = store.eventsForIssue(projectId, issueId).getOrThrow()
            val named = events.lastOrNull { it.issueIdentifier != null }
            val byAttempt = events.filter { it.attemptId != null }.groupBy { it.attemptId }
            buildJsonObject {
                put("issue", named?.let { ids.name(it.issueId, it.issueIdentifier.orEmpty()) } ?: ids.id(issueId))
                put(
                    "attempts",
                    JsonArray(byAttempt.values.mapIndexed { index, ofAttempt -> attemptOf(index + 1, ofAttempt) }),
                )
                put(
                    "issue_level",
                    JsonArray(
                        events
                            .filter { it.attemptId == null && EventDefinitions.of(it.kind)?.trace?.issueLevel == true }
                            .map { lineOf(it, null) },
                    ),
                )
            }
        }

    /**
     * What the attempts that finished in the last 24 hours spent, the project's against `budgets.per_day_*` and, with a
     * machine config, every project's against the machine's day budgets. A running attempt is in no ledger row yet, so it
     * is not counted, as in `loop status`.
     */
    suspend fun spendToday(): Result<JsonObject> =
        runCatching {
            val since = clock.now() - DAY
            val project = store.attemptRowsSince(projectId, since).getOrThrow()
            buildJsonObject {
                put("since", since.toString())
                put("project", spendOf(project, budgets.perDayTokens, budgets.perDayUsd))
                put(
                    "machine",
                    machine?.let { spendOf(store.machineAttemptRowsSince(since).getOrThrow(), it.perDayTokens, it.perDayUsd) } ?: JsonNull,
                )
                put("counts", "finished attempts only, a running attempt is counted once it ends")
            }
        }

    private suspend fun snapshot(): RuntimeSnapshot {
        val events = store.eventsOfKinds(projectId, SNAPSHOT_KINDS).getOrThrow()
        return runtimeSnapshot(events, liveRun, store.parked(projectId).getOrThrow(), readWaits(), drainAsked)
    }

    private suspend fun readWaits(): List<Wait> = store.waits(projectId).getOrThrow().map(Wait::of)

    private suspend fun pendingRequests(): List<ApprovalRequest> =
        ApprovalLog.pending(store.eventsOfKinds(projectId, ApprovalLog.KINDS).getOrThrow())

    /** True when [wait] waits for a human: an approval not yet decided, or a question not yet answered. */
    private fun forYou(wait: Wait): Boolean =
        when (wait) {
            is Wait.Approval -> !wait.approved && !wait.sentBack
            is Wait.Ask -> !wait.answered
            else -> false
        }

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
            put("error", row.error)
        }

    private fun waitingOf(row: WaitingRow): JsonObject =
        buildJsonObject {
            put("issue", name(row.issueId, row.identifier))
            put("attempt_id", row.attempt?.id?.value)
            put("reason", row.reason)
            put("since", row.since.toString())
            put("queue", row.queue)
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
                    put("pull_request_number", wait.pullRequestNumber)
                    put("phase", wait.phase.name.lowercase())
                    put("approved_by", wait.approvedBy)
                }
                is Wait.Ask -> {
                    put("question", wait.question?.let(PrintableText::oneLine))
                    put("answered", wait.answered)
                    put("answer_with", if (forYou(wait)) "loop answer" else null)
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

    private fun requestOf(
        request: ApprovalRequest,
        now: Instant,
    ): JsonObject =
        buildJsonObject {
            val issue = name(request.issueId, request.identifier)
            put("id", request.id)
            put("issue", issue)
            put("attempt_id", request.attemptId.value)
            put("kind", request.kind.wire)
            put("action", PrintableText.oneLine(request.shownAction))
            put("reason", PrintableText.oneLine(request.reason))
            put("since", request.at.toString())
            put("deadline", request.deadline.toString())
            put("timed_out", request.timedOut(now))
            put("answer_with", "loop approve $issue --request ${request.id} or loop deny $issue --request ${request.id}")
        }

    private fun attemptOf(
        number: Int,
        events: List<RecordedEvent>,
    ): JsonObject {
        val first = events.first()
        val started = events.firstOrNull { it.kind == AttemptStarted.name } ?: first
        val finished = events.lastOrNull { it.kind == AttemptFinished.name }
        val thread = events.firstNotNullOfOrNull { it.data[TurnEvent.THREAD_ID] }
        return buildJsonObject {
            put("number", number)
            put("attempt_id", first.attemptId?.value)
            put("run", first.runId?.value)
            put("started", started.ts.toString())
            put("outcome", finished?.data?.get(AttemptFinished.OUTCOME) ?: if (finished == null) RUNNING else FINISHED)
            put("finished", finished?.ts?.toString())
            put(
                "events",
                JsonArray(
                    events
                        .filter { event -> EventDefinitions.of(event.kind)?.showsInTimeline(event) == true }
                        .map { lineOf(it, thread) },
                ),
            )
        }
    }

    /** One line of `loop trace`, as its time, kind, name and details, ids in full. */
    private fun lineOf(
        event: RecordedEvent,
        thread: String?,
    ): JsonObject {
        val definition = EventDefinitions.of(event.kind)
        val details =
            definition?.traceDetails(event, TraceContext(fullIds = true, thread = thread))
                ?: event.data.map { (key, value) -> "$key=$value" }
        return buildJsonObject {
            put("ts", event.ts.toString())
            put("kind", event.kind)
            put("name", definition?.traceName(event) ?: event.kind)
            put("details", details.joinToString(" "))
        }
    }

    private fun spendOf(
        rows: List<LedgerRow>,
        tokenLimit: Long?,
        usdLimit: Double?,
    ): JsonObject =
        buildJsonObject {
            put("attempts", rows.size)
            put("tokens", rows.sumOf { it.attempt.tokens?.total ?: 0L })
            put("usd", dollars(rows.sumOf { it.attempt.costUsd ?: 0.0 }))
            put("budget_tokens", tokenLimit)
            put("budget_usd", usdLimit?.let(::dollars) ?: JsonNull)
        }

    /** [value] rounded to the millionth of a dollar, without the float noise of a sum. */
    private fun dollars(value: Double): JsonPrimitive =
        JsonPrimitive(BigDecimal.valueOf(value).setScale(USD_SCALE, RoundingMode.HALF_UP).toDouble())

    private fun obj(vararg pairs: Pair<String, String?>): JsonObject = JsonObject(pairs.associate { (k, v) -> k to json(v) })

    private fun json(value: String?): JsonElement = value?.let(::JsonPrimitive) ?: JsonNull

    private companion object {
        const val RUNNING = "running"
        const val FINISHED = "finished"
        const val USD_SCALE = 6

        /** The window of the day budgets, the project's and the machine's. */
        val DAY = 24.hours
    }
}
