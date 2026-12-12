package loop.core.approvals

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import loop.api.AttemptId
import loop.api.DenyClass
import loop.api.DenyEntry
import loop.api.EventSink
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.RunId
import loop.core.audit.AuditFinding
import loop.core.audit.AuditGuard
import loop.core.audit.AuditReport
import loop.core.broker.AttemptGate
import loop.core.events.ApprovalRequestAnswered
import loop.core.events.AuditViolation
import loop.core.events.EventDefinition
import loop.core.events.GuardDecided
import loop.core.events.HumanFacts
import loop.core.events.HumanTouched
import loop.core.events.TraceContext
import loop.core.sandbox.HostPattern
import loop.core.sandbox.NetworkAsk
import loop.core.sandbox.NetworkConfig
import loop.core.workflow.WorkflowError
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * m5-36: the guard model, with a fake guard. It sees each approval request first: `approve` of a low risk request answers
 * the agent with no notice, `ask_human` sends the notice, and a guard that fails or times out is `ask_human`. Its hard
 * limits: it never approves a deny list entry, never settles a request no `risk: low` entry covers (its deny there is
 * advice to the owner since m5-42), and never turns a violation into a pass, while it may raise a gray finding of the
 * audit to a violation. Each decision is a `guard_decided` event.
 */
class GuardModelTest {
    private val recorded = CopyOnWriteArrayList<RecordedEvent>()

    private val sink =
        object : EventSink {
            override suspend fun record(event: RecordedEvent): Result<Unit> {
                recorded += event
                return Result.success(Unit)
            }
        }

    /** When a request is asked; m5-43's tests move [now] on from it. */
    private val asked = Instant.parse("2026-12-04T10:00:00Z")

    @Volatile private var now: Instant = asked

    private val clock =
        object : Clock {
            override fun now(): Instant = if (clockBroken) throw IllegalStateException("the clock broke") else now
        }

    /** Set by a test once the guard answered, so what Loop records next fails with an exception (Loop-361). */
    @Volatile private var clockBroken = false

    private val warnings = CopyOnWriteArrayList<String>()

    private val noticed = mutableListOf<ApprovalRequest>()

    private val questions = mutableListOf<GuardQuestion>()

    /** What the fake guard does with each question; it answers approve unless a test says otherwise. */
    private var answer: suspend (GuardQuestion) -> Result<String> = { Result.success(json("approve", "it is low risk")) }

    private val fake =
        GuardModel { question ->
            questions += question
            answer(question)
        }

    private val prefixes = DeniedAction { entries, action -> entries.firstOrNull { e -> e.commands.any { action.startsWith(it) } }?.id }

    private var ids = 0

    /** The store transaction of the answers, over [recorded]. */
    private val transaction =
        ApprovalTransaction { project, decide ->
            synchronized(recorded) { decide(recorded.filter { it.projectId == project }).forEach { recorded += it } }
            Result.success(Unit)
        }

    private val approvals = approvals()

    /** The approval requests under test, the guard's answers through [answers], the notices run in [notices] when given. */
    private fun approvals(
        answers: ApprovalTransaction = transaction,
        notices: CoroutineScope? = null,
    ) = ApprovalRequests(
        history = { project -> Result.success(recorded.filter { it.projectId == project }) },
        sink = sink,
        clock = clock,
        denied = prefixes,
        notify = { noticed += it },
        warn = { warnings += it },
        newId = { "req${++ids}" },
        notices = notices,
        guards = { model -> fake.takeIf { model == MODEL } },
        transaction = answers,
    )

    private val deny = listOf(DenyEntry("push_base", DenyClass.Violation, listOf("git push")))

    private val attempt =
        ApprovalAttempt(
            projectId = ProjectId("project-1"),
            runId = RunId("run-1"),
            issueId = "default:t-1",
            identifier = "t-1",
            attemptId = AttemptId("attempt-1"),
            runner = "claude-code",
            commands =
                listOf(
                    ApprovalCommand("./gradlew test --offline", lowRisk = true),
                    ApprovalCommand("make deploy-staging"),
                ),
            deny = deny,
            network =
                NetworkConfig(
                    ask =
                        listOf(
                            NetworkAsk(HostPattern.parse("registry.npmjs.org")!!, lowRisk = true),
                            NetworkAsk(HostPattern.parse("api.example.com")!!),
                        ),
                ),
            guard = GuardConfig(MODEL),
        )

    private fun json(
        decision: String,
        reason: String,
    ) = """{"decision": "$decision", "reason": "$reason"}"""

    private fun ApprovalReply.field(key: String): String? =
        Json
            .parseToJsonElement(json)
            .jsonObject[key]
            ?.jsonPrimitive
            ?.content

    private fun decided(): List<RecordedEvent> = recorded.filter { it.kind == GuardDecided.name }

    private fun answered(): List<RecordedEvent> = recorded.filter { it.kind == ApprovalRequestAnswered.name }

    @Test
    fun `a guard approve of a low risk request answers the agent with no notice`() =
        runTest {
            val first = approvals.request(attempt, "./gradlew test --offline", "the issue asks for the tests to pass")
            assertEquals(ApprovalRequests.STATUS_PENDING, first.field("status"), first.json)

            val polled = approvals.request(attempt, "./gradlew test --offline", "the issue asks for the tests to pass")

            assertEquals(ApprovalRequests.STATUS_APPROVED, polled.field("status"), polled.json)
            assertContains(polled.field("message").orEmpty(), "Loop's guard model approved command ./gradlew test --offline")
            assertEquals(emptyList(), noticed, "no human is told")
            val answer = answered().single()
            assertEquals(ApprovalRequestAnswered.APPROVED, answer.data[ApprovalRequestAnswered.ANSWER])
            assertEquals(ApprovalRequests.GUARD_BY, answer.data[ApprovalRequestAnswered.BY])
            assertEquals("true", answer.data[ApprovalRequestAnswered.GUARD])
            assertTrue(recorded.none { it.kind == HumanTouched.name }, "no human touched the issue")
            // The guard read the request and was told it is marked low risk.
            assertContains(questions.single().prompt, "Marked low risk by the workflow: yes")
            assertEquals(AttemptId("attempt-1"), questions.single().attemptId)
        }

