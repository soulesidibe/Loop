package loop.core.operator

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import loop.api.AttemptId
import loop.api.LedgerAttempt
import loop.api.LedgerRow
import loop.api.LedgerSetup
import loop.api.LedgerTokens
import loop.api.ParkReason
import loop.api.ParkedIssue
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.RunId
import loop.api.WaitingIssue
import loop.core.machine.MachineLimits
import loop.core.trackers.IssueIdDisplay
import loop.core.waiting.Wait
import loop.core.workflow.BudgetsConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** The operator's read model (op-05) on a seeded store: status, waits, an issue's timeline and spend today. */
class OperatorViewTest {
    private val project = ProjectId("aaaaaaaaaaaaaaaa")
    private val other = ProjectId("bbbbbbbbbbbbbbbb")
    private val live = RunId("live-run")
    private val now = Instant.parse("2026-12-15T12:00:00Z")
    private val clock =
        object : Clock {
            override fun now(): Instant = now
        }
    private val ids = IssueIdDisplay("default", listOf("default"), namespaced = false)

    private fun event(
        kind: String,
        issue: String,
        attempt: String?,
        minutesAgo: Int,
        data: Map<String, String> = emptyMap(),
    ) = RecordedEvent(
        ts = now - minutesAgo.minutes,
        projectId = project,
        kind = kind,
        runId = live,
        issueId = issue,
        issueIdentifier = issue,
        attemptId = attempt?.let(::AttemptId),
        data = data,
    )

    private fun row(
        projectId: ProjectId,
        issue: String,
        tokens: Long,
        usd: Double,
        hoursAgo: Int,
    ) = LedgerRow(
        LedgerAttempt(
            projectId = projectId,
            runId = live,
            issueId = issue,
            identifier = issue,
            attemptId = AttemptId("$issue-attempt"),
            setup = LedgerSetup("files", null, "command", null, "t".repeat(64), null),
            startedAt = now - hoursAgo.hours - 1.hours,
            finishedAt = now - hoursAgo.hours,
            outcome = "succeeded",
            reason = null,
            turns = 1,
            issueState = "review",
            tokens = LedgerTokens(tokens, 0, 0, 0),
            costUsd = usd,
            checks = null,
            guards = null,
            verdict = null,
        ),
        number = 1,
        humanTouches = 0,
    )

    private val events =
        listOf(
            event("attempt_started", "t-1", "a-1", 30),
            event("turn_started", "t-1", "a-1", 29, mapOf("turn" to "1")),
            event("usage", "t-1", "a-1", 20, mapOf("attempt_tokens" to "1200")),
            event(
                "approval_requested_mid_run",
                "t-1",
                "a-1",
                10,
                mapOf(
                    "request" to "3f9a1c2e",
                    "action_kind" to "host",
                    "action" to "registry.npmjs.org",
                    "reason" to "npm install\nneeds it",
                    "deadline" to (now + 20.minutes).toString(),
                ),
            ),
            event("attempt_started", "t-2", "a-2", 120),
            event("attempt_finished", "t-2", "a-2", 90, mapOf("outcome" to "succeeded", "turns" to "1")),
        )

    private val waits =
        listOf(
            Wait
                .approval(project, "t-2", "t-2", AttemptId("a-2"), live, now - 80.minutes, "review", "f".repeat(40))
                .commented("https://github.com/o/r/pull/7")
                .toRecord(),
            Wait.ask(project, "t-3", "t-3", AttemptId("a-3"), live, now - 60.minutes, "todo", "product").asking("Blue\nor red?").toRecord(),
        )

    private val parked =
        listOf(
            ParkedIssue(project, "t-4", "t-4", ParkReason.MaxAttempts, "todo", setOf("ready-for-agent"), now - 5.hours, live),
        )

    private val ledger =
        listOf(row(project, "t-2", 1000, 0.25, 2), row(other, "o-1", 500, 0.5, 3), row(project, "t-5", 99, 9.0, 30))

    /** An in memory store that counts its reads and has no way to write. */
    private val store =
        object : OperatorStore {
            override suspend fun eventsOfKinds(
                projectId: ProjectId,
                kinds: Set<String>,
            ) = Result.success(events.filter { it.projectId == projectId && it.kind in kinds })

            override suspend fun eventsForIssue(
                projectId: ProjectId,
                issueId: String,
            ) = Result.success(events.filter { it.projectId == projectId && it.issueId == issueId })

            override suspend fun parked(projectId: ProjectId) = Result.success(parked.filter { it.projectId == projectId })

            override suspend fun waits(projectId: ProjectId): Result<List<WaitingIssue>> =
                Result.success(
                    waits.filter {
                        it.projectId ==
                            projectId
                    },
                )

            override suspend fun attemptRowsSince(
                projectId: ProjectId,
                since: Instant,
            ) = Result.success(ledger.filter { it.attempt.projectId == projectId && it.attempt.finishedAt > since })

            override suspend fun machineAttemptRowsSince(since: Instant) = Result.success(ledger.filter { it.attempt.finishedAt > since })
        }

