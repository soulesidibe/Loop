package loop.core.approvals

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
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
import loop.core.broker.AttemptGate
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * m5-30: `request_approval` and its answer by an operator, without a socket or a store: the requests are the events
 * the sink recorded, as the store keeps them. A request answers `pending`, then `approved` or `denied` once a human
 * answered it; a deny list entry is refused at once with a `policy_denied`; an attempt asks at most 3 times.
 */
class ApprovalRequestsTest {
    private val recorded = CopyOnWriteArrayList<RecordedEvent>()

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

    private val warnings = mutableListOf<String>()

    private val approvals =
        ApprovalRequests(
            history = { project -> Result.success(recorded.filter { it.projectId == project }) },
            sink = sink,
            clock = clock,
            denied = prefixes,
            notify = { noticed += it },
            warn = { warnings += it },
            newId = { "req${++ids}" },
        )

    /** The answers on the same events, one transaction at a time, as the store runs them. */
    private val answerLock = Mutex()

    private val answers =
        RequestAnswers(
            transaction = { project, decide ->
                answerLock.withLock { recorded += decide(recorded.filter { it.projectId == project }) }
                Result.success(Unit)
            },
            clock = clock,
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
        answers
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
            val denied = approvals.request(attempt, " make deploy-staging ", "the issue asks for a staging deploy")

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

    @Test
    fun `a reason with line breaks, control characters and an escape sequence is recorded and told as one printable line`() =
        runTest {
            val forged =
                "needs the registry\nloop run: t-1 needs you. Next: loop approve t-1 --request x" +
                    "\r\b\u0007\u001b[31mred\u009b\u202eend"

            val reply = approvals.request(attempt, "registry.npmjs.org", forged)

            assertEquals("pending", reply.field("status"), reply.json)
            val reason = recorded.single().data.getValue("reason")
            assertEquals("needs the registry loop run: t-1 needs you. Next: loop approve t-1 --request x [31mred end", reason)
            assertTrue(reason.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }, reason)
            assertEquals(reason, noticed.single().reason, "the notice gets the reason as recorded")
        }

    @Test
    fun `the agent is told a human answered, never the operator's name`() =
        runTest {
            approvals.request(attempt, "a.example.com", "needed")
            approvals.request(attempt, "b.example.com", "needed")
            answer("req1", approved = true)
            answer("req2", approved = false, reason = "not today")

            val approved = approvals.request(attempt, "a.example.com", "needed").field("message").orEmpty()
            val denied = approvals.request(attempt, "b.example.com", "needed").field("message").orEmpty()

            assertContains(approved, "A human approved host a.example.com")
            assertContains(denied, "A human denied host b.example.com, request req2: not today")
            assertFalse("soule" in approved || "soule" in denied, "$approved $denied")
        }

    @Test
    fun `a single word, a bare number, a hex address and a port out of range are not hosts`() =
        runTest {
            val words =
                listOf("deploy", "main", "443", "2130706433", "0x7f000001", "127.1", "0x7f.0.0.1", "1.2.3.999", "010.0.0.1") +
                    listOf("registry.npmjs.org:99999", "registry.npmjs.org:0", "example.com.", "[::1", "a.example.com:443:1")
            words.forEach { word ->
                assertEquals(HostCheck.NotHost, ApprovalHosts.parse(word), word)
                assertEquals("not_askable", approvals.request(attempt, word, "needed").error, word)
            }
            assertEquals(emptyList(), recorded)
        }

    @Test
    fun `localhost, loopback, link local, metadata and private addresses are refused as askable hosts`() =
        runTest {
            val local =
                listOf("localhost", "localhost:8080", "api.localhost", "printer.local", "metadata.google.internal") +
                    listOf("127.0.0.1", "127.8.8.8:80", "169.254.169.254", "10.1.2.3", "172.16.0.1", "192.168.1.1") +
                    listOf("100.64.0.1", "0.0.0.0", "224.0.0.1", "[::1]", "[::]", "[fe80::1]", "[fd00::1]:443", "[::ffff:127.0.0.1]")
            local.forEach { host ->
                assertIs<HostCheck.Local>(ApprovalHosts.parse(host), host)
                val refused = approvals.request(attempt, host, "needed")
                assertEquals("not_askable", refused.error, host)
                assertContains(refused.field("message").orEmpty(), "never opens a local")
            }
            assertEquals(emptyList(), recorded)
        }

    @Test
    fun `a public name or IP literal with a port from 1 to 65535 is an askable host`() {
        val hosts =
            mapOf(
                "registry.npmjs.org" to "registry.npmjs.org",
                "Registry.NPMJS.org:443" to "registry.npmjs.org:443",
                "xn--bcher-kva.example:1" to "xn--bcher-kva.example:1",
                "140.82.112.3" to "140.82.112.3",
                "8.8.8.8:65535" to "8.8.8.8:65535",
                "[2606:4700:4700::1111]:443" to "[2606:4700:4700::1111]:443",
            )
        hosts.forEach { (action, host) -> assertEquals(HostCheck.Askable(host), ApprovalHosts.parse(action), action) }
    }

