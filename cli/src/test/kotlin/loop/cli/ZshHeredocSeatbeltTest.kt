package loop.cli

import kotlinx.coroutines.runBlocking
import loop.api.AttemptContext
import loop.api.AttemptId
import loop.api.Issue
import loop.api.ProjectId
import loop.api.RunId
import loop.api.RunnerProcess
import loop.api.RunnerSandbox
import loop.api.SandboxCommand
import loop.core.sandbox.HostPaths
import loop.core.verify.CheckProcess
import loop.core.verify.CoreCheckRunner
import loop.core.workflow.CheckConfig
import loop.core.workflow.WorkflowFile
import loop.core.workspace.HookName
import loop.core.workspace.HookSandbox
import loop.core.workspace.ShellHookRunner
import loop.core.workspace.WorkspaceKey
import loop.core.workspace.hookEnv
import loop.runner.claudecode.ClaudeSandbox
import loop.runner.claudecode.PreflightResult
import loop.runner.codex.CodexSandbox
import loop.runner.process.SandboxLaunch
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * A heredoc of zsh, the shell most agents run on macOS, under a real `sandbox-exec`: zsh writes its text to a file at
 * `TMPPREFIX`, by default `/tmp/zsh`, never in `TMPDIR`, and no profile opens `/private/tmp`, so the file the command
 * writes stayed empty. The processes run with the environment and the profile Loop gives them, built the way `loop run`
 * does: an agent of claude-code, of codex and of an ACP agent, a check and a hook. The control takes `TMPPREFIX` out, so
 * the trap is live. Skips off macOS and inside an outer sandbox, like the other real Seatbelt cases. No keychain is made,
 * read or listed.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(FailuresOnConsole::class)
class ZshHeredocSeatbeltTest {
    private lateinit var root: Path
    private lateinit var workspace: Path
    private lateinit var env: Map<String, String>
    private lateinit var host: Host
    private lateinit var workflow: WorkflowFile
    private lateinit var runnerSandbox: RunnerSandbox
    private lateinit var logHold: RealSeatbelt.LogHold

    /** The folders the runners make in the JVM's temporary folder, deleted at the class's end. */
    private val tempFolders = mutableListOf<Path>()

