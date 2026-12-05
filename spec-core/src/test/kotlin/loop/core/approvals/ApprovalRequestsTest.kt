package loop.core.approvals

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
import loop.core.broker.BrokerResources
import loop.core.verify.CheckResult
import loop.core.verify.CheckRunner
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlin.time.measureTime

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

    /** When the first request is asked; m5-31's tests move [now] on from it. */
    private val asked = Instant.parse("2026-12-02T10:00:00Z")

    @Volatile private var now: Instant = asked

    private val clock =
        object : Clock {
            override fun now(): Instant = now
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
            commands = listOf(ApprovalCommand("make deploy-staging")),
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
                    "deadline" to "2026-12-02T10:30:00Z",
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
    fun `a host name over 253 characters is not a host, one of 253 is`() {
        val name = (1..4).joinToString(".") { "a".repeat(61) } + ".abcde"

        assertEquals(253, name.length)
        assertEquals(HostCheck.Askable("$name:443"), ApprovalHosts.parse("$name:443"))
        assertEquals(HostCheck.NotHost, ApprovalHosts.parse("a$name"))
        assertEquals(HostCheck.NotHost, ApprovalHosts.parse("a$name:443"))
    }

    @Test
    fun `a port with a sign or non ASCII digits is not a host, and one with leading zeros is recorded in canonical form`() =
        runTest {
            val refused =
                listOf("example.com:+80", "example.com:-1", "example.com:\u0668\u0660", "example.com:\uFF18\uFF10") +
                    listOf("example.com:", "example.com:000080", "[2606:4700:4700::1111]:+443", "\u212Aubernetes.io")
            refused.forEach { action -> assertEquals(HostCheck.NotHost, ApprovalHosts.parse(action), action) }
            assertEquals(HostCheck.Askable("example.com:80"), ApprovalHosts.parse("example.com:0080"))
            assertEquals(HostCheck.Askable("[2606:4700:4700::1111]:443"), ApprovalHosts.parse("[2606:4700:4700::1111]:00443"))

            val first = approvals.request(attempt, "example.com:80", "needed")
            val again = approvals.request(attempt, "example.com:00080", "needed")

            assertEquals("req1", again.field("request"), again.json)
            assertEquals(first.field("request"), again.field("request"))
            assertEquals(listOf("example.com:80"), recorded.map { it.data["action"] })
        }

    @Test
    fun `IPv6 forms that hold an IPv4 address, reserved IPv4 blocks and private use names are refused as askable hosts`() =
        runTest {
            val local =
                listOf("[64:ff9b::7f00:1]", "[64:ff9b::808:808]:443", "[64:ff9b:1::a00:1]", "[2002:7f00:1::1]", "[2002:808:808::1]") +
                    listOf("[::ffff:0:7f00:1]", "[::ffff:0:808:808]", "[2001:0:4136:e378:8000:63bf:3fff:fdd2]") +
                    listOf("255.255.255.255", "240.0.0.1", "250.1.2.3", "198.18.0.1", "198.19.255.254", "192.0.0.8", "192.0.0.170") +
                    listOf("printer.lan", "nas.home", "git.corp", "api.default.svc", "Git.CORP:443")
            local.forEach { host ->
                assertIs<HostCheck.Local>(ApprovalHosts.parse(host), host)
                assertEquals("not_askable", approvals.request(attempt, host, "needed").error, host)
            }
            assertEquals(emptyList(), recorded)
            val public = listOf("198.17.0.1", "198.20.0.1", "192.0.1.1", "8.8.4.4", "[2003::1]", "lan.example.com")
            public.forEach { host -> assertIs<HostCheck.Askable>(ApprovalHosts.parse(host), host) }
        }

    @Test
    fun `a long reason is cut on a character boundary`() =
        runTest {
            val reason = "x".repeat(ApprovalRequests.REASON_MAX - 1) + "\uD83D\uDE00"

            approvals.request(attempt, "registry.npmjs.org", reason)

            assertEquals("x".repeat(ApprovalRequests.REASON_MAX - 1), recorded.single().data["reason"])
        }

    @Test
    fun `a request waiting for another attempt's record holds no slot of its gate, so its close does not wait`() =
        runTest {
            val stall = CompletableDeferred<Unit>()
            val inHistory = CompletableDeferred<Unit>()
            val slowStore =
                ApprovalRequests(
                    history = { project ->
                        // The first read stalls, as a store would, while it holds the lock every attempt shares.
                        if (inHistory.complete(Unit)) stall.await()
                        Result.success(recorded.filter { it.projectId == project })
                    },
                    sink = sink,
                    clock = clock,
                    denied = prefixes,
                    newId = { "req${++ids}" },
                )
            val other = attempt.copy(attemptId = AttemptId("attempt-2"))
            val gate = AttemptGate()

            withContext(Dispatchers.Default) {
                withTimeout(10.seconds) {
                    val first = async { slowStore.request(other, "a.example.com", "needed") }
                    inHistory.await()
                    val second = async { slowStore.request(attempt, "b.example.com", "needed", gate) }
                    // The second request now waits for the lock the first one holds.
                    delay(200)
                    val closing = TimeSource.Monotonic.measureTime { gate.close(5.seconds) }
                    assertTrue(closing < 2.seconds, "the close waited $closing")
                    stall.complete(Unit)
                    assertEquals("pending", first.await().field("status"))
                    assertEquals("ended", second.await().error)
                }
            }
            assertEquals(listOf("a.example.com"), recorded.map { it.data["action"] })
        }

    @Test
    fun `with a scope for the notices, a request answers before its notice runs, so a hanging hook delays no answer`() =
        runTest {
            val started = CompletableDeferred<String>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val detached =
                    ApprovalRequests(
                        history = { project -> Result.success(recorded.filter { it.projectId == project }) },
                        sink = sink,
                        clock = clock,
                        denied = prefixes,
                        notify = { request ->
                            started.complete(request.id)
                            awaitCancellation()
                        },
                        newId = { "req${++ids}" },
                        notices = scope,
                    )

                val reply =
                    withContext(Dispatchers.Default) {
                        withTimeout(5.seconds) { detached.request(attempt, "registry.npmjs.org", "needed") }
                    }

                assertEquals("pending", reply.field("status"), reply.json)
                assertEquals("req1", withContext(Dispatchers.Default) { withTimeout(5.seconds) { started.await() } })
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `a deny list refusal the caller does not record says nothing about a record`() =
        runTest {
            val first = approvals.request(attempt, "git push", "needed", recordDenial = { true })
            val second = approvals.request(attempt, "git push origin main", "needed", recordDenial = { false })

            assertContains(first.field("message").orEmpty(), "Loop recorded it")
            assertFalse("recorded" in second.field("message").orEmpty(), second.json)
            assertEquals(listOf("policy_denied"), kinds())
        }

    @Test
    fun `a store failure answers the broker's store error code, which a retry may not meet`() =
        runTest {
            val failing =
                ApprovalRequests(
                    history = { Result.failure(IllegalStateException("database is locked")) },
                    sink = sink,
                    clock = clock,
                    denied = prefixes,
                )

            assertEquals(BrokerResources.STORE_ERROR, failing.request(attempt, "registry.npmjs.org", "needed").error)
        }

    @Test
    fun `a command is matched exactly as written, blanks inside quotes included`() =
        runTest {
            val quoted = attempt.copy(commands = listOf(ApprovalCommand("""echo "two  blanks"""")))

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

    /** A second instance on the same store, as `loop run` after a restart, whose ids never meet the first's. */
    private fun restarted(runs: ApprovedRuns? = null) =
        ApprovalRequests(
            history = { project -> Result.success(recorded.filter { it.projectId == project }) },
            sink = sink,
            clock = clock,
            denied = prefixes,
            newId = { "new${++ids}" },
            runs = runs,
        )

    @Test
    fun `m5-31 an answer before the timeout wins, even when the agent polls after it`() =
        runTest {
            approvals.request(attempt, "registry.npmjs.org", "needed")
            now = asked + 29.minutes

            assertIs<ApprovalAnswerOutcome.Answered>(answer("req1", approved = true))
            now = asked + 45.minutes
            val polled = approvals.request(attempt, "registry.npmjs.org", "needed")

            assertEquals("approved", polled.field("status"), polled.json)
            assertNull(polled.field("timed_out"), polled.json)
            assertEquals(listOf("approval_requested_mid_run", "approval_request_answered", "human_touch"), kinds())
        }

    @Test
    fun `m5-31 a request with no answer is denied at 30 minutes, the agent is told and the request stays listed`() =
        runTest {
            approvals.request(attempt, "registry.npmjs.org", "needed")
            now = asked + 30.minutes - 1.seconds
            assertEquals("pending", approvals.request(attempt, "registry.npmjs.org", "needed").field("status"))

            now = asked + 30.minutes
            val denied = approvals.request(attempt, "registry.npmjs.org", "needed")

            assertEquals("denied", denied.field("status"), denied.json)
            assertNull(denied.error, "a timeout is an answer, not a tool error")
            assertEquals("true", denied.field("timed_out"))
            assertEquals("req1", denied.field("request"))
            val message = denied.field("message").orEmpty()
            assertTrue(message.startsWith("denied: no answer in 30 minutes."), message)
            assertContains(message, "go on without it, or end with needs_info")
            assertEquals(listOf("approval_requested_mid_run"), kinds(), "a timeout records nothing")
            assertEquals(1, noticed.size, "the human is not told again")
            val listed = ApprovalLog.pending(recorded).single()
            assertEquals("req1", listed.id, "the request stays listed until an operator answers it")
            assertTrue(listed.timedOut(now))
        }

    @Test
    fun `m5-31 a restart in between keeps the deadline the store recorded`() =
        runTest {
            approvals.request(attempt, "registry.npmjs.org", "needed")
            assertEquals("2026-12-02T10:30:00Z", recorded.single().data["deadline"])
            now = asked + 10.minutes

            // A restart, after a reload that raised the timeout: the request keeps the deadline it was asked with.
            val after = restarted()
            val longer = attempt.copy(timeout = 60.minutes)
            val pending = after.request(longer, "registry.npmjs.org", "needed")
            assertEquals("pending", pending.field("status"), pending.json)
            assertEquals("req1", pending.field("request"), "the restarted Loop polls the same request")

            now = asked + 30.minutes
            val denied = after.request(longer, "registry.npmjs.org", "needed")

            assertEquals("denied", denied.field("status"), denied.json)
            assertTrue(denied.field("message").orEmpty().startsWith("denied: no answer in 30 minutes."), denied.json)
            assertEquals(listOf("approval_requested_mid_run"), kinds())
        }

    @Test
    fun `m5-31 approvals timeout_minutes changes the timeout`() =
        runTest {
            val five = attempt.copy(timeout = ApprovalsConfig(timeoutMinutes = 5).timeout)
            approvals.request(five, "registry.npmjs.org", "needed")
            assertEquals("2026-12-02T10:05:00Z", recorded.single().data["deadline"])

            now = asked + 5.minutes - 1.seconds
            assertEquals("pending", approvals.request(five, "registry.npmjs.org", "needed").field("status"))
            now = asked + 5.minutes
            val denied = approvals.request(five, "registry.npmjs.org", "needed")

            assertEquals("denied", denied.field("status"), denied.json)
            assertTrue(denied.field("message").orEmpty().startsWith("denied: no answer in 5 minutes."), denied.json)
        }

    @Test
    fun `m5-31 an answer after the timeout only dismisses the request, which stays denied and runs nothing`() =
        runTest {
            val checks = CopyOnWriteArrayList<String>()
            val runner = CheckRunner { check, _, _ -> CheckResult(0, false, 1).also { checks += check.label } }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val running = restarted(ApprovedRuns(ApprovedCommand(), scope))
            val mine = attempt.copy(workspace = Path.of("/workspace"), checks = { runner })
            running.request(mine, "make deploy-staging", "needed")
            now = asked + 31.minutes

            val outcome = answer("new1", approved = true)

            assertIs<ApprovalAnswerOutcome.Dismissed>(outcome)
            assertEquals(listOf("approval_requested_mid_run", "approval_request_answered"), kinds(), "no human touch")
            assertEquals(
                mapOf("request" to "new1", "answer" to "approved", "by" to "soule", "dismissed" to "true"),
                recorded.last().data,
            )
            assertTrue(ApprovalLog.pending(recorded).isEmpty(), "the listing and the notice are cleared")
            val polled = running.request(mine, "make deploy-staging", "needed")
            assertEquals("denied", polled.field("status"), polled.json)
            assertEquals("true", polled.field("timed_out"))
            assertIs<ApprovalAnswerOutcome.AlreadyAnswered>(answer("new1", approved = false), "a dismissal is said once")
            assertEquals(emptyList(), checks, "a dismissed request runs no command")
            scope.cancel()
        }

    @Test
    fun `m5-31 an approved command runs once, told it runs, then its output, and its end is recorded`() =
        runTest {
            val release = CompletableDeferred<Unit>()
            val checks = CopyOnWriteArrayList<Pair<String, Path>>()
            val runner =
                CheckRunner { check, cwd, _ ->
                    checks += check.label to cwd
                    release.await()
                    CheckResult(0, timedOut = false, durationMs = 12, output = "deployed to staging\n")
                }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val running = restarted(ApprovedRuns(ApprovedCommand(), scope))
            val mine = attempt.copy(workspace = Path.of("/workspace"), checks = { runner })
            running.request(mine, "make deploy-staging", "needed")
            answer("new1", approved = true)

            val first = running.request(mine, "make deploy-staging", "needed")
            assertEquals("approved", first.field("status"), first.json)
            assertEquals("running", first.field("run"), first.json)
            assertContains(first.field("message").orEmpty(), "call request_approval again later")
            release.complete(Unit)
            withContext(Dispatchers.Default) {
                withTimeout(10.seconds) { while (recorded.none { it.kind == "approved_command_ran" }) delay(10) }
            }

            val second = running.request(mine, "make deploy-staging", "needed")
            assertEquals("approved", second.field("status"), second.json)
            assertEquals("finished", second.field("run"))
            assertEquals("0", second.field("exit_code"))
            assertEquals("false", second.field("timed_out"))
            assertEquals("deployed to staging\n", second.field("output"))
            assertEquals("finished", running.request(mine, "make deploy-staging", "needed").field("run"))
            assertEquals(listOf("make deploy-staging" to Path.of("/workspace")), checks.toList(), "it ran once, in the workspace")
            val ran = recorded.single { it.kind == "approved_command_ran" }
            assertEquals(AttemptId("attempt-1"), ran.attemptId)
            assertEquals(
                mapOf(
                    "request" to "new1",
                    "command" to "make deploy-staging",
                    "exit_code" to "0",
                    "timed_out" to "false",
                    "duration_ms" to "12",
                ),
                ran.data,
            )

            // After a restart the output is gone, and the command is not run again.
            val later = restarted(ApprovedRuns(ApprovedCommand(), scope)).request(mine, "make deploy-staging", "needed")
            assertEquals("finished", later.field("run"), later.json)
            assertContains(later.field("message").orEmpty(), "Loop ran it already")
            assertEquals(1, checks.size)
            scope.cancel()
        }
}
