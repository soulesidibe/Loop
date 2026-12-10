package loop.cli

import kotlinx.coroutines.runBlocking
import loop.api.AttemptContext
import loop.api.AttemptId
import loop.api.Issue
import loop.api.ProjectId
import loop.api.RunId
import loop.api.RunnerProcess
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxPath
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import loop.core.sandbox.CheckSandbox
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.SandboxConfig
import loop.core.verify.CheckProcess
import loop.core.verify.CoreCheckRunner
import loop.core.verify.Holdouts
import loop.core.workflow.CheckConfig
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * m5-39: the variables of `sandbox.env` reach the agent of a runner ([HostRunnerSandbox.environment]) and a check started
 * by the core check runner through its [CheckSandbox], the seams every sandboxed process of an attempt goes through. The
 * sandbox here wraps nothing, so the check is a plain `env` whose output is the environment it really got. The hook seam
 * is tested in spec-core (`HookRunnerTest`).
 */
class SandboxEnvSeamTest {
    @TempDir
    lateinit var root: Path

    private val unwrapped =
        object : Sandbox {
            override val kind = "probe"

            override fun wrap(
                command: SandboxCommand,
                profile: SandboxProfile,
            ): SandboxedCommand =
                object : SandboxedCommand {
                    override val argv = command.argv
                    override val environment = command.environment

                    override fun denials(): List<SandboxDenial> = emptyList()
                }
        }

    private val config = SandboxConfig(kind = "probe", env = mapOf("GRADLE_USER_HOME" to "/opt/gradle-loop"))

    private fun host(home: Path): HostPaths =
        HostPaths(home, root.resolve("user-temp"), root.resolve("user-cache"), home.resolve("loop.keychain-db"), PATH)

    @Test
    fun `an agent gets a variable of sandbox env, and none under kind none`() {
        val home = root.resolve("home").createDirectories()
        val workspace = root.resolve("workspaces/t-1").createDirectories()
        val temp = root.resolve("agent-temp").createDirectories()
        val ctx =
            AttemptContext(
                runId = RunId("run-1"),
                projectId = ProjectId("p"),
                issue = Issue("t-1", "t-1", "Probe", "todo", null, emptyList(), emptyList(), null, null),
                attemptId = AttemptId("attempt-1"),
                workspace = workspace,
                env = emptyMap(),
            )

        fun box(config: SandboxConfig) =
            HostRunnerSandbox(unwrapped, config, DenyList(), home.resolve(".loop"), workspace.parent, host(home))
        val env = mapOf("HOME" to home.toString(), "PATH" to PATH)

        assertEquals("/opt/gradle-loop", box(config).environment(ctx, env, temp)["GRADLE_USER_HOME"])
        assertFalse("GRADLE_USER_HOME" in box(config.copy(kind = SandboxConfig.NONE)).environment(ctx, env, temp))
    }

    @Test
    fun `a check gets a variable of sandbox env`() {
        val home = root.resolve("home").createDirectories()
        val workspaceRoot = root.resolve("workspaces").createDirectories()
        val workspace = workspaceRoot.resolve("t-1").createDirectories()
        val checks =
            CheckSandbox(
                sandbox = unwrapped,
                config = config,
                deny = DenyList(),
                loopHome = home.resolve(".loop"),
                workspaceRoot = workspaceRoot,
                host = host(home),
                tempRoot = Files.createDirectories(root.resolve("tmp")),
            )
        val env = mapOf("HOME" to home.toString(), "PATH" to PATH)

        val result =
            runBlocking {
                CoreCheckRunner(sandbox = Result.success(checks))
                    .run(CheckConfig.Command("env", timeoutMs = 30_000), workspace, env, CheckProcess.CHECK)
            }

        assertEquals(0, result.exitCode, "${result.startError} ${result.output}")
        val got =
            result.output
                .lines()
                .filter { '=' in it }
                .associate { it.substringBefore('=') to it.substringAfter('=') }
        assertEquals("/opt/gradle-loop", got["GRADLE_USER_HOME"], result.output)
    }

    @Test
    fun `the host runner sandbox denies Holdouts dir of loopHome in both agent and reviewer profiles`() {
        val home = root.resolve("home-holdout").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val workspaceRoot = root.resolve("workspaces-holdout").createDirectories()
        val workspace = workspaceRoot.resolve("t-1").createDirectories()
        val temp = root.resolve("agent-temp-holdout").createDirectories()
        val ctx =
            AttemptContext(
                runId = RunId("run-1"),
                projectId = ProjectId("p"),
                issue = Issue("t-1", "t-1", "Probe", "todo", null, emptyList(), emptyList(), null, null),
                attemptId = AttemptId("attempt-1"),
                workspace = workspace,
                env = emptyMap(),
            )
        val box = HostRunnerSandbox(unwrapped, config, DenyList(), loopHome, workspaceRoot, host(home))
        val holdout = Holdouts.dir(loopHome.toRealPath())
        val expected = SandboxPath(holdout.toString(), SandboxPath.Match.Subpath)

        val agentProfile = box.agent(ctx, RunnerProcess(temp))
        val reviewerProfile = box.reviewer(workspace, RunnerProcess(temp))

        assertTrue(expected in agentProfile.secrets, "agent secrets: ${agentProfile.secrets}")
        assertTrue(expected in reviewerProfile.secrets, "reviewer secrets: ${reviewerProfile.secrets}")
    }

    private companion object {
        const val PATH = "/usr/bin:/bin:/usr/sbin:/sbin"
    }
}