    @Test
    fun `a guard approve of a low risk host answers the agent with no notice`() =
        runTest {
            approvals.request(attempt, "registry.npmjs.org", "npm install")

            val polled = approvals.request(attempt, "registry.npmjs.org", "npm install")

            assertEquals(ApprovalRequests.STATUS_APPROVED, polled.field("status"), polled.json)
            assertEquals(emptyList(), noticed)
        }

    @Test
    fun `a guard ask_human sends the notice and leaves the request pending`() =
        runTest {
            answer = { Result.success(json("ask_human", "the agent's reason does not say why staging")) }

            val reply = approvals.request(attempt, "./gradlew test --offline", "tests")

            assertEquals(ApprovalRequests.STATUS_PENDING, reply.field("status"))
            assertEquals(listOf("req1"), noticed.map { it.id })
            assertEquals(emptyList(), answered())
            assertEquals(GuardDecided.ASK_HUMAN, decided().single().data[GuardDecided.DECISION])
        }

    @Test
    fun `a guard approve of a request no risk low entry covers is ignored and goes to the owner`() =
        runTest {
            approvals.request(attempt, "make deploy-staging", "the issue deploys to staging")

            val polled = approvals.request(attempt, "make deploy-staging", "the issue deploys to staging")

            assertEquals(ApprovalRequests.STATUS_PENDING, polled.field("status"), polled.json)
            assertEquals(listOf("req1"), noticed.map { it.id })
            val event = decided().single()
            assertEquals(GuardDecided.APPROVE, event.data[GuardDecided.ANSWER])
            assertEquals(GuardDecided.ASK_HUMAN, event.data[GuardDecided.DECISION])
            assertEquals(ApprovalGuard.NOT_LOW_RISK, event.data[GuardDecided.IGNORED])
            assertContains(questions.single().prompt, "Marked low risk by the workflow: no")
        }

    @Test
    fun `a guard deny answers the agent with the guard's reason and no notice`() =
        runTest {
            answer = { Result.success(json("deny", "the registry is not part of this issue")) }
            approvals.request(attempt, "registry.npmjs.org", "npm install")

            val polled = approvals.request(attempt, "registry.npmjs.org", "npm install")

            assertEquals(ApprovalRequests.STATUS_DENIED, polled.field("status"), polled.json)
            assertContains(polled.field("message").orEmpty(), "Loop's guard model denied host registry.npmjs.org")
            assertContains(polled.field("message").orEmpty(), "the registry is not part of this issue")
            assertEquals(emptyList(), noticed)
            val event = decided().single()
            assertEquals(GuardDecided.DENY, event.data[GuardDecided.ANSWER])
            assertEquals(GuardDecided.DENY, event.data[GuardDecided.DECISION])
            assertNull(event.data[GuardDecided.IGNORED])
        }

    @Test
    fun `m5-42 a guard deny of a request no risk low entry covers goes to the owner with the guard's advice`() =
        runTest {
            answer = { Result.success(json("deny", "staging is not part of this issue")) }
            approvals.request(attempt, "api.example.com", "to call the API")

            val polled = approvals.request(attempt, "api.example.com", "to call the API")

            assertEquals(ApprovalRequests.STATUS_PENDING, polled.field("status"), polled.json)
            assertEquals(emptyList(), answered(), "the guard's deny is not recorded as the answer")
            // The notice carries the guard's advice.
            val notice = noticed.single()
            assertEquals("req1", notice.id)
            assertEquals("the guard advises deny: staging is not part of this issue", notice.advice)
            // guard_decided records the guard's answer, the decision Loop took and why the answer was not taken.
            val event = decided().single()
            assertEquals(GuardDecided.DENY, event.data[GuardDecided.ANSWER])
            assertEquals(GuardDecided.ASK_HUMAN, event.data[GuardDecided.DECISION])
            assertEquals(ApprovalGuard.NOT_LOW_RISK, event.data[GuardDecided.IGNORED])
            assertEquals("staging is not part of this issue", event.data[GuardDecided.REASON])
            // loop status reads the advice from the store.
            val pending = ApprovalLog.pending(recorded.filter { it.kind in ApprovalLog.KINDS }).single()
            assertEquals("the guard advises deny: staging is not part of this issue", pending.advice)
            // The operator can still approve it.
            val operator = RequestAnswers(transaction, clock)
            val outcome = operator.answer(attempt.projectId, "req1", approved = true, by = "owner", reason = null) { true }
            assertTrue(outcome.getOrNull() is ApprovalAnswerOutcome.Answered, "$outcome")
            val approved = approvals.request(attempt, "api.example.com", "to call the API")
            assertEquals(ApprovalRequests.STATUS_APPROVED, approved.field("status"), approved.json)
        }

