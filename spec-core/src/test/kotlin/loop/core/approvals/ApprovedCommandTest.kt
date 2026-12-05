package loop.core.approvals

import kotlinx.coroutines.runBlocking
import loop.api.AttemptId
import loop.api.FakeSandbox
import loop.api.ProjectId
import loop.api.RunId
import loop.core.sandbox.CheckSandbox
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.SandboxConfig
import loop.core.verify.CheckProcess
import loop.core.verify.CoreCheckRunner
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
            assertNull(outcome.startError)
            assertEquals("deployed\n$workspace\nattempt=attempt-1 tool=none\n", outcome.output)
            assertFalse(outcome.outputCut)
            val wrapped = sandbox.wrapped.single()
            assertEquals(listOf("sh", "-lc", command), wrapped.command.argv)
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
}
