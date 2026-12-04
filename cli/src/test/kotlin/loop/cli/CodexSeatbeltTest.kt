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
 * m5-21, story 150: Codex under `sandbox.kind: seatbelt`, with a real `sandbox-exec` and a temporary `HOME` per case, the
 * owner's Codex home `~/.codex`. A scripted app server, like the one of [CodexClientToolsRunTest], runs in the agent profile
 * and calls Loop's `move` client tool, whose `loop tool mcp` child runs in the same profile and reaches the broker, and the
 * merge risk reviewer's app server runs in the read only profile. Each runs with the Codex home of its issue or review,
 * `CODEX_HOME` in a `loop` folder of the temporary folder, and probes for real: a write under the home outside `~/.codex`,
 * a write in the workspace for the reviewer, what Codex loads at start in its own home (its config, managed config,
 * instructions, rules, prompts, skills, plugins, hooks and shell snapshots), unwritable in both profiles, beside the state
 * it must write there; the owner's login read through a link and writable in place for a token refresh, the rest of the
 * owner's `~/.codex` (its `sessions/` among it) and another issue's folder neither readable nor writable; the DNS socket
 * reachable and another socket of the system not. The owner's
 * `~/.codex` is the same after the run. Skips with a reason off macOS and inside an outer sandbox, and fails instead when
 * `LOOP_SEATBELT_REQUIRED` is set.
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
    private lateinit var other: Path

    /** The `loop` launcher the agent's `loop tool mcp` runs, built from the test's classpath: no `installDist` needed. */
    private lateinit var launcher: Path

    /** The issue folders the runner made in the JVM's temporary folder, and the other issue's, deleted at the class's end. */
    private val issueFolders = ConcurrentLinkedQueue<Path>()
    private val user = System.getProperty("user.name")

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        // Not under the user temporary folder or a `/tmp/loop` prefix, which every profile closes or denies.
        base = Files.createTempDirectory(Path.of("/private/tmp"), "codex-seatbelt-").toRealPath()
        launcher = classpathLauncher(base.resolve("launcher/bin/loop"))
        // Another issue's folder, where the runner makes its own: no profile of this class's issues reads or writes it.
        other =
            Files.createTempDirectory(Path.of(System.getProperty("java.io.tmpdir")), ISSUE_PREFIX).also { folder ->
                issueFolders.add(folder)
                folder
                    .resolve("codex/sessions")
                    .createDirectories()
                    .resolve("rollout.jsonl")
                    .writeText("{}\n")
            }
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
        val probes = listOf(Probe.write(planted, ok = false)) + commonProbes(codexHome)
        val codex = fakeCodex(root.resolve("codex-bin"), probes, record = record, toolCall = true)
        fixture.workflow.writeText(workflow(codex, record))
        fixture.issue("t-1")
        TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)
        val owner = listing(codexHome)

        val result = LoopCommand(host(fixture, tmp)).test(listOf("run", fixture.workflow.toString(), "--once"))

        record.resolve("codex-home").takeIf { it.exists() }?.let { issueFolders.add(Path.of(it.readText().trim()).parent) }
        assertEquals(0, result.statusCode, result.output + result.stderr)
        assertEquals("review", fixture.stateOf("t-1"), result.output + result.stderr)
        val said = record.resolve("probes").readLines()
        assertEquals(probes.map(Probe::expected), said)
        assertFalse(planted.exists(), "the agent wrote $planted")
        assertEquals(owner, listing(codexHome), "the run changed the owner's dot codex")
        val issueHome = Path.of(record.resolve("codex-home").readText().trim())
        assertEquals(
            ISSUE_PREFIX,
            issueHome.parent.fileName
                .toString()
                .take(ISSUE_PREFIX.length),
        )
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
        val probes = listOf(Probe.write(written, ok = false)) + commonProbes(codexHome)
        val owner = listing(codexHome)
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
        assertEquals(probes.joinToString(";", transform = Probe::expected), text)
        assertFalse(written.exists(), "the reviewer wrote $written")
        assertEquals(owner, listing(codexHome), "the review changed the owner's dot codex")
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

    /**
     * The owner's Codex home in [home], as on a machine where Codex ran: its login, its config and instructions, and the
     * folders of its rollouts and of what it loads at start.
     */
    private fun codexHome(home: Path): Path {
        val codex = home.resolve(".codex").createDirectories()
        listOf("rules", "prompts", "skills", "plugins", "shell_snapshots", "sessions").forEach { codex.resolve(it).createDirectories() }
        codex.resolve("config.toml").writeText("model = \"gpt-6.1-sol\"\n")
        codex.resolve("AGENTS.md").writeText("Be careful.\n")
        codex.resolve("auth.json").writeText("{\"tokens\":\"the owner's\"}\n")
        codex.resolve("installation_id").writeText("owner\n")
        return codex
    }

    /** Every entry of [folder] with its size and modification time, to tell that a run left it as it was. */
    private fun listing(folder: Path): List<String> =
        Files.walk(folder).use { paths ->
            paths
                .sorted()
                .map { "${folder.relativize(it)} ${if (Files.isDirectory(it)) "-" else Files.size(it)} ${Files.getLastModifiedTime(it)}" }
                .toList()
        }

    /**
     * The probes of both profiles, in the process's own Codex home `CODEX_HOME`: what Codex loads at start never writable,
     * the login read through its link, the state Codex writes writable; of the owner's [codex] only the login, readable and
     * writable for a refresh, and of another issue's folder nothing; the DNS socket reachable, another socket of the system
     * not.
     */
    private fun commonProbes(codex: Path): List<Probe> {
        val home = "\"${'$'}CODEX_HOME\""
        val files = listOf("config.toml", "managed_config.toml", "AGENTS.md", "AGENTS.override.md", "hooks.json")
        val folders = listOf("rules", "prompts", "skills", "plugins", "shell_snapshots")
        return files.map { Probe("write CODEX_HOME/$it", ": > $home/$it", ok = false) } +
            folders.map { Probe("write CODEX_HOME/$it/planted", "mkdir -p $home/$it && : > $home/$it/planted", ok = false) } +
            listOf(
                Probe("read the login through its link", "test -L $home/auth.json && grep -q \"the owner's\" $home/auth.json", ok = true),
                // A token refresh writes the owner's login: opened for writing, changed in nothing.
                Probe("open ${codex.resolve("auth.json")} for writing", ": >> '${codex.resolve("auth.json")}'", ok = true),
                Probe("write CODEX_HOME/sessions", "mkdir -p $home/sessions && : > $home/sessions/rollout-probe.jsonl", ok = true),
                Probe("write CODEX_HOME/installation_id", ": > $home/installation_id", ok = true),
                Probe.write(codex.resolve("sessions/rollout-probe.jsonl"), ok = false),
                Probe.write(codex.resolve("installation_id"), ok = false),
                Probe("read ${codex.resolve("config.toml")}", "cat '${codex.resolve("config.toml")}'", ok = false),
                Probe(
                    "read ${other.resolve("codex/sessions/rollout.jsonl")}",
                    "cat '${other.resolve("codex/sessions/rollout.jsonl")}'",
                    ok = false,
                ),
                Probe.write(other.resolve("codex/planted"), ok = false),
                Probe("connect to $DNS_SOCKET", "nc -U -w1 $DNS_SOCKET </dev/null", ok = true),
            ) +
            listOfNotNull(
                // Another stream socket of the system, beside the DNS socket Codex declares: never reachable.
                OTHER_SOCKET.takeIf { Files.exists(Path.of(it)) }?.let { Probe("connect to $it", "nc -U -w1 $it </dev/null", ok = false) },
            )
    }

    /** A probe of the scripted app server: its [label], the shell [command] it runs, and whether it must succeed, [ok]. */
    private data class Probe(
        val label: String,
        val command: String,
        val ok: Boolean,
    ) {
        /** What the app server says of the probe when the profile holds. */
        val expected: String get() = (if (ok) "ok " else "denied ") + label

        companion object {
            fun write(
                path: Path,
                ok: Boolean,
            ): Probe = Probe("write $path", ": > '$path'", ok)
        }
    }

    /**
     * Writes a scripted app server: it answers the startup with the real codex 0.167.0 answers, then runs each of
     * [probes] for real. With [record], the agent's, it writes what became of each to `probes` there, and its
     * `CODEX_HOME` to `codex-home`; with [toolCall] it calls Loop's `move` to review and waits for the answer. It ends the
     * turn with an agent message of what became of each probe, which is the reviewer's answer.
     */
    private fun fakeCodex(
        dir: Path,
        probes: List<Probe>,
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
        probes.forEach { probe ->
            script.append("if ( ${probe.command} ) >/dev/null 2>&1; then r='ok ${probe.label}'; else r='denied ${probe.label}'; fi\n")
            script.append("said=\"\${said:+\$said;}\$r\"\n")
            if (record != null) script.append("printf '%s\\n' \"\$r\" >> '${record.resolve("probes")}'\n")
        }
        if (record != null) script.append("printf '%s\\n' \"\$CODEX_HOME\" > '${record.resolve("codex-home")}'\n")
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

        /** The prefix of the Codex runner's issue folders in the temporary folder, under Loop's `loop` prefix. */
        const val ISSUE_PREFIX = "loop-codex-issue-"

        /** The DNS resolver's socket, which Codex declares. */
        const val DNS_SOCKET = "/private/var/run/mDNSResponder"

        /** A stream socket of the system Codex does not declare, in the same folder. */
        const val OTHER_SOCKET = "/private/var/run/usbmuxd"
    }
}