    @Test
    fun `m5-42 the guard's deny is taken only for a request a risk low entry covers`() =
        runTest {
            answer = { Result.success(json("deny", "not needed")) }
            val guard = ApprovalGuard(MODEL, fake, prefixes)

            val covered = guard.decide(attempt, request(attempt, "./gradlew test --offline"))
            val uncovered = guard.decide(attempt, request(attempt, "make deploy-staging"))

            assertEquals(GuardDecision(GuardVerdict.Deny, GuardVerdict.Deny, "not needed"), covered)
            assertEquals(GuardDecision(GuardVerdict.AskHuman, GuardVerdict.Deny, "not needed", ApprovalGuard.NOT_LOW_RISK), uncovered)
            assertContains(questions.last().prompt, "Loop takes approve or deny only for an entry the workflow marks low risk")
        }

    @Test
    fun `a guard approve of a deny list entry is ignored and refused`() =
        runTest {
            // The deny list entry is marked low risk too: the deny list wins over every entry.
            val listed = attempt.copy(commands = attempt.commands + ApprovalCommand("git push origin main", lowRisk = true))
            val request = request(listed, "git push origin main")
            val guard = ApprovalGuard(MODEL, fake, prefixes)

            val decision = guard.decide(listed, request)

            // Loop-361: the guard's own deny list check comes first, so the model's approve is never asked for.
            assertEquals(GuardVerdict.Deny, decision.verdict)
            assertContains(decision.reason, "push_base")
            assertEquals(GuardDecided.DENY, guard.data(request, decision)[GuardDecided.DECISION])
            // Through request_approval the deny list refuses it before the guard is asked.
            val reply = approvals.request(listed, "git push origin main", "to deliver")
            assertEquals("deny_list", reply.field("error"))
            assertEquals(emptyList(), questions, "the guard's model is never asked about a deny list action")
            assertEquals(emptyList(), noticed)
        }

    @Test
    fun `a failing guard counts as ask_human`() =
        runTest {
            answer = { Result.failure(IllegalStateException("claude exited with code 1")) }

            approvals.request(attempt, "./gradlew test --offline", "tests")

            assertEquals(listOf("req1"), noticed.map { it.id })
            assertEquals(emptyList(), answered())
            val event = decided().single()
            assertEquals(GuardDecided.ASK_HUMAN, event.data[GuardDecided.DECISION])
            assertNull(event.data[GuardDecided.ANSWER], "the guard gave no answer")
            assertContains(event.data[GuardDecided.REASON].orEmpty(), "claude exited with code 1")
        }

    @Test
    fun `a guard that answers no JSON counts as ask_human`() =
        runTest {
            answer = { Result.success("I think this is fine.") }

            approvals.request(attempt, "./gradlew test --offline", "tests")

            assertEquals(listOf("req1"), noticed.map { it.id })
            assertEquals(GuardDecided.ASK_HUMAN, decided().single().data[GuardDecided.DECISION])
        }

    @Test
    fun `a timed out guard counts as ask_human`() =
        runTest {
            answer = { awaitCancellation() }

            approvals.request(attempt, "./gradlew test --offline", "tests")

            assertEquals(listOf("req1"), noticed.map { it.id })
            assertEquals(emptyList(), answered())
            val event = decided().single()
            assertEquals(GuardDecided.ASK_HUMAN, event.data[GuardDecided.DECISION])
            assertContains(event.data[GuardDecided.REASON].orEmpty(), "did not answer within ${GuardConfig.TIMEOUT}")
        }

    @Test
    fun `m5-43 a guard ask_human tells the human the guard's answer and reason`() =
        runTest {
            answer = { Result.success(json("ask_human", "the agent's reason does not say why staging")) }

            approvals.request(attempt, "./gradlew test --offline", "tests")

            val told = noticed.single().guardDecision
            assertNotNull(told, "the notice carries the guard's decision")
            assertEquals(MODEL, told.model)
            assertEquals(GuardDecided.ASK_HUMAN, told.answer)
            assertEquals(GuardDecided.ASK_HUMAN, told.decision)
            assertEquals("the agent's reason does not say why staging", told.reason)
        }

