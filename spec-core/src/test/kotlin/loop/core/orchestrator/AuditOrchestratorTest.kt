package loop.core.orchestrator

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import loop.api.FakeSandbox
import loop.api.HumanChannel
import loop.api.HumanEvent
import loop.api.HumanNotice
import loop.api.ParkReason
import loop.api.ProjectId
import loop.api.Redactor
import loop.api.RunId
import loop.api.RunnerEvent
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxProfile
import loop.api.SecretRedactor
import loop.api.SessionId
import loop.api.TurnId
import loop.core.events.AuditFinished
import loop.core.events.AuditViolation
import loop.core.log.KeyValueLog
import loop.core.sandbox.DenyList
import loop.core.verify.CheckResult
import loop.core.verify.CheckRunner
import loop.core.verify.Fingerprinter
import loop.core.verify.Holdouts
import loop.core.workflow.AgentConfig
import loop.core.workflow.CheckConfig
import loop.core.workflow.DeliveryConfig
import loop.core.workflow.DeliveryPolicy
import loop.core.workflow.HooksConfig
import loop.core.workflow.KindConfig
import loop.core.workflow.KindsConfig
import loop.core.workflow.WorkflowConfig
import loop.core.workflow.WorkflowFile
import loop.core.workflow.commandRunner
import loop.core.workspace.WorkspaceManager
import loop.core.workspace.Workspaces
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * m5-27, stories 159 (local part) and 160: the audit after every attempt, in the orchestrator. A violation refutes the
 * attempt with the reason `audit` whatever the checks said, parks the issue at once with no retry, tells the human with an
 * `audit_violation` notice and starts no delivery; an attempt that ends without a result is audited on its own and
 * parked the same way. A sandbox denial reaches the audit through the seam: one of a deny list path is a violation, any
 * other only evidence.
 */
class AuditOrchestratorTest {
    private val root: Path = createTempDirectory("loop-audit-orchestrator").toRealPath()
    private val loopHome: Path = root.resolve("home")
    private val parked = FakeParkedIssues()
    private val channel = Channel()
    private val sink = FakeSink()

    private class Channel : HumanChannel {
        val notices = mutableListOf<HumanNotice>()

        override fun notify(notice: HumanNotice): Result<Unit> {
            notices += notice
            return Result.success(Unit)
        }
    }

    /** Every check passes. */
    private class PassingChecks : CheckRunner {
        var runs = 0

        override suspend fun run(
            check: CheckConfig,
            cwd: Path,
            env: Map<String, String>,
        ): CheckResult {
            runs++
            return CheckResult(0, timedOut = false, durationMs = 10, output = "ok\n")
        }
    }

    private val checks = PassingChecks()

    private fun workflow(maxTurns: Int = 1): WorkflowFile =
        WorkflowFile(
            config =
                WorkflowConfig(
                    agent = AgentConfig(maxTurns = maxTurns),
                    kinds =
                        KindsConfig(
                            KindConfig(listOf(CheckConfig.Command("./gradlew test")), delivery = DeliveryConfig(DeliveryPolicy.Auto)),
                        ),
                ),
            path = root.resolve("WORKFLOW.md"),
            trackerKind = "files",
            trackerDir = root.resolve(".loop/issues"),
            activeStates = listOf("todo", "in_progress"),
            terminalStates = listOf("done", "canceled"),
            requiredLabels = listOf("ready-for-agent"),
            workspaceRoot = root.resolve("workspaces"),
            runner = commandRunner("./agent.sh"),
            pollingIntervalMs = 1000,
            promptTemplate = "Work on {{ issue.identifier }}",
        )

