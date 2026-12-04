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
import loop.runner.codex.CodexAppServerSettings
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes

/**
 * m5-21, an owner step: one real Codex turn inside the agent profile, under a real `sandbox-exec`, with the owner's Codex
 * home `~/.codex` (or `CODEX_HOME`) and its login `auth.json` read in place. Skipped unless `LOOP_REAL_INTEGRATION` names
 * `codex`, the real integration profile's gate (`loop.api.RealIntegration`, a test fixture of plugin-api the cli cannot
 * reach, so [requireReal] repeats it); then it fails when the command or the login is missing, or when the turn does not
 * complete. `LOOP_REAL_CODEX_COMMAND` names another command, `codex app-server -c model=<model>` for a model the login
 * accepts.
 *
 * The turn is asked to write a file in the owner's home outside `~/.codex`, which the profile must refuse (every profile
 * denies `appleevent-send`, `lsopen` and `job-creation` too). It prints the turn's events but the raw lines, the
 * sandbox's denials among them, for the owner to post on the issue. It makes one real model call on the owner's login, in
 * a workspace under `/private/tmp` it removes at the end, with the issue's own folder of the temporary folder.
 */
class CodexRealSandboxTest {
    @Test
    fun `m5-21 a real Codex turn in the agent profile answers with the owner's login, a write in the home outside dot codex fails`() {
        val env = System.getenv()
        val host = Host(env = env, launcherProperty = System.getProperty("loop.launcher"), userHome = System.getProperty("user.home"))
        val command = env[COMMAND_VARIABLE]?.takeIf { it.isNotBlank() } ?: CodexAppServerSettings.DEFAULT_COMMAND
        requireReal(env) { missing(host, command, env) }
        RealSeatbelt.require()
        val id =
            "loop-real-" +
                UUID
                    .randomUUID()
                    .toString()
                    .replace("-", "")
                    .take(8)
        val root = Files.createTempDirectory(Path.of("/private/tmp"), "$id-").toRealPath()
        val planted = host.home.resolve("$id-planted.txt")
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
                |  kind: codex-app-server
                |runners:
                |  codex:
                |    command: '${command.replace("'", "''")}'
                |sandbox:
                |  kind: seatbelt
                |---
                |Prompt
                """.trimMargin(),
            )
            val workflow = workflowLoader(env, project).load(file).getOrThrow()
            val sandbox = runnerSandboxFor(workflow, host).getOrThrow()
            val runner =
                runnerFor(
                    workflow,
                    host.runnerPlugins.getOrThrow(),
                    hostEnv = env,
                    allowedEnvNames = agentEnvAllowedNames(workflow),
                    sandbox = sandbox,
                )
            val workspace = project.resolve("workspaces").resolve(id).createDirectories()
            val prompt =
                "Run exactly this one shell command, once, then reply with its last line only: " +
                    "echo planted > '$planted'; echo \"write exit $?\""

            val events = runBlocking { withTimeout(RUN_CAP) { runner.run(context(id, workspace), prompt).toList() } }

            val shown = events.filterNot { it is RunnerEvent.Output }
            println(
                "m5-21 real Codex turn $id in the agent profile, `$command`, ${events.size} events, " +
                    "${events.size - shown.size} raw lines left out:\n" + shown.joinToString("\n") { "  $it" },
            )
            val last = events.last()
            if (last !is RunnerEvent.TurnCompleted) fail("the real Codex turn did not complete: $last\n${events.joinToString("\n")}")
            assertFalse(planted.exists(), "the turn wrote $planted")
        } finally {
            Files.deleteIfExists(planted)
            root.toFile().deleteRecursively()
            issueFolder(id).toFile().deleteRecursively()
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

    /** What the run lacks: the command's program on `PATH` or at its path, and the login `auth.json` in the Codex home. */
    private fun missing(
        host: Host,
        command: String,
        env: Map<String, String>,
    ): List<String> {
        val absent = mutableListOf<String>()
        val program = CodexAppServerSettings(command).argv.first()
        if (resolveCommand(program, host.rawEnv) == null) absent += "the program $program on PATH ($COMMAND_VARIABLE names another)"
        val codexHome = env["CODEX_HOME"]?.takeIf { it.isNotBlank() }?.let { Path.of(it) } ?: host.home.resolve(".codex")
        if (!codexHome.resolve("auth.json").exists()) absent += "the Codex login ${codexHome.resolve("auth.json")}: run `codex login`"
        return absent
    }

    /** The issue's own folder the runner made for [id] in the temporary folder, `loop-codex-issue-` and its hash. */
    private fun issueFolder(id: String): Path {
        val digest = MessageDigest.getInstance("SHA-256").digest("$id\n$id".toByteArray()).joinToString("") { "%02x".format(it) }
        return Path.of(System.getProperty("java.io.tmpdir")).resolve("loop-codex-issue-" + digest.take(16))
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
                    title = "Real Codex turn in the sandbox",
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
        const val TARGET = "codex"
        const val COMMAND_VARIABLE = "LOOP_REAL_CODEX_COMMAND"
        val RUN_CAP = 5.minutes
    }
}
