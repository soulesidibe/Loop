package loop.core.approvals

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import loop.api.AttemptId
import loop.api.EventSink
import loop.api.FakeSandbox
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.Redactor
import loop.api.RunId
import loop.core.broker.AttemptGrant
import loop.core.broker.AttemptTokens
import loop.core.broker.BrokerReply
import loop.core.broker.BrokerRequest
import loop.core.broker.BrokerTools
import loop.core.broker.ToolBroker
import loop.core.sandbox.CheckSandbox
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.SandboxConfig
import loop.core.verify.CheckProcess
import loop.core.verify.CoreCheckRunner
import loop.core.verify.sandboxedCheckCommand
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * m5-31: Loop runs a command a human approved, host side, through the attempt's check runner: in the workspace, wrapped
 * in the check profile of m5-23, with its entry's timeout, and the agent gets its output. The fake sandbox runs the
 * command unwrapped and records the profile it got, so this runs without macOS. The root's name never starts with
 * `loop`, which every profile denies in the temporary folders.
 */
class ApprovedCommandTest {
    private val root: Path = createTempDirectory("approved-command").toRealPath()
    private val home: Path = root.resolve("home").createDirectories()
    private val loopHome: Path = home.resolve(".loop").createDirectories()
    private val workspaceRoot: Path = root.resolve("workspaces").createDirectories()
    private val workspace: Path = workspaceRoot.resolve("t-1").createDirectories()

    private val hostPaths =
        HostPaths(
            home = home,
            userTemp = root.resolve("T").createDirectories(),
            userCache = root.resolve("C").createDirectories(),
            keychainFile = home.resolve("Library/Keychains/loop.keychain-db"),
            agentPath = "/usr/bin:/bin",
        )

    private val sandbox = FakeSandbox()

    private val checks =
        CheckSandbox(
            sandbox = sandbox,
            config = SandboxConfig(kind = sandbox.kind),
            deny = DenyList(),
            loopHome = loopHome,
            workspaceRoot = workspaceRoot,
            host = hostPaths,
            tempRoot = hostPaths.userTemp,
        )