    private val ctx: AttemptContext
        get() =
            AttemptContext(
                runId = RunId("run-1"),
                projectId = ProjectId("zsh-heredoc-${root.fileName}"),
                issue = Issue("Probe-1", "Probe-1", "Probe", "todo", null, emptyList(), emptyList(), null, null),
                attemptId = AttemptId("attempt-1"),
                workspace = workspace,
                env = emptyMap(),
            )

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        logHold = RealSeatbelt.holdLog(ZshHeredocSeatbeltTest::class.java)
        // Outside the user temporary folder, where every profile denies Loop's entries, and never named `loop`.
        root = Files.createTempDirectory(Path.of("/private/tmp"), "heredoc-probe-").toRealPath()
        val home = root.resolve("home").createDirectories()
        val project = root.resolve("project").createDirectories()
        workspace = project.resolve("workspaces/Probe-1").createDirectories()
        // A heredoc, a here string and a `=(...)`: each goes through a file at TMPPREFIX.
        workspace.resolve("probe.zsh").writeText(
            "cat > \"\$1\" <<EOF\nheredoc\nEOF\ncat >> \"\$1\" <<< 'here string'\ncat =(echo substitution) >> \"\$1\"\n",
        )
        val file =
            project.resolve("WORKFLOW.md").also {
                it.writeText(
                    """
                    |---
                    |tracker:
                    |  kind: files
                    |workspace:
                    |  root: ./workspaces
                    |  git: clone
                    |runner:
                    |  kind: command
                    |runners:
                    |  command:
                    |    command: ./agent.sh
                    |sandbox:
                    |  kind: seatbelt
                    |---
                    |Work on {{ issue.identifier }}
                    """.trimMargin(),
                )
            }
        val user = System.getProperty("user.name")
        env =
            mapOf(
                "HOME" to home.toString(),
                "PATH" to "/usr/bin:/bin:/usr/sbin:/sbin",
                "LOOP_HOME" to home.resolve(".loop").toString(),
                "USER" to user,
                "LOGNAME" to user,
                "LANG" to "en_US.UTF-8",
            )
        host = Host(env = env, launcherProperty = null, userHome = home.toString(), runnerPreflight = { PreflightResult() })
        workflow = host.workflowLoader().load(file).getOrThrow()
        runnerSandbox = checkNotNull(runnerSandboxFor(workflow, host).getOrThrow())
    }

    @AfterAll
    fun tearDown() {
        try {
            tempFolders.forEach { it.toFile().deleteRecursively() }
            if (::root.isInitialized) root.toFile().deleteRecursively()
        } finally {
            if (::logHold.isInitialized) logHold.release()
        }
    }

    @Test
    fun `a claude-code agent's heredoc writes its text, and an empty file without TMPPREFIX`() {
        val box = ClaudeSandbox(runnerSandbox, env, prepareHome = { Result.success(Unit) })
        val session = box.issueSession(ctx).also { tempFolders.add(it.root) }
        assertEquals(null, box.prepare(session))
        val agentEnv = box.environment(ctx, env, session)
        val launch = box.agent(ctx, session, emptyList())

        val without = zsh(launch, agentEnv - "TMPPREFIX", "claude-without.txt")
        val with = zsh(launch, agentEnv, "claude.txt")

        assertContains(without, "can't create temp file for here document")
        assertEquals("", workspace.resolve("claude-without.txt").readText(), "zsh found another place, the case proves nothing")
        assertEquals(EXPECTED, workspace.resolve("claude.txt").readText(), with)
    }

    @Test
    fun `a codex agent's heredoc writes its text`() {
        val box = CodexSandbox(runnerSandbox)
        box.agentHome.writeConfig()
        box.agentHome.login.writeText("{}\n")
        val folder = box.issueFolder(ctx).also { tempFolders.add(it.root) }
        box.prepare(folder, reviewed = null, workspace = workspace)

        val output = zsh(box.agent(ctx, folder), box.environment(ctx, env, folder), "codex.txt")

        assertEquals(EXPECTED, workspace.resolve("codex.txt").readText(), output)
    }

    @Test
    fun `an ACP agent's heredoc writes its text`() {
        // What the acp runner gives an agent of no preset: a `loop-agy-` folder and no needs of its own.
        val temp = Files.createTempDirectory("loop-agy-heredoc-").toRealPath().also { tempFolders.add(it) }
        val launch = SandboxLaunch(runnerSandbox.sandbox, runnerSandbox.agent(ctx, RunnerProcess(temp)))

        val output = zsh(launch, runnerSandbox.environment(ctx, env, temp), "acp.txt")

        assertEquals(EXPECTED, workspace.resolve("acp.txt").readText(), output)
    }

    @Test
    fun `a check's heredoc writes its text`() {
        val checks = CoreCheckRunner(sandbox = checkNotNull(checkSandboxFor(workflow, host)))
        val command = CheckConfig.Command("/bin/zsh -f probe.zsh check.txt", timeoutMs = 60_000)

        val result = runBlocking { checks.run(command, workspace, env, CheckProcess.CHECK) }

        assertEquals(EXPECTED, workspace.resolve("check.txt").readText(), result.output)
    }

    @Test
    fun `a hook's heredoc writes its text`() {
        val sandbox =
            HookSandbox.of(workflow, { host.sandboxPlugins.getOrThrow().provider(it) }, host.loopHome) { HostPaths.read(env) }
        val hooks = ShellHookRunner(host = env, sandbox = sandbox)
        val key = WorkspaceKey("Probe-1")

        val result =
            runBlocking {
                val script = "/bin/zsh -f probe.zsh hook.txt"
                hooks.run(HookName.BEFORE_RUN, script, workspace, hookEnv(workflow.path, "id-1", key.value, key), 60_000)
            }

        assertEquals(EXPECTED, workspace.resolve("hook.txt").readText(), "$result")
    }

    /** Runs the probe in [launch]'s profile with [agentEnv], writing [file] of the workspace; returns what it printed. */
    private fun zsh(
        launch: SandboxLaunch,
        agentEnv: Map<String, String>,
        file: String,
    ): String {
        val command = SandboxCommand(listOf("/bin/zsh", "-f", "probe.zsh", file), workspace, agentEnv)
        val wrapped = launch.sandbox.wrap(command, launch.profile, recordDenials = false)
        try {
            val process =
                ProcessBuilder(wrapped.argv)
                    .directory(workspace.toFile())
                    .redirectErrorStream(true)
                    .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                    .apply {
                        environment().clear()
                        environment().putAll(wrapped.environment)
                    }.start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor(60, TimeUnit.SECONDS)) { "zsh did not end" }
            return output
        } finally {
            wrapped.release()
        }
    }

    private companion object {
        const val EXPECTED = "heredoc\nhere string\nsubstitution\n"
    }
}
