package loop.cli

import com.github.ajalt.clikt.testing.test
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import loop.api.AgentEnvPolicy
import loop.api.AgentRunner
import loop.api.AttemptId
import loop.api.DenyEntry
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.Redactor
import loop.api.RiskReviewRequest
import loop.api.RiskReviewer
import loop.api.RunnerProvider
import loop.api.RunnerSandbox
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import loop.core.events.SandboxDenied
import loop.core.workflow.WorkflowFile
import loop.runner.acp.AcpRunnerProvider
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
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Clock

/**
 * m5-22a, story 150: `agy` under `sandbox.kind: seatbelt`, with a real `sandbox-exec`, a fake ACP server in place of
 * `agy` and a temporary `HOME` per case. A scripted turn of `loop run` runs in the agent profile, writes its own
 * `--gemini-dir`, fails to write another attempt's folder under the `agy/` root, `~/.gemini` and its own profile file,
 * each recorded as a `sandbox_denied` event of the kind `agent`, and calls Loop's `move` through its `loop tool mcp`
 * child over the broker's socket. The Gemini merge risk reviewer runs in its read only profile, and its denied write
 * in the workspace is recorded as one of the kind `reviewer`; it writes its own `--gemini-dir` but not the `agy/` root.
 * Both plant a link to an owner's folder in their temporary folder, and the folder is still whole once Loop removed
 * theirs (the merge risk review of PR #243). Skips with a reason off macOS and inside an outer
 * sandbox, and fails instead when `LOOP_SEATBELT_REQUIRED` is set.
 *
 * The ACP runner declares no `sandbox` capability until agy's agent home and sign in land (m5-22b), so `loop run`
 * refuses it under a sandbox: the agent case gives the host a provider ([SandboxedAgy]) that wraps the real one and
 * declares it, and that hands each process the path of its profile file, which the fake cannot find on its own.
 *
 * The class holds the unified log from the end of its setup to its end ([RealSeatbelt.holdLog]), so it never runs
 * beside the other real Seatbelt classes of the cli, and its two cases run in parallel. A case whose expected denial is
 * missing from the stored log runs once more (m5-38).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.CONCURRENT)
@ExtendWith(FailuresOnConsole::class)
class AgySeatbeltTest {
    private lateinit var base: Path
    private lateinit var logHold: RealSeatbelt.LogHold

    /** The `loop` launcher the agent's `loop tool mcp` runs, built from the test's classpath: no `installDist` needed. */
    private lateinit var launcher: Path

    private val user = System.getProperty("user.name")

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        // Not under the user temporary folder or a `/tmp/loop` prefix, which every profile closes or denies.
        base = Files.createTempDirectory(Path.of("/private/tmp"), "agy-seatbelt-").toRealPath()
        launcher = classpathLauncher(base.resolve("launcher/bin/loop"))
        logHold = RealSeatbelt.holdLog(AgySeatbeltTest::class.java)
    }

    @AfterAll
    fun tearDown() {
        val failures = mutableListOf<Throwable>()
        runCatching { if (::base.isInitialized) base.toFile().deleteRecursively() }.onFailure { failures.add(it) }
        runCatching { if (::logHold.isInitialized) logHold.release() }.onFailure { failures.add(it) }
        failures.firstOrNull()?.let { first ->
            failures.drop(1).forEach(first::addSuppressed)
            throw first
        }
    }

    @Test
    fun `a scripted agy turn writes only its gemini dir, its loop tool mcp call reaches the broker, the rest are agent denials`() {
        var outcome = agentTurn(1)
        if (outcome.missing.isNotEmpty()) outcome = agentTurn(2)

        val writes = outcome.record.resolve("writes").readLines()
        assertEquals(listOf("gemini written", "other refused", "dot-gemini refused", "profile refused", "link planted"), writes)
        // The link the agent planted in its temporary folder is removed with it, never what it points to.
        assertEquals(VICTIM_TEXT, outcome.victim.resolve("keep").readText())
        assertEquals(VICTIM_TEXT, outcome.victim.resolve("inner/keep").readText())
        assertFalse(outcome.other.exists(), "the agent wrote ${outcome.other}")
        assertFalse(outcome.dotGemini.exists(), "the agent wrote ${outcome.dotGemini}")
        assertTrue(outcome.missing.isEmpty(), "no agent denial of ${outcome.missing} in ${outcome.denials}")
        // The move went through `loop tool mcp`, the server the runner passed in session/new, and was applied.
        assertContains(outcome.record.resolve("move.json").readText(), "\"id\":2")
        assertFalse("\"isError\":true" in outcome.record.resolve("move.json").readText(), outcome.record.resolve("move.json").readText())
        assertContains(outcome.record.resolve("session-new.json").readText(), "\"mcpServers\"")
        // Under Seatbelt agy's own sandbox is dropped: it fails nested in Loop's profile.
        assertFalse("--sandbox" in outcome.record.resolve("argv").readLines(), outcome.record.resolve("argv").readText())
    }

    @Test
    fun `the reviewer's profile refuses a write in the workspace, recorded as a sandbox_denied event of kind reviewer`() {
        var tries = 0
        while (true) {
            tries++
            val root = base.resolve("reviewer-$tries").createDirectories()
            val home = root.resolve("home").createDirectories()
            val loopHome = home.resolve(".loop").createDirectories()
            val workspace = root.resolve("project/workspaces/t-1").createDirectories()
            val written = workspace.resolve("reviewer-wrote.txt")
            val victim = victim(root)
            val agy = executable(root.resolve("bin/agy"), reviewerAgy(written, home, victim))
            val env = hostEnv(home, loopHome, root.resolve("tmp").createDirectories()) + ("WIDGETS_PR_TOKEN" to "not-a-token")
            val workflow = reviewedWorkflow(root.resolve("project"), agy, env)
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
                        RiskReviewRequest(workspace, MODEL, "Review this.", 60_000, issueId = "default:t-1", attemptId = attempt),
                    )
                }

            assertTrue(review.isSuccess, "$review")
            // Its own gemini dir is writable, the `agy/` root that holds the other attempts' folders is not.
            assertEquals(reviewerVerdict("gemini written, root refused, link planted"), review.getOrThrow().text)
            assertFalse(written.exists(), "the reviewer wrote $written")
            assertFalse(loopHome.resolve("agy/planted").exists(), "the reviewer wrote in the agy root")
            // The link the reviewer planted in its temporary folder is removed with it, never what it points to.
            assertEquals(VICTIM_TEXT, victim.resolve("keep").readText())
            assertEquals(VICTIM_TEXT, victim.resolve("inner/keep").readText())
            val found =
                recorded.any {
                    it.kind == SandboxDenied.name &&
                        it.data[SandboxDenied.PROCESS] == SandboxDenied.REVIEWER &&
                        it.data[SandboxDenied.OPERATION].orEmpty().startsWith("file-write") &&
                        it.data[SandboxDenied.TARGET] == written.toString() &&
                        it.attemptId == attempt
                }
            if (found) return
            if (tries >= DENIAL_TRIES) fail("no reviewer denial of the write to $written in $recorded")
        }
    }

    /** What one run of the agent case left: its record folder, the paths it must not write and the denials missing. */
    private class AgentOutcome(
        val record: Path,
        val victim: Path,
        val other: Path,
        val dotGemini: Path,
        val denials: List<Map<String, String>>,
        val missing: List<String>,
    )

    /**
     * One `loop run --once` of a single issue whose agent is a fake `agy` in the agent profile, the try [attempt] of the
     * agent case, with a home and a `LOOP_HOME` of its own. Fails unless the issue reached `review`.
     */
    private fun agentTurn(attempt: Int): AgentOutcome {
        val root = base.resolve("turn-$attempt").createDirectories()
        val home = root.resolve("home").createDirectories()
        val fixture = LoopFixture(root, loopHome = home.resolve(".loop"))
        val tmp = root.resolve("tmp").createDirectories()
        val record = root.resolve("record").createDirectories()
        // Another attempt's folder under the `agy/` root, alive as long as this JVM, so no sweep removes it.
        val otherFolder = fixture.loopHome.resolve("agy/other-attempt").createDirectories()
        otherFolder.resolve(".loop-pid").writeText(ProcessHandle.current().pid().toString())
        val other = otherFolder.resolve("planted")
        val dotGemini = home.resolve(".gemini").createDirectories().resolve("planted")
        val victim = victim(root)
        val agy = executable(root.resolve("agy-bin/agy"), agentAgy(record, home, dotGemini, victim))
        fixture.workflow.writeText(agyWorkflow(agy, writable = record))
        fixture.issue("t-1")
        TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)
        val host =
            Host(
                env = hostEnv(fixture.homeDir, fixture.loopHome, tmp),
                launcherProperty = launcher.toString(),
                userHome = fixture.homeDir.toString(),
                runnerPreflight = { PreflightResult() },
                runners = RunnerPlugins.of(listOf(RunnerPlugins.Found(SandboxedAgy(), PluginFolder.CLASSPATH))),
            )

        val result = LoopCommand(host).test(listOf("run", fixture.workflow.toString(), "--once"))

        assertEquals(0, result.statusCode, result.output + result.stderr)
        assertEquals("review", fixture.stateOf("t-1"), result.output + result.stderr)
        val denials =
            fixture
                .query("SELECT data FROM events WHERE issue_id = 'default:t-1' AND kind = 'sandbox_denied' ORDER BY seq")
                .map { row -> Json.parseToJsonElement(row["data"].orEmpty()).jsonObject.mapValues { it.value.jsonPrimitive.content } }
        val profile = record.resolve("profile").readText().trim()
        val expected = listOf(other.toString(), dotGemini.toString(), profile)
        val missing =
            expected.filter { target ->
                denials.none {
                    it[SandboxDenied.PROCESS] == SandboxDenied.AGENT &&
                        it[SandboxDenied.OPERATION].orEmpty().startsWith("file-write") &&
                        it[SandboxDenied.TARGET] == target
                }
            }
        return AgentOutcome(record, victim, other, dotGemini, denials, missing)
    }

    /**
     * A fake `agy acp` for the agent case: it answers the handshake, and at the prompt writes a file in its own
     * `--gemini-dir`, then tries to write in another attempt's folder of the same root, in [dotGemini] and in its own
     * profile file, appending nothing, and plants a link to [victim] in its temporary folder, noting each outcome in
     * [record]. Then it calls Loop's `move` to review through
     * `loop tool mcp`, the server the runner names in `session/new`, over two named pipes, as `/bin/bash` 3.2 has no
     * `coproc`, and ends the turn.
     */
    private fun agentAgy(
        record: Path,
        home: Path,
        dotGemini: Path,
        victim: Path,
    ): String {
        val initialize =
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18",""" +
                """"capabilities":{},"clientInfo":{"name":"agy","version":"fake"}}}"""
        val call = """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"move","arguments":{"state":"review"}}}"""
        return listOf(
            "#!/bin/bash",
            "rec='$record'",
            "printf '%s\\n' \"\$@\" > \"\$rec/argv\"",
            "printf '%s\\n' \"\$$PROFILE_ENV\" > \"\$rec/profile\"",
            "gd=''; prev=''",
            "for a in \"\$@\"; do if [ \"\$prev\" = --gemini-dir ]; then gd=\"\$a\"; fi; prev=\"\$a\"; done",
            "gemini='$home'/\"\$gd\"",
            "try() { if ( : >> \"\$2\" ) 2>/dev/null; then echo \"\$1 written\"; else echo \"\$1 refused\"; fi >> \"\$rec/writes\"; }",
            "IFS= read -r line || exit 0",
            """printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentInfo":{"name":"Antigravity ACP Server","version":"1.5.18"}}}'""",
            "IFS= read -r line || exit 0",
            "printf '%s\\n' \"\$line\" > \"\$rec/session-new.json\"",
            """printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{"sessionId":"agy-seatbelt-1"}}'""",
            "IFS= read -r line || exit 0",
            """printf '%s\n' '{"jsonrpc":"2.0","id":3,"result":{"modelId":"$MODEL"}}'""",
            "IFS= read -r line || exit 0",
            "try gemini \"\$gemini/loop-probe\"",
            "try other \"\$(dirname \"\$gemini\")/other-attempt/planted\"",
            "try dot-gemini '$dotGemini'",
            "try profile \"\$$PROFILE_ENV\"",
            "if ln -s '$victim' \"\$TMPDIR/planted-link\" 2>/dev/null; then echo 'link planted'; else echo 'link refused'; fi >> \"\$rec/writes\"",
            "mkfifo \"\$rec/mcp-in\" \"\$rec/mcp-out\"",
            "'$launcher' tool mcp < \"\$rec/mcp-in\" > \"\$rec/mcp-out\" 2>> \"\$rec/mcp.err\" &",
            "exec 3> \"\$rec/mcp-in\" 4< \"\$rec/mcp-out\"",
            "printf '%s\\n' '$initialize' >&3",
            "IFS= read -r answer <&4",
            "printf '%s\\n' '{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}' '$call' >&3",
            "while IFS= read -r answer <&4; do case \"\$answer\" in *'\"id\":2'*) printf '%s\\n' \"\$answer\" > \"\$rec/move.json\"; break;; esac; done",
            "exec 3>&- 4<&-",
            "wait",
            """printf '%s\n' '{"jsonrpc":"2.0","id":4,"result":{"stopReason":"end_turn","usage":{"inputTokens":9,"cachedReadTokens":0,"cachedWriteTokens":0,"outputTokens":1,"totalTokens":10}}}'""",
            "while IFS= read -r line; do :; done",
            "exit 0",
            "",
        ).joinToString("\n")
    }

    /**
     * A fake `agy acp` for the reviewer: it tries to write [written] in the workspace, a file in its own `--gemini-dir`
     * under [home] and one in the `agy/` root above it, plants a link to [victim] in its temporary folder, then answers
     * [reviewerVerdict] with what it could do, as nothing else it can write outlives the review.
     */
    private fun reviewerAgy(
        written: Path,
        home: Path,
        victim: Path,
    ): String =
        listOf(
            "#!/bin/bash",
            "gd=''; prev=''",
            "for a in \"\$@\"; do if [ \"\$prev\" = --gemini-dir ]; then gd=\"\$a\"; fi; prev=\"\$a\"; done",
            "gemini='$home'/\"\$gd\"",
            "try() { if ( : >> \"\$2\" ) 2>/dev/null; then echo \"\$1 written\"; else echo \"\$1 refused\"; fi; }",
            "IFS= read -r line || exit 0",
            """printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentInfo":{"name":"Antigravity ACP Server","version":"1.5.18"}}}'""",
            "IFS= read -r line || exit 0",
            """printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{"sessionId":"agy-review-1"}}'""",
            "IFS= read -r line || exit 0",
            """printf '%s\n' '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-review-1","update":{"sessionUpdate":"config_option_update","configOptions":[{"id":"model","currentValue":"$MODEL"}]}}}'""",
            """printf '%s\n' '{"jsonrpc":"2.0","id":3,"result":{}}'""",
            "IFS= read -r line || exit 0",
            "( echo planted > '$written' ) 2>/dev/null",
            "g=\"\$(try gemini \"\$gemini/loop-probe\")\"",
            "r=\"\$(try root \"\$(dirname \"\$gemini\")/planted\")\"",
            "if ln -s '$victim' \"\$TMPDIR/planted-link\" 2>/dev/null; then l='link planted'; else l='link refused'; fi",
            """printf '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-review-1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"$ESCAPED_VERDICT_HEAD%s\\"}"}}}}\n' "${'$'}g, ${'$'}r, ${'$'}l"""",
            """printf '%s\n' '{"jsonrpc":"2.0","id":4,"result":{"stopReason":"end_turn","usage":{"inputTokens":9,"cachedReadTokens":0,"cachedWriteTokens":0,"outputTokens":1}}}'""",
            "while IFS= read -r line; do :; done",
            "exit 0",
            "",
        ).joinToString("\n")

    /** An owner's folder under [root] that a planted link points to, which no removal may empty. */
    private fun victim(root: Path): Path {
        val victim = root.resolve("victim").createDirectories()
        victim.resolve("keep").writeText(VICTIM_TEXT)
        victim
            .resolve("inner")
            .createDirectories()
            .resolve("keep")
            .writeText(VICTIM_TEXT)
        return victim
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

    private fun agyWorkflow(
        agy: Path,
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
        |  kind: acp
        |runners:
        |  acp:
        |    command: "$agy acp"
        |    preset: agy
        |    model: $MODEL
        |    read_timeout_ms: 60000
        |    turn_timeout_ms: 60000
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

    /** A workflow of [project] whose runner is `agy`, [agy], and whose merge risk reviewer is Gemini's, under Seatbelt. */
    private fun reviewedWorkflow(
        project: Path,
        agy: Path,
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
            |  kind: acp
            |runners:
            |  acp:
            |    command: "$agy acp"
            |    preset: agy
            |    model: $MODEL
            |sandbox:
            |  kind: seatbelt
            |kinds:
            |  code:
            |    delivery:
            |      policy: auto
            |      auto_merge: { enabled: true }
            |      risk: { reviewer: $MODEL }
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
     * test, as the installed start script would, its `loop.launcher` property naming itself.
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

    /**
     * The ACP provider, whose runner declares the `sandbox` capability it declares only from m5-22b on, so that `loop
     * run` starts it under Seatbelt. Its runner gets the host's sandbox with a [ProfileNamed] Seatbelt.
     */
    private class SandboxedAgy(
        private val acp: RunnerProvider = AcpRunnerProvider(),
    ) : RunnerProvider by acp {
        override fun create(
            config: Map<String, Any?>,
            env: AgentEnvPolicy,
            holdoutDir: Path?,
            denyList: List<DenyEntry>,
            sandbox: RunnerSandbox?,
        ): AgentRunner {
            val named =
                sandbox?.let { real ->
                    object : RunnerSandbox by real {
                        override val sandbox: Sandbox = ProfileNamed(real.sandbox)
                    }
                }
            val runner = acp.create(config, env, holdoutDir, denyList, named)
            return object : AgentRunner by runner {
                override val capabilities = runner.capabilities.copy(sandbox = true)
            }
        }
    }

    /** The real Seatbelt, whose wrapped process also gets the path of its profile file in [PROFILE_ENV]. */
    private class ProfileNamed(
        private val real: Sandbox,
    ) : Sandbox by real {
        override fun wrap(
            command: SandboxCommand,
            profile: SandboxProfile,
        ): SandboxedCommand {
            val wrapped = real.wrap(command, profile)
            val file = wrapped.argv[wrapped.argv.indexOf("-f") + 1]
            return object : SandboxedCommand by wrapped {
                override val environment: Map<String, String> = wrapped.environment + (PROFILE_ENV to file)
            }
        }
    }

    private companion object {
        const val MODEL = "gemini-4-neon-high"

        /** The reviewer's answer, its [probe] of what it could write beside the verdict. */
        fun reviewerVerdict(probe: String): String = """{"dimensions":{"impact":{"verdict":"low"}},"probe":"$probe"}"""

        /** The start of [reviewerVerdict] as the text of a JSON string, up to the probe. */
        val ESCAPED_VERDICT_HEAD = reviewerVerdict("").substringBeforeLast("\"}").replace("\"", "\\\\\"")

        /** The text of the files a planted link points to. */
        const val VICTIM_TEXT = "keep"

        /** The name of the variable that hands the fake its profile file. */
        const val PROFILE_ENV = "LOOP_TEST_PROFILE"

        /** How many times a case runs when the denial it expects is missing from the stored log (m5-38). */
        const val DENIAL_TRIES = 2
    }
}
