package loop.core.orchestrator

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import loop.api.AttemptId
import loop.api.ProjectId
import loop.api.Redactor
import loop.api.RunId
import loop.api.SecretRedactor
import loop.core.approvals.ApprovalAttempt
import loop.core.approvals.ApprovalCommand
import loop.core.approvals.ApprovalKind
import loop.core.approvals.ApprovalRequest
import loop.core.approvals.ApprovedCommand
import loop.core.approvals.ApprovedOutcome
import loop.core.approvals.ApprovedRuns
import loop.core.approvals.RunStop
import loop.core.audit.AttemptAudits
import loop.core.broker.AttemptBroker
import loop.core.broker.AttemptGrant
import loop.core.broker.BrokerEnv
import loop.core.log.KeyValueLog
import loop.core.verify.CheckResult
import loop.core.verify.CheckRunner
import loop.core.verify.CoreCheckRunner
import loop.core.verify.EvidenceFiles
import loop.core.workflow.AgentConfig
import loop.core.workflow.CheckConfig
import loop.core.workflow.DeliveryConfig
import loop.core.workflow.DeliveryPolicy
import loop.core.workflow.KindConfig
import loop.core.workflow.KindMatch
import loop.core.workflow.KindPopulate
import loop.core.workflow.KindWorkspace
import loop.core.workflow.KindsConfig
import loop.core.workflow.WorkflowConfig
import loop.core.workflow.WorkflowFile
import loop.core.workflow.commandRunner
import loop.core.workspace.WorkspaceManager
import loop.core.workspace.Workspaces
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * m5-31: an approved command Loop started during a turn is stopped, and its process group waited for, once the turn
 * ends: before the drain applies the turn's requests and before the checks run, so nothing of it writes in the
 * workspace while Loop verifies or delivers. The broker here runs the real [ApprovedRuns] the broker of `loop run`
 * holds, with a real process appending to a file of the workspace.
 */
class ApprovedRunsOrchestratorTest {
    private val root: Path = createTempDirectory("approved-runs").toRealPath()
    private val loopHome: Path = root.resolve("home")
    private val order = CopyOnWriteArrayList<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runs = ApprovedRuns(ApprovedCommand(), scope, stopWait = STOP_WAIT)

    @AfterTest
    fun cancel() = scope.cancel()

    /** The run the turn started, and the size of the ticks file when the first check ran. */
    private var run: ApprovedRuns.Run? = null
    private var atCheck: Long? = null
    private var workspace: Path? = null

    private fun ticks(): Long = checkNotNull(workspace).resolve("ticks").let { if (it.exists()) it.fileSize() else 0 }

    /** The broker's side of the turns and of the attempt's end, as `loop run` wires it to the tool broker. */
    private inner class RunningBroker : AttemptBroker {
        override fun grant(grant: AttemptGrant): Map<String, String> {
            order += "grant"
            return mapOf(BrokerEnv.SOCKET to root.resolve("b.sock").toString(), BrokerEnv.TOKEN to "b0".repeat(32))
        }

        override fun revoke(attemptId: AttemptId) {
            order += "revoke"
            runBlocking { runs.stop(attemptId, RunStop.AttemptEnded) }
            runs.forget(attemptId)
        }

        override fun turnStarting(attemptId: AttemptId) {
            order += "turn starting"
            runs.resume(attemptId)
        }

        override suspend fun turnEnded(attemptId: AttemptId) {
            withContext(Dispatchers.IO) { runs.stop(attemptId, RunStop.TurnEnded) }
            order += "turn ended"
        }
    }

    /** An agent whose approved command Loop starts during its turn, then moves its issue to review. */
    private fun agent() =
        FakeRunner().apply {
            onCall = { ctx ->
                order += "turn"
                workspace = ctx.workspace
                val attempt =
                    ApprovalAttempt(
                        projectId = PROJECT,
                        runId = RunId("r1"),
                        issueId = ctx.issue.id,
                        identifier = ctx.issue.identifier,
                        attemptId = AttemptId(checkNotNull(ctx.env["LOOP_ATTEMPT_ID"])),
                        runner = "command",
                        commands = listOf(ApprovalCommand(TICKING, timeoutMs = 60_000)),
                        deny = emptyList(),
                        workspace = ctx.workspace,
                        checks = { CoreCheckRunner() },
                    )
                val request =
                    ApprovalRequest(
                        id = "req1",
                        projectId = PROJECT,
                        runId = attempt.runId,
                        issueId = attempt.issueId,
                        identifier = attempt.identifier,
                        attemptId = attempt.attemptId,
                        kind = ApprovalKind.Command,
                        action = TICKING,
                        reason = "needed",
                        at = Clock.System.now(),
                    )
                run = runs.start(attempt, request) {}
                val started = System.nanoTime()
                while (ticks() == 0L && System.nanoTime() - started < 20_000_000_000L) Thread.sleep(20)
                ToolRequestQueue(Path.of(checkNotNull(ctx.env["LOOP_TOOL_CONFIG"])).parent).enqueue(ToolRequest.Move("review"))
            }
        }

