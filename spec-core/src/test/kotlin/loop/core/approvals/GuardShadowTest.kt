package loop.core.approvals

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import loop.api.AttemptId
import loop.api.EventSink
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.RunId
import loop.core.audit.AuditFinding
import loop.core.audit.AuditGuard
import loop.core.events.ApprovalRequestAnswered
import loop.core.events.ApprovalRequestedMidRun
import loop.core.events.AuditViolation
import loop.core.events.GuardDecided
import loop.core.workflow.WorkflowError
import loop.core.workflow.WorkflowLoader
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * m5-45: the guard in shadow mode. It runs and records each decision as a `guard_decided` marked `shadow`, but every
 * request goes to the operator as if there were no guard, and no gray finding is raised. `enforce`, the default, is the
 * guard of m5-36.
 */
class GuardShadowTest {
    private val recorded = CopyOnWriteArrayList<RecordedEvent>()

    private val sink =
        object : EventSink {
            override suspend fun record(event: RecordedEvent): Result<Unit> {
                recorded += event
                return Result.success(Unit)
            }
        }

    /** Set once the guard answered, so what Loop records next fails with an exception (Loop-361). */
    @Volatile private var clockBroken = false

    private var breakClockOnAnswer = false

    private val clock =
        object : Clock {
            override fun now(): Instant {
                check(!clockBroken) { "the clock broke" }
                return Instant.parse("2026-12-12T10:00:00Z")
            }
        }

    private val noticed = mutableListOf<ApprovalRequest>()

    private var answer: String = """{"decision": "approve", "reason": "the offline tests are low risk"}"""

    private val asked = mutableListOf<GuardQuestion>()

    private val fake =
        GuardModel { question ->
            asked += question
            if (breakClockOnAnswer) clockBroken = true
            Result.success(answer)
        }

    private val transaction =
        ApprovalTransaction { project, decide ->
            synchronized(recorded) { decide(recorded.filter { it.projectId == project }).forEach { recorded += it } }
            Result.success(Unit)
        }

    private var ids = 0

    private val approvals =
        ApprovalRequests(
            history = { project -> Result.success(recorded.filter { it.projectId == project }) },
            sink = sink,
            clock = clock,
            denied = { _, _ -> null },
            notify = { noticed += it },
            newId = { "req${++ids}" },
            guards = { model -> fake.takeIf { model == MODEL } },
            transaction = transaction,
        )

    private fun attempt(guard: GuardConfig) =
        ApprovalAttempt(
            projectId = ProjectId("project-1"),
            runId = RunId("run-1"),
            issueId = "default:t-1",
            identifier = "t-1",
            attemptId = AttemptId("attempt-1"),
            runner = "claude-code",
            commands = listOf(ApprovalCommand("./gradlew test --offline", lowRisk = true)),
            deny = emptyList(),
            guard = guard,
        )

    private fun ApprovalReply.status(): String? =
        Json
            .parseToJsonElement(json)
            .jsonObject["status"]
            ?.jsonPrimitive
            ?.content

    @Test
    fun `in shadow a guard approve of a risk low request leaves it pending, tells the operator and is marked shadow`() =
        runTest {
            val shadow = attempt(GuardConfig(MODEL, mode = GuardMode.Shadow))

            approvals.request(shadow, "./gradlew test --offline", "the issue asks for the tests to pass")
            val polled = approvals.request(shadow, "./gradlew test --offline", "the issue asks for the tests to pass")

            assertEquals(ApprovalRequests.STATUS_PENDING, polled.status(), polled.json)
            assertEquals(listOf("req1"), noticed.map { it.id }, "the operator is told")
            assertNull(noticed.single().guardDecision, "the operator reads the request as if there were no guard")
            assertNull(noticed.single().advice)
            assertEquals(emptyList(), recorded.filter { it.kind == ApprovalRequestAnswered.name }, "nobody answered")
            assertEquals(1, asked.size, "the guard still ran")
            val decided = recorded.single { it.kind == GuardDecided.name }
            assertEquals(GuardDecided.SHADOW, decided.data[GuardDecided.MODE])
            assertEquals(GuardDecided.APPROVE, decided.data[GuardDecided.ANSWER])
            assertEquals(GuardDecided.APPROVE, decided.data[GuardDecided.DECISION], "what enforce would have taken")
            // No guard checks the request as the store and loop status read it.
            val request = recorded.single { it.kind == ApprovalRequestedMidRun.name }
            assertNull(request.data[ApprovalRequestedMidRun.GUARD])
            val folded = ApprovalLog.requests(recorded).single()
            assertFalse(folded.guardChecking)
            assertNull(folded.guardDecision)
            assertContains(polled.json, "A human was asked")
        }