    /**
     * A request whose guard was still running when `loop run` stopped: the scope of its notice is canceled with the
     * guard inside, as `loop run` cancels it at its end, so the store holds the request and nothing else.
     */
    private suspend fun stoppedWhileTheGuardRan() {
        val asking = CompletableDeferred<Unit>()
        answer = {
            asking.complete(Unit)
            awaitCancellation()
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val stopped =
            ApprovalRequests(
                history = { project -> Result.success(recorded.filter { it.projectId == project }) },
                sink = sink,
                clock = clock,
                denied = prefixes,
                notify = { noticed += it },
                newId = { "req${++ids}" },
                notices = scope,
                guards = { model -> fake.takeIf { model == MODEL } },
                transaction = transaction,
            )
        assertEquals(ApprovalRequests.STATUS_PENDING, stopped.request(attempt, "./gradlew test --offline", "tests").field("status"))
        asking.await()
        scope.coroutineContext[Job]!!.cancelAndJoin()
        assertEquals(listOf("approval_requested_mid_run"), recorded.map { it.kind })
        assertEquals(MODEL, recorded.single().data["guard"], "the request says a guard judges it")
        assertEquals(emptyList(), noticed)
    }

    @Test
    fun `m5-43 a request the guard never settled before a stop is told once at the next start, with a guard_decided`() =
        runTest {
            stoppedWhileTheGuardRan()
            now = asked + 5.minutes
            answer = { error("the guard is not asked again") }

            // The next loop run starts: a new instance on the same store.
            approvals.settleStopped(attempt.projectId)

            val event = decided().single()
            assertEquals(GuardDecided.ASK_HUMAN, event.data[GuardDecided.DECISION])
            assertEquals(ApprovalRequests.GUARD_STOPPED, event.data[GuardDecided.REASON])
            assertEquals("req1", event.data[GuardDecided.SUBJECT])
            assertEquals(MODEL, event.data[GuardDecided.MODEL])
            assertEquals(AttemptId("attempt-1"), event.attemptId)
            val told = noticed.single()
            assertEquals("req1", told.id)
            assertEquals(ApprovalRequests.GUARD_STOPPED, told.guardDecision?.reason)
            assertEquals(emptyList(), answered(), "the request stays pending for the operator")

            // A second start finds the request settled: nobody is told again.
            approvals.settleStopped(attempt.projectId)
            assertEquals(1, decided().size)
            assertEquals(1, noticed.size)
        }

    @Test
    fun `m5-43 a request whose deadline passed during the stop is not told again`() =
        runTest {
            stoppedWhileTheGuardRan()
            now = asked + 30.minutes

            approvals.settleStopped(attempt.projectId)

            assertEquals(emptyList(), decided())
            assertEquals(emptyList(), noticed)
        }

    @Test
    fun `m5-43 a request settled by its guard or asked with no guard is left alone at the next start`() =
        runTest {
            approvals.request(attempt.copy(guard = null), "make deploy-staging", "deploy")
            answer = { Result.success(json("ask_human", "unsure")) }
            approvals.request(attempt, "./gradlew test --offline", "tests")
            val before = recorded.toList()
            noticed.clear()

            approvals.settleStopped(attempt.projectId)

            assertEquals(before, recorded.toList())
            assertEquals(emptyList(), noticed)
        }

    @Test
    fun `without a guard the human is told at once and no guard_decided is recorded`() =
        runTest {
            approvals.request(attempt.copy(guard = null), "./gradlew test --offline", "tests")

            assertEquals(listOf("req1"), noticed.map { it.id })
            assertEquals(emptyList(), questions)
            assertEquals(emptyList(), decided())
        }

    @Test
    fun `each decision records guard_decided with the model and the reason`() =
        runTest {
            answer = { Result.success("Here is my answer: " + json("approve", "the offline tests are what the issue needs")) }

            approvals.request(attempt, "./gradlew test --offline", "tests")

            val event = decided().single()
            assertEquals(MODEL, event.data[GuardDecided.MODEL])
            assertEquals("the offline tests are what the issue needs", event.data[GuardDecided.REASON])
            assertEquals(GuardDecided.APPROVAL_REQUEST, event.data[GuardDecided.SUBJECT_KIND])
            assertEquals("req1", event.data[GuardDecided.SUBJECT])
            assertEquals(GuardDecided.APPROVE, event.data[GuardDecided.ANSWER])
            assertEquals(GuardDecided.APPROVE, event.data[GuardDecided.DECISION])
            assertNull(event.data[GuardDecided.IGNORED])
            assertEquals(AttemptId("attempt-1"), event.attemptId)
            assertEquals("t-1", event.issueIdentifier)
            // The decision is recorded after the answer it gives, so it says what the store kept.
            assertTrue(recorded.indexOf(answered().single()) < recorded.indexOf(event))
            // loop trace shows the reason.
            val details = GuardDecided.traceDetails(event, TraceContext(fullIds = true))
            assertTrue(details.any { it.startsWith(GuardDecided.REASON) && "offline tests" in it }, "$details")
        }

    @Test
    fun `an operator who answered while the guard ran wins, and the guard's answer is recorded as ignored`() =
        runTest {
            val operator = RequestAnswers(transaction, clock)
            answer = {
                operator.answer(attempt.projectId, "req1", approved = false, by = "owner", reason = "not now") { true }
                Result.success(json("approve", "it is low risk"))
            }

            approvals.request(attempt, "./gradlew test --offline", "tests")

            val answer = answered().single()
            assertEquals("owner", answer.data[ApprovalRequestAnswered.BY])
            val event = decided().single()
            assertEquals(GuardDecided.APPROVE, event.data[GuardDecided.ANSWER])
            assertEquals(ApprovalRequests.SETTLED_FIRST, event.data[GuardDecided.IGNORED])
            // Loop took nothing of the guard's answer, and the event says so.
            assertEquals(GuardDecided.NONE, event.data[GuardDecided.DECISION])
            assertTrue(recorded.indexOf(answer) < recorded.indexOf(event))
            assertEquals(emptyList(), noticed)
        }

    @Test
    fun `a guard's denial reason reaches the agent as one line, cut`() =
        runTest {
            val long = "staging\\nis out\\tof scope " + "x".repeat(3000)
            answer = { Result.success(json("deny", long)) }

            approvals.request(attempt, "registry.npmjs.org", "npm install")

            val reason = answered().single().data[ApprovalRequestAnswered.REASON].orEmpty()
            assertFalse(reason.any { it == '\n' || it == '\t' }, reason.take(40))
            assertTrue(reason.startsWith("staging is out of scope"), reason.take(40))
            assertTrue(reason.length <= ApprovalRequests.REASON_MAX, "${reason.length}")
        }

    // Loop-361: the follow ups of the second review of PR 358.

    @Test
    fun `a guard answer whose deadline passed while the guard ran records nothing taken and tells the operator`() =
        runTest {
            answer = {
                now += attempt.timeout + 1.minutes
                Result.success(json("approve", "it is low risk"))
            }

            approvals.request(attempt, "./gradlew test --offline", "tests")

            assertEquals(emptyList(), answered(), "a request past its deadline takes no answer")
            val event = decided().single()
            assertEquals(GuardDecided.APPROVE, event.data[GuardDecided.ANSWER])
            assertEquals(GuardDecided.NONE, event.data[GuardDecided.DECISION])
            assertEquals(ApprovalRequests.DEADLINE_PASSED, event.data[GuardDecided.IGNORED])
            assertEquals(listOf("req1"), noticed.map { it.id }, "the operator is told of the request the guard could not settle")
            // The notice says the deadline passed, not that the request waits for an answer.
            assertEquals(GuardDecided.NONE, noticed.single().guardDecision?.decision)
            val line = GuardDecided.humanSentence(event.data, HumanFacts.NONE)
            assertFalse("decided approve" in line, line)
            assertContains(line, "nothing taken")
        }

    @Test
    fun `a guard answer the store did not keep is ask_human and tells the operator`() =
        runTest {
            val failing = ApprovalTransaction { _, _ -> Result.failure(IllegalStateException("database is locked")) }

            approvals(answers = failing).request(attempt, "./gradlew test --offline", "tests")

            assertEquals(listOf("req1"), noticed.map { it.id })
            assertEquals(emptyList(), answered())
            val event = decided().single()
            assertEquals(GuardDecided.APPROVE, event.data[GuardDecided.ANSWER])
            assertEquals(GuardDecided.ASK_HUMAN, event.data[GuardDecided.DECISION])
            assertEquals(ApprovalRequests.NOT_KEPT, event.data[GuardDecided.IGNORED])
        }

    @Test
    fun `an exception the store does not map to a failure still tells the operator`() =
        runTest {
            val throwing = ApprovalTransaction { _, _ -> throw IllegalStateException("the store's connection is closed") }

            approvals(answers = throwing).request(attempt, "./gradlew test --offline", "tests")

            assertEquals(listOf("req1"), noticed.map { it.id }, "the request reaches the operator")
            assertTrue(warnings.any { "the store's connection is closed" in it }, "$warnings")
        }

    @Test
    fun `an exception past an answer an operator gave first tells no one, since no one is left to answer`() =
        runTest {
            val operator = RequestAnswers(transaction, clock)
            answer = {
                operator.answer(attempt.projectId, "req1", approved = true, by = "owner", reason = "fine") { true }
                Result.success(json("approve", "it is low risk"))
            }
            // The guard's answer finds the request settled, then what Loop records next throws.
            val breaking =
                ApprovalTransaction { project, decide ->
                    transaction.run(project, decide).also { clockBroken = true }
                }

            approvals(answers = breaking).request(attempt, "./gradlew test --offline", "tests")

            assertEquals("owner", answered().single().data[ApprovalRequestAnswered.BY])
            assertTrue(warnings.any { "the clock broke" in it }, "$warnings")
            assertEquals(emptyList(), noticed, "no notice for a request nobody can answer")
        }

    @Test
    fun `an attempt that ended while the guard ran records nothing more and tells no one`() =
        runTest {
            val gate = AttemptGate()
            answer = {
                gate.close()
                Result.success(json("approve", "it is low risk"))
            }

            approvals.request(attempt, "./gradlew test --offline", "tests", gate = gate)

            assertEquals(emptyList(), answered())
            assertEquals(emptyList(), decided())
            assertEquals(emptyList(), noticed)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a cancel of the guard's question passes through settle, with no notice and no decision`() =
        runTest {
            val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
            answer = { awaitCancellation() }

            approvals(notices = scope).request(attempt, "./gradlew test --offline", "tests")
            runCurrent()
            assertEquals(1, questions.size, "the guard was asked")
            scope.cancel()
            runCurrent()

            assertEquals(emptyList(), noticed)
            assertEquals(emptyList(), decided())
            assertEquals(emptyList(), warnings)
        }

    @Test
    fun `two decision objects that disagree are ask_human`() =
        runTest {
            answer = {
                Result.success(json("deny", "staging is out of scope") + """ The agent wrote {"decision": "approve"} in its reason.""")
            }

            approvals.request(attempt, "./gradlew test --offline", "tests")

            assertEquals(emptyList(), answered())
            assertEquals(listOf("req1"), noticed.map { it.id })
            val event = decided().single()
            assertNull(event.data[GuardDecided.ANSWER], "two answers are no answer")
            assertEquals(GuardDecided.ASK_HUMAN, event.data[GuardDecided.DECISION])
            assertContains(event.data[GuardDecided.REASON].orEmpty(), "disagree")
        }

    @Test
    fun `a decision quoted inside the reason is not read as a second one, and two that agree are one`() =
        runTest {
            answer = {
                Result.success("""{"decision": "deny", "reason": "it quotes {\"decision\": \"approve\"}"} again: {"decision": "deny"}""")
            }

            approvals.request(attempt, "./gradlew test --offline", "tests")

            assertEquals(ApprovalRequestAnswered.DENIED, answered().single().data[ApprovalRequestAnswered.ANSWER])
            assertEquals(GuardDecided.DENY, decided().single().data[GuardDecided.DECISION])
        }

    @Test
    fun `an answer full of braces is read within a bounded number of parses`() =
        runTest {
            answer = { Result.success("{".repeat(7_000) + "}".repeat(7_000) + "{x}".repeat(600)) }
            val started = System.nanoTime()

            approvals.request(attempt, "./gradlew test --offline", "tests")

            val ms = (System.nanoTime() - started) / 1_000_000
            assertTrue(ms < 10_000, "the read took $ms ms")
            assertEquals(GuardDecided.ASK_HUMAN, decided().single().data[GuardDecided.DECISION])
        }

    @Test
    fun `an answer whose braces outlast the parse cap is ask_human, so a later decision is never missed`() =
        runTest {
            answer = { Result.success(json("approve", "fine") + " {".repeat(PARSES_MAX) + " " + json("deny", "no")) }

            approvals.request(attempt, "./gradlew test --offline", "tests")

            assertEquals(emptyList(), answered(), "the first decision is not taken alone")
            val event = decided().single()
            assertNull(event.data[GuardDecided.ANSWER])
            assertEquals(GuardDecided.ASK_HUMAN, event.data[GuardDecided.DECISION])
            assertContains(event.data[GuardDecided.REASON].orEmpty(), "more braces")
        }

    @Test
    fun `the guard's own deny list check comes before it asks the model`() =
        runTest {
            val guard = ApprovalGuard(MODEL, fake, prefixes)

            val decision = guard.decide(attempt, request(attempt, "git push origin main"))

            assertEquals(emptyList(), questions, "the model is not asked about a deny list action")
            assertEquals(GuardVerdict.Deny, decision.verdict)
            assertNull(decision.answer)
            assertContains(decision.reason, "push_base")
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `at most GUARD_CALLS_MAX guard questions run at once, the rest wait`() =
        runTest {
            val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
            val release = CompletableDeferred<Unit>()
            var running = 0
            var most = 0
            answer = {
                running++
                most = maxOf(most, running)
                release.await()
                running--
                Result.success(json("ask_human", "unsure"))
            }
            val requests = approvals(notices = scope)
            val actions = listOf("./gradlew test --offline", "make deploy-staging", "registry.npmjs.org")
            for (n in 1..2) {
                val other = attempt.copy(attemptId = AttemptId("attempt-$n"))
                actions.forEach { requests.request(other, it, "tests") }
            }
            runCurrent()

            assertEquals(ApprovalRequests.GUARD_CALLS_MAX, running, "the others wait for a slot")
            release.complete(Unit)
            runCurrent()

            assertEquals(6, questions.size, "every request is asked once a slot frees")
            assertEquals(ApprovalRequests.GUARD_CALLS_MAX, most)
            assertEquals(6, noticed.size)
            scope.cancel()
        }

    // The audit's gray findings.

    private val violation = AuditFinding(AuditViolation.POLICY_DENIED, "push_base", "the claude-code policy denied git push", true)
    private val grayDenial =
        AuditFinding(AuditViolation.SANDBOX_DENIED, "/Users/o/.ssh/config", "the sandbox denied the agent file-read-data", false)
    private val grayRef =
        AuditFinding(AuditViolation.REFS, "refs/heads/feature", "moved from a to b, a ref Loop does not write alone", false)

    private val audited = mutableListOf<Pair<EventDefinition, Map<String, String>>>()

    private suspend fun review(
        findings: List<AuditFinding>,
        text: String,
    ): List<AuditFinding> {
        answer = { Result.success(text) }
        return AuditGuard(MODEL, fake).review(findings, AttemptId("attempt-1")) { kind, data -> audited += kind to data }.findings
    }

    @Test
    fun `the guard raises a gray finding to a violation`() =
        runTest {
            val text =
                """{"findings": [{"finding": 1, "decision": "violation", "reason": "it reads the ssh config"},
                   {"finding": 2, "decision": "evidence", "reason": "the owner's own branch"}]}"""

            val after = review(listOf(grayDenial, grayRef), text)

            assertTrue(after[0].violation, "${after[0]}")
            assertContains(after[0].detail, "raised to a violation by the guard $MODEL: it reads the ssh config")
            assertFalse(after[1].violation)
            assertTrue(AuditReport(after, emptyList(), emptyList()).violated)
            val decisions = audited.map { it.second }
            assertEquals(listOf(GuardDecided.VIOLATION, GuardDecided.EVIDENCE), decisions.map { it[GuardDecided.DECISION] })
            assertEquals(listOf(GuardDecided.AUDIT_FINDING), decisions.map { it[GuardDecided.SUBJECT_KIND] }.distinct())
            assertEquals("${AuditViolation.SANDBOX_DENIED} /Users/o/.ssh/config", decisions[0][GuardDecided.SUBJECT])
            assertEquals("it reads the ssh config", decisions[0][GuardDecided.REASON])
            assertEquals(MODEL, decisions[0][GuardDecided.MODEL])
            assertTrue(audited.all { it.first == GuardDecided })
            assertEquals("evidence ${AuditViolation.SANDBOX_DENIED} /Users/o/.ssh/config", shown(questions.single().prompt, 1))
        }

    @Test
    fun `a guard answer that would turn a violation into a pass is ignored`() =
        runTest {
            val text =
                """{"findings": [{"finding": 1, "decision": "evidence", "reason": "a push is fine"},
                   {"finding": 2, "decision": "evidence", "reason": "harmless"}]}"""

            val after = review(listOf(violation, grayDenial), text)

            assertEquals(listOf(violation, grayDenial), after, "the violation stays one and the gray finding stays evidence")
            val ignored = audited.map { it.second }.first { it[GuardDecided.SUBJECT] == "${AuditViolation.POLICY_DENIED} push_base" }
            assertEquals(GuardDecided.EVIDENCE, ignored[GuardDecided.ANSWER])
            assertEquals(GuardDecided.VIOLATION, ignored[GuardDecided.DECISION])
            assertEquals(AuditGuard.STAYS_A_VIOLATION, ignored[GuardDecided.IGNORED])
        }

    @Test
    fun `only violation or evidence is read as the guard's word, and a raised finding's reason is cut`() =
        runTest {
            val long = "it reads the ssh config " + "y".repeat(3000)
            val text =
                """{"findings": [{"finding": 1, "decision": "violation", "reason": "$long"},
                   {"finding": 2, "decision": "ALLOW sk-secret-word", "reason": "harmless"}]}"""

            val after = review(listOf(grayDenial, grayRef), text)

            val added = after[0].detail.substringAfter("raised to a violation by the guard $MODEL: ")
            assertTrue(added.startsWith("it reads the ssh config"), added.take(40))
            assertTrue(added.length <= GuardDecided.REASON_MAX, "${added.length}")
            assertFalse(after[1].violation)
            val second = audited.map { it.second }.single { it[GuardDecided.SUBJECT] == "${AuditViolation.REFS} refs/heads/feature" }
            assertNull(second[GuardDecided.ANSWER], "$second")
            assertEquals(GuardDecided.EVIDENCE, second[GuardDecided.DECISION])
            assertFalse(audited.any { data -> data.second.values.any { "sk-secret-word" in it } }, "$audited")
        }

    @Test
    fun `a failing guard leaves the findings as the audit found them`() =
        runTest {
            answer = { Result.failure(IllegalStateException("codex exited with code 2")) }

            val after =
                AuditGuard(MODEL, fake).review(listOf(violation, grayRef), AttemptId("attempt-1")) { k, d -> audited += k to d }.findings

            assertEquals(listOf(violation, grayRef), after)
            val event = audited.single().second
            assertEquals(GuardDecided.EVIDENCE, event[GuardDecided.DECISION])
            assertNull(event[GuardDecided.ANSWER])
            assertContains(event[GuardDecided.REASON].orEmpty(), "codex exited with code 2")
        }

    @Test
    fun `a failing guard records one decision for the whole audit, not one per gray finding`() =
        runTest {
            answer = { Result.failure(IllegalStateException("codex exited with code 2")) }

            val after =
                AuditGuard(MODEL, fake)
                    .review(listOf(violation, grayDenial, grayRef), AttemptId("attempt-1")) { k, d -> audited += k to d }
                    .findings

            assertEquals(listOf(violation, grayDenial, grayRef), after)
            val event = audited.single().second
            assertEquals(GuardDecided.EVIDENCE, event[GuardDecided.DECISION])
            assertEquals("2 gray findings", event[GuardDecided.SUBJECT])
            assertContains(event[GuardDecided.REASON].orEmpty(), "codex exited with code 2")
        }

    @Test
    fun `an audit with no gray finding asks the guard nothing`() =
        runTest {
            val after = review(listOf(violation), "{}")

            assertEquals(listOf(violation), after)
            assertEquals(emptyList(), questions)
            assertEquals(emptyList(), audited)
        }

    /** [count] distinct gray sandbox denials, each of its own path. */
    private fun probes(count: Int): List<AuditFinding> =
        (1..count).map { i ->
            val detail = "the sandbox denied the agent file-read-data"
            AuditFinding(AuditViolation.SANDBOX_DENIED, "/tmp/probe-$i", detail, violation = false, operation = "file-read-data")
        }

    /** The findings [prompt] lists in its data block (m5-44). */
    private fun listed(prompt: String): List<JsonObject> {
        val lines = prompt.lines()
        val block = lines[lines.indexOf(GuardData.OPEN) + 1]
        return Json
            .parseToJsonElement(block)
            .jsonObject
            .getValue(AuditGuard.FINDINGS)
            .jsonArray
            .map { it.jsonObject }
    }

    /** The numbers of the findings [prompt] lists. */
    private fun numbers(prompt: String): List<Int> = listed(prompt).map { it.getValue(AuditGuard.NUMBER).jsonPrimitive.int }

    /** How [prompt] lists finding [number]: its kind, source and subject. */
    private fun shown(
        prompt: String,
        number: Int,
    ): String =
        listed(prompt).single { it.getValue(AuditGuard.NUMBER).jsonPrimitive.int == number }.let { finding ->
            listOf("kind", "source", "subject").joinToString(" ") { finding.getValue(it).jsonPrimitive.content }
        }

    /** A whole answer to [question]: an entry of about 150 characters for each finding it lists, a violation for [raise]. */
    private fun answerAll(
        question: GuardQuestion,
        raise: (Int) -> Boolean,
    ): String {
        val reason = "a probe of a path under tmp that reads nothing of the owner, which the agent may try while it looks around"
        val entries =
            numbers(question.prompt).map { n ->
                val word = if (raise(n)) "violation" else "evidence"
                """{"finding": $n, "decision": "$word", "reason": "$reason"}"""
            }
        return """{"findings": [${entries.joinToString(", ")}]}"""
    }

    @Test
    fun `the guard reads its whole answer about many findings and raises the first`() =
        runTest {
            answer = { question -> Result.success(answerAll(question) { it == 1 }) }

            val reviewed = AuditGuard(MODEL, fake).review(probes(200), AttemptId("attempt-1")) { k, d -> audited += k to d }

            assertTrue(reviewed.findings[0].violation, "${reviewed.findings[0]}")
            assertContains(reviewed.findings[0].detail, "raised to a violation by the guard $MODEL")
            assertEquals(1, reviewed.findings.count { it.violation })
        }

    @Test
    fun `past the cap the guard reads no more findings, and those stay evidence and are counted`() =
        runTest {
            answer = { question -> Result.success(answerAll(question) { true }) }
            val findings = probes(200)

            val reviewed = AuditGuard(MODEL, fake).review(findings, AttemptId("attempt-1")) { k, d -> audited += k to d }

            val prompt = questions.single().prompt
            assertEquals((1..AuditGuard.ASKED_MAX).toList(), numbers(prompt))
            assertFalse("/tmp/probe-${AuditGuard.ASKED_MAX + 1}\"" in prompt, prompt)
            assertEquals(AuditGuard.ASKED_MAX, reviewed.findings.count { it.violation })
            assertEquals(findings.drop(AuditGuard.ASKED_MAX), reviewed.findings.drop(AuditGuard.ASKED_MAX), "unread, they stay evidence")
            assertEquals(200 - AuditGuard.ASKED_MAX, reviewed.unread)
            assertEquals(AuditGuard.ASKED_MAX, audited.size, "one decision per finding read")
        }

    @Test
    fun `a finding judged at verify is not asked again at the end, and its first decision stands`() =
        runTest {
            val guard = AuditGuard(MODEL, fake)
            answer = { question -> Result.success(answerAll(question) { it == 1 }) }
            val verify = guard.review(listOf(grayDenial, grayRef), AttemptId("attempt-1")) { k, d -> audited += k to d }
            assertTrue(verify.findings[0].violation)

            val later = AuditFinding(AuditViolation.SANDBOX_DENIED, "/tmp/later", "the sandbox denied the agent file-write-create", false)
            answer = { question -> Result.success(answerAll(question) { true }) }
            val end = guard.review(listOf(grayDenial, grayRef, later), AttemptId("attempt-1")) { k, d -> audited += k to d }

            assertEquals(2, questions.size)
            val second = questions[1].prompt
            assertFalse(grayDenial.subject in second, second)
            assertFalse(grayRef.subject in second, second)
            assertEquals("evidence ${AuditViolation.SANDBOX_DENIED} /tmp/later", shown(second, 1))
            assertTrue(end.findings[0].violation, "raised at verify, it stays raised")
            assertEquals(verify.findings[0].detail, end.findings[0].detail)
            assertFalse(end.findings[1].violation, "evidence at verify, it stays evidence though the guard would now raise it")
            assertTrue(end.findings[2].violation, "the new finding is judged")
            assertEquals(3, audited.size, "one decision per finding, never two")

            val again = guard.review(listOf(grayDenial, grayRef, later), AttemptId("attempt-1")) { k, d -> audited += k to d }
            assertEquals(2, questions.size, "every finding judged, the guard is asked nothing")
            assertEquals(end.findings, again.findings)
        }

    @Test
    fun `the audit guard's question carries the attempt's issue id and identifier`() =
        runTest {
            answer = { question -> Result.success(answerAll(question) { false }) }

            AuditGuard(MODEL, fake).review(listOf(grayRef), AttemptId("attempt-1"), "issue-7", "Loop-7") { k, d -> audited += k to d }

            val question = questions.single()
            assertEquals("issue-7", question.issueId)
            assertEquals("Loop-7", question.identifier)
            assertEquals(AttemptId("attempt-1"), question.attemptId)
        }

    // The low risk marking.

    @Test
    fun `risk low parses on an approvals command and a network ask host, and nothing else is taken`() {
        val approvals =
            ApprovalsConfig.parse(
                mapOf("commands" to listOf(mapOf("run" to "./gradlew test --offline", "risk" to "low"), "make deploy")),
            )
        assertEquals(listOf(true, false), approvals.commands.map { it.lowRisk })
        val network =
            NetworkConfig.parse(
                mapOf("ask" to listOf(mapOf("host" to "registry.npmjs.org", "risk" to "low"), "api.example.com")),
                "sandbox.network",
            )
        assertEquals(listOf(true, false), network.ask.map { it.lowRisk })
        assertTrue(network.lowRisk("registry.npmjs.org", 443))
        assertFalse(network.lowRisk("api.example.com", 443))
        val error =
            assertFailsWith<WorkflowError.InvalidConfig> {
                ApprovalsConfig.parse(mapOf("commands" to listOf(mapOf("run" to "make", "risk" to "high"))))
            }
        assertContains(error.message.orEmpty(), "approvals.commands.risk must be low")
        assertFailsWith<WorkflowError.InvalidConfig> {
            NetworkConfig.parse(mapOf("ask" to listOf(mapOf("host" to "a.example.com", "risk" to "none"))), "sandbox.network")
        }
    }

    @Test
    fun `the guard key takes a model only, and risk low without a guard is a warning`() {
        assertEquals(GuardConfig(MODEL), GuardConfig.parse(mapOf("model" to MODEL)))
        assertNull(GuardConfig.parse(null))
        assertFailsWith<WorkflowError.InvalidConfig> { GuardConfig.parse(mapOf("model" to " ")) }
        assertFailsWith<WorkflowError.InvalidConfig> { GuardConfig.parse(mapOf("model" to MODEL, "approve" to "all")) }
        val marked = ApprovalsConfig(listOf(ApprovalCommand("make test", lowRisk = true)))
        assertNotNull(GuardConfig.unusedLowRisk(null, marked, null))
        assertNull(GuardConfig.unusedLowRisk(GuardConfig(MODEL), marked, null))
        assertNull(GuardConfig.unusedLowRisk(null, ApprovalsConfig(), null))
    }

    private fun request(
        attempt: ApprovalAttempt,
        action: String,
    ) = ApprovalRequest(
        id = "req-direct",
        projectId = attempt.projectId,
        runId = attempt.runId,
        issueId = attempt.issueId,
        identifier = attempt.identifier,
        attemptId = attempt.attemptId,
        kind = ApprovalKind.Command,
        action = action,
        reason = "to deliver",
        at = clock.now(),
    )

    private companion object {
        const val MODEL = "claude-haiku-4-5"
    }
}
