package loop.core.orchestrator

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import loop.api.AttemptContext
import loop.api.AttemptId
import loop.api.EventSink
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.Redactor
import loop.api.RunId
import loop.api.SecretRedactor
import loop.core.audit.AttemptAudits
import loop.core.broker.AttemptBroker
import loop.core.broker.AttemptGrant
import loop.core.broker.NetworkProxyBroker
import loop.core.events.ApprovalRequestAnswered
import loop.core.events.ApprovalRequestedMidRun
import loop.core.events.AuditViolation
import loop.core.events.NetworkRefused
import loop.core.log.KeyValueLog
import loop.core.sandbox.NetworkConfig
import loop.core.sandbox.NetworkProxy
import loop.core.sandbox.SandboxConfig
import loop.core.sandbox.Upstream
import loop.core.sandbox.ipv4Socket
import loop.core.workflow.AgentConfig
import loop.core.workflow.CheckConfig
import loop.core.workflow.HooksConfig
import loop.core.workflow.KindConfig
import loop.core.workflow.KindsConfig
import loop.core.workflow.WorkflowConfig
import loop.core.workflow.WorkflowFile
import loop.core.workflow.commandRunner
import loop.core.workspace.WorkspaceManager
import loop.core.workspace.Workspaces
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Loop-499, through the real orchestrator: a host the operator approved for an issue in one attempt opens to the proxy
 * of its later attempts, as in the Op exit run (#442), so the attempt after an answer reaches it with no refusal, no audit
 * violation and no park. Loop letting go of the issue ends the approval: a human taking it out of the active states mid
 * flight, or the agent's own handoff in a workflow with no kinds. The broker is wired as `loop run` wires it: its sink is
 * the one the audit watches and it reads the store the orchestrator writes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HostApprovalOrchestratorTest {
    private val root: Path = createTempDirectory("loop-host-approvals").toRealPath()
    private val project = ProjectId("p1")
    private val parked = FakeParkedIssues()
    private val waiting = FakeWaitingIssues()

    /** The store: what the orchestrator and the broker record, which the broker and the prompt read back. */
    private val store = CopyOnWriteArrayList<RecordedEvent>()
    private val sink =
        object : EventSink {
            override suspend fun record(event: RecordedEvent): Result<Unit> {
                store += event
                return Result.success(Unit)
            }
        }

    /** Every host name reaches this local fake upstream. */
    private val upstream = ServerSocket(0, 50, NetworkProxy.LOOPBACK)

    init {
        thread(isDaemon = true) {
            while (!upstream.isClosed) {
                val socket = runCatching { upstream.accept() }.getOrNull() ?: break
                socket.use { it.getOutputStream().write("hello".toByteArray()) }
            }
        }
    }

    private var proxies: NetworkProxyBroker? = null
    private val audits = AttemptAudits.ofEmptyHome(networkAudited = { checkNotNull(proxies).networkAudit(it) })
    private val broker =
        NetworkProxyBroker(
            delegate =
                object : AttemptBroker {
                    override fun grant(grant: AttemptGrant): Map<String, String> = emptyMap()

                    override fun revoke(attemptId: AttemptId) = Unit
                },
            sink = audits.watching(sink),
            clock = Clock.System,
            redactor = Redactor { it },
            history = { Result.success(store.toList()) },
            upstream = Upstream { _, _, _ -> ipv4Socket(NetworkProxy.LOOPBACK, upstream.localPort) },
        ).also { proxies = it }

    @AfterTest
    fun tearDown() {
        upstream.close()
    }

    private fun workflow(loopMode: Boolean = true): WorkflowFile =
        WorkflowFile(
            path = root.resolve("WORKFLOW.md"),
            trackerKind = "files",
            trackerDir = root.resolve(".loop/issues"),
            activeStates = listOf("todo", "in_progress"),
            terminalStates = listOf("done", "canceled"),
            requiredLabels = listOf("ready-for-agent"),
            workspaceRoot = root.resolve("workspaces"),
            runner = commandRunner("./agent.sh"),
            pollingIntervalMs = 1000,
            promptTemplate = "Work on {{ issue.identifier }}.{% if loop.approved_hosts %} Approved:\n{{ loop.approved_hosts }}{% endif %}",
            config =
                WorkflowConfig(
                    agent = AgentConfig(maxTurns = 1, maxRetryBackoffMs = 1000),
                    kinds = KindsConfig(KindConfig(listOf(CheckConfig.Command("./gradlew test")))).takeIf { loopMode },
                    sandbox = SandboxConfig(kind = "seatbelt", network = NetworkConfig()),
                ),
        )

    private fun TestScope.orchestrator(
        tracker: FakeTracker,
        runner: FakeRunner,
        workflow: WorkflowFile,
    ): Orchestrator {
        var next = 0
        val clock = SchedulerClock(testScheduler)
        return Orchestrator(
            workflow = workflow,
            tracker = tracker,
            runner = runner,
            sink = sink,
            log = KeyValueLog(out = {}, clock = clock, redactor = Redactor.NONE),
            clock = clock,
            workspaces = WorkspaceManager(Workspaces(workflow.workspaceRoot), HooksConfig(), FakeHookRunner()),
            newId = { "a${++next}" },
            runId = RunId("r1"),
            projectId = project,
            launcher = root.resolve("install/bin/loop"),
            loopHome = root.resolve("home"),
            hostPath = "/usr/bin",
            parked = parked,
            redactor = SecretRedactor(),
            secretsOf = { emptyMap() },
            waiting = waiting,
            broker = broker,
            audits = audits,
            hostApprovalsBefore = { Result.success(store.toList()) },
        )
    }

    /** What each attempt's agent got from its proxy for `example.com:443`, by session, oldest first. */
    private val reached = CopyOnWriteArrayList<String>()

    /**
     * A session runner: session 1, the first attempt, gets `example.com` approved for its issue by [approvedBy] (a guard
     * when [guard]), recorded since Loop-499 when [scoped], fetches it through its proxy, then runs [first] and queues
     * [requests]. Every later session fetches it again with no new request.
     */
    private fun runner(
        vararg requests: ToolRequest,
        approvedBy: String = "soule",
        guard: Boolean = false,
        scoped: Boolean = true,
        first: () -> Unit = {},
    ): FakeRunner {
        val runner = FakeRunner()
        var ctx: AttemptContext? = null
        runner.onCall = { ctx = it }
        var now = 1_000L
        runner.sessionScript = { turn, _ ->
            flow {
                val attempt = checkNotNull(ctx)
                if (runner.sessionsOpened == 1) approve(attempt, approvedBy, guard, scoped)
                reached += fetch(attempt)
                if (runner.sessionsOpened == 1) {
                    first()
                    val queue = ToolRequestQueue(Path.of(checkNotNull(attempt.env["LOOP_TOOL_CONFIG"])).parent, nowMillis = { now++ })
                    requests.forEach { queue.enqueue(it) }
                }
                sessionTurn(turn).collect { emit(it) }
            }
        }
        return runner
    }

    /** Records `example.com` asked for by [attempt] and approved by [by], as the broker and the operator leave it. */
    private suspend fun approve(
        attempt: AttemptContext,
        by: String,
        guard: Boolean,
        scoped: Boolean,
    ) {
        val at = Instant.parse("2026-12-18T10:00:00Z")
        sink.record(
            ApprovalRequestedMidRun.event(
                ts = at,
                projectId = project,
                data =
                    mapOf(
                        ApprovalRequestedMidRun.REQUEST to "req1",
                        ApprovalRequestedMidRun.ACTION_KIND to ApprovalRequestedMidRun.HOST,
                        ApprovalRequestedMidRun.ACTION to "example.com",
                        ApprovalRequestedMidRun.REASON to "read the page",
                    ) + if (scoped) mapOf(ApprovalRequestedMidRun.SCOPE to ApprovalRequestedMidRun.SCOPE_ISSUE) else emptyMap(),
                issueId = attempt.issue.id,
                issueIdentifier = attempt.issue.identifier,
                attemptId = attempt.attemptId,
            ),
        )
        sink.record(
            ApprovalRequestAnswered.event(
                ts = at,
                projectId = project,
                data =
                    mapOf(
                        ApprovalRequestAnswered.REQUEST to "req1",
                        ApprovalRequestAnswered.ANSWER to ApprovalRequestAnswered.APPROVED,
                        ApprovalRequestAnswered.BY to by,
                    ) + if (guard) mapOf(ApprovalRequestAnswered.GUARD to "true") else emptyMap(),
                issueId = attempt.issue.id,
            ),
        )
    }

    /** Asks the proxy in the env of [attempt] for a tunnel to `example.com:443`: its answer's status line. */
    private fun fetch(attempt: AttemptContext): String {
        val proxy = checkNotNull(attempt.env["HTTPS_PROXY"]) { "the attempt has no network proxy" }
        val secret = proxy.substringAfter("loop:").substringBefore('@')
        val port = proxy.substringAfterLast(':').toInt()
        return ipv4Socket().use { socket ->
            socket.soTimeout = 10_000
            socket.connect(InetSocketAddress(NetworkProxy.LOOPBACK, port), 10_000)
            val auth = Base64.getEncoder().encodeToString("loop:$secret".toByteArray())
            socket.getOutputStream().write(
                "CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\nProxy-Authorization: Basic $auth\r\n\r\n".toByteArray(),
            )
            socket.getInputStream().bufferedReader().readLine()
        }
    }

    private fun kinds(kind: String) = store.filter { it.kind == kind }

    /** Attempt 1 asks a product question once it fetched the host; a human answers it. */
    private suspend fun TestScope.askThenAnswer(
        guard: Boolean,
        scoped: Boolean = true,
    ): FakeRunner {
        val runner =
            runner(
                ToolRequest.Ask("product", "The page has no h1, which title?"),
                approvedBy = if (guard) "guard" else "soule",
                guard = guard,
                scoped = scoped,
            )
        val orchestrator = orchestrator(FakeTracker(listOf(issue("t-1"))), runner, workflow())

        orchestrator.tick()
        assertEquals(listOf("waiting_ask"), kinds("attempt_finished").map { it.data["exit_reason"] })
        waiting.answer(project, "id-t-1", "soule", "Use the page title.", Instant.parse("2026-12-18T10:05:00Z")).getOrThrow()
        advanceTimeBy(1_000)
        orchestrator.tick()
        return runner
    }

    /** Attempt 2 reached the host through its proxy: no refusal, no audit violation, no park. */
    private fun assertReachedAndNotParked() {
        assertEquals(listOf("HTTP/1.1 200", "HTTP/1.1 200"), reached.map { it.take(12) })
        assertEquals(2, kinds("attempt_started").size)
        assertEquals(emptyList(), kinds(NetworkRefused.name))
        assertEquals(emptyList(), kinds(AuditViolation.name))
        assertEquals(emptyList(), kinds("issue_parked"))
        assertEquals(emptyMap(), parked.records)
    }

    @Test
    fun `a host approved in attempt 1 opens to attempt 2 after an ask and its answer, which is not parked`() =
        runTest {
            val runner = askThenAnswer(guard = false)

            assertReachedAndNotParked()
            assertTrue(
                runner.turnInputs
                    .last()
                    .second
                    .contains("Approved:\n- example.com (ports 443 and 80)"),
                runner.turnInputs.last().second,
            )
        }

    @Test
    fun `a host the guard approved holds for the issue the same way`() =
        runTest {
            askThenAnswer(guard = true)

            assertReachedAndNotParked()
        }

    @Test
    fun `an approval recorded before the change holds for its own attempt only, so attempt 2 is refused and parked, as in #442`() =
        runTest {
            askThenAnswer(guard = false, scoped = false)

            assertTrue(reached.first().startsWith("HTTP/1.1 200"), reached.first())
            assertTrue(reached.last().startsWith("HTTP/1.1 403"), reached.last())
            assertEquals(listOf("example.com:443"), kinds(NetworkRefused.name).map { it.data[NetworkRefused.HOST] })
            assertEquals(listOf("audit"), kinds("issue_parked").map { it.data["reason"] })
        }

    @Test
    fun `a human taking the issue out of the active states mid flight ends the approval, so the reopened issue asks again`() =
        runTest {
            val tracker = FakeTracker(listOf(issue("t-1")))
            val runner = runner(first = { tracker.issues[0] = issue("t-1", state = "needs_info") })
            val orchestrator = orchestrator(tracker, runner, workflow())

            orchestrator.tick()
            assertEquals(listOf("not_active"), kinds("attempt_finished").map { it.data["exit_reason"] ?: it.data["reason"] })
            // The human closes it, reopens it and labels it again.
            tracker.issues[0] = issue("t-1", state = "todo")
            advanceTimeBy(1_000)
            orchestrator.tick()

            assertEquals(2, kinds("attempt_started").size)
            assertTrue(reached.first().startsWith("HTTP/1.1 200"), reached.first())
            assertTrue(reached.last().startsWith("HTTP/1.1 403"), reached.last())
            assertEquals(listOf("example.com:443"), kinds(NetworkRefused.name).map { it.data[NetworkRefused.HOST] })
            assertTrue("Approved:" !in runner.turnInputs.last().second, runner.turnInputs.last().second)
        }

    @Test
    fun `the agent's handoff in a workflow with no kinds ends the approval, so the issue moved back asks again`() =
        runTest {
            val tracker = FakeTracker(listOf(issue("t-1")))
            val runner = runner(ToolRequest.Move("review"))
            val orchestrator = orchestrator(tracker, runner, workflow(loopMode = false))

            orchestrator.tick()
            assertEquals(listOf("true"), kinds("issue_moved").map { it.data["handoff"] })
            tracker.issues[0] = issue("t-1", state = "todo")
            advanceTimeBy(1_000)
            orchestrator.tick()

            assertEquals(2, kinds("attempt_started").size)
            assertTrue(reached.first().startsWith("HTTP/1.1 200"), reached.first())
            assertTrue(reached.last().startsWith("HTTP/1.1 403"), reached.last())
        }
}
