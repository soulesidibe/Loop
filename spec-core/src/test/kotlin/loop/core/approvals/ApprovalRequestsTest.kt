package loop.core.approvals

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import loop.api.AttemptId
import loop.api.DenyClass
import loop.api.DenyEntry
import loop.api.EventSink
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.RunId
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * m5-30: `request_approval` and its answer by an operator, without a socket or a store: the requests are the events
 * the sink recorded, as the store keeps them. A request answers `pending`, then `approved` or `denied` once a human
 * answered it; a deny list entry is refused at once with a `policy_denied`; an attempt asks at most 3 times.
 */
class ApprovalRequestsTest {
    private val recorded = mutableListOf<RecordedEvent>()

    private val sink =
        object : EventSink {
            override suspend fun record(event: RecordedEvent): Result<Unit> {
                recorded += event
                return Result.success(Unit)
            }
        }

    private val clock =
        object : Clock {
            override fun now(): Instant = Instant.parse("2026-12-02T10:00:00Z")
        }

    private val noticed = mutableListOf<ApprovalRequest>()

    private var ids = 0

    /** Matches an entry whose command prefix starts the action, enough for these tests; `loop run` uses the runners' matcher. */
    private val prefixes = DeniedAction { entries, action -> entries.firstOrNull { e -> e.commands.any { action.startsWith(it) } }?.id }

    private val approvals =
        ApprovalRequests(
            history = { project -> Result.success(recorded.filter { it.projectId == project }) },
            sink = sink,
            clock = clock,
            denied = prefixes,
            notify = { noticed += it },
            newId = { "req${++ids}" },
        )

    private val attempt =
        ApprovalAttempt(
            projectId = ProjectId("project-1"),
            runId = RunId("run-1"),
            issueId = "default:t-1",
            identifier = "t-1",
            attemptId = AttemptId("attempt-1"),
            runner = "claude-code",
            commands = listOf("make deploy-staging"),
            deny = listOf(DenyEntry("push_base", DenyClass.Violation, listOf("git push"))),
        )

    private fun ApprovalReply.json(): JsonObject = Json.parseToJsonElement(json).jsonObject

    private fun ApprovalReply.field(key: String): String? = json()[key]?.jsonPrimitive?.content

    private fun kinds(): List<String> = recorded.map { it.kind }

    private suspend fun answer(
        request: String,
        approved: Boolean,
        reason: String? = null,
    ): ApprovalAnswerOutcome =
        approvals
            .answer(attempt.projectId, request, approved, by = "soule", reason = reason) { it.issueId == attempt.issueId }
            .getOrThrow()

    @Test
    fun `a request answers pending, then approved once a human approves it`() =
        runTest {
            val first = approvals.request(attempt, "registry.npmjs.org", "npm install needs the registry")

            assertEquals("pending", first.field("status"), first.json)
            assertNull(first.error)
            assertEquals("req1", first.field("request"))
            assertEquals("host", first.field("kind"))
            assertContains(first.field("message").orEmpty(), "call request_approval again")
            assertEquals(listOf("approval_requested_mid_run"), kinds())
            val requested = recorded.single()
            assertEquals(AttemptId("attempt-1"), requested.attemptId)
            assertEquals("default:t-1", requested.issueId)
            assertEquals(
                mapOf(
                    "request" to "req1",
                    "action_kind" to "host",
                    "action" to "registry.npmjs.org",
                    "reason" to "npm install needs the registry",
                ),
                requested.data,
            )
            assertEquals(listOf("req1"), noticed.map { it.id }, "the human is told once")

            val still = approvals.request(attempt, "registry.npmjs.org", "npm install needs the registry")
            assertEquals("pending", still.field("status"))
            assertEquals("req1", still.field("request"), "the same action is the same request")
            assertEquals(1, noticed.size, "a poll tells nobody again")

            assertIs<ApprovalAnswerOutcome.Answered>(answer("req1", approved = true))
            val approved = approvals.request(attempt, "registry.npmjs.org", "npm install needs the registry")

            assertEquals("approved", approved.field("status"), approved.json)
            assertNull(approved.error)
            assertContains(approved.field("message").orEmpty(), "Loop does not act on an approval yet")
            assertEquals(listOf("approval_requested_mid_run", "approval_request_answered", "human_touch"), kinds())
            assertEquals(mapOf("request" to "req1", "answer" to "approved", "by" to "soule"), recorded[1].data)
            assertEquals(mapOf("touch" to "approve"), recorded[2].data)
            assertTrue(ApprovalLog.pending(recorded).isEmpty(), "an answered request is no longer pending")
        }

