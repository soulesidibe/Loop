package loop.core.orchestrator

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import loop.api.AttemptId
import loop.api.ProjectId
import loop.api.ResourceLockRows
import loop.api.ResourceLockStore
import loop.api.ResourceLockUpdate
import loop.api.RunId
import loop.api.RunnerEvent
import loop.api.SecretRedactor
import loop.core.approvals.IssueFacts
import loop.core.audit.AttemptAudits
import loop.core.broker.AttemptBroker
import loop.core.broker.AttemptGrant
import loop.core.broker.BrokerEnv
import loop.core.log.KeyValueLog
import loop.core.workflow.HooksConfig
import loop.core.workflow.WorkflowConfig
import loop.core.workflow.WorkflowFile
import loop.core.workflow.commandRunner
import loop.core.workspace.WorkspaceManager
import loop.core.workspace.Workspaces
import java.nio.file.Path
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Loop-160: the broker's side of an attempt's end. The token is revoked first, in a step of its own, before the final
 * drain and before the resource free, so a late request is refused, never queued after the drain or given a lock
 * nothing frees. The token is redacted from the attempt's records, and the hooks never get it.
 */
class AttemptBrokerOrchestratorTest {
    private val root: Path = createTempDirectory("loop-attempt-broker").toRealPath()
    private val logLines = mutableListOf<String>()
    private val sink = FakeSink()
    private val hookRunner = FakeHookRunner()
    private val order = mutableListOf<String>()
    private val token = "b0".repeat(32)

    /** Records each grant and revoke in [order]; [onRevoke] runs inside the revoke, as a write in flight would end. */
    private inner class RecordingBroker(
        val onRevoke: (AttemptGrant) -> Unit = {},
    ) : AttemptBroker {
        var granted: AttemptGrant? = null

        override fun grant(grant: AttemptGrant): Map<String, String> {
            granted = grant
            order += "grant"
            return mapOf(BrokerEnv.SOCKET to root.resolve("b.sock").toString(), BrokerEnv.TOKEN to token)
        }

        override fun revoke(attemptId: AttemptId) {
            order += "revoke"
            granted?.let(onRevoke)
        }
    }

    /** A lock store whose every change throws [failure], as a provider's timeout would, after it is noted in [order]. */
    private inner class FailingLocks(
        private val failure: Throwable,
    ) : ResourceLockStore {
        override suspend fun resourceLockRows(): Result<ResourceLockRows> = Result.success(ResourceLockRows())

        override suspend fun <T> updateResourceLocks(change: (ResourceLockRows) -> ResourceLockUpdate<T>): Result<T> {
            order += "free"
            throw failure
        }
    }

    /** Notes each free in [order], then frees nothing. */
    private inner class NotingLocks : ResourceLockStore {
        override suspend fun resourceLockRows(): Result<ResourceLockRows> = Result.success(ResourceLockRows())

        override suspend fun <T> updateResourceLocks(change: (ResourceLockRows) -> ResourceLockUpdate<T>): Result<T> {
            order += "free"
            return Result.success(change(ResourceLockRows()).value)
        }
    }

    private fun workflow(hooks: HooksConfig = HooksConfig()): WorkflowFile =
        WorkflowFile(
            path = root.resolve("WORKFLOW.md"),
            trackerKind = "files",
            trackerDir = root.resolve(".loop/issues"),
            activeStates = listOf("todo"),
            terminalStates = listOf("done", "canceled"),
            requiredLabels = listOf("ready-for-agent"),
            workspaceRoot = root.resolve("workspaces"),
            runner = commandRunner("./agent.sh"),
            pollingIntervalMs = 1000,
            promptTemplate = "Work on {{ issue.identifier }}",
            config = WorkflowConfig(hooks = hooks),
        )

    private fun orchestrator(
        tracker: FakeTracker,
        runner: FakeRunner,
        broker: AttemptBroker,
        locks: ResourceLockStore = NotingLocks(),
        workflow: WorkflowFile = workflow(),
        io: CoroutineContext = EmptyCoroutineContext,
    ): Orchestrator {
        val redactor = SecretRedactor()
        var next = 0
        val clock = FixedClock()
        return Orchestrator(
            workflow = workflow,
            tracker = tracker,
            runner = runner,
            sink = sink,
            log = KeyValueLog(out = { logLines += it }, clock = clock, redactor = redactor),
            clock = clock,
            workspaces = WorkspaceManager(Workspaces(workflow.workspaceRoot), workflow.config.hooks, hookRunner),
            newId = { "a${++next}" },
            runId = RunId("r1"),
            projectId = ProjectId("p1"),
            launcher = root.resolve("install/bin/loop"),
            loopHome = root.resolve("home"),
            hostPath = "/usr/bin",
            parked = FakeParkedIssues(),
            redactor = redactor,
            secretsOf = { emptyMap() },
            resourceLockStore = locks,
            broker = broker,
            io = io,
            audits = AttemptAudits.ofEmptyHome(),
        )
    }

