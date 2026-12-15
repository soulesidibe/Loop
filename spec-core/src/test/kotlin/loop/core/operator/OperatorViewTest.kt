package loop.core.operator

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import loop.api.AttemptId
import loop.api.LedgerAttempt
import loop.api.LedgerRow
import loop.api.LedgerSetup
import loop.api.LedgerTokens
import loop.api.ParkReason
import loop.api.ParkedIssue
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.Redactor
import loop.api.RunId
import loop.api.WaitingIssue
import loop.core.machine.MachineLimits
import loop.core.trackers.IssueIdDisplay
import loop.core.waiting.Wait
import loop.core.workflow.BudgetsConfig
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

    /** How many times the store's waits were read. */
    private var waitReads = 0

    /** An in memory store of [events] that counts its reads of the waits and has no way to write. */
    private fun storeOf(events: List<RecordedEvent>) =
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

            override suspend fun waits(projectId: ProjectId): Result<List<WaitingIssue>> {
                waitReads++
                return Result.success(waits.filter { it.projectId == projectId })
            }

            override suspend fun attemptRowsSince(
                projectId: ProjectId,
                since: Instant,
            ) = Result.success(ledger.filter { it.attempt.projectId == projectId && it.attempt.finishedAt > since })

            override suspend fun machineAttemptRowsSince(since: Instant) = Result.success(ledger.filter { it.attempt.finishedAt > since })
        }

    private val store = storeOf(events)

    private fun view(
        machine: MachineLimits? = MachineLimits(perDayTokens = 10_000),
        source: OperatorStore = store,
        machineConfigError: String? = null,
    ) = OperatorView(
        source,
        project,
        ids,
        live,
        BudgetsConfig(perDayTokens = 5000, perDayUsd = 2.0),
        machine,
        machineConfigError = machineConfigError,
        clock = clock,
    )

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
            assertEquals(1, waitReads, "the waits are read once")
        }

    @Test
    fun `waits give each wait with its pull request, each parked issue and each pending request, what the agent wrote apart`() =
        runTest {
            val waits = view().waits().getOrThrow()

            val (approval, ask) = waits.getValue("waits").jsonArray.map { it.jsonObject }
            assertEquals("https://github.com/o/r/pull/7", approval.string("pull_request"))
            assertEquals(true, approval.getValue("for_you").jsonPrimitive.boolean)
            assertEquals(null, ask["question"], "$ask")
            assertEquals("Blue or red?", ask.getValue("from_agent").jsonObject.string("question"))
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
            assertEquals(null, request["action"], "$request")
            assertEquals(null, request["reason"], "$request")
            val fromAgent = request.getValue("from_agent").jsonObject
            assertEquals("registry.npmjs.org (ports 443 and 80)", fromAgent.string("action"))
            assertEquals("npm install needs it", fromAgent.string("reason"))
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

    @Test
    fun `what the agent wrote is cut to 200 characters as in loop status`() =
        runTest {
            val long =
                events.map {
                    if (it.kind ==
                        "approval_requested_mid_run"
                    ) {
                        it.copy(data = it.data + ("reason" to "x".repeat(500)))
                    } else {
                        it
                    }
                }

            val reason =
                view(source = storeOf(long))
                    .waits()
                    .getOrThrow()
                    .getValue("approval_requests")
                    .jsonArray
                    .single()
                    .jsonObject
                    .getValue("from_agent")
                    .jsonObject
                    .string("reason")

            assertEquals("x".repeat(200) + "...", reason)
        }

    @Test
    fun `the timeline keeps the last attempts and the last lines of each, and says more were left out`() =
        runTest {
            val many =
                (1..25).flatMap { n ->
                    listOf(
                        event("attempt_started", "t-9", "b-$n", 1000 - n * 10),
                        event(
                            "attempt_finished",
                            "t-9",
                            "b-$n",
                            999 - n * 10,
                        ),
                    )
                } +
                    (1..250).map { n -> event("turn_started", "t-8", "c-1", 300 - n, mapOf("turn" to "$n")) }

            val timeline = view(source = storeOf(many)).timeline("t-9").getOrThrow()
            val attempts = timeline.getValue("attempts").jsonArray.map { it.jsonObject }
            assertEquals(20, attempts.size)
            assertEquals(
                6,
                attempts
                    .first()
                    .getValue("number")
                    .jsonPrimitive.int,
            )
            assertEquals("b-25", attempts.last().string("attempt_id"))
            assertEquals(true, timeline.getValue("more_attempts").jsonPrimitive.boolean)
            assertEquals(
                false,
                attempts
                    .last()
                    .getValue("more_events")
                    .jsonPrimitive.boolean,
            )

            val long = view(source = storeOf(many)).timeline("t-8").getOrThrow()
            assertEquals(false, long.getValue("more_attempts").jsonPrimitive.boolean)
            val attempt =
                long
                    .getValue("attempts")
                    .jsonArray
                    .single()
                    .jsonObject
            val lines = attempt.getValue("events").jsonArray
            assertEquals(200, lines.size)
            assertEquals(true, attempt.getValue("more_events").jsonPrimitive.boolean)
            assertTrue(
                lines
                    .last()
                    .jsonObject
                    .string("details")
                    .orEmpty()
                    .contains("250"),
                "${lines.last()}",
            )
        }

    @Test
    fun `the timeline shows the drains of the issue's runs and the output lines of a failed hook, as loop trace does`() =
        runTest {
            val drain = { run: String, minutesAgo: Int ->
                RecordedEvent(ts = now - minutesAgo.minutes, projectId = project, kind = "run_draining", runId = RunId(run))
            }
            val hook =
                event(
                    "hook_finished",
                    "t-2",
                    "a-2",
                    100,
                    mapOf("hook" to "before_run", "command" to "./setup.sh", "exit_code" to "1", "output" to "one\ntwo\n"),
                )
            val seeded = events + hook + drain("live-run", 85) + drain("other-run", 84)

            val timeline = view(source = storeOf(seeded)).timeline("t-2").getOrThrow()

            val issueLevel = timeline.getValue("issue_level").jsonArray.map { it.jsonObject }
            assertEquals(listOf("run_draining"), issueLevel.map { it.string("kind") }, "only the drain of a run of t-2")
            val line =
                timeline
                    .getValue("attempts")
                    .jsonArray
                    .single()
                    .jsonObject
                    .getValue("events")
                    .jsonArray
                    .map { it.jsonObject }
                    .single { it.string("kind") == "hook_finished" }
            assertEquals(listOf("one", "two"), line.getValue("output").jsonArray.map { it.jsonPrimitive.content })
        }

    /** The lines of the attempt of t-2 in [timeline], by kind. */
    private fun linesOf(
        timeline: JsonObject,
        kind: String,
    ): JsonObject =
        timeline
            .getValue("attempts")
            .jsonArray
            .single()
            .jsonObject
            .getValue("events")
            .jsonArray
            .map { it.jsonObject }
            .single { it.string("kind") == kind }

    /** A failed hook of t-2 named [hook], a details field, and whose output is [output]. */
    private fun failedHook(
        hook: String,
        output: String,
    ) = event(
        "hook_finished",
        "t-2",
        "a-2",
        100,
        mapOf("hook" to hook, "command" to "./setup.sh", "exit_code" to "1", "output" to output),
    )

    @Test
    fun `the timeline cuts a details string and an output line over 2000 characters, and keeps shorter ones whole`() =
        runTest {
            val long = "y".repeat(2500)
            val hook = failedHook("x".repeat(2500), "$long\nshort line\n")

            val timeline = view(source = storeOf(events + hook)).timeline("t-2").getOrThrow()

            val line = linesOf(timeline, "hook_finished")
            val details = line.string("details")!!
            assertEquals(2003, details.length, details)
            assertTrue(details.endsWith("x..."), details.takeLast(10))
            assertEquals(
                listOf("y".repeat(2000) + "...", "short line"),
                line.getValue("output").jsonArray.map { it.jsonPrimitive.content },
            )
            // 1997 characters with "hook=" and " exit_code=1": under the limit, kept whole.
            val short = "b".repeat(1980)
            val whole = view(source = storeOf(events + failedHook(short, "one\n"))).timeline("t-2").getOrThrow()
            val wholeDetails = linesOf(whole, "hook_finished").string("details")!!
            assertTrue(wholeDetails.startsWith("hook=$short ") && wholeDetails.endsWith("exit_code=1"), wholeDetails)
        }

    @Test
    fun `a timeline line is redacted before it is cut, so no part of a secret across the cut reaches the reply`() =
        runTest {
            val secret = "s3cr3t-" + "k".repeat(40)
            // The secret starts 30 characters before the cut, so a cut first would leave a part the redactor misses.
            val line = "z".repeat(1970) + secret + " tail"
            val redactor = Redactor { it.replace(secret, "[redacted:token]") }
            val hook = failedHook("x".repeat(1965) + secret, "$line\n")
            val view =
                OperatorView(
                    storeOf(events + hook),
                    project,
                    ids,
                    live,
                    BudgetsConfig(),
                    null,
                    redactor = redactor,
                    clock = clock,
                )

            val text = redacted(view.timeline("t-2").getOrThrow(), redactor).toString()

            assertTrue("s3cr3t" !in text && "kkkkk" !in text, "no part of the secret: $text")
            assertTrue("z".repeat(1970) + "[redacted:token] tail" in text, "the redacted line is whole, under the limit")
            assertTrue("[redacted:token]" in linesOf(view.timeline("t-2").getOrThrow(), "hook_finished").string("details")!!)
        }

    @Test
    fun `spend today says why the machine config did not read`() =
        runTest {
            val spend = view(machine = MachineLimits(), machineConfigError = "bad yaml").spendToday().getOrThrow()

            assertEquals("bad yaml", spend.string("machine_config_error"))
            assertEquals(null, view().spendToday().getOrThrow()["machine_config_error"])
        }

    @Test
    fun `a cancelled read is cancelled, not a store that cannot be read`() =
        runTest {
            val cancelled =
                object : OperatorStore by store {
                    override suspend fun waits(projectId: ProjectId): Result<List<WaitingIssue>> = throw CancellationException("stop")
                }

            assertFailsWith<CancellationException> { view(source = cancelled).waits() }
            assertFailsWith<CancellationException> { view(source = cancelled).status() }
        }

    @Test
    fun `every string leaf is redacted before it is serialized`() {
        val secret = "s3cr3t"
        val redactor = Redactor { it.replace(secret, "[redacted]") }
        val json =
            buildJsonObject {
                put("plain", "a $secret b")
                put("quoted", "say \"$secret\" and \\$secret")
                put("n", 3)
                put("list", JsonArray(listOf(JsonPrimitive(secret), JsonNull)))
                put("nested", buildJsonObject { put("x", secret) })
            }

        val text = redacted(json, redactor).toString()

        assertTrue(secret !in text, text)
        assertEquals(5, Regex("\\[redacted]").findAll(text).count(), text)
        assertTrue("\"n\":3" in text, text)
    }

    private fun lineView(
        liveRun: RunId? = live,
        budgets: BudgetsConfig = BudgetsConfig(perDayTokens = 5000, perDayUsd = 2.0),
        source: OperatorStore = store,
    ) = OperatorView(source, project, ids, liveRun, budgets, MachineLimits(perDayTokens = 10_000), clock = clock)

    @Test
    fun `the status line gives what runs, what waits for the operator and the project's spend today against its budget`() =
        runTest {
            // t-1 runs; the approval of t-2, the question of t-3 and the mid-run request of t-1 wait for the operator.
            assertEquals("Loop: 1 running, 3 waiting for you, \$0.25 of \$2.00 today", lineView().line().getOrThrow())
            assertEquals("Loop: 1 running, 3 waiting for you, \$0.25 today", lineView(budgets = BudgetsConfig()).line().getOrThrow())
        }

    @Test
    fun `the status line says no run when none is live, and the waits still wait`() =
        runTest {
            assertEquals("Loop: no run, 3 waiting for you, \$0.25 of \$2.00 today", lineView(liveRun = null).line().getOrThrow())
        }

    @Test
    fun `the status line counts the running attempts as status does, from the attempt starts and ends only`() =
        runTest {
            val asked = mutableSetOf<String>()
            val more =
                events +
                    listOf(
                        event("attempt_started", "t-6", "a-6", 15),
                        event("attempt_started", "t-7", "a-7", 14),
                        event("attempt_finished", "t-7", "a-7", 5, mapOf("outcome" to "failed")),
                    )
            val counting =
                object : OperatorStore by storeOf(more) {
                    override suspend fun eventsOfKinds(
                        projectId: ProjectId,
                        kinds: Set<String>,
                    ): Result<List<RecordedEvent>> {
                        asked += kinds
                        return Result.success(more.filter { it.projectId == projectId && it.kind in kinds })
                    }
                }

            val line = lineView(source = counting).line().getOrThrow()

            val status = lineView(source = storeOf(more)).status().getOrThrow()
            val running = status.getValue("running").jsonArray.size
            assertEquals(2, running)
            assertTrue(line.startsWith("Loop: $running running, "), line)
            assertTrue("turn_started" !in asked && "usage" !in asked, "$asked")
        }

    @Test
    fun `the status line fails when the store cannot be read, it does not throw`() =
        runTest {
            val broken =
                object : OperatorStore by store {
                    override suspend fun attemptRowsSince(
                        projectId: ProjectId,
                        since: Instant,
                    ): Result<List<LedgerRow>> = Result.failure(IllegalStateException("locked"))
                }

            assertEquals("locked", lineView(source = broken).line().exceptionOrNull()?.message)
        }
}