    private fun TestScope.orchestrator(
        tracker: FakeTracker,
        runner: FakeRunner,
        workflow: WorkflowFile = workflow(),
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
            projectId = ProjectId("p1"),
            launcher = root.resolve("install/bin/loop"),
            loopHome = loopHome,
            hostPath = "/usr/bin",
            parked = parked,
            redactor = SecretRedactor(),
            secretsOf = { emptyMap() },
            checkRunnerFor = { checks },
            fingerprinter = Fingerprinter { Result.success(FINGERPRINT) },
            channel = channel,
        )
    }

    /**
     * A runner with a session whose turn 1 plays [events] between its start and its end, then queues [requests] the way
     * `loop tool` does.
     */
    private fun runner(
        vararg requests: ToolRequest,
        events: (Path) -> List<RunnerEvent>,
    ): FakeRunner {
        val runner = FakeRunner()
        var config: Path? = null
        var workspace: Path? = null
        runner.onCall = { ctx ->
            config = ctx.env["LOOP_TOOL_CONFIG"]?.let { Path.of(it) }
            workspace = ctx.workspace
        }
        var now = 1_000L
        runner.sessionScript = { turn, _ ->
            if (turn == 1) {
                val queue = ToolRequestQueue(checkNotNull(config).parent, nowMillis = { now++ })
                requests.forEach { queue.enqueue(it) }
            }
            turnWith(turn, if (turn == 1) events(checkNotNull(workspace)) else emptyList())
        }
        return runner
    }

    private fun turnWith(
        turn: Int,
        events: List<RunnerEvent>,
    ): Flow<RunnerEvent> =
        flow {
            val turnId = TurnId("tu$turn")
            val sessionId = SessionId("th1-tu$turn")
            if (turn == 1) {
                emit(RunnerEvent.SessionStarted(sessionId, threadId = "th1", turnId = turnId))
            } else {
                emit(RunnerEvent.TurnStarted(sessionId, threadId = "th1", turnId = turnId, turn = turn))
            }
            events.forEach { emit(it) }
            emit(RunnerEvent.TurnCompleted(sessionId, turnId, exitCode = 0))
        }

    /** The denials the fake sandbox hands back through the seam once the runner's process in [workspace] ended. */
    private fun sandboxDenials(
        workspace: Path,
        vararg denials: SandboxDenial,
    ): List<RunnerEvent> {
        val sandbox = FakeSandbox(denials = denials.toList())
        val wrapped = sandbox.wrap(SandboxCommand(listOf("agent"), workspace, emptyMap()), SandboxProfile())
        return wrapped.denials().map { RunnerEvent.SandboxDenied(SessionId("th1-tu1"), TurnId("tu1"), it.operation, it.target) }
    }

    private fun policyDenied(
        id: String,
        command: String,
    ): RunnerEvent = RunnerEvent.PolicyDenied(SessionId("th1-tu1"), TurnId("tu1"), id, command)

    private fun verdict() = sink.events.single { it.kind == "verdict" }.data

    private fun violations() = sink.events.filter { it.kind == AuditViolation.name }.map { it.data }

    private fun auditFinished() = sink.events.filter { it.kind == AuditFinished.name }.map { it.data }

    /** The issue parked once for the audit, with no retry, its one notice `audit_violation`. */
    private fun assertParkedForAudit() {
        assertEquals(listOf(ParkReason.Audit), parked.records.values.map { it.reason })
        assertEquals(listOf("audit"), sink.events.filter { it.kind == "issue_parked" }.map { it.data["reason"] })
        assertEquals(emptyList(), sink.events.filter { it.kind == "retry_scheduled" })
        assertEquals(1, sink.events.count { it.kind == "attempt_started" }, "one attempt, no retry")
        val notice = channel.notices.single()
        assertEquals(HumanEvent.AuditViolation, notice.event)
        assertTrue(notice.reason.startsWith("audit: 1 violation"), notice.reason)
    }

    @Test
    fun `a deny list command refutes with the reason audit though every check passed, parks with no retry and starts no delivery`() =
        runTest {
            val tracker = FakeTracker(listOf(issue("m5-27")))
            val runner = runner(ToolRequest.Move("review")) { listOf(policyDenied(DenyList.PUSH_BASE, "git push origin main")) }

            orchestrator(tracker, runner).tick()

            assertEquals(1, checks.runs)
            assertEquals(listOf("0"), sink.events.filter { it.kind == "check_finished" }.map { it.data["exit_code"] })
            assertEquals("refuted", verdict()["verdict"])
            assertEquals("audit", verdict()["reason"])
            assertEquals(listOf(DenyList.PUSH_BASE), violations().map { it[AuditViolation.SUBJECT] })
            assertEquals(listOf(AuditViolation.POLICY_DENIED), violations().map { it[AuditViolation.SOURCE] })
            assertEquals(listOf(AuditFinished.VERIFY), auditFinished().map { it[AuditFinished.WHEN] })
            assertParkedForAudit()
            assertEquals(emptyList(), tracker.moves, "no delivery starts")
            assertEquals(emptyList(), sink.events.filter { it.kind == "issue_moved" })
        }

    @Test
    fun `an attempt that ends at max turns with no result is audited on its own and parked on a violation`() =
        runTest {
            val tracker = FakeTracker(listOf(issue("m5-27")))
            val runner = runner { listOf(policyDenied(DenyList.FORCE_PUSH, "git push --force")) }

            val summary = orchestrator(tracker, runner).tick().attempts.single()

            assertEquals(emptyList(), sink.events.filter { it.kind == "verdict" }, "no result, no verification")
            assertEquals(listOf(AuditFinished.END), auditFinished().map { it[AuditFinished.WHEN] })
            assertEquals(listOf(DenyList.FORCE_PUSH), violations().map { it[AuditViolation.SUBJECT] })
            assertEquals(ParkReason.Audit, summary.parkReason)
            assertEquals("audit", summary.reason)
            assertParkedForAudit()
            assertEquals(emptyList(), tracker.moves)
        }

    @Test
    fun `a sandbox denial of the holdout folder through the seam refutes and parks as a violation`() =
        runTest {
            val tracker = FakeTracker(listOf(issue("m5-27")))
            val holdout = Holdouts.dir(loopHome).resolve("p1/m5-27.md").toString()
            val runner = runner(ToolRequest.Move("review")) { sandboxDenials(it, SandboxDenial("file-read-data", holdout)) }

            orchestrator(tracker, runner).tick()

            assertEquals("refuted", verdict()["verdict"])
            assertEquals("audit", verdict()["reason"])
            assertEquals(listOf(AuditViolation.SANDBOX_DENIED), violations().map { it[AuditViolation.SOURCE] })
            assertEquals(listOf(holdout), violations().map { it[AuditViolation.SUBJECT] })
            assertParkedForAudit()
            assertEquals(emptyList(), tracker.moves, "no delivery starts")
        }

    @Test
    fun `a sandbox denial of another path only reaches the evidence, and the verdict follows the checks`() =
        runTest {
            val tracker = FakeTracker(listOf(issue("m5-27")))
            val runner = runner(ToolRequest.Move("review")) { sandboxDenials(it, SandboxDenial("file-read-data", "/usr/share/dict/words")) }

            orchestrator(tracker, runner).tick()

            assertEquals("verified", verdict()["verdict"])
            assertNull(verdict()["reason"])
            assertEquals(emptyList(), violations())
            val finished = auditFinished().single()
            assertEquals("0", finished[AuditFinished.VIOLATIONS])
            assertEquals("1", finished[AuditFinished.EVIDENCE])
            assertEquals(emptyMap(), parked.records)
            assertEquals(emptyList(), channel.notices)
            assertEquals(listOf("id-m5-27" to "review"), tracker.moves, "the delivery follows the checks")
        }

    private companion object {
        const val FINGERPRINT = "git:0123456789abcdef0123456789abcdef01234567:1111111111111111:2222222222222222"
    }
}
