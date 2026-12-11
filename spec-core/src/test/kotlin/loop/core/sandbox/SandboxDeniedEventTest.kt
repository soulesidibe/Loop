package loop.core.sandbox

import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import loop.api.AttemptId
import loop.api.FakeSandbox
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
import loop.core.audit.AttemptAudits
import loop.core.events.SandboxDenialsIncomplete
import loop.core.events.SandboxDenied
import loop.core.log.KeyValueLog
import loop.core.orchestrator.FakeHookRunner
import loop.core.orchestrator.FakeParkedIssues
import loop.core.orchestrator.FakeRunner
import loop.core.orchestrator.FakeSink
import loop.core.orchestrator.FakeTracker
import loop.core.orchestrator.FixedClock
import loop.core.orchestrator.Orchestrator
import loop.core.orchestrator.issue
import loop.core.workflow.AgentConfig
import loop.core.workflow.WorkflowConfig
import loop.core.workflow.WorkflowFile
import loop.core.workflow.commandRunner
import loop.core.workspace.WorkspaceManager
import loop.core.workspace.Workspaces
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * m5-18: a runner reports the sandbox denials of its process through [RunnerEvent.SandboxDenied], and the core records
 * each as a `sandbox_denied` event of the attempt and its turn, with the operation, the path redacted and the process
 * kind `agent`, the carrier the audit (m5-27) reads.
 */
class SandboxDeniedEventTest {
    private val root: Path = createTempDirectory("loop-sandbox-denied").toRealPath()
    private val sink = FakeSink()
    private val secret = "s3cr3tvalue0123456789"

    private fun workflow(): WorkflowFile =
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
            promptTemplate = "Do {{ issue.identifier }}",
            config = WorkflowConfig(agent = AgentConfig(maxTurns = 1)),
        )

    private fun orchestrator(
        tracker: FakeTracker,
        runner: FakeRunner,
    ): Orchestrator {
        val workflow = workflow()
        var next = 0
        val clock = FixedClock()
        return Orchestrator(
            workflow = workflow,
            tracker = tracker,
            runner = runner,
            sink = sink,
            log = KeyValueLog(out = { }, clock = clock, redactor = Redactor.NONE),
            clock = clock,
            workspaces = WorkspaceManager(Workspaces(workflow.workspaceRoot), workflow.config.hooks, FakeHookRunner()),
            newId = { "a${++next}" },
            runId = RunId("r1"),
            projectId = ProjectId("p1"),
            launcher = root.resolve("install/bin/loop"),
            loopHome = root.resolve("home"),
            hostPath = "/usr/bin",
            parked = FakeParkedIssues(),
            redactor = SecretRedactor(),
            secretsOf = { mapOf("LOOP_TRACKER_TOKEN" to secret) },
            audits = AttemptAudits.ofEmptyHome(),
        )
    }

    @Test
    fun `a scripted sandbox denial of the runner's process is recorded as sandbox_denied of kind agent, its path redacted`() =
        runTest {
            val sessionId = SessionId("th1-tu1")
            val turnId = TurnId("tu1")
            val sandbox = FakeSandbox(denials = listOf(SandboxDenial("file-read-data", "/Users/me/notes/$secret.txt")))
            val runner =
                FakeRunner { ctx, _ ->
                    flow {
                        emit(RunnerEvent.SessionStarted(sessionId, threadId = "th1", turnId = turnId))
                        // The runner's process ran wrapped in the fake sandbox; once it ended, the seam hands back its denials.
                        val wrapped = sandbox.wrap(SandboxCommand(listOf("agent"), ctx.workspace, emptyMap()), SandboxProfile())
                        wrapped.denials().forEach { emit(RunnerEvent.SandboxDenied(sessionId, turnId, it.operation, it.target)) }
                        emit(RunnerEvent.TurnCompleted(sessionId, turnId, exitCode = 0))
                    }
                }

            orchestrator(FakeTracker(listOf(issue("m5-18"))), runner).tick()

            val recorded = sink.events.single { it.kind == "sandbox_denied" }
            assertEquals(
                mapOf(
                    SandboxDenied.OPERATION to "file-read-data",
                    SandboxDenied.TARGET to "/Users/me/notes/[redacted:LOOP_TRACKER_TOKEN].txt",
                    SandboxDenied.PROCESS to "agent",
                ),
                recorded.data,
            )
            assertFalse(secret in recorded.data.values.joinToString())
            assertEquals(AttemptId("a1"), recorded.attemptId)
            assertEquals(sessionId, recorded.sessionId)
            assertEquals(turnId, recorded.turnId)
            assertEquals(listOf("succeeded"), sink.events.filter { it.kind == "attempt_finished" }.map { it.data["outcome"] })
        }

    @Test
    fun `denials the sandbox could not hand back, or dropped past the cap, are recorded so the audit reads them as unknown`() =
        runTest {
            val sessionId = SessionId("th1-tu1")
            val turnId = TurnId("tu1")
            val runner =
                FakeRunner { _, _ ->
                    flow {
                        emit(RunnerEvent.SessionStarted(sessionId, threadId = "th1", turnId = turnId))
                        emit(RunnerEvent.SandboxDenialsIncomplete(sessionId, turnId, dropped = null, reason = "no log for $secret"))
                        emit(RunnerEvent.SandboxDenialsIncomplete(sessionId, turnId, dropped = 12, reason = "more than the 1000 kept"))
                        emit(RunnerEvent.SandboxDenied(sessionId, turnId, "x".repeat(500), "/tmp/a"))
                        emit(RunnerEvent.TurnCompleted(sessionId, turnId, exitCode = 0))
                    }
                }

            orchestrator(FakeTracker(listOf(issue("m5-18"))), runner).tick()

            val incomplete = sink.events.filter { it.kind == "sandbox_denials_incomplete" }.map { it.data }
            assertEquals(
                listOf(
                    mapOf(
                        SandboxDenialsIncomplete.DROPPED to SandboxDenialsIncomplete.UNKNOWN,
                        SandboxDenialsIncomplete.REASON to "no log for [redacted:LOOP_TRACKER_TOKEN]",
                        SandboxDenialsIncomplete.PROCESS to "agent",
                    ),
                    mapOf(
                        SandboxDenialsIncomplete.DROPPED to "12",
                        SandboxDenialsIncomplete.REASON to "more than the 1000 kept",
                        SandboxDenialsIncomplete.PROCESS to "agent",
                    ),
                ),
                incomplete,
            )
            val denied = sink.events.single { it.kind == "sandbox_denied" }
            assertEquals(SandboxDenied.OPERATION_MAX, denied.data.getValue(SandboxDenied.OPERATION).length, "the operation is cut")
        }
}