    private val checks =
        CheckRunner { _, _, _ ->
            order += "check"
            if (atCheck == null) atCheck = ticks()
            CheckResult(0, timedOut = false, durationMs = 1, output = "ok")
        }

    private fun workflow(): WorkflowFile {
        val code = KindConfig(listOf(CheckConfig.Command("code-check")), delivery = DeliveryConfig(DeliveryPolicy.Human))
        val notes =
            KindConfig(
                listOf(CheckConfig.Command("notes-check")),
                delivery = DeliveryConfig(DeliveryPolicy.Human),
                match = KindMatch(label = "notes"),
                workspace = KindWorkspace.Plain,
                populate = KindPopulate.Empty,
            )
        return WorkflowFile(
            config =
                WorkflowConfig(
                    agent = AgentConfig(maxTurns = 1),
                    kinds = KindsConfig(linkedMapOf("code" to code, "notes" to notes)),
                ),
            path = root.resolve("WORKFLOW.md"),
            trackerKind = "files",
            trackerDir = root.resolve(".loop/issues"),
            activeStates = listOf("todo"),
            terminalStates = listOf("done", "canceled"),
            requiredLabels = listOf("ready-for-agent"),
            workspaceRoot = root.resolve("workspaces"),
            runner = commandRunner("./agent.sh"),
            pollingIntervalMs = 1_000,
            promptTemplate = "Work on {{ issue.identifier }}",
        )
    }

    @Test
    fun `a run still going at the turn's end is stopped and waited for before the checks, and the workspace no longer changes`() =
        runTest {
            val workflow = workflow()
            val tracker =
                FakeTracker(listOf(issue("n-1", labels = listOf("ready-for-agent", "notes")))).apply {
                    definedStatesOverride = listOf("todo", "review", "needs_info", "done", "canceled")
                }
            var next = 0
            val clock = SchedulerClock(testScheduler)
            val orchestrator =
                Orchestrator(
                    workflow = workflow,
                    tracker = tracker,
                    runner = agent(),
                    sink = FakeSink(),
                    log = KeyValueLog(out = {}, clock = clock, redactor = Redactor.NONE),
                    clock = clock,
                    workspaces = WorkspaceManager(Workspaces(workflow.workspaceRoot), workflow.config.hooks, FakeHookRunner()),
                    newId = { "a${++next}" },
                    runId = RunId("r1"),
                    projectId = PROJECT,
                    launcher = root.resolve("install/bin/loop"),
                    loopHome = loopHome,
                    hostPath = "/usr/bin:/bin",
                    parked = FakeParkedIssues(),
                    redactor = SecretRedactor(),
                    secretsOf = { emptyMap() },
                    checkRunnerFor = { checks },
                    waiting = FakeWaitingIssues(),
                    evidence = EvidenceFiles(loopHome, Redactor.NONE),
                    deliveryFor = { null },
                    broker = RunningBroker(),
                    audits = AttemptAudits.ofEmptyHome(),
                )

            orchestrator.tick()

            val started = assertNotNull(run, "the turn started the approved command")
            val stopped = assertIs<ApprovedOutcome.Stopped>(started.outcome.also { assertTrue(it.isCompleted) }.await())
            assertEquals(RunStop.TurnEnded, stopped.why)
            assertTrue(stopped.joined, stopped.toString())
            val expected = listOf("grant", "turn starting", "turn", "turn ended", "check", "revoke")
            assertEquals(expected, order.filter { it in expected }.distinct(), order.toString())
            assertTrue(order.indexOf("turn ended") < order.indexOf("check"), order.toString())
            val size = assertNotNull(atCheck, "the checks ran")
            assertTrue(size > 0, "the command wrote before the turn ended")
            Thread.sleep(400)
            assertEquals(size, ticks(), "nothing wrote in the workspace once the turn ended")
        }

    private companion object {
        val PROJECT = ProjectId("p1")

        /** The wait of a stop here, over the 10 seconds of `loop run`: a loaded machine forks the kill slowly. */
        val STOP_WAIT = 60.seconds

        /** A command that appends to `ticks` in the workspace until it is stopped. */
        const val TICKING = "while :; do echo tick >> ticks; sleep 0.05; done"
    }
}