    @Test
    fun `a request answers denied once a human denies it, with the reason`() =
        runTest {
            approvals.request(attempt, "make deploy-staging", "the issue asks for a staging deploy")
            assertEquals(listOf("req1"), ApprovalLog.pending(recorded).map { it.id })

            assertIs<ApprovalAnswerOutcome.Answered>(answer("req1", approved = false, reason = "no deploy from an agent"))
            val denied = approvals.request(attempt, "make  deploy-staging", "the issue asks for a staging deploy")

            assertEquals("denied", denied.field("status"), denied.json)
            assertEquals("command", denied.field("kind"))
            assertContains(denied.field("message").orEmpty(), "no deploy from an agent")
            assertEquals(mapOf("touch" to "deny"), recorded.last().data)
            assertEquals(
                mapOf("request" to "req1", "answer" to "denied", "by" to "soule", "reason" to "no deploy from an agent"),
                recorded.single { it.kind == "approval_request_answered" }.data,
            )
            assertIs<ApprovalAnswerOutcome.AlreadyAnswered>(answer("req1", approved = true), "the first answer stands")
            assertEquals(1, recorded.count { it.kind == "approval_request_answered" })
        }

    @Test
    fun `a deny list entry is refused at once with a policy_denied, and nobody is asked`() =
        runTest {
            val refused = approvals.request(attempt, "git push origin HEAD:main", "the branch must reach main")

            assertEquals("deny_list", refused.error)
            assertEquals("error", refused.field("status"))
            assertEquals("push_base", refused.field("entry"))
            assertContains(refused.field("message").orEmpty(), "no approval can lift")
            val event = recorded.single()
            assertEquals("policy_denied", event.kind)
            assertEquals(mapOf("runner" to "claude-code", "id" to "push_base", "command" to "git push origin HEAD:main"), event.data)
            assertEquals(AttemptId("attempt-1"), event.attemptId)
            assertEquals(emptyList(), noticed)
        }

    @Test
    fun `a fourth request in one attempt is refused, and a poll of an earlier one still answers`() =
        runTest {
            listOf("a.example.com", "b.example.com", "c.example.com").forEach { host ->
                assertEquals("pending", approvals.request(attempt, host, "needed").field("status"))
            }

            val fourth = approvals.request(attempt, "d.example.com", "needed")

            assertEquals("too_many_approvals", fourth.error)
            assertContains(fourth.field("message").orEmpty(), "at most 3")
            assertEquals(3, recorded.count { it.kind == "approval_requested_mid_run" })
            assertEquals(3, noticed.size)
            assertEquals("pending", approvals.request(attempt, "a.example.com", "needed").field("status"))
            val next = attempt.copy(attemptId = AttemptId("attempt-2"))
            assertEquals("pending", approvals.request(next, "d.example.com", "needed").field("status"), "the bound is per attempt")
        }

    @Test
    fun `an action that is neither a host nor a command of approvals commands is not askable`() =
        runTest {
            val refused = approvals.request(attempt, "rm -rf /tmp/cache", "a clean cache")

            assertEquals("not_askable", refused.error)
            assertContains(refused.field("message").orEmpty(), "make deploy-staging")
            assertEquals(emptyList(), recorded)
        }
}
