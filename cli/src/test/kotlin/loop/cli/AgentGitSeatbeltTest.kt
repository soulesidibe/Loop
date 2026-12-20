package loop.cli

import loop.api.AttemptContext
import loop.api.AttemptId
import loop.api.Issue
import loop.api.ProjectId
import loop.api.RunId
import loop.api.RunnerSandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.runner.claudecode.ClaudeSandbox
import loop.runner.claudecode.PreflightResult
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
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Loop-534: the claude-code agent's git under a real `sandbox-exec`, with a workflow whose `sandbox:` block is the one
 * `loop init` writes (`kind: seatbelt`, `~/.gitconfig` not in `read_home`), loaded and its runner sandbox built the way
 * `loop run` does ([runnerSandboxFor]), in a fresh temporary `HOME` whose `~/.gitconfig` holds the owner's name and email
 * beside an alias and a credential helper. The agent profile keeps that file unreadable. The control first runs git in
 * the agent profile with the owner's `~/.gitconfig` as `GIT_CONFIG_GLOBAL`, as before Loop-534, and sees it stop on the
 * denied read, so the trap is live. Then git runs with the environment [ClaudeSandbox.environment] gives: `status`, `add`
 * and `commit` pass, no read of `~/.gitconfig` is denied, and the commit carries the owner's name and email.
 *
 * Skips with a reason off macOS and inside an outer sandbox, and fails instead when `LOOP_SEATBELT_REQUIRED` is set. The
 * class holds the unified log ([RealSeatbelt.holdLog]), since it reads denials. No keychain is made, read or listed.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(FailuresOnConsole::class)
class AgentGitSeatbeltTest {
    private lateinit var root: Path
    private lateinit var home: Path
    private lateinit var workspace: Path
    private lateinit var env: Map<String, String>
    private lateinit var runnerSandbox: RunnerSandbox
    private lateinit var logHold: RealSeatbelt.LogHold

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        logHold = RealSeatbelt.holdLog(AgentGitSeatbeltTest::class.java)
        // Outside the user temporary folder, where every profile denies Loop's entries, and never named `loop`.
        root = Files.createTempDirectory(Path.of("/private/tmp"), "agent-git-probe-").toRealPath()
        home = root.resolve("home").createDirectories()
        home.resolve(".gitconfig").writeText(
            "[user]\n\tname = Owner Probe\n\temail = owner@example.com\n" +
                "[alias]\n\tco = checkout\n[credential]\n\thelper = store\n",
        )
        val project = root.resolve("project").createDirectories()
        workspace = project.resolve("workspaces/Probe-1").createDirectories()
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
                    |  kind: claude-code
                    |runners:
                    |  claude-code:
                    |    command: /usr/bin/true
                    |sandbox:
                    |  kind: seatbelt
                    |  network:
                    |    allow:
                    |      - registry.npmjs.org:443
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
        val host = Host(env = env, launcherProperty = null, userHome = home.toString(), runnerPreflight = { PreflightResult() })
        val workflow = host.workflowLoader().load(file).getOrThrow()
        runnerSandbox = checkNotNull(runnerSandboxFor(workflow, host).getOrThrow())
        // The workspace, made host side with git isolated from every config, one file committed.
        setup("init", "-q", "-b", "main")
        workspace.resolve("a.txt").writeText("one\n")
        setup("add", "a.txt")
        setup("commit", "-q", "-m", "first")
    }

    @AfterAll
    fun tearDown() {
        try {
            if (::root.isInitialized) root.toFile().deleteRecursively()
        } finally {
            if (::logHold.isInitialized) logHold.release()
        }
    }

    private val ctx: AttemptContext
        get() =
            AttemptContext(
                runId = RunId("run-1"),
                projectId = ProjectId("probe"),
                issue = Issue("Probe-1", "Probe-1", "Probe", "todo", null, listOf("ready-for-agent"), emptyList(), null, null),
                attemptId = AttemptId("attempt-1"),
                workspace = workspace,
                env = emptyMap(),
            )

    @Test
    fun `the agent's git runs status, add and commit with the owner's name and email and never reads the owner's gitconfig`() {
        val box = ClaudeSandbox(runnerSandbox, env, prepareHome = { Result.success(Unit) })
        val session = box.issueSession(ctx)
        assertEquals(null, box.prepare(session))
        val agentEnv = box.environment(ctx, mapOf("PATH" to env.getValue("PATH"), "LANG" to "en_US.UTF-8"), session)
        val launch = box.agent(ctx, session, emptyList())
        val ownerConfig = home.resolve(".gitconfig").toString()

        // The control: the owner's ~/.gitconfig as the agent's global config, as before Loop-534, is denied.
        val control = git(launch, agentEnv + ("GIT_CONFIG_GLOBAL" to ownerConfig), "status", "--porcelain")
        assertNotEquals(0, control.code, "git read the owner's gitconfig in the agent profile, the case proves nothing: ${control.output}")
        assertTrue("Operation not permitted" in control.output, control.output)

        assertEquals(box.home.gitConfig.toString(), agentEnv["GIT_CONFIG_GLOBAL"])
        assertEquals(
            "[user]\n\tname = \"Owner Probe\"\n\temail = \"owner@example.com\"\n",
            box.home.gitConfig.readText(),
            "only the owner's name and email, no alias or credential helper",
        )
        workspace.resolve("b.txt").writeText("two\n")
        val runs =
            listOf(
                git(launch, agentEnv, "status", "--porcelain"),
                git(launch, agentEnv, "add", "b.txt"),
                git(launch, agentEnv, "commit", "-q", "-m", "second"),
            )

        runs.forEach { run ->
            assertEquals(0, run.code, "${run.args}: ${run.output}, denials ${run.denials}")
            assertTrue(
                run.denials.none { it.target.startsWith(ownerConfig) },
                "${run.args} was denied a read of $ownerConfig: ${run.denials}",
            )
        }
        assertEquals("Owner Probe <owner@example.com>", setup("log", "-1", "--format=%an <%ae>"))
    }

    /** What git printed and what the sandbox denied it, for [args]. */
    private data class Run(
        val args: List<String>,
        val code: Int,
        val output: String,
        val denials: List<SandboxDenial>,
    )

    /** Runs git with [args] in the workspace, wrapped by [launch] with the environment [agentEnv]. */
    private fun git(
        launch: SandboxLaunch,
        agentEnv: Map<String, String>,
        vararg args: String,
    ): Run {
        val wrapped = launch.sandbox.wrap(SandboxCommand(listOf("/usr/bin/git") + args, workspace, agentEnv), launch.profile)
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
            check(process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "git ${args.toList()} did not end" }
            return Run(args.toList(), process.exitValue(), output, wrapped.denials())
        } finally {
            wrapped.release()
        }
    }

    /** Git host side in the workspace, isolated from every config. */
    private fun setup(vararg args: String): String {
        val process =
            ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@example.com") + args)
                .directory(workspace.toFile())
                .redirectErrorStream(true)
                .apply {
                    environment()["HOME"] = home.toString()
                    environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
                    environment()["GIT_CONFIG_NOSYSTEM"] = "1"
                }.start()
        val out = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${args.toList()} failed: $out" }
        return out.trim()
    }

    private companion object {
        const val TIMEOUT_SECONDS = 60L
    }
}
