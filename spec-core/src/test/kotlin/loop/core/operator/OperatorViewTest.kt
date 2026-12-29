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
import loop.core.trackers.NamespacedId
import loop.core.waiting.Wait
import loop.core.workflow.BudgetsConfig
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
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

    /** [events] with the sequence numbers a store gives them in that order. */
    private fun sequenced(events: List<RecordedEvent>) = events.mapIndexed { index, event -> SequencedEvent(index + 1L, event) }

    /** How many times the store's waits were read. */
    private var waitReads = 0

    /** An in memory store of [events] that counts its reads of the waits and has no way to write. */
    private fun storeOf(
        events: List<RecordedEvent>,
        waits: List<WaitingIssue> = this.waits,
        ledger: List<LedgerRow> = this.ledger,
    ) = object : OperatorStore {
        override suspend fun eventsOfKinds(
            projectId: ProjectId,
            kinds: Set<String>,
        ) = Result.success(sequenced(events).filter { it.event.projectId == projectId && it.event.kind in kinds })

        override suspend fun eventsForIssue(
            projectId: ProjectId,
            issueId: String,
        ) = Result.success(sequenced(events).filter { it.event.projectId == projectId && it.event.issueId == issueId })

        override suspend fun issueIdsNamed(
            projectId: ProjectId,
            identifier: String,
        ) = Result.success(
            events
                .filter { it.projectId == projectId && it.issueIdentifier == identifier }
                .mapNotNull { it.issueId }
                .distinct(),
        )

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
        liveRun: RunId? = live,
        redactor: Redactor = Redactor.NONE,
        runFileError: String? = null,
    ) = OperatorView(
        source,
        project,
        ids,
        liveRun,
        BudgetsConfig(perDayTokens = 5000, perDayUsd = 2.0),
        machine,
        machineConfigError = machineConfigError,
        redactor = redactor,
        clock = clock,
        runFileError = runFileError,
    )

    private fun JsonObject.string(key: String): String? = this[key]?.takeIf { it != JsonNull }?.jsonPrimitive?.content

    /** The field [key] of the `untrusted` envelope of this object. */
    private fun JsonObject.untrusted(key: String): String? = this["untrusted"]?.jsonObject?.string(key)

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
    fun `status gives the unproved criteria of a result that waits for approval as untrusted text, and nothing for another wait`() =
        runTest {
            val judged =
                Wait
                    .approval(
                        project,
                        "t-2",
                        "t-2",
                        AttemptId("a-2"),
                        live,
                        now - 80.minutes,
                        "review",
                        "f".repeat(40),
                        judgmentCalls = 2,
                        unproved = listOf("The copy\u001bis clear.", "A human reads it."),
                    )
            val waits = waits.map { if (it.issueId == "t-2") judged.toRecord() else it }

            val status = view(source = storeOf(events, waits = waits)).status().getOrThrow()
            val (approval, ask) = status.getValue("waiting").jsonArray.map { it.jsonObject }

            assertEquals(2, approval.getValue("unproved_criteria").jsonPrimitive.int)
            val untrusted = approval.getValue("untrusted").jsonObject
            val texts = untrusted.getValue("unproved_criteria").jsonArray
            assertEquals(listOf("The copy is clear.", "A human reads it."), texts.map { it.jsonPrimitive.content })
            assertEquals(setOf("issue", "attempt_id", "reason", "since", "queue"), ask.keys)
        }

    @Test
    fun `Loop-535 status lists an issue whose agent asked a question in an older run under asked, not waiting for you`() =
        runTest {
            val older = RunId("older-run")
            val asked =
                events +
                    event("attempt_started", "t-6", "a-6", 50).copy(runId = older) +
                    event("issue_moved", "t-6", "a-6", 45, mapOf("to" to "needs_info", "by" to "host")).copy(runId = older) +
                    event("attempt_finished", "t-6", "a-6", 44, mapOf("outcome" to "succeeded")).copy(runId = older)

            val status = view(source = storeOf(asked)).status().getOrThrow()

            val row =
                status
                    .getValue("asked")
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals(setOf("issue", "attempt_id", "since"), row.keys)
            assertEquals("t-6", row.string("issue"))
            assertEquals("a-6", row.string("attempt_id"))
            assertEquals((now - 45.minutes).toString(), row.string("since"))
            // The question is on the tracker, which this view does not read: it is listed, not counted.
            assertEquals(3, status.getValue("waiting_for_you").jsonPrimitive.int)
            assertEquals(
                view()
                    .statusRead()
                    .getOrThrow()
                    .snapshot.asked,
                emptyList(),
            )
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

    /** Loop-498: the events of issue 31, identifier pg-31, an attempt and an issue level line, and of local:7, pg-7. */
    private val named =
        listOf(
            event("attempt_started", "x", "a-31", 50).named("default:31", "pg-31"),
            event("attempt_finished", "x", "a-31", 40, mapOf("outcome" to "succeeded")).named("default:31", "pg-31"),
            event("issue_unparked", "x", null, 30).named("default:31", "pg-31"),
            event("attempt_started", "x", "a-7", 20).named("local:7", "pg-7"),
        )

    private fun RecordedEvent.named(
        issueId: String,
        identifier: String,
    ) = copy(issueId = issueId, issueIdentifier = identifier)

    private fun namedView(ids: IssueIdDisplay) = OperatorView(storeOf(named), project, ids, live, BudgetsConfig(), null, clock = clock)

    @Test
    fun `Loop-498 the timeline of an issue by its identifier is its timeline by its id`() =
        runTest {
            val view = namedView(ids)

            val byId = view.issueTimeline(NamespacedId("default", "31")).getOrThrow()
            val byIdentifier = view.issueTimeline(NamespacedId("default", "pg-31")).getOrThrow()

            assertEquals(byId, byIdentifier)
            assertEquals("pg-31", byId?.string("issue"))
            assertEquals(1, byId?.getValue("attempts")?.jsonArray?.size)
            assertEquals(1, byId?.getValue("issue_level")?.jsonArray?.size)
        }

    @Test
    fun `Loop-498 with trackers, a namespaced identifier is the issue of its own tracker only`() =
        runTest {
            val view = namedView(IssueIdDisplay("default", listOf("default", "local"), namespaced = true))

            val byId = view.issueTimeline(NamespacedId("local", "7")).getOrThrow()
            val byIdentifier = view.issueTimeline(NamespacedId("local", "pg-7")).getOrThrow()

            assertEquals(byId, byIdentifier)
            assertEquals("local:pg-7", byId?.string("issue"))
            assertEquals(1, byId?.getValue("attempts")?.jsonArray?.size)
            assertEquals("default:pg-31", view.issueTimeline(NamespacedId("default", "pg-31")).getOrThrow()?.string("issue"))
            assertNull(view.issueTimeline(NamespacedId("default", "pg-7")).getOrThrow(), "pg-7 is the local tracker's")
        }

    @Test
    fun `Loop-498 an issue the store recorded nothing for, by its id or its identifier, has no timeline`() =
        runTest {
            val view = namedView(ids)

            assertNull(view.issueTimeline(NamespacedId("default", "99")).getOrThrow())
            assertNull(view.issueTimeline(NamespacedId("default", "pg-99")).getOrThrow())
            assertContains(issueNotRecorded("pg-99"), "\"pg-99\"")
            assertContains(issueNotRecorded("pg-99"), "issue id or as an issue identifier")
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
                    .untrusted("details")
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
            assertEquals(
                listOf("one", "two"),
                line
                    .getValue("untrusted")
                    .jsonObject
                    .getValue("output")
                    .jsonArray
                    .map { it.jsonPrimitive.content },
            )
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
            val details = line.untrusted("details")!!
            assertEquals(2003, details.length, details)
            assertTrue(details.endsWith("x..."), details.takeLast(10))
            assertEquals(
                listOf("y".repeat(2000) + "...", "short line"),
                line
                    .getValue("untrusted")
                    .jsonObject
                    .getValue("output")
                    .jsonArray
                    .map { it.jsonPrimitive.content },
            )
            // 1997 characters with "hook=" and " exit_code=1": under the limit, kept whole.
            val short = "b".repeat(1980)
            val whole = view(source = storeOf(events + failedHook(short, "one\n"))).timeline("t-2").getOrThrow()
            val wholeDetails = linesOf(whole, "hook_finished").untrusted("details")!!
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
            assertTrue("[redacted:token]" in linesOf(view.timeline("t-2").getOrThrow(), "hook_finished").untrusted("details")!!)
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
                    ): Result<List<SequencedEvent>> {
                        asked += kinds
                        return Result.success(sequenced(more).filter { it.event.projectId == projectId && it.event.kind in kinds })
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
            // op-15: the line reads the day's costs alone, never the ledger rows.
            val broken =
                object : OperatorStore by store {
                    override suspend fun finishedCostsSince(
                        projectId: ProjectId,
                        since: Instant,
                    ): Result<List<Double?>> = Result.failure(IllegalStateException("locked"))
                }

            assertEquals("locked", lineView(source = broken).line().exceptionOrNull()?.message)
        }

    /** The mid-run request of t-1 in [events] with [extra] data, and its other events as they are. */
    private fun withRequest(extra: Map<String, String>): List<RecordedEvent> =
        events.map { if (it.kind == "approval_requested_mid_run") it.copy(data = it.data + extra) else it }

    @Test
    fun `a secret across the 200 character cut of a question or a request reason reaches no reply, not even in part`() =
        runTest {
            val secret = "s3cr3t-" + "k".repeat(40)
            // The secret starts 20 characters before the cut, so a cut before the redaction would leave a part of it.
            val text = "q".repeat(180) + secret + " and more"
            val redactor = Redactor { it.replace(secret, "[redacted:token]") }
            val asked =
                listOf(
                    Wait.ask(project, "t-3", "t-3", AttemptId("a-3"), live, now - 60.minutes, "todo", "product").asking(text).toRecord(),
                )
            val source = storeOf(withRequest(mapOf("reason" to text)), waits = asked)

            val reply = redacted(view(source = source, redactor = redactor).waits().getOrThrow(), redactor).toString()

            assertTrue("s3cr3t" !in reply && "kkkk" !in reply, "no part of the secret: $reply")
            assertEquals(2, Regex("q{180}\\[redacted:token]").findAll(reply).count(), reply)
        }

    @Test
    fun `a timed out request and one a guard still checks do not wait for the operator, and a timed out one is listed apart`() =
        runTest {
            val timedOut = withRequest(mapOf("deadline" to (now - 1.minutes).toString()))
            val guarded = withRequest(mapOf("guard" to "claude-haiku-5-5"))

            // Only the approval of t-2 and the question of t-3 wait for the operator.
            listOf(timedOut, guarded).forEach { seeded ->
                assertEquals(
                    2,
                    view(source = storeOf(seeded))
                        .status()
                        .getOrThrow()
                        .getValue("waiting_for_you")
                        .jsonPrimitive.int,
                )
                assertEquals(
                    "Loop: 1 running, 2 waiting for you, \$0.25 of \$2.00 today",
                    lineView(source = storeOf(seeded)).line().getOrThrow(),
                )
            }
            val status = view(source = storeOf(timedOut)).status().getOrThrow()
            assertEquals(0, status.getValue("approval_requests").jsonPrimitive.int)
            assertEquals(1, status.getValue("timed_out_requests").jsonPrimitive.int)

            val waits = view(source = storeOf(timedOut)).waits().getOrThrow()
            assertEquals(0, waits.getValue("approval_requests").jsonArray.size)
            val denied =
                waits
                    .getValue("timed_out_requests")
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals("3f9a1c2e", denied.string("id"))
            assertEquals(true, denied.getValue("denied").jsonPrimitive.boolean)
            assertEquals(null, denied["answer_with"], "$denied")
            val clear = denied.string("clear_with")!!
            assertTrue("only clears this listing" in clear && "stays denied" in clear, clear)

            val checking =
                view(source = storeOf(guarded))
                    .waits()
                    .getOrThrow()
                    .getValue("approval_requests")
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals(true, checking.getValue("guard_checking").jsonPrimitive.boolean)
            assertEquals(false, checking.getValue("for_you").jsonPrimitive.boolean)
            assertEquals(JsonNull, checking.getValue("guard_decision"))
        }

    @Test
    fun `a request the guard sent on to the operator says what the guard decided and advised`() =
        runTest {
            val decided =
                event(
                    "guard_decided",
                    "t-1",
                    "a-1",
                    9,
                    mapOf(
                        "subject_kind" to "approval_request",
                        "subject" to "3f9a1c2e",
                        "model" to "claude-haiku-5-5",
                        "answer" to "deny",
                        "decision" to "ask_human",
                        "reason" to "the host\nis unusual",
                    ),
                )
            val seeded = withRequest(mapOf("guard" to "claude-haiku-5-5")) + decided

            val request =
                view(source = storeOf(seeded))
                    .waits()
                    .getOrThrow()
                    .getValue("approval_requests")
                    .jsonArray
                    .single()
                    .jsonObject

            assertEquals(false, request.getValue("guard_checking").jsonPrimitive.boolean)
            assertEquals(true, request.getValue("for_you").jsonPrimitive.boolean)
            val decision = request.getValue("guard_decision").jsonObject
            assertEquals("ask_human", decision.string("decision"))
            assertEquals("claude-haiku-5-5", decision.string("model"))
            val fromGuard = request.getValue("from_guard").jsonObject
            assertEquals("the host is unusual", fromGuard.string("guard_reason"))
            assertEquals("the guard advises deny: the host is unusual", fromGuard.string("guard_advice"))
        }

    @Test
    fun `a merge wait gives its pull request url and number`() =
        runTest {
            val merging =
                listOf(
                    Wait
                        .approval(project, "t-2", "t-2", AttemptId("a-2"), live, now - 80.minutes, "review", "f".repeat(40))
                        .merging(7, "https://github.com/o/r/pull/7", now - 70.minutes)
                        .toRecord(),
                )

            val wait =
                view(source = storeOf(events, waits = merging))
                    .waits()
                    .getOrThrow()
                    .getValue("waits")
                    .jsonArray
                    .single()
                    .jsonObject

            assertEquals("merge", wait.string("reason"))
            assertEquals("https://github.com/o/r/pull/7", wait.string("pull_request"))
            assertEquals(7, wait.getValue("pull_request_number").jsonPrimitive.int)
        }

    /** The single attempt of t-1 in the timeline of [view]. */
    private suspend fun attemptOfT1(view: OperatorView): JsonObject =
        view
            .timeline("t-1")
            .getOrThrow()
            .getValue("attempts")
            .jsonArray
            .single()
            .jsonObject

    @Test
    fun `an attempt with no end is running only while its run is live, crashed once it is not, unfinished when the run file cannot say`() =
        runTest {
            assertEquals("running", attemptOfT1(view()).string("outcome"))
            val crashed = attemptOfT1(view(liveRun = null))
            assertEquals("crashed", crashed.string("outcome"))
            assertEquals("crashed", attemptOfT1(view(liveRun = RunId("a-later-run"))).string("outcome"))
            val unknown = view(liveRun = null, runFileError = "bad json")
            assertEquals("unfinished", attemptOfT1(unknown).string("outcome"))
            assertEquals("bad json", unknown.timeline("t-1").getOrThrow().string("run_file_error"))
        }

    @Test
    fun `the timeline orders the lines outside an attempt by their sequence, not their time`() =
        runTest {
            // Recorded in this order, the second with an earlier clock than the first, as after a clock step back.
            val first = RecordedEvent(ts = now - 1.minutes, projectId = project, kind = "run_draining", runId = live)
            val second = RecordedEvent(ts = now - 5.minutes, projectId = project, kind = "run_drained", runId = live)

            val timeline = view(source = storeOf(events + first + second)).timeline("t-1").getOrThrow()

            assertEquals(
                listOf("run_draining", "run_drained"),
                timeline.getValue("issue_level").jsonArray.map { it.jsonObject.string("kind") },
            )
        }

    @Test
    fun `the timeline shows a kind Loop does not know, and the turns, tokens and reason of each attempt`() =
        runTest {
            val seeded =
                events +
                    listOf(
                        event("usage", "t-2", "a-2", 95, mapOf("attempt_tokens" to "4321")),
                        event("future_kind", "t-2", "a-2", 94, mapOf("note" to "two words")),
                    )
            // The end of a-2 with its turns and reason.
            val finished =
                seeded.map {
                    if (it.kind == "attempt_finished" && it.issueId == "t-2") {
                        it.copy(data = mapOf("outcome" to "failed", "turns" to "3", "reason" to "runner\nerror"))
                    } else {
                        it
                    }
                }

            val attempt =
                view(source = storeOf(finished))
                    .timeline("t-2")
                    .getOrThrow()
                    .getValue("attempts")
                    .jsonArray
                    .single()
                    .jsonObject

            assertEquals(3, attempt.getValue("turns").jsonPrimitive.int)
            assertEquals(4321, attempt.getValue("tokens").jsonPrimitive.long)
            assertEquals("runner error", attempt.untrusted("reason"))
            val unknown =
                attempt
                    .getValue("events")
                    .jsonArray
                    .map { it.jsonObject }
                    .single { it.string("kind") == "future_kind" }
            assertEquals("future_kind", unknown.string("name"))
            assertEquals("note=\"two words\"", unknown.untrusted("details"))
            assertEquals(false, unknown.getValue("known_kind").jsonPrimitive.boolean)
        }

    @Test
    fun `a timeline of many long lines stays under 64 KiB, keeps the latest attempt and says it was truncated`() =
        runTest {
            val many =
                (1..20).flatMap { n ->
                    listOf(event("attempt_started", "t-9", "b-$n", 5000 - n * 100)) +
                        (1..200).map { line ->
                            failedHook("x".repeat(1900) + "$n-$line", "out\n").copy(issueId = "t-9", attemptId = AttemptId("b-$n"))
                        }
                }

            val timeline = view(source = storeOf(many)).timeline("t-9").getOrThrow()

            val size = timeline.toString().encodeToByteArray().size
            assertTrue(size <= 64 * 1024, "the reply is $size bytes")
            assertEquals(true, timeline.getValue("truncated").jsonPrimitive.boolean)
            assertEquals(true, timeline.getValue("more_attempts").jsonPrimitive.boolean)
            val last =
                timeline
                    .getValue("attempts")
                    .jsonArray
                    .last()
                    .jsonObject
            assertEquals("b-20", last.string("attempt_id"))
            assertEquals(true, last.getValue("more_events").jsonPrimitive.boolean)
            val newest =
                last
                    .getValue("events")
                    .jsonArray
                    .last()
                    .jsonObject
            assertTrue(newest.untrusted("details")!!.contains("20-200"), "the newest line is kept")
            assertEquals(
                false,
                view()
                    .timeline("t-2")
                    .getOrThrow()
                    .getValue("truncated")
                    .jsonPrimitive.boolean,
            )
        }

    @Test
    fun `a cost that is not a finite number is left out of the sums and says the cost is not all reported`() =
        runTest {
            val corrupt =
                ledger +
                    listOf(
                        row(project, "t-6", 10, Double.NaN, 1),
                        row(project, "t-7", 10, Double.POSITIVE_INFINITY, 1),
                        row(project, "t-8", 10, Double.NEGATIVE_INFINITY, 1),
                    )
            val source = storeOf(events, ledger = corrupt)

            val spend = view(source = source).spendToday().getOrThrow()

            val ofProject = spend.getValue("project").jsonObject
            assertEquals(4, ofProject.getValue("attempts").jsonPrimitive.int)
            assertEquals(0.25, ofProject.getValue("usd").jsonPrimitive.double)
            assertEquals(false, ofProject.getValue("cost_reported").jsonPrimitive.boolean)
            assertEquals(
                true,
                view()
                    .spendToday()
                    .getOrThrow()
                    .getValue("project")
                    .jsonObject
                    .getValue("cost_reported")
                    .jsonPrimitive.boolean,
            )
            assertEquals("Loop: 1 running, 3 waiting for you, \$0.25 of \$2.00 today", lineView(source = source).line().getOrThrow())
        }

    @Test
    fun `an attempt with no cost reported says so instead of counting it as nothing spent`() =
        runTest {
            val unreported = ledger + row(project, "t-6", 10, 0.0, 1).let { it.copy(attempt = it.attempt.copy(costUsd = null)) }

            val ofProject =
                view(source = storeOf(events, ledger = unreported))
                    .spendToday()
                    .getOrThrow()
                    .getValue("project")
                    .jsonObject

            assertEquals(false, ofProject.getValue("cost_reported").jsonPrimitive.boolean)
        }

    @Test
    fun `spend today gives what the running attempts of the live run spent so far, apart and in the totals`() =
        runTest {
            val withCost = events.map { if (it.kind == "usage") it.copy(data = it.data + ("total_cost_usd" to "0.1")) else it }

            val ofProject =
                view(source = storeOf(withCost))
                    .spendToday()
                    .getOrThrow()
                    .getValue("project")
                    .jsonObject

            assertEquals(1, ofProject.getValue("live_attempts").jsonPrimitive.int)
            assertEquals(1200, ofProject.getValue("live_tokens").jsonPrimitive.long)
            assertEquals(0.1, ofProject.getValue("live_usd").jsonPrimitive.double)
            assertEquals(2200, ofProject.getValue("total_tokens").jsonPrimitive.long)
            assertEquals(0.35, ofProject.getValue("total_usd").jsonPrimitive.double)
            assertEquals(0.25, ofProject.getValue("usd").jsonPrimitive.double, "usd stays the finished attempts'")
            val noRun =
                view(liveRun = null)
                    .spendToday()
                    .getOrThrow()
                    .getValue("project")
                    .jsonObject
            assertEquals(0, noRun.getValue("live_attempts").jsonPrimitive.int)
            // The usage of the running attempt reports no cost.
            assertEquals(
                false,
                view()
                    .spendToday()
                    .getOrThrow()
                    .getValue("project")
                    .jsonObject
                    .getValue("live_cost_reported")
                    .jsonPrimitive.boolean,
            )
        }

    @Test
    fun `an error of a retry is untrusted, one printable line, redacted and cut`() =
        runTest {
            val secret = "s3cr3t-" + "k".repeat(40)
            val retry =
                event(
                    "retry_scheduled",
                    "t-5",
                    "a-5",
                    3,
                    mapOf("kind" to "failure", "attempt" to "1", "due_at" to now.toString(), "error" to "e".repeat(180) + "\n" + secret),
                )
            val redactor = Redactor { it.replace(secret, "[redacted]") }

            val status = view(source = storeOf(events + retry), redactor = redactor).status().getOrThrow()

            val row =
                status
                    .getValue("retrying")
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals(null, row["error"], "$row")
            assertEquals("e".repeat(180) + " [redacted]", row.untrusted("error"))
        }

    /** What a [recording] store was asked: the kinds read over every run, the runs and kinds read of one run, and the other reads. */
    private class Asked {
        val acrossRuns = mutableSetOf<String>()
        val ofRun = mutableMapOf<RunId, MutableSet<String>>()
        val reads = mutableListOf<String>()
    }

    /** [source] answering as it does, each read written down in [asked]; the reads of one run filter [events] itself. */
    private fun recording(
        events: List<RecordedEvent>,
        asked: Asked,
        source: OperatorStore = storeOf(events),
    ) = object : OperatorStore by source {
        override suspend fun eventsOfKinds(
            projectId: ProjectId,
            kinds: Set<String>,
        ): Result<List<SequencedEvent>> {
            asked.acrossRuns += kinds
            return source.eventsOfKinds(projectId, kinds)
        }

        override suspend fun eventsOfKindsInRun(
            projectId: ProjectId,
            runId: RunId,
            kinds: Set<String>,
        ): Result<List<SequencedEvent>> {
            asked.ofRun.getOrPut(runId) { mutableSetOf() } += kinds
            return Result.success(
                sequenced(events).filter { it.event.projectId == projectId && it.event.runId == runId && it.event.kind in kinds },
            )
        }

        override suspend fun attemptRowsSince(
            projectId: ProjectId,
            since: Instant,
        ): Result<List<LedgerRow>> {
            asked.reads += "attemptRowsSince"
            return source.attemptRowsSince(projectId, since)
        }

        override suspend fun finishedCostsSince(
            projectId: ProjectId,
            since: Instant,
        ): Result<List<Double?>> {
            asked.reads += "finishedCostsSince"
            return source.finishedCostsSince(projectId, since)
        }
    }

    /** [events] with an older run of t-1 before them: its attempt, turns, usage and context reports. */
    private val withHistory: List<RecordedEvent> by lazy {
        val old = RunId("old-run")
        val history =
            (1..50).flatMap { n ->
                listOf(
                    event("attempt_started", "t-1", "old-$n", 600 - n).copy(runId = old),
                    event("turn_started", "t-1", "old-$n", 599 - n, mapOf("turn" to "1")).copy(runId = old),
                    event("usage", "t-1", "old-$n", 599 - n, mapOf("attempt_tokens" to "9")).copy(runId = old),
                    event("context_usage", "t-1", "old-$n", 599 - n).copy(runId = old),
                    event("attempt_finished", "t-1", "old-$n", 598 - n, mapOf("outcome" to "failed")).copy(runId = old),
                )
            }
        history + events
    }

    @Test
    fun `status reads the turns, usage and context reports of the live run only, and its rows are those of every run's events`() =
        runTest {
            val asked = Asked()

            val status = view(source = recording(withHistory, asked)).status().getOrThrow()

            val heavy = setOf("turn_started", "usage", "context_usage", "context_window_unknown")
            assertTrue(asked.acrossRuns.none { it in heavy }, "read over every run: ${asked.acrossRuns}")
            assertEquals(setOf(live), asked.ofRun.keys)
            assertTrue(asked.ofRun.getValue(live).containsAll(heavy), "${asked.ofRun}")
            assertEquals(view(source = storeOf(withHistory)).status().getOrThrow(), status)
            val running =
                status
                    .getValue("running")
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals(51, running.getValue("attempt").jsonPrimitive.int, "the attempt is numbered over every run")
            assertEquals(1, running.getValue("turns").jsonPrimitive.int)
            assertEquals(1200, running.getValue("tokens").jsonPrimitive.long)

            val noRun = Asked()
            view(source = recording(withHistory, noRun), liveRun = null).status().getOrThrow()
            assertTrue(noRun.acrossRuns.none { it in heavy } && noRun.ofRun.isEmpty(), "${noRun.acrossRuns} ${noRun.ofRun}")
        }

    @Test
    fun `the status line reads the live run's attempts and the day's costs only, never a ledger row nor an older run's events`() =
        runTest {
            val asked = Asked()

            val line = lineView(source = recording(withHistory, asked)).line().getOrThrow()

            assertEquals("Loop: 1 running, 3 waiting for you, \$0.25 of \$2.00 today", line)
            assertEquals(setOf(live), asked.ofRun.keys)
            assertTrue(asked.acrossRuns.none { it.startsWith("attempt_") || it in setOf("turn_started", "usage") }, "${asked.acrossRuns}")
            assertEquals(listOf("finishedCostsSince"), asked.reads)
        }

    @Test
    fun `the status line counts what the running attempts of the live run spent so far`() =
        runTest {
            val withCost = events.map { if (it.kind == "usage") it.copy(data = it.data + ("total_cost_usd" to "0.1")) else it }

            assertEquals(
                "Loop: 1 running, 3 waiting for you, \$0.35 of \$2.00 today",
                lineView(source = storeOf(withCost)).line().getOrThrow(),
            )
            assertEquals(
                "Loop: no run, 3 waiting for you, \$0.25 of \$2.00 today",
                lineView(source = storeOf(withCost), liveRun = null).line().getOrThrow(),
            )
        }

    @Test
    fun `the counts of the status line say each part of it apart`() =
        runTest {
            val counts = lineView().lineCounts().getOrThrow()

            assertEquals(LineCounts(running = 1, waiting = 3, requests = 1, usd = 0.25, budgetUsd = 2.0), counts)
            assertEquals(lineView().line().getOrThrow(), counts.line())
        }

    @Test
    fun `a timeline of an issue with no recorded event reads no drain`() =
        runTest {
            val asked = Asked()

            val timeline = view(source = recording(events, asked)).timeline("t-9").getOrThrow()

            assertEquals(0, timeline.getValue("attempts").jsonArray.size)
            assertEquals(emptySet(), asked.acrossRuns)
        }

    @Test
    fun `op-17 the status read of loop status gives the snapshot and the pending requests, the waits read once`() =
        runTest {
            val read = view().statusRead().getOrThrow()

            assertEquals(listOf("t-1"), read.snapshot.running.map { it.issueId })
            assertEquals(listOf("t-2", "t-3"), read.snapshot.waiting.map { it.issueId })
            assertEquals(listOf("t-4"), read.snapshot.parked.map { it.issueId })
            assertEquals(listOf("3f9a1c2e"), read.requests.map { it.id })
            assertEquals(1, waitReads, "the waits are read once")
        }

    /** The other project: o-2 runs in its own live run, o-3 waits for approval, and o-1 spent 50 cents 3 hours ago. */
    private val otherRun = RunId("other-run")

    private val machineStore =
        storeOf(
            events +
                event("attempt_started", "o-2", "b-2", 15).copy(projectId = other, runId = otherRun),
            waits +
                Wait.approval(other, "o-3", "o-3", AttemptId("b-3"), otherRun, now - 10.minutes, "review", "e".repeat(40)).toRecord(),
        )

    private fun machineView(
        liveRuns: Map<ProjectId, RunId?> = mapOf(project to live, other to otherRun),
        machine: MachineLimits? = MachineLimits(perDayUsd = 5.0),
    ) = MachineView(
        machineStore,
        liveRuns.map { (id, run) -> MachineProject(id, run) },
        machine,
        clock = clock,
    )

    @Test
    fun `op-17 the machine wide line sums what runs, what waits for you and the spend of every project, against the machine budget`() =
        runTest {
            val line = machineView().line().getOrThrow()

            // t-1 and o-2 run; the approval, the question and the request of the project and the approval of the other wait for you;
            // t-2 spent 25 cents and o-1 50 cents in the last 24 hours, t-5 is older.
            assertEquals("Loop, 2 active projects: 2 running, 4 waiting for you, \$0.75 of \$5.00 today", line)
        }

    @Test
    fun `op-17 the machine wide line says no run when no project runs, and gives no budget without a machine one`() =
        runTest {
            val line = machineView(mapOf(project to null, other to null), machine = null).line().getOrThrow()

            assertEquals("Loop, 2 active projects: no run, 4 waiting for you, \$0.75 today", line)
        }

    @Test
    fun `op-17 the machine wide status gives each project's status and the totals`() =
        runTest {
            val status = machineView().status().getOrThrow()

            val projects = status.getValue("projects").jsonArray.map { it.jsonObject }
            assertEquals(listOf(project.value, other.value), projects.map { it.string("project") })
            assertEquals(listOf("live-run", "other-run"), projects.map { it.string("run") })
            assertEquals(listOf(3, 1), projects.map { it.getValue("waiting_for_you").jsonPrimitive.int })
            assertEquals(2, status.getValue("running").jsonPrimitive.int)
            assertEquals(4, status.getValue("waiting_for_you").jsonPrimitive.int)
        }

    @Test
    fun `op-17 the machine wide spend gives each project's spend and the machine's against its budget`() =
        runTest {
            val spend = machineView().spendToday().getOrThrow()

            val projects = spend.getValue("projects").jsonArray.map { it.jsonObject }
            assertEquals(listOf(project.value, other.value), projects.map { it.string("project") })
            assertEquals(
                listOf(0.25, 0.5),
                projects.map {
                    it
                        .getValue("spend")
                        .jsonObject
                        .getValue("usd")
                        .jsonPrimitive.double
                },
            )
            val machine = spend.getValue("machine").jsonObject
            assertEquals(0.75, machine.getValue("usd").jsonPrimitive.double)
            assertEquals(5.0, machine.getValue("budget_usd").jsonPrimitive.double)
        }

    @Test
    fun `op-17 a project of the machine is found by its id or a unique prefix of it`() {
        val view = machineView()

        assertEquals(other, view.project(other.value).getOrThrow().id)
        assertEquals(project, view.project("aaaa").getOrThrow().id)
        assertTrue(view.project("cccc").isFailure)
        assertTrue(view.project("").isFailure)
    }

    @Test
    fun `a tracker that does not answer is in the status and at the end of the status line`() =
        runTest {
            val outage =
                RecordedEvent(
                    ts = clock.now(),
                    projectId = project,
                    kind = "tracker_unavailable",
                    runId = live,
                    data = mapOf("tracker" to "gh", "since" to "2026-11-11T09:00:00Z", "reason" to "refused"),
                )
            val source = storeOf(events + outage)

            assertEquals(
                "Loop: 1 running, 3 waiting for you, \$0.25 of \$2.00 today, tracker gh does not answer",
                lineView(source = source).line().getOrThrow(),
            )
            assertEquals(
                """[{"tracker":"gh","since":"2026-11-11T09:00:00Z","untrusted":{"reason":"refused"}}]""",
                view(source = source).status().getOrThrow()["silent_trackers"].toString(),
            )
        }
}
