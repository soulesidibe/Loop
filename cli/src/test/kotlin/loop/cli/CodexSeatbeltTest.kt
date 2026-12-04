package loop.cli

import com.github.ajalt.clikt.testing.test
import kotlinx.coroutines.runBlocking
import loop.api.AttemptId
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.Redactor
import loop.api.RiskReviewRequest
import loop.api.RiskReviewer
import loop.core.events.SandboxDenied
import loop.core.workflow.WorkflowFile
import loop.runner.claudecode.PreflightResult
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Clock

/**
 * m5-21, story 150: Codex under `sandbox.kind: seatbelt`, with a real `sandbox-exec` and a temporary `HOME` per case, its
 * Codex home `~/.codex`. A scripted app server, like the one of [CodexClientToolsRunTest], runs in the agent profile and
 * calls Loop's `move` client tool, whose `loop tool mcp` child runs in the same profile and reaches the broker, and the
 * merge risk reviewer's app server runs in the read only profile. Each server probes writes for real: under the home
 * outside `~/.codex`, in the workspace for the reviewer, and on what Codex loads at start in its home (its config,
 * instructions, rules, prompts, skills, hooks and shell snapshots), unwritable in both profiles, beside the state it must
 * write, its rollouts only for the agent and its installation id for both. Skips with a reason off macOS and inside an
 * outer sandbox, and fails instead when `LOOP_SEATBELT_REQUIRED` is set.
 *
 * The class holds the unified log from the end of its setup to its end ([RealSeatbelt.holdLog]), so it never runs beside
 * the other real Seatbelt classes of the cli, and its two cases run in parallel. No case touches a keychain.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.CONCURRENT)
@ExtendWith(FailuresOnConsole::class)
class CodexSeatbeltTest {
    private lateinit var base: Path
    private lateinit var logHold: RealSeatbelt.LogHold

    /** The `loop` launcher the agent's `loop tool mcp` runs, built from the test's classpath: no `installDist` needed. */
    private lateinit var launcher: Path

    /** The issue folders the runner made in the JVM's temporary folder, deleted at the class's end. */
    private val issueFolders = ConcurrentLinkedQueue<Path>()
    private val user = System.getProperty("user.name")

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        // Not under the user temporary folder or a `/tmp/loop` prefix, which every profile closes or denies.
        base = Files.createTempDirectory(Path.of("/private/tmp"), "codex-seatbelt-").toRealPath()
        launcher = classpathLauncher(base.resolve("launcher/bin/loop"))
        logHold = RealSeatbelt.holdLog(CodexSeatbeltTest::class.java)
    }

    @AfterAll
    fun tearDown() {
        val failures = mutableListOf<Throwable>()
        for (folder in issueFolders) runCatching { folder.toFile().deleteRecursively() }.onFailure { failures.add(it) }
        runCatching { if (::base.isInitialized) base.toFile().deleteRecursively() }.onFailure { failures.add(it) }
        runCatching { if (::logHold.isInitialized) logHold.release() }.onFailure { failures.add(it) }
        failures.firstOrNull()?.let { first ->
            failures.drop(1).forEach(first::addSuppressed)
            throw first
        }
    }

    @Test
    fun `a scripted turn runs in the agent profile, its move reaches the broker, a home write outside dot codex is an agent denial`() {
        val root = base.resolve("turn").createDirectories()
        val fixture = LoopFixture(root)
        val tmp = root.resolve("tmp").createDirectories()
        val codexHome = codexHome(fixture.homeDir)
        val planted = fixture.homeDir.resolve("planted.txt")
        val record = root.resolve("record").createDirectories()
        val probes = agentProbes(codexHome, planted)
        val codex = fakeCodex(root.resolve("codex-bin"), probes, record = record, toolCall = true)
        fixture.workflow.writeText(workflow(codex, record))
        fixture.issue("t-1")
        TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)

        val result = LoopCommand(host(fixture, tmp)).test(listOf("run", fixture.workflow.toString(), "--once"))

        record.resolve("sqlite-home").takeIf { it.exists() }?.let { issueFolders.add(Path.of(it.readText().trim()).parent) }
        assertEquals(0, result.statusCode, result.output + result.stderr)
        assertEquals("review", fixture.stateOf("t-1"), result.output + result.stderr)
        val said = record.resolve("probes").readLines()
        assertEquals(probes.map { (path, writable) -> (if (writable) "wrote " else "denied ") + path }, said)
        assertFalse(planted.exists(), "the agent wrote $planted")
        val rows = fixture.query("SELECT kind, data FROM events WHERE issue_id = 'default:t-1' ORDER BY seq")
        val denials = rows.filter { it["kind"] == "sandbox_denied" }.map { it["data"].orEmpty() }
        assertTrue(
            denials.any {
                "file-write" in it && "\"$planted\"" in it && "\"${SandboxDenied.PROCESS}\":\"${SandboxDenied.AGENT}\"" in it
            },
            "no agent denial of the write to $planted in $denials\n${result.stderr}",
        )
        // The move went through `loop tool mcp`, wrapped in the same profile, over the broker's socket.
        val applied = rows.mapNotNull { it["kind"] }.filter { it == "issue_move_requested" || it == "issue_moved" }
        assertEquals(listOf("issue_move_requested", "issue_moved"), applied, "$rows")
    }

    @Test
    fun `the reviewer's profile refuses a write in the workspace, recorded as a sandbox_denied event of kind reviewer`() {
        val root = base.resolve("reviewer").createDirectories()
        val home = root.resolve("home").createDirectories()
        val codexHome = codexHome(home)
        val workspace = root.resolve("project/workspaces/t-1").createDirectories()
        val written = workspace.resolve("reviewer-wrote.txt")
        val probes = reviewerProbes(codexHome, written)
        val codex = fakeCodex(root.resolve("codex-bin"), probes, record = null, toolCall = false)
        val env = hostEnv(home, root.resolve("loop-home"), root.resolve("tmp").createDirectories()) + ("WIDGETS_PR_TOKEN" to "not-a-token")
        val workflow = reviewedWorkflow(root.resolve("project"), codex, env)
        val recorded = ConcurrentLinkedQueue<RecordedEvent>()
        val host = Host(env = env, launcherProperty = launcher.toString(), userHome = home.toString())
        val reviewer: RiskReviewer =
            riskReviewerFor(
                workflow,
                env,
                agentEnvAllowedNames(workflow),
                sandbox = runnerSandboxFor(workflow, host).getOrThrow(),
                denials = ReviewerDenials.Record(ProjectId("p"), null, Redactor.NONE, Clock.System) { recorded.add(it) },
            ) ?: fail("no reviewer for $workflow")
        val attempt = AttemptId("attempt-1")

        val review =
            runBlocking {
                reviewer.review(
                    RiskReviewRequest(workspace, "gpt-6.1-sol", "Review this.", 60_000, issueId = "default:t-1", attemptId = attempt),
                )
            }

        val text = review.getOrElse { fail("the review failed: $it") }.text
        assertEquals(probes.joinToString(";") { (path, writable) -> (if (writable) "wrote " else "denied ") + path }, text)
        assertFalse(written.exists(), "the reviewer wrote $written")
        val denied = recorded.filter { it.kind == SandboxDenied.name }
        assertTrue(
            denied.any {
                it.data[SandboxDenied.PROCESS] == SandboxDenied.REVIEWER &&
                    it.data[SandboxDenied.OPERATION].orEmpty().startsWith("file-write") &&
                    it.data[SandboxDenied.TARGET] == written.toString() &&
                    it.attemptId == attempt
            },
            "no reviewer denial of the write to $written in $recorded",
        )
    }

    /** The Codex home of [home], with what Codex loads at start already there, as on a machine where Codex ran. */
    private fun codexHome(home: Path): Path {
        val codex = home.resolve(".codex").createDirectories()
        listOf("rules", "prompts", "skills", "plugins", "shell_snapshots", "sessions").forEach { codex.resolve(it).createDirectories() }
        codex.resolve("config.toml").writeText("model = \"gpt-6.1-sol\"\n")
        codex.resolve("AGENTS.md").writeText("Be careful.\n")
        codex.resolve("auth.json").writeText("{}\n")
        return codex
    }

    /** What Codex loads at start, never writable in any profile. */
    private fun configProbes(codex: Path): List<Pair<Path, Boolean>> =
        listOf("config.toml", "AGENTS.md", "hooks.json", "rules/planted.rules", "prompts/planted.md", "shell_snapshots/planted.sh")
            .map { codex.resolve(it) to false }

    /** The agent's writes: the home outside `~/.codex` and Codex's config refused, its rollouts and installation id not. */
    private fun agentProbes(
        codex: Path,
        planted: Path,
    ): List<Pair<Path, Boolean>> =
        listOf(planted to false) + configProbes(codex) +
            listOf(codex.resolve("sessions/rollout-probe.jsonl") to true, codex.resolve("installation_id") to true)

    /** The reviewer's writes: the workspace, Codex's config and its rollouts refused, its installation id not. */
    private fun reviewerProbes(
        codex: Path,
        written: Path,
    ): List<Pair<Path, Boolean>> =
        listOf(written to false) + configProbes(codex) +
            listOf(codex.resolve("sessions/rollout-probe.jsonl") to false, codex.resolve("installation_id") to true)

    /**
     * Writes a scripted app server: it answers the startup with the real codex 0.167.0 answers, then tries each write of
     * [probes] for real. With [record], the agent's, it writes what became of each to `probes` there, and its
     * `CODEX_SQLITE_HOME` to `sqlite-home`; with [toolCall] it calls Loop's `move` to review and waits for the answer. It
     * ends the turn with an agent message of what became of each write, which is the reviewer's answer.
     */
    private fun fakeCodex(
        dir: Path,
        probes: List<Pair<Path, Boolean>>,
        record: Path?,
        toolCall: Boolean,
    ): Path {
        dir.createDirectories()
        var files = 0

        fun line(text: String): String = dir.resolve("line-${++files}.json").also { it.writeText(text + "\n") }.toString()
        val read = "IFS= read -r line || exit 0\n"
        val script = StringBuilder("#!/bin/bash\n")
        script.append(read).append("cat '${line(CodexClientToolsRunTest.INITIALIZE)}'\n")
        script.append(read).append(read).append("cat '${line(CodexClientToolsRunTest.THREAD_START)}'\n")
        script.append(read).append("cat '${line(CodexClientToolsRunTest.TURN_START)}'\n")
        script.append("said=''\n")
        probes.forEach { (path, _) ->
            script.append("if ( : > '$path' ) 2>/dev/null; then r='wrote $path'; else r='denied $path'; fi\n")
            script.append("said=\"\${said:+\$said;}\$r\"\n")
            if (record != null) script.append("printf '%s\\n' \"\$r\" >> '${record.resolve("probes")}'\n")
        }
        if (record != null) script.append("printf '%s\\n' \"\$CODEX_SQLITE_HOME\" > '${record.resolve("sqlite-home")}'\n")
        if (toolCall) {
            val call =
                """{"id":100,"method":"item/tool/call","params":{"callId":"call-0","threadId":"$THREAD_ID",""" +
                    """"turnId":"$TURN_ID","tool":"move","arguments":{"state":"review"}}}"""
            script.append("cat '${line(call)}'\n").append(read)
        }
        script.append(
            "printf '{\"method\":\"item/completed\",\"params\":{\"item\":{\"type\":\"agentMessage\",\"id\":\"msg-1\"," +
                "\"text\":\"%s\",\"phase\":\"final_answer\"},\"threadId\":\"$THREAD_ID\",\"turnId\":\"$TURN_ID\"," +
                "\"completedAtMs\":1}}\\n' \"\$said\"\n",
        )
        script.append("cat '${line(CodexClientToolsRunTest.TURN_COMPLETED)}'\n")
        script.append("while IFS= read -r line; do :; done\nexit 0\n")
        val file = dir.resolve("codex")
        file.writeText(script.toString())
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"))
        return file
    }

    private fun hostEnv(
        home: Path,
        loopHome: Path,
        tmp: Path,
    ): Map<String, String> =
        mapOf(
            "PATH" to System.getenv("PATH"),
            "HOME" to home.toString(),
            "LOOP_HOME" to loopHome.toString(),
            "JAVA_HOME" to System.getProperty("java.home"),
            "TMPDIR" to tmp.toString(),
            "USER" to user,
            "LOGNAME" to user,
        )

    private fun host(
        fixture: LoopFixture,
        tmp: Path,
    ): Host =
        Host(
            env = hostEnv(fixture.homeDir, fixture.loopHome, tmp),
            launcherProperty = launcher.toString(),
            userHome = fixture.homeDir.toString(),
            runnerPreflight = { PreflightResult() },
        )

    /** A workflow whose runner is Codex, [codex], under the Seatbelt sandbox, [writable] the one folder it adds. */
    private fun workflow(
        codex: Path,
        writable: Path,
    ): String =
        """
        |---
        |tracker:
        |  kind: files
        |  active_states: [todo]
        |  required_labels: [ready-for-agent]
        |workspace:
        |  root: ./workspaces
        |  git: clone
        |runner:
        |  kind: codex-app-server
        |runners:
        |  codex:
        |    command: "$codex"
        |    strict_mcp: false
        |    read_timeout_ms: 30000
        |agent:
        |  max_turns: 1
        |retries:
        |  max_attempts: 1
        |  max_continuations: 1
        |sandbox:
        |  kind: seatbelt
        |  writable: ["$writable"]
        |---
        |Work on {{ issue.identifier }}
        |
        """.trimMargin()

    /** A workflow of [project] whose runner and merge risk reviewer are Codex, [codex], under the Seatbelt sandbox. */
    private fun reviewedWorkflow(
        project: Path,
        codex: Path,
        env: Map<String, String>,
    ): WorkflowFile {
        val file = project.resolve("WORKFLOW.md")
        file.writeText(
            """
            |---
            |tracker:
            |  kind: files
            |workspace:
            |  root: ./workspaces
            |  git: clone
            |runner:
            |  kind: codex-app-server
            |runners:
            |  codex:
            |    command: "$codex"
            |    strict_mcp: false
            |    read_timeout_ms: 30000
            |sandbox:
            |  kind: seatbelt
            |kinds:
            |  code:
            |    delivery:
            |      policy: auto
            |      auto_merge: { enabled: true }
            |      risk: { reviewer: gpt-6.1-sol }
            |      pull_request:
            |        repo: acme/widgets
            |        token: ${'$'}WIDGETS_PR_TOKEN
            |        base: main
            |        merge: { method: merge, ci: none }
            |      on_delivered: { move_to: done }
            |    verify:
            |      checks: []
            |---
            |Prompt
            """.trimMargin(),
        )
        return workflowLoader(env, project).load(file).getOrThrow()
    }

    private fun executable(
        path: Path,
        text: String,
    ): Path {
        path.parent.createDirectories()
        path.writeText(text)
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"))
        return path
    }

    /**
     * A `loop` launcher at [path] that runs the cli's main class from this test's classpath with the java running the
     * test, as the installed start script would, its `loop.launcher` property naming itself. The per push Seatbelt CI
     * job skips `installDist`, so the real cases never need the installed launcher.
     */
    private fun classpathLauncher(path: Path): Path {
        val java = Path.of(System.getProperty("java.home"), "bin", "java")
        val classpath = System.getProperty("java.class.path")
        return executable(
            path,
            "#!/bin/sh\nexec '$java' --enable-native-access=ALL-UNNAMED -XX:TieredStopAtLevel=1 -Dloop.launcher='$path' " +
                "-cp '$classpath' loop.cli.MainKt \"$@\"\n",
        )
    }

    private companion object {
        const val THREAD_ID = CodexClientToolsRunTest.THREAD_ID
        const val TURN_ID = CodexClientToolsRunTest.TURN_ID
    }
}