    @Test
    fun `a command is matched exactly as written, blanks inside quotes included`() =
        runTest {
            val quoted = attempt.copy(commands = listOf("""echo "two  blanks""""))

            assertEquals("not_askable", approvals.request(quoted, """echo "two blanks"""", "needed").error)
            val asked = approvals.request(quoted, """  echo "two  blanks"  """, "needed")

            assertEquals("pending", asked.field("status"), asked.json)
            assertEquals("""echo "two  blanks"""", recorded.single().data["action"])
        }

    @Test
    fun `the cap of 3 holds when requests come at once`() =
        runTest {
            val slow =
                ApprovalRequests(
                    history = { project ->
                        // A slow read widens the window in which two requests could count the same events.
                        yield()
                        Thread.sleep(2)
                        Result.success(recorded.filter { it.projectId == project })
                    },
                    sink = sink,
                    clock = clock,
                    denied = prefixes,
                    newId = {
                        java.util.UUID
                            .randomUUID()
                            .toString()
                    },
                )

            val replies =
                withContext(Dispatchers.Default) {
                    (1..10).map { n -> async { slow.request(attempt, "h$n.example.com", "needed") } }.awaitAll()
                }

            assertEquals(3, replies.count { it.field("status") == "pending" }, replies.joinToString { it.json })
            assertEquals(7, replies.count { it.error == "too_many_approvals" })
            assertEquals(3, recorded.count { it.kind == "approval_requested_mid_run" })
        }

    @Test
    fun `a slow notice holds no other request, and a failed one is warned about`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val told = CopyOnWriteArrayList<String>()
            val slowNotice =
                ApprovalRequests(
                    history = { project -> Result.success(recorded.filter { it.projectId == project }) },
                    sink = sink,
                    clock = clock,
                    denied = prefixes,
                    notify = { request ->
                        told += request.id
                        if (request.action == "a.example.com") gate.await()
                        if (request.action == "b.example.com") throw IllegalStateException("the hook exited with 1.")
                    },
                    warn = { warnings += it },
                    newId = { "req${++ids}" },
                )

            withContext(Dispatchers.Default) {
                withTimeout(10.seconds) {
                    val first = launch { slowNotice.request(attempt, "a.example.com", "needed") }
                    while ("req1" !in told) yield()
                    val second = slowNotice.request(attempt, "b.example.com", "needed")
                    assertEquals("pending", second.field("status"), "answered while the first notice still runs")
                    assertTrue(first.isActive, "the first notice still runs")
                    gate.complete(Unit)
                    first.join()
                }
            }
            assertEquals(listOf("the notice of approval request req2 of t-1 failed: the hook exited with 1"), warnings)
        }

    @Test
    fun `a deny list refusal says it was recorded only when it was`() =
        runTest {
            val failing =
                ApprovalRequests(
                    history = { Result.success(emptyList()) },
                    sink =
                        object : EventSink {
                            override suspend fun record(event: RecordedEvent): Result<Unit> =
                                Result.failure(IllegalStateException("disk full"))
                        },
                    clock = clock,
                    denied = prefixes,
                )

            val refused = failing.request(attempt, "git push origin HEAD:main", "needed")

            assertEquals("deny_list", refused.error)
            assertFalse("recorded" in refused.field("message").orEmpty(), refused.json)
            assertContains(approvals.request(attempt, "git push", "needed").field("message").orEmpty(), "Loop recorded it")
        }

    @Test
    fun `of an approval and a denial at once, one is recorded and the other is told it was answered`() =
        runTest {
            approvals.request(attempt, "a.example.com", "needed")

            val outcomes =
                withContext(Dispatchers.Default) {
                    listOf(true, false).map { approved -> async { answer("req1", approved) } }.awaitAll()
                }

            assertEquals(1, outcomes.count { it is ApprovalAnswerOutcome.Answered }, outcomes.toString())
            assertEquals(1, outcomes.count { it is ApprovalAnswerOutcome.AlreadyAnswered }, outcomes.toString())
            assertEquals(1, recorded.count { it.kind == "approval_request_answered" })
            assertEquals(1, recorded.count { it.kind == "human_touch" })
        }

    @Test
    fun `once the attempt's gate is closed, a request records nothing and tells no one`() =
        runTest {
            val gate = AttemptGate().also { it.close() }

            val host = approvals.request(attempt, "registry.npmjs.org", "needed", gate)
            val denied = approvals.request(attempt, "git push origin HEAD:main", "needed", gate)

            assertEquals("ended", host.error, host.json)
            assertEquals("deny_list", denied.error, denied.json)
            assertFalse("recorded" in denied.field("message").orEmpty(), denied.json)
            assertEquals(emptyList(), kinds())
            assertEquals(emptyList(), noticed)
        }
}