    @Test
    fun `in enforce the same approve answers the request and its guard_decided has no mode`() =
        runTest {
            val enforce = attempt(GuardConfig(MODEL))

            approvals.request(enforce, "./gradlew test --offline", "tests")

            assertEquals(emptyList(), noticed)
            assertEquals(1, recorded.count { it.kind == ApprovalRequestAnswered.name })
            assertNull(recorded.single { it.kind == GuardDecided.name }.data[GuardDecided.MODE])
        }

    @Test
    fun `in shadow a gray finding the guard calls a violation stays evidence`() =
        runTest {
            val gray = AuditFinding(AuditViolation.SANDBOX_DENIED, "/Users/o/.ssh/config", "the sandbox denied a read", false)
            answer = """{"findings": [{"finding": 1, "decision": "violation", "reason": "it reads the ssh config"}]}"""
            val decisions = mutableListOf<Map<String, String>>()

            val after =
                AuditGuard(MODEL, fake, shadow = true).review(listOf(gray), AttemptId("attempt-1")) { _, data -> decisions += data }

            assertEquals(listOf(gray), after.findings, "the finding stays evidence, unchanged")
            val decided = decisions.single()
            assertEquals(GuardDecided.VIOLATION, decided[GuardDecided.ANSWER])
            assertEquals(GuardDecided.VIOLATION, decided[GuardDecided.DECISION], "what enforce would have taken")
            assertEquals(GuardDecided.SHADOW, decided[GuardDecided.MODE])
            // A later audit of the attempt keeps it evidence and does not ask again.
            val again = AuditGuard(MODEL, fake, shadow = true)
            assertEquals(listOf(gray), again.review(listOf(gray), AttemptId("attempt-1")) { _, _ -> }.findings)
        }

    @Test
    fun `Loop-361 in shadow a failed audit question records one decision, marked shadow`() =
        runTest {
            val gray =
                listOf(
                    AuditFinding(AuditViolation.SANDBOX_DENIED, "/Users/o/.ssh/config", "the sandbox denied a read", false),
                    AuditFinding(AuditViolation.SANDBOX_DENIED, "/Users/o/.aws/config", "the sandbox denied a read", false),
                )
            answer = "I cannot judge these."
            val decisions = mutableListOf<Map<String, String>>()

            val after = AuditGuard(MODEL, fake, shadow = true).review(gray, AttemptId("attempt-1")) { _, data -> decisions += data }

            assertEquals(gray, after.findings)
            val decided = decisions.single()
            assertNull(decided[GuardDecided.ANSWER])
            assertEquals("2 gray findings", decided[GuardDecided.SUBJECT])
            assertEquals(GuardDecided.SHADOW, decided[GuardDecided.MODE], "loop report counts it as shadow, not enforce")
        }

    @Test
    fun `Loop-361 in shadow an exception while the decision is recorded does not tell the operator twice`() =
        runTest {
            breakClockOnAnswer = true

            approvals.request(attempt(GuardConfig(MODEL, mode = GuardMode.Shadow)), "./gradlew test --offline", "tests")

            assertEquals(1, asked.size, "the guard ran")
            assertEquals(listOf("req1"), noticed.map { it.id }, "told once, before the guard ran")
        }

    @Test
    fun `a guard with no mode is enforce, shadow and enforce are read, and an unknown mode fails the load`() {
        assertEquals(GuardMode.Enforce, load("guard: { model: $MODEL }").config.guard?.mode)
        assertEquals(GuardMode.Shadow, load("guard: { model: $MODEL, mode: shadow }").config.guard?.mode)
        assertEquals(GuardMode.Enforce, load("guard: { model: $MODEL, mode: enforce }").config.guard?.mode)

        val error = loader().load(write("guard: { model: $MODEL, mode: watch }")).exceptionOrNull()

        assertIs<WorkflowError.InvalidConfig>(error)
        assertContains(error.message.orEmpty(), "guard.mode must be shadow or enforce")
    }

    private val folder: Path = createTempDirectory("loop-guard-mode").toRealPath()

    private fun write(extra: String): Path =
        folder.resolve("WORKFLOW.md").also {
            it.writeText(
                """
                |---
                |tracker:
                |  kind: files
                |runner:
                |  kind: command
                |runners:
                |  command:
                |    command: ./agent.sh
                |$extra
                |---
                |Work on {{ issue.identifier }}
                """.trimMargin(),
            )
        }

    private fun loader() = WorkflowLoader(env = mapOf("HOME" to folder.toString()), home = folder)

    private fun load(extra: String) = loader().load(write(extra)).getOrThrow()

    private companion object {
        const val MODEL = "claude-haiku-4-5"
    }
}