    private fun view(
        machine: MachineLimits? = MachineLimits(perDayTokens = 10_000),
        source: OperatorStore = store,
    ) = OperatorView(source, project, ids, live, BudgetsConfig(perDayTokens = 5000, perDayUsd = 2.0), machine, clock = clock)

    private fun JsonObject.string(key: String): String? = this[key]?.takeIf { it != JsonNull }?.jsonPrimitive?.content

    @Test
    fun `status gives the running attempt, the waits, the parked issue and what waits for the operator`() =
        runTest {
            val status = view().status().getOrThrow()

            assertEquals("live-run", status.string("run"))
            val running =
                status
                    .getValue("running")
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals("t-1", running.string("issue"))
            assertEquals("a-1", running.string("attempt_id"))
            assertEquals(1, running.getValue("turns").jsonPrimitive.int)
            assertEquals(1200, running.getValue("tokens").jsonPrimitive.long)
            assertEquals(listOf("t-2", "t-3"), status.getValue("waiting").jsonArray.map { it.jsonObject.string("issue") })
            assertEquals(listOf("approval", "ask"), status.getValue("waiting").jsonArray.map { it.jsonObject.string("reason") })
            assertEquals(
                "max_attempts",
                status
                    .getValue("parked")
                    .jsonArray
                    .single()
                    .jsonObject
                    .string("reason"),
            )
            // The approval, the question and the mid-run request.
            assertEquals(3, status.getValue("waiting_for_you").jsonPrimitive.int)
            assertEquals(1, status.getValue("approval_requests").jsonPrimitive.int)
        }

    @Test
    fun `waits give each wait with its pull request, each parked issue and each pending request as one printable line`() =
        runTest {
            val waits = view().waits().getOrThrow()

            val (approval, ask) = waits.getValue("waits").jsonArray.map { it.jsonObject }
            assertEquals("https://github.com/o/r/pull/7", approval.string("pull_request"))
            assertEquals(true, approval.getValue("for_you").jsonPrimitive.boolean)
            assertEquals("Blue or red?", ask.string("question"))
            assertEquals("loop answer", ask.string("answer_with"))
            val park =
                waits
                    .getValue("parked")
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals("t-4", park.string("issue"))
            assertEquals("max_attempts", park.string("reason"))
            val request =
                waits
                    .getValue("approval_requests")
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals("3f9a1c2e", request.string("id"))
            assertEquals("registry.npmjs.org (ports 443 and 80)", request.string("action"))
            assertEquals("npm install needs it", request.string("reason"))
            assertEquals(false, request.getValue("timed_out").jsonPrimitive.boolean)
            assertEquals("loop approve t-1 --request 3f9a1c2e or loop deny t-1 --request 3f9a1c2e", request.string("answer_with"))
        }

    @Test
    fun `the timeline of an issue gives its attempts in start order with how each ended`() =
        runTest {
            val timeline = view().timeline("t-2").getOrThrow()

            assertEquals("t-2", timeline.string("issue"))
            val attempt =
                timeline
                    .getValue("attempts")
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals(1, attempt.getValue("number").jsonPrimitive.int)
            assertEquals("a-2", attempt.string("attempt_id"))
            assertEquals("succeeded", attempt.string("outcome"))
            val running =
                view()
                    .timeline("t-1")
                    .getOrThrow()
                    .getValue("attempts")
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals("running", running.string("outcome"))
            assertTrue(
                running.getValue("events").jsonArray.any { it.jsonObject.string("kind") == "approval_requested_mid_run" },
                "$running",
            )
            assertEquals(
                0,
                view()
                    .timeline("nothing")
                    .getOrThrow()
                    .getValue("attempts")
                    .jsonArray.size,
            )
        }

    @Test
    fun `spend today counts the last 24 hours, the project's against its budgets and the machine's against its own`() =
        runTest {
            val spend = view().spendToday().getOrThrow()

            val project = spend.getValue("project").jsonObject
            assertEquals(1, project.getValue("attempts").jsonPrimitive.int)
            assertEquals(1000, project.getValue("tokens").jsonPrimitive.long)
            assertEquals(0.25, project.getValue("usd").jsonPrimitive.double)
            assertEquals(5000, project.getValue("budget_tokens").jsonPrimitive.long)
            assertEquals(2.0, project.getValue("budget_usd").jsonPrimitive.double)
            val machine = spend.getValue("machine").jsonObject
            assertEquals(1500, machine.getValue("tokens").jsonPrimitive.long)
            assertEquals(0.75, machine.getValue("usd").jsonPrimitive.double)
            assertEquals(10_000, machine.getValue("budget_tokens").jsonPrimitive.long)
            assertEquals(JsonNull, machine.getValue("budget_usd"))
            assertEquals(JsonNull, view(machine = null).spendToday().getOrThrow().getValue("machine"), "no machine config")
        }

    @Test
    fun `a store that cannot be read fails the read, it does not throw`() =
        runTest {
            val broken =
                object : OperatorStore by store {
                    override suspend fun waits(projectId: ProjectId): Result<List<WaitingIssue>> =
                        Result.failure(IllegalStateException("locked"))
                }

            assertEquals("locked", view(source = broken).waits().exceptionOrNull()?.message)
            assertEquals("locked", view(source = broken).status().exceptionOrNull()?.message)
        }
}
