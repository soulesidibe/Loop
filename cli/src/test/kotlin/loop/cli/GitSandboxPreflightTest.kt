package loop.cli

import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import loop.core.sandbox.DenyList
import loop.core.sandbox.GitPlace
import loop.core.sandbox.GitProfileSandbox
import loop.core.sandbox.HostPaths
import loop.core.sandbox.SandboxConfig
import loop.core.workflow.RunnerSettings
import loop.core.workflow.WorkflowConfig
import loop.core.workflow.WorkflowFile
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Loop-302: preflight runs `git version` in the git profile, a canary, and fails the run with the reason when it cannot
 * run there. The fake sandbox stands in for the provider, so this runs without macOS; under it the canary's git runs
 * as the wrap says. The root's name never starts with `loop`, which every profile denies in the temporary folders.
 */
class GitSandboxPreflightTest {
    private val root: Path = createTempDirectory("git-preflight").toRealPath()
    private val home: Path = root.resolve("home").createDirectories()
    private val project: Path = root.resolve("project").createDirectories()
    private val workspaceRoot: Path = root.resolve("workspaces")
    private val hostEnv = mapOf("PATH" to System.getenv("PATH").orEmpty(), "HOME" to home.toString(), "LANG" to "C")

    private val workflow =
        WorkflowFile(
            path = project.resolve("WORKFLOW.md").also { it.writeText("---\n---\n") },
            trackerKind = "files",
            trackerDir = project.resolve(".loop/issues"),
            activeStates = listOf("todo"),
            terminalStates = listOf("done"),
            requiredLabels = emptyList(),
            workspaceRoot = workspaceRoot,
            runner = RunnerSettings("command", mapOf("command" to mapOf("command" to "./agent.sh"))),
            pollingIntervalMs = 1000,
            promptTemplate = "Do it",
            config = WorkflowConfig(sandbox = SandboxConfig(kind = "fake")),
        )

    /** A sandbox that starts [argvOf] in place of each command. */
    private fun fake(argvOf: (SandboxCommand) -> List<String>) =
        object : Sandbox {
            override val kind = "fake"

            override fun wrap(
                command: SandboxCommand,
                profile: SandboxProfile,
            ): SandboxedCommand =
                object : SandboxedCommand {
                    override val argv = argvOf(command)
                    override val environment = command.environment

                    override fun denials() = emptyList<loop.api.SandboxDenial>()
                }
        }

    private fun gitSandbox(sandbox: Sandbox) =
        GitProfileSandbox(
            sandbox = sandbox,
            config = SandboxConfig(kind = "fake"),
            deny = DenyList(),
            loopHome = home.resolve(".loop"),
            places = { listOf(GitPlace(workspaceRoot)) },
            host = {
                Result.success(
                    HostPaths(
                        home = home,
                        userTemp = root.resolve("T").createDirectories(),
                        userCache = root.resolve("C"),
                        keychainFile = home.resolve("Library/Keychains/loop.keychain-db"),
                        agentPath = "",
                    ),
                )
            },
            project = project,
        )

    /** The canary of preflight with the test's environment, as `RunCommand` asks it with the host's. */
    private fun refusal(built: Result<GitProfileSandbox>?): String? =
        gitSandboxRefusal(workflow, built) { sandbox -> sandbox.canary(hostEnv) }

    @Test
    fun `a workflow with no sandbox has no canary`() {
        assertNull(refusal(null))
    }

    @Test
    fun `a git sandbox that cannot be built fails preflight with the reason`() {
        val reason = refusal(Result.failure(IllegalStateException("no sandbox plugin serves the sandbox kind fake")))

        assertEquals("cannot build the sandbox of Loop's git: no sandbox plugin serves the sandbox kind fake", reason)
    }

    @Test
    fun `git version that cannot run in the git profile fails preflight with the reason`() {
        val failing = fake { listOf("sh", "-c", "echo 'sandbox-exec: execvp() of git failed: Operation not permitted' >&2; exit 71") }

        val reason = refusal(Result.success(gitSandbox(failing)))

        assertTrue(reason != null && "fake git profile" in reason && "execvp() of git failed" in reason, reason)
    }

    @Test
    fun `git version that exits non zero in the git profile fails preflight with its code`() {
        val failing = fake { listOf("sh", "-c", "echo 'fatal: cannot read' >&2; exit 128") }

        val reason = refusal(Result.success(gitSandbox(failing)))

        assertTrue(reason != null && "exited with code 128" in reason, reason)
    }

    @Test
    fun `git version that runs in the git profile passes preflight, leaving no folder behind`() {
        val wrapped = mutableListOf<List<String>>()
        val passing = fake { command -> command.argv.also { wrapped += it } }

        assertNull(refusal(Result.success(gitSandbox(passing))))
        assertTrue(wrapped.single().last() == "version", "$wrapped")
        assertEquals(emptyList(), workspaceRoot.toFile().list()!!.toList())
    }
}