    /**
     * The orchestrator's `io`, run on [delegate]. Its first dispatch from inside the attempt's revoke cancels [target]
     * first, as a `loop stop` or a SIGINT landing between the end of the turns and the revoke's dispatch would.
     */
    private class CancelAtRevoke(
        private val delegate: CoroutineDispatcher,
    ) : CoroutineDispatcher() {
        var target: Job? = null
        var fired = false

        override fun isDispatchNeeded(context: CoroutineContext): Boolean = true

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            if (!fired && Thread.currentThread().stackTrace.any { it.methodName == "revokeBroker" }) {
                fired = true
                target?.cancel()
            }
            delegate.dispatch(context, block)
        }
    }

    @Test
    fun `the token is revoked before the resource free, and still when the free throws a CancellationException`() =
        runTest {
            val broker = RecordingBroker()
            val runner = FakeRunner()

            try {
                orchestrator(FakeTracker(listOf(issue("m5-15"))), runner, broker, FailingLocks(CancellationException("provider timed out")))
                    .tick()
            } catch (e: CancellationException) {
                // The attempt's end rethrows the cancel once the rest of its end ran.
            }

            assertEquals(listOf("grant", "revoke", "free"), order)
            val dir = assertNotNull(broker.granted).attemptDir
            assertFalse(dir.exists(), "the attempt directory is deleted even when the free is canceled")
        }

    @Test
    fun `a cancel that lands between the end of the turns and the revoke still revokes the token`() =
        runTest {
            val broker = RecordingBroker()
            val io = CancelAtRevoke(coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
            val orchestrator = orchestrator(FakeTracker(listOf(issue("m5-15"))), FakeRunner(), broker, io = io)

            val run = launch { orchestrator.tick() }
            io.target = run
            run.join()

            assertTrue(io.fired, "the cancel never landed at the revoke")
            assertTrue(run.isCancelled)
            assertEquals(listOf("grant", "revoke", "free"), order)
        }

    @Test
    fun `the token is revoked before the resource free on a normal end, so a late request_resource takes no lock`() =
        runTest {
            val broker = RecordingBroker()

            orchestrator(FakeTracker(listOf(issue("m5-15"))), FakeRunner(), broker).tick()

            assertEquals(listOf("grant", "revoke", "free"), order)
        }

    @Test
    fun `a write that was in flight when the token was revoked is applied at the final drain, never dropped`() =
        runTest {
            val tracker = FakeTracker(listOf(issue("m5-15")))
            // The revoke waits for the writes in flight: this one lands as the revoke returns.
            val broker = RecordingBroker { grant -> ToolRequestQueue(grant.attemptDir).enqueue(ToolRequest.Comment("late but ok")) }

            orchestrator(tracker, FakeRunner(), broker).tick()

            assertEquals(listOf("late but ok"), tracker.comments.map { it.second.text })
            assertEquals(emptyList(), sink.events.filter { it.kind == "tool_request_dropped" })
        }

    @Test
    fun `the grant gives the guard the issue's title and criteria, and no changed files of a workspace git cannot read`() =
        runTest {
            val broker = RecordingBroker()
            var changed: List<String>? = listOf("not read")
            val runner =
                FakeRunner { _, _ ->
                    flow {
                        // m5-44: read in the turn, as the guard reads it; the plain workspace is no git work tree.
                        changed = assertNotNull(broker.granted).changedFiles()
                        emit(RunnerEvent.SessionStarted(SESSION, threadId = "th1", turnId = TURN))
                        emit(RunnerEvent.TurnCompleted(SESSION, TURN, exitCode = 0))
                    }
                }
            val issue = issue("m5-44", description = "## Acceptance criteria\n\n- [ ] The guard sees the issue.\n")

            orchestrator(FakeTracker(listOf(issue)), runner, broker).tick()

            assertEquals(IssueFacts("Title of m5-44", listOf("The guard sees the issue.")), assertNotNull(broker.granted).issue)
            assertNull(changed, "unread changed files send a risk: low command to the operator")
        }

    @Test
    fun `the attempt's broker token is redacted from its records, and no hook gets it`() =
        runTest {
            val runner =
                FakeRunner { ctx, _ ->
                    flow {
                        emit(RunnerEvent.SessionStarted(SESSION, threadId = "th1", turnId = TURN))
                        emit(RunnerEvent.Output(RunnerEvent.Output.Stream.Stdout, "env: LOOP_BROKER_TOKEN=${ctx.env[BrokerEnv.TOKEN]}"))
                        emit(RunnerEvent.TurnCompleted(SESSION, TURN, exitCode = 0))
                    }
                }
            val workflow = workflow(HooksConfig(beforeRun = "true", afterRun = "true"))

            orchestrator(FakeTracker(listOf(issue("m5-15"))), runner, RecordingBroker(), workflow = workflow).tick()

            assertEquals(
                token,
                runner.calls
                    .single()
                    .first.env[BrokerEnv.TOKEN],
                "the agent gets its token",
            )
            val line =
                sink.events
                    .single { it.kind == "runner_output" }
                    .data
                    .getValue("line")
            assertEquals("env: LOOP_BROKER_TOKEN=[redacted:LOOP_BROKER_TOKEN]", line)
            sink.events.forEach { event ->
                assertFalse(event.data.values.any { it.contains(token.take(8)) }, "${event.kind} holds the token")
            }
            logLines.forEach { assertFalse(it.contains(token.take(8)), "a log line holds the token: $it") }
            assertTrue(hookRunner.calls.isNotEmpty())
            hookRunner.calls.forEach { call ->
                assertFalse(BrokerEnv.TOKEN in call.env, "${call.hook} gets the token")
                assertFalse(BrokerEnv.SOCKET in call.env, "${call.hook} gets the socket")
            }
        }
}