    private val runner = CoreCheckRunner(sandbox = Result.success(checks))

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
                    ApprovalCommand("echo deployed; pwd; echo \"attempt=\$LOOP_ATTEMPT_ID tool=\${LOOP_TOOL_CONFIG:-none}\""),
                    ApprovalCommand("sleep 30", timeoutMs = 300),
                    ApprovalCommand(TICKING, timeoutMs = 60_000),
                ),
            deny = emptyList(),
            workspace = workspace,
            checks = { runner },
        )

    @Test
    fun `an approved command runs in the workspace through the check profile, and its output is returned`() =
        runBlocking {
            val command = attempt.commands.first().run

            val outcome = assertIs<ApprovedOutcome.Ran>(ApprovedCommand().run(attempt, command))

            assertEquals(0, outcome.exitCode, outcome.toString())
            assertFalse(outcome.timedOut)
            assertEquals("deployed\n$workspace\nattempt=attempt-1 tool=none\n", outcome.output)
            assertFalse(outcome.outputCut)
            val wrapped = sandbox.wrapped.single()
            assertEquals(sandboxedCheckCommand(command, wrapped.command.environment["PATH"]), wrapped.command.argv)
            assertEquals(workspace, wrapped.command.cwd)
            val temp = Path.of(wrapped.command.environment.getValue("TMPDIR"))
            assertEquals(checks.profile(CheckProcess.CHECK, workspace, temp), wrapped.profile, "the check profile of m5-23")
        }

    @Test
    fun `a command not listed under approvals commands is refused and never runs`() =
        runBlocking {
            val outcome = ApprovedCommand().run(attempt, "make deploy-production")

            val refused = assertIs<ApprovedOutcome.Refused>(outcome)
            assertContains(refused.reason, "is not a command of the attempt's approvals.commands")
            assertTrue(sandbox.wrapped.isEmpty(), "nothing was wrapped, so nothing ran")
        }

    @Test
    fun `a command past its timeout is stopped`() =
        runBlocking {
            val outcome = assertIs<ApprovedOutcome.Ran>(ApprovedCommand().run(attempt, "sleep 30"))

            assertTrue(outcome.timedOut, outcome.toString())
            assertNull(outcome.exitCode)
            assertTrue(outcome.durationMs < 10_000, "stopped at its 300 ms timeout, not at its end: $outcome")
            assertEquals(1, sandbox.wrapped.size)
        }

    /** The size of the file [TICKING] appends to, 0 before it exists. */
    private fun ticks(): Long = workspace.resolve("ticks").let { if (it.exists()) it.fileSize() else 0 }

    /** Waits until [TICKING] wrote in the workspace, so its run is going. */
    private suspend fun ticking() =
        withTimeout(20.seconds) {
            while (ticks() == 0L) delay(20)
        }

    /** The size of the ticks file, asserted unchanged over a while: nothing of the run writes in the workspace any more. */
    private suspend fun assertStill(after: String) {
        val size = ticks()
        delay(400)
        assertEquals(size, ticks(), "the workspace changed after $after")
    }

    private fun request(id: String) =
        ApprovalRequest(
            id = id,
            projectId = attempt.projectId,
            runId = attempt.runId,
            issueId = attempt.issueId,
            identifier = attempt.identifier,
            attemptId = attempt.attemptId,
            kind = ApprovalKind.Command,
            action = TICKING,
            reason = "needed",
            at = Clock.System.now(),
        )

    @Test
    fun `a run still going when the turn ends is stopped and waited for, and none starts until the next turn`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val runs = ApprovedRuns(ApprovedCommand(), scope, stopWait = STOP_WAIT)
            val ended = CopyOnWriteArrayList<ApprovedOutcome>()
            val run = assertNotNull(runs.start(attempt, request("req1")) { ended += it })
            ticking()

            runs.stop(attempt.attemptId, RunStop.TurnEnded)

            val stopped = assertIs<ApprovedOutcome.Stopped>(run.outcome.also { assertTrue(it.isCompleted) }.await())
            assertEquals(RunStop.TurnEnded, stopped.why)
            assertTrue(stopped.joined, "its run ended within the wait: $stopped")
            assertEquals(listOf<ApprovedOutcome>(stopped), ended.toList(), "its end is told once")
            assertStill("the stop returned")
            assertNull(runs.start(attempt, request("req2")) { ended += it }, "nothing starts between two turns")
            assertEquals(run, runs.start(attempt, request("req1")) { ended += it }, "the stopped run is not started again")

            runs.resume(attempt.attemptId)
            val next = assertNotNull(runs.start(attempt, request("req2")) { ended += it }, "the next turn starts it")
            runs.stop(attempt.attemptId, RunStop.TurnEnded)
            assertIs<ApprovedOutcome.Stopped>(next.outcome.also { assertTrue(it.isCompleted) }.await())
            scope.cancel()
        }

    @Test
    fun `at the attempt's end the broker stops a run still going and waits for it, its end recorded`() =
        runBlocking {
            val all = CopyOnWriteArrayList<RecordedEvent>()
            val sink =
                object : EventSink {
                    override suspend fun record(event: RecordedEvent): Result<Unit> {
                        all += event
                        return Result.success(Unit)
                    }
                }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val warnings = CopyOnWriteArrayList<String>()
            val approvals =
                ApprovalRequests(
                    history = { project -> Result.success(all.filter { it.projectId == project }) },
                    sink = sink,
                    clock = Clock.System,
                    denied = { _, _ -> null },
                    warn = { warnings += it },
                    newId = { "req1" },
                    runs = ApprovedRuns(ApprovedCommand(), scope, stopWait = STOP_WAIT),
                )
            val tokens = AttemptTokens()
            val token =
                tokens.grant(
                    AttemptGrant(
                        projectId = attempt.projectId,
                        runId = attempt.runId,
                        attemptId = attempt.attemptId,
                        issueId = attempt.issueId,
                        issueIdentifier = attempt.identifier,
                        attemptDir = root.resolve("attempt").createDirectories(),
                        definedStates = listOf("todo", "review"),
                        runner = "claude-code",
                        approvals = ApprovalsConfig(commands = attempt.commands),
                        deny = emptyList(),
                        workspace = { workspace },
                        checks = { runner },
                    ),
                )
            val broker = ToolBroker({ tokens.of(it) }, sink, Redactor.NONE, Clock.System, approvals = approvals)
            var ids = 0

            suspend fun ask(): BrokerReply =
                broker.handle(
                    BrokerRequest(token, BrokerTools.REQUEST_APPROVAL, action = TICKING, reason = "needed", requestId = "r-${++ids}"),
                )

            fun BrokerReply.field(key: String) =
                answer?.let {
                    Json
                        .parseToJsonElement(it)
                        .jsonObject[key]
                        ?.jsonPrimitive
                        ?.content
                }

            assertEquals("pending", ask().field("status"))
            RequestAnswers({ project, decide ->
                all += decide(all.filter { it.projectId == project })
                Result.success(Unit)
            }, Clock.System).answer(attempt.projectId, "req1", approved = true, by = "soule", reason = null) { true }.getOrThrow()
            assertEquals("running", ask().field("run"))
            ticking()

            tokens.revoke(attempt.attemptId)
            broker.forget(attempt.attemptId)

            assertStill("the broker forgot the attempt")
            val ran = all.single { it.kind == "approved_command_ran" }
            assertEquals("attempt_ended", ran.data["stopped"], ran.data.toString())
            assertEquals("true", ran.data["stop_joined"], ran.data.toString())
            assertEquals(attempt.attemptId, ran.attemptId)
            assertEquals(emptyList(), warnings.toList())
            scope.cancel()
        }

    private companion object {
        /** The wait of a stop here, over the 10 seconds of `loop run`: a loaded machine forks the kill slowly. */
        val STOP_WAIT = 60.seconds

        /** A command that appends to `ticks` in the workspace until it is stopped. */
        const val TICKING = "while :; do echo tick >> ticks; sleep 0.05; done"
    }
}
