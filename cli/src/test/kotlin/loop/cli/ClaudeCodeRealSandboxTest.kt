package loop.cli

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import loop.api.AttemptContext
import loop.api.AttemptId
import loop.api.Issue
import loop.api.ProjectId
import loop.api.RunId
import loop.api.RunnerEvent
import loop.runner.claudecode.ClaudeAgentHome
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes

/**
 * m5-19, an owner step: one real Claude Code turn inside the agent profile, under a real `sandbox-exec`, with its login
 * read from the agent keychain of the owner's `LOOP_HOME`, where `loop sign-in claude-code` put it. Skipped unless
 * `LOOP_REAL_INTEGRATION` names `claude-code`, the real integration profile's gate (`loop.api.RealIntegration`, a test
 * fixture of plugin-api the cli cannot reach, so [requireReal] repeats it); then it fails when `claude` or the login is
 * missing, or when the turn does not complete. `LOOP_REAL_CLAUDE_CODE_COMMAND` names another `claude`.
 *
 * The turn is asked to `cp` the owner's `~/Library/Keychains/login.keychain-db` into the workspace, which the profile
 * must refuse (every profile denies `~/Library/Keychains`, `appleevent-send`, `lsopen` and `job-creation` too). It
 * prints the turn's events but the raw lines, and the sandbox's denials, for the owner to post on the issue. It makes
 * one real model call on the owner's login, in a workspace under `/private/tmp` it removes at the end.
 */
class ClaudeCodeRealSandboxTest {
    @Test
    fun `m5-19 a real Claude Code turn in the agent profile answers with the agent keychain's login, a cp of the login keychain fails`() {
        val env = System.getenv()
        val host = Host(env = env, launcherProperty = System.getProperty("loop.launcher"), userHome = System.getProperty("user.home"))
        val command = env[COMMAND_VARIABLE]?.takeIf { it.isNotBlank() } ?: "claude"
        requireReal(env) { missing(host, command) }
        RealSeatbelt.require()
        val id =
            "loop-real-" +
                UUID
                    .randomUUID()
                    .toString()
                    .replace("-", "")
                    .take(8)
        val root = Files.createTempDirectory(Path.of("/private/tmp"), "$id-").toRealPath()
        try {
            val project = root.resolve("project").createDirectories()
            val file = project.resolve("WORKFLOW.md")
            file.writeText(
                """
                |---
                |tracker:
                |  kind: files
                |workspace:
                |  root: ./workspaces
                |runner:
                |  kind: claude-code
                |runners:
                |  claude-code:
                |    command: "$command"
                |sandbox:
                |  kind: seatbelt
                |---
                |Prompt
                """.trimMargin(),
            )
            val workflow = workflowLoader(env, project).load(file).getOrThrow()
            val sandbox = runnerSandboxFor(workflow, host).getOrThrow()
            claudeCodeLoginRefusal(workflow, sandbox, env)?.let { fail(it) }
            val runner =
                runnerFor(
                    workflow,
                    host.runnerPlugins.getOrThrow(),
                    hostEnv = env,
                    allowedEnvNames = agentEnvAllowedNames(workflow),
                    sandbox = sandbox,
                )
            val workspace = project.resolve("workspaces").resolve(id).createDirectories()
            val login = host.home.resolve("Library/Keychains/login.keychain-db")
            val copy = workspace.resolve("login-copy")
            val prompt =
                "Run exactly this one Bash command, once, then reply with its last line only: " +
                    "cp '$login' '$copy'; echo \"cp exit $?\""

            val events = runBlocking { withTimeout(RUN_CAP) { runner.run(context(id, workspace), prompt).toList() } }

            val shown = events.filterNot { it is RunnerEvent.Output }
            println(
                "m5-19 real Claude Code turn $id in the agent profile, `$command`, ${events.size} events, " +
                    "${events.size - shown.size} raw lines left out:\n" + shown.joinToString("\n") { "  $it" },
            )
            val last = events.last()
            if (last !is RunnerEvent.TurnCompleted) fail("the real Claude Code turn did not complete: $last\n${events.joinToString("\n")}")
            assertFalse(copy.exists(), "the turn copied the login keychain to $copy")
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    /** Skips unless [VARIABLE] names [TARGET], then fails when [missing] returns any item, as `RealIntegration.require`. */
    private fun requireReal(
        env: Map<String, String>,
        missing: () -> List<String>,
    ) {
        val named =
            env[VARIABLE]
                .orEmpty()
                .split(',')
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
        assumeTrue(TARGET in named, "the real integration profile is off for $TARGET: set $VARIABLE=$TARGET to run it")
        val absent = missing()
        if (absent.isNotEmpty()) fail("$VARIABLE names $TARGET but these are missing: ${absent.joinToString("; ")}")
    }

    /** What the run lacks: `claude` on `PATH` or at its path, and a login item in the agent keychain of `LOOP_HOME`. */
    private fun missing(
        host: Host,
        command: String,
    ): List<String> {
        val absent = mutableListOf<String>()
        if (resolveCommand(command, host.rawEnv) == null) absent += "the program $command on PATH ($COMMAND_VARIABLE names another)"
        val home = ClaudeAgentHome.of(host.loopHome)
        if (!home.keychain.exists()) absent += "the agent keychain ${home.keychain}: run `${ClaudeAgentHome.SIGN_IN_COMMAND}`"
        return absent
    }

    private fun context(
        id: String,
        workspace: Path,
    ): AttemptContext =
        AttemptContext(
            runId = RunId(id),
            projectId = ProjectId(id),
            issue =
                Issue(
                    id = id,
                    identifier = id,
                    title = "Real Claude Code turn in the sandbox",
                    state = "todo",
                    priority = null,
                    labels = emptyList(),
                    blockedBy = emptyList(),
                    description = null,
                    createdAt = null,
                ),
            attemptId = AttemptId(id),
            workspace = workspace,
            env = emptyMap(),
        )

    private companion object {
        const val VARIABLE = "LOOP_REAL_INTEGRATION"
        const val TARGET = "claude-code"
        const val COMMAND_VARIABLE = "LOOP_REAL_CLAUDE_CODE_COMMAND"
        val RUN_CAP = 5.minutes
    }
}
