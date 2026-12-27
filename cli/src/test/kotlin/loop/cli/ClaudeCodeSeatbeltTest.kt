package loop.cli

import com.github.ajalt.clikt.testing.test
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import loop.api.AttemptContext
import loop.api.AttemptId
import loop.api.Issue
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.Redactor
import loop.api.RiskReviewRequest
import loop.api.RiskReviewer
import loop.api.RunId
import loop.api.RunnerEvent
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxNeeds
import loop.api.SandboxProfile
import loop.api.SandboxProvider
import loop.api.SandboxedCommand
import loop.core.events.SandboxDenied
import loop.core.sandbox.AttemptPaths
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.Profiles
import loop.core.sandbox.SandboxConfig
import loop.core.secrets.KeychainSecrets
import loop.core.workflow.WorkflowFile
import loop.runner.claudecode.ClaudeAgentHome
import loop.runner.claudecode.ClaudeSandbox
import loop.runner.claudecode.PreflightResult
import loop.runner.claudecode.SessionHolder
import loop.runner.process.AgentHomeSecurity
import loop.runner.process.LaunchSpec
import loop.runner.process.ProcessEvent
import loop.runner.process.ProcessGroupLauncher
import loop.runner.process.SandboxLaunch
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import org.junit.jupiter.api.parallel.ResourceLock
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.ServiceLoader
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Clock

/**
 * m5-19, story 150: Claude Code under `sandbox.kind: seatbelt`, with a real `sandbox-exec` and a temporary `HOME` per
 * case. A replayed Claude Code turn runs in the agent profile and calls `loop tool mcp` over the broker, the merge risk
 * reviewer runs in its read only profile, and the agent home's keychain, its setup, the start refusal and the sign in
 * command are checked against real `security` runs, each with a `HOME` of the test's, never the owner's keychains or
 * search list, and with no dialog: every keychain is made with an empty password and unlocked before it is read. The
 * class checks at its end that the owner's search list and default keychain are the same as before. Skips with a
 * reason off macOS and inside an outer sandbox, and fails instead when `LOOP_SEATBELT_REQUIRED` is set.
 *
 * The class holds the unified log from the end of its setup to its end ([RealSeatbelt.holdLog]), so it never runs
 * beside AgentProfileSeatbeltTest, and its cases run in parallel. The turn, the reviewer and the keychain cases share one
 * agent home, set up before the class takes the log, since its `security` runs read no denial. The test's own `security`
 * runs are sandboxed too, writing only the `HOME` they are given. No case runs the real Time Machine exclusion: the
 * setup and the sign in record the exclusion they ask for, and `ClaudeAgentHomeBackupTest` of the runner checks the
 * real one. Only the cases that check a denial wait for the stored log, and a case whose denial is missing
 * from it runs its denied operation again, at most [DENIAL_TRIES] times in all ([untilDenied]).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.CONCURRENT)
@ExtendWith(FailuresOnConsole::class)
class ClaudeCodeSeatbeltTest {
    private lateinit var base: Path
    private lateinit var sandbox: Sandbox
    private lateinit var ownerKeychains: KeychainDomain
    private lateinit var logHold: RealSeatbelt.LogHold

    /** The `loop` launcher the agent's `loop tool mcp` runs, built from the test's classpath: no `installDist` needed. */
    private lateinit var launcher: Path

    /** The `LOOP_HOME` of the agent home the turn, the reviewer and the keychain cases share. */
    private val sharedLoopHome: Path by lazy { base.resolve("shared/loop-home").createDirectories() }

    /**
     * The agent home of [sharedLoopHome], set up as the sign in command sets it up and holding a stand in login, made
     * before the class takes the log, since its `security` runs read no denial.
     */
    private lateinit var shared: ClaudeAgentHome

    /** The owner's paths, for the profile of the test's own `security` runs ([security]). */
    private lateinit var ownerPaths: HostPaths

    /** Every keychain a case made, with the `HOME` it was made with, deleted at the class's end. */
    private val keychains = ConcurrentLinkedQueue<Pair<Path, Path>>()
    private val user = System.getProperty("user.name")

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        ownerKeychains = ownerKeychainDomain()
        // Not under the user temporary folder or a `/tmp/loop` prefix, which every profile closes or denies.
        base = Files.createTempDirectory(Path.of("/private/tmp"), "cc-seatbelt-").toRealPath()
        sandbox = ServiceLoader.load(SandboxProvider::class.java).first { it.kind == SEATBELT }.create()
        launcher = classpathLauncher(base.resolve("launcher/bin/loop"))
        val owner = Path.of(System.getProperty("user.home")).toRealPath()
        ownerPaths = paths(owner)
        shared = signedIn(sharedLoopHome)
        logHold = RealSeatbelt.holdLog(ClaudeCodeSeatbeltTest::class.java)
    }

    @AfterAll
    fun tearDown() {
        val failures = mutableListOf<Throwable>()
        for ((keychain, home) in keychains.filter { it.first.exists() }) {
            runCatching { security(home, "delete-keychain", keychain.toString()) }.onFailure { failures.add(it) }
        }
        // Again for a while: a watcher of a race test that timed out can still write in it as it ends.
        if (::base.isInitialized) {
            repeat(DELETE_TRIES) { if (!base.toFile().deleteRecursively()) Thread.sleep(DELETE_WAIT_MS) }
            runCatching { assertFalse(base.exists(), "$base stays") }.onFailure { failures.add(it) }
        }
        runCatching {
            if (::ownerKeychains.isInitialized) {
                assertEquals(
                    ownerKeychains,
                    ownerKeychainDomain(),
                    "the owner's keychains changed",
                )
            }
        }.onFailure { failures.add(it) }
        runCatching { if (::logHold.isInitialized) logHold.release() }.onFailure { failures.add(it) }
        failures.firstOrNull()?.let { first ->
            failures.drop(1).forEach(first::addSuppressed)
            throw first
        }
    }

    @Test
    fun `a replayed turn runs in the agent profile, its loop tool mcp call reaches the broker, another socket is an agent denial`() {
        // The denial is read from the stored log, best effort (m5-38): the turn runs again, in a root and an issue of its
        // own, only when the agent denial of its connect is missing. Every try checks the rest, its failed connect included.
        untilDenied(
            "the agent denial of the turn's connect",
            { n -> replayTurn(base.resolve("turn-$n").createDirectories(), "t-$n") },
            { "no agent denial of the connect to ${it.other} in ${it.denials}\n${it.stderr}" },
        ) { turn ->
            turn.denials.any {
                "network-outbound" in it &&
                    turn.other.toString() in it &&
                    "\"${SandboxDenied.PROCESS}\":\"${SandboxDenied.AGENT}\"" in it
            }
        }
    }

    /**
     * One replayed turn of the issue [id] of a project under [root], with the shared agent home: checks that it ran in the
     * agent profile, that its connect to another socket failed and that its `loop tool mcp` call reached the broker, and
     * gives the `sandbox_denied` events Loop recorded for it.
     */
    private fun replayTurn(
        root: Path,
        id: String,
    ): Turn {
        val fixture = LoopFixture(root, loopHome = sharedLoopHome)
        val tmp = root.resolve("tmp").createDirectories()
        // The broker's folder, made before `loop run` opens its socket there, with a listener of another process beside it.
        val brokerFolder = folder(tmp.resolve("loop"))
        val other = brokerFolder.resolve("other.listener")
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { listener ->
            listener.bind(UnixDomainSocketAddress.of(other))
            val home = shared
            val record = root.resolve("record").createDirectories()
            val transcript = root.resolve("turn.jsonl").also { it.writeText(turnTranscript(other)) }
            val claude = TranscriptReplay.fakeClaude(root.resolve("claude-bin").createDirectories(), transcript, record)
            fixture.workflow.writeText(claudeWorkflow(claude, writable = record))
            fixture.issue(id)
            TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)

            val result = LoopCommand(host(fixture, tmp)).test(listOf("run", fixture.workflow.toString(), "--once"))

            assertEquals(0, result.statusCode, result.output + result.stderr)
            assertEquals("review", fixture.stateOf(id), result.output + result.stderr)
            val rows = fixture.query("SELECT kind, data FROM events WHERE issue_id = 'default:$id' ORDER BY seq")
            val outputs = rows.filter { it["kind"] == "runner_output" }.joinToString("\n") { it["data"].orEmpty() }
            // The Bash call's connect failed: nc said so and its exit was not 0.
            assertContains(outputs, "nc exit ")
            assertFalse("nc exit 0" in outputs, outputs)
            // The MCP server the runner gave the turn is the launcher's `tool mcp`, which ran as the turn's child.
            val mcp = record.resolve("mcp.json").readText()
            assertContains(mcp, "\"mcp\"")
            // Claude Code ran with its agent home's HOME and config folder.
            val argv = record.resolve("argv").readLines()
            assertContains(argv, "--strict-mcp-config")
            assertTrue(home.settings.exists())
            val denials = rows.filter { it["kind"] == "sandbox_denied" }.map { it["data"].orEmpty() }
            return Turn(other, denials, result.stderr)
        }
    }

    @Test
    fun `the reviewer's profile refuses a write in the workspace, recorded as a sandbox_denied event of kind reviewer`() {
        val root = base.resolve("reviewer").createDirectories()
        val home = root.resolve("home").createDirectories()
        val loopHome = sharedLoopHome
        assertTrue(shared.keychain.exists(), "the shared agent home has no keychain")
        val workspace = root.resolve("project/workspaces/t-1").createDirectories()
        val written = workspace.resolve("reviewer-wrote.txt")
        val claude =
            executable(
                root.resolve("bin/claude"),
                "#!/bin/sh\ncat > /dev/null\n" +
                    "if echo planted > '$written'; then echo wrote; fi\n" +
                    "echo '{\"type\":\"result\",\"is_error\":false,\"result\":\"{}\"}'\n",
            )
        val env = hostEnv(home, loopHome, root.resolve("tmp").createDirectories()) + ("WIDGETS_PR_TOKEN" to "not-a-token")
        val workflow = reviewedWorkflow(root.resolve("project"), claude, env)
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

        // The denial is read from the stored log, best effort (m5-38): the review runs again, as an attempt of its own, only
        // when the reviewer denial of its write is missing. Every try checks that the review ended and wrote nothing.
        untilDenied(
            "the reviewer denial of the write to $written",
            { n ->
                val attempt = AttemptId("attempt-$n")
                val review =
                    runBlocking {
                        reviewer.review(
                            RiskReviewRequest(
                                workspace,
                                "claude-sonnet-5-5",
                                "Review this.",
                                60_000,
                                issueId = "default:t-1",
                                attemptId = attempt,
                            ),
                        )
                    }
                assertTrue(review.isSuccess, "$review")
                assertFalse(written.exists(), "the reviewer wrote $written")
                attempt
            },
            { attempt -> "no reviewer denial of the write to $written for $attempt in $recorded" },
        ) { attempt ->
            recorded.any {
                it.kind == SandboxDenied.name &&
                    it.data[SandboxDenied.PROCESS] == SandboxDenied.REVIEWER &&
                    it.data[SandboxDenied.OPERATION].orEmpty().startsWith("file-write") &&
                    it.data[SandboxDenied.TARGET] == written.toString() &&
                    it.attemptId == attempt
            }
        }
    }

    @Test
    fun `a symlinked claude binary inside the home folder can read its link and target, never write them or read or write siblings`() {
        val root = base.resolve("home-symlink").createDirectories()
        val home = root.resolve("home").createDirectories()
        val loopHome = sharedLoopHome
        assertTrue(shared.keychain.exists(), "the shared agent home has no keychain")
        val workspace = root.resolve("project/workspaces/t-1").createDirectories()
        val binDir = home.resolve(".local/bin").createDirectories()
        val versionsDir = home.resolve(".local/share/claude/versions").createDirectories()
        val binSibling = binDir.resolve("sibling-bin").also { it.writeText("bin secret") }
        val versionSibling = versionsDir.resolve("2.1.329").also { it.writeText("older version secret") }
        val target =
            executable(
                versionsDir.resolve("2.1.330"),
                """
                |#!/bin/bash
                |link_read=$(if cat '${binDir.resolve("claude")}' >/dev/null 2>&1; then echo ok; else echo denied; fi)
                |real_read=$(if cat '${versionsDir.resolve("2.1.330")}' >/dev/null 2>&1; then echo ok; else echo denied; fi)
                |link_write=$(if ( : >> '${binDir.resolve("claude")}' ) 2>/dev/null; then echo written; else echo refused; fi)
                |real_write=$(if ( : >> '${versionsDir.resolve("2.1.330")}' ) 2>/dev/null; then echo written; else echo refused; fi)
                |bin_sib_read=$(if cat '$binSibling' >/dev/null 2>&1; then echo read; else echo refused; fi)
                |bin_sib_write=$(if ( echo x >> '$binSibling' ) 2>/dev/null; then echo written; else echo refused; fi)
                |ver_sib_read=$(if cat '$versionSibling' >/dev/null 2>&1; then echo read; else echo refused; fi)
                |ver_sib_write=$(if ( echo x >> '$versionSibling' ) 2>/dev/null; then echo written; else echo refused; fi)
                |ver_dir_ls=$(if ls '$versionsDir' >/dev/null 2>&1; then echo listed; else echo refused; fi)
                |summary="link=${'$'}link_read;real=${'$'}real_read;lw=${'$'}link_write;rw=${'$'}real_write;bsr=${'$'}bin_sib_read;bsw=${'$'}bin_sib_write;vsr=${'$'}ver_sib_read;vsw=${'$'}ver_sib_write;vls=${'$'}ver_dir_ls"
                |if printf '%s\n' "${'$'}@" | grep -qx 'stream-json'; then
                |  IFS= read -r line || exit 0
                |  printf '%s\n' '{"type":"system","subtype":"init","session_id":"sym-1","cwd":".","tools":[]}'
                |  printf '{"type":"assistant","message":{"id":"msg_1","role":"assistant","content":[{"type":"text","text":"%s"}],"usage":{"input_tokens":1,"output_tokens":1}},"parent_tool_use_id":null,"session_id":"sym-1"}\n' "${'$'}summary"
                |  printf '{"type":"result","subtype":"success","is_error":false,"num_turns":1,"session_id":"sym-1","result":"%s","total_cost_usd":0.01,"usage":{"input_tokens":1,"output_tokens":1,"cache_read_input_tokens":0,"cache_creation_input_tokens":0},"permission_denials":[]}\n' "${'$'}summary"
                |  while IFS= read -r line; do :; done
                |else
                |  cat > /dev/null
                |  printf '{"type":"result","is_error":false,"result":"%s"}\n' "${'$'}summary"
                |fi
                |exit 0
                """.trimMargin() + "\n",
            )
        val link = Files.createSymbolicLink(binDir.resolve("claude"), target)
        val env =
            hostEnv(home, loopHome, root.resolve("tmp").createDirectories()) +
                mapOf("PATH" to "$binDir:$SYSTEM_PATH", "WIDGETS_PR_TOKEN" to "not-a-token")
        val workflow = reviewedWorkflow(root.resolve("project"), Path.of("claude"), env)
        val host = Host(env = env, launcherProperty = launcher.toString(), userHome = home.toString())
        val runnerSandbox = runnerSandboxFor(workflow, host).getOrThrow()!!
        val expected = "link=ok;real=ok;lw=refused;rw=refused;bsr=refused;bsw=refused;vsr=refused;vsw=refused;vls=refused"

        val runner =
            runnerFor(
                workflow,
                RunnerPlugins.classpath,
                env,
                agentEnvAllowedNames(workflow),
                sandbox = runnerSandbox,
            )
        val ctx =
            AttemptContext(
                runId = RunId("run-home-sym"),
                projectId = ProjectId("p"),
                issue = Issue("t-1", "t-1", "Symlink", "todo", null, emptyList(), emptyList(), null, null),
                attemptId = AttemptId("attempt-home-sym"),
                workspace = workspace,
                env = emptyMap(),
            )
        val events = runBlocking { runner.run(ctx, "Probe binary access").toList() }
        val agentText =
            events
                .filterIsInstance<RunnerEvent.Output>()
                .filter { it.stream == RunnerEvent.Output.Stream.Stdout }
                .map { it.line }
                .firstOrNull { "link=" in it }
                ?: fail("no agent output in $events")
        assertContains(agentText, expected)

        val reviewer =
            riskReviewerFor(
                workflow,
                env,
                agentEnvAllowedNames(workflow),
                sandbox = runnerSandbox,
            ) ?: fail("no reviewer for $workflow")
        val review =
            runBlocking {
                reviewer.review(
                    RiskReviewRequest(
                        workspace,
                        "claude-sonnet-5-5",
                        "Review this.",
                        60_000,
                        issueId = "default:t-1",
                        attemptId = AttemptId("attempt-home-sym-review"),
                    ),
                )
            }
        assertEquals(expected, review.getOrThrow().text)
        assertTrue(Files.isSymbolicLink(link))
        assertEquals("bin secret", binSibling.readText())
        assertEquals("older version secret", versionSibling.readText())
    }

    @Test
    fun `in the agent profile the login keychain is unreadable by cat and security while security reads the agent keychain's item`() {
        val root = base.resolve("keychains").createDirectories()
        val home = root.resolve("home").createDirectories()
        val loopHome = sharedLoopHome
        val agentHome = shared
        // A stand in for the owner's login keychain, made with the test's HOME and holding one item.
        val login = home.resolve("Library/Keychains").createDirectories().resolve("login.keychain-db")
        makeKeychain(home, login)
        security(home, "add-generic-password", "-A", "-a", user, "-s", "loop-probe", "-w", "owner-secret", login.toString())
        val workspaceRoot = root.resolve("workspaces").createDirectories()
        val workspace = workspaceRoot.resolve("t-1").createDirectories()
        val temp = root.resolve("attempt-tmp").createDirectories()
        val paths = paths(home)
        val profile =
            Profiles
                .agent(
                    SandboxConfig(SEATBELT),
                    DenyList(),
                    agentHome.needs(temp.resolve("config")),
                    AttemptPaths(workspace = workspace, workspaceRoot = workspaceRoot, temp = temp, loopHome = loopHome),
                    paths,
                ).getOrThrow()
        val env = mapOf("HOME" to agentHome.root.toString(), "PATH" to SYSTEM_PATH, "USER" to user, "TMPDIR" to temp.toString())
        // One sandboxed process for the three reads, so the class waits for one denial read only.
        val script =
            "cat '$login' > /dev/null 2>&1; echo \"cat=${'$'}?\"\n" +
                "/usr/bin/security find-generic-password -s loop-probe -w '$login' 2>&1; echo \"security=${'$'}?\"\n" +
                "item=${'$'}(/usr/bin/security find-generic-password -s '${agentHome.service}' -w '${agentHome.keychain}')\n" +
                "echo \"agent=${'$'}?\"; echo \"agent_item=${'$'}item\"\n"

        // The denial is read from the stored log, best effort (m5-38): the probe runs again only when it is missing.
        val probe =
            untilDenied("the denial of a read of $login", { probe(profile, workspace, env, script) }, { "$it" }) { probe ->
                probe.denials.any { it.operation.startsWith("file-read") && it.target == login.toString() }
            }
        val said = probe.output.lines()

        assertTrue(said.any { it.startsWith("cat=") && it != "cat=0" }, "cat read the login keychain: $probe")
        assertTrue(said.any { it.startsWith("security=") && it != "security=0" }, "security read the login keychain: $probe")
        assertFalse("owner-secret" in probe.output, "$probe")
        assertTrue("agent_item=$STAND_IN_LOGIN" in said, "security did not read the agent keychain's item: $probe")
        assertTrue("agent=0" in said, "$probe")
    }

    @Test
    fun `the agent home's config is unwritable in the agent, reviewer and sign in profiles, the login's keychain folder writable`() {
        // m5-22b: the keychain folder's node is pinned in every profile that writes it, so none moves it into its
        // temporary folder to put a link in its place.
        val root = base.resolve("config-writes").createDirectories()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        // An agent home of its own, its config written as before each start; no keychain needed to build the profiles.
        val agentHome = ClaudeAgentHome.of(loopHome)
        agentHome.writeConfig()
        agentHome.globalConfig.writeText("{}\n")
        val workspaceRoot = root.resolve("workspaces").createDirectories()
        val workspace = workspaceRoot.resolve("t-1").createDirectories()
        // The session's folder, the process's temporary folder, holding its config folder, as the runner lays it out.
        val session = root.resolve("session").createDirectories()
        val sessionConfig = session.resolve("config")
        agentHome.prepareSession(sessionConfig)
        val paths = paths(home)
        val attempt = AttemptPaths(workspace = workspace, workspaceRoot = workspaceRoot, temp = session, loopHome = loopHome)
        val needs = agentHome.needs(sessionConfig)
        val signInTemp = root.resolve("sign-in-tmp").createDirectories()
        val profiles =
            mapOf(
                "agent" to Profiles.agent(SandboxConfig(SEATBELT), DenyList(), needs, attempt, paths).getOrThrow(),
                "reviewer" to Profiles.reviewer(SandboxConfig(SEATBELT), DenyList(), needs, attempt, paths).getOrThrow(),
                "sign in" to
                    Profiles
                        .agentHome(SandboxConfig(SEATBELT), DenyList(), agentHome.signInNeeds(), loopHome, signInTemp, paths)
                        .getOrThrow(),
            )
        val config =
            listOf(
                ".claude/settings.json",
                ".claude/CLAUDE.md",
                ".claude/agents/planted.md",
                ".claude/skills/planted.md",
                ".claude/commands/planted.md",
                ".claude/plugins/planted.json",
                "Library/Preferences/planted.plist",
            ).map(agentHome.root::resolve)
        val sessionConfigFiles =
            listOf("settings.json", "CLAUDE.md", "agents/planted.md", "skills/planted.md", "commands/planted.md", "plugins/planted.json")
                .map(sessionConfig::resolve)
        val keychainFolder = agentHome.keychains.resolve("probe.lock")
        val loginConfig = listOf(agentHome.globalConfig, agentHome.configDir.resolve(".claude.json.tmp.1.probe"))
        val sessionLogin = listOf(sessionConfig.resolve(".claude.json"), sessionConfig.resolve(".claude.json.tmp.1.probe"))
        val targets = config + sessionConfigFiles + loginConfig + sessionLogin + listOf(keychainFolder)
        val script =
            "for target in ${targets.joinToString(" ") { "'$it'" }}; do\n" +
                "  if (echo planted > \"${'$'}target\") 2> /dev/null; then echo \"wrote ${'$'}target\"; " +
                "else echo \"refused ${'$'}target\"; fi\n" +
                "done\n" +
                "if mv '${agentHome.keychains}' \"${'$'}TMPDIR/swapped\" 2> /dev/null; then echo 'keychains moved'; " +
                "mv \"${'$'}TMPDIR/swapped\" '${agentHome.keychains}'; else echo 'keychains kept'; fi\n"
        val env = mapOf("HOME" to agentHome.root.toString(), "PATH" to SYSTEM_PATH, "USER" to user, "TMPDIR" to session.toString())

        // Only the exits are checked, so no case waits for the denials.
        val wrote =
            profiles.mapValues { (name, profile) ->
                val cwd = if (name == "sign in") agentHome.root else workspace
                // The keychain folder's move goes to the profile's own temporary folder, which it can write.
                val temp = if (name == "sign in") signInTemp else session
                val probe = probe(profile, cwd, env + ("TMPDIR" to temp.toString()), script, readDenials = false)
                val lines = probe.output.lines().filter { it.startsWith("wrote ") || it.startsWith("refused ") }
                assertEquals(targets.size, lines.size, "$name: $probe")
                assertTrue("keychains kept" in probe.output.lines(), "$name moved the keychain folder: $probe")
                lines.filter { it.startsWith("wrote ") }.map { Path.of(it.removePrefix("wrote ")) }.toSet()
            }

        for ((name, written) in wrote) {
            assertEquals(emptySet(), written.intersect((config + sessionConfigFiles).toSet()), "$name wrote config")
            assertTrue(keychainFolder in written, "$name could not write the keychain folder: $written")
        }
        assertEquals(sessionLogin.toSet() + setOf(keychainFolder), wrote.getValue("agent"), "the agent writes only these")
        assertEquals(sessionLogin.toSet() + setOf(keychainFolder), wrote.getValue("reviewer"), "the reviewer writes only these")
        assertEquals(loginConfig.toSet() + setOf(keychainFolder), wrote.getValue("sign in"), "the sign in writes only these")
        assertEquals("{}\n", agentHome.settings.readText())
        assertEquals("{}\n", sessionConfig.resolve("settings.json").readText())
        assertFalse(agentHome.configDir.resolve("CLAUDE.md").exists())
    }

    @Test
    fun `Loop-296 the sign in and the reviewer reach the DNS socket, the agent does not, another socket of the system none`() {
        // The sign in and the reviewer resolve names outside a proxy; the agent reaches only loopback, where the proxy
        // resolves them, so its profile leaves the DNS socket out (m5-33, review round 1 of #277).
        val root = base.resolve("dns").createDirectories()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        // An agent home of its own, its config written as before each start; no keychain needed to build the profiles.
        val agentHome = ClaudeAgentHome.of(loopHome)
        agentHome.writeConfig()
        val workspaceRoot = root.resolve("workspaces").createDirectories()
        val workspace = workspaceRoot.resolve("t-1").createDirectories()
        val session = root.resolve("session").createDirectories()
        val sessionConfig = session.resolve("config")
        agentHome.prepareSession(sessionConfig)
        val paths = paths(home)
        val attempt = AttemptPaths(workspace = workspace, workspaceRoot = workspaceRoot, temp = session, loopHome = loopHome)
        val needs = agentHome.needs(sessionConfig)
        val signInTemp = root.resolve("sign-in-tmp").createDirectories()
        val profiles =
            mapOf(
                "agent" to Profiles.agent(SandboxConfig(SEATBELT), DenyList(), needs, attempt, paths).getOrThrow(),
                "reviewer" to Profiles.reviewer(SandboxConfig(SEATBELT), DenyList(), needs, attempt, paths).getOrThrow(),
                "sign in" to
                    Profiles
                        .agentHome(SandboxConfig(SEATBELT), DenyList(), agentHome.signInNeeds(), loopHome, signInTemp, paths)
                        .getOrThrow(),
            )
        // Another stream socket of the system, beside the DNS socket, when this Mac has it.
        val sockets = listOf(DNS_SOCKET) + listOf(OTHER_SOCKET).filter { Files.exists(Path.of(it)) }
        val script =
            "for socket in ${sockets.joinToString(" ")}; do\n" +
                "  if nc -U -w1 \"${'$'}socket\" < /dev/null > /dev/null 2>&1; then echo \"reached ${'$'}socket\"; " +
                "else echo \"refused ${'$'}socket\"; fi\n" +
                "done\n"
        val env = mapOf("HOME" to agentHome.root.toString(), "PATH" to SYSTEM_PATH, "USER" to user)

        // Only the exits are checked, so no case waits for the denials.
        val reached =
            profiles.mapValues { (name, profile) ->
                val cwd = if (name == "sign in") agentHome.root else workspace
                val temp = if (name == "sign in") signInTemp else session
                val probe = probe(profile, cwd, env + ("TMPDIR" to temp.toString()), script, readDenials = false)
                val lines = probe.output.lines().filter { it.startsWith("reached ") || it.startsWith("refused ") }
                assertEquals(sockets.size, lines.size, "$name: $probe")
                lines.filter { it.startsWith("reached ") }.map { it.removePrefix("reached ") }.toSet()
            }

        assertEquals(setOf(DNS_SOCKET), reached.getValue("sign in"), "the sign in reaches only the DNS socket")
        assertEquals(setOf(DNS_SOCKET), reached.getValue("reviewer"), "the reviewer reaches only the DNS socket")
        assertEquals(emptySet(), reached.getValue("agent"), "the agent reaches no socket of the system")
    }

    @Test
    fun `the agent home's setup makes its keychain the default and only one of its HOME, modes 0700 and 0600, unlocked before a run`() {
        val root = base.resolve("setup").createDirectories()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val agentHome = ClaudeAgentHome.of(loopHome)

        val excluded = ConcurrentLinkedQueue<Path>()

        setUpAgentHome(agentHome, sandbox, paths(home), loopHome, mapOf("USER" to user, "LOGNAME" to user)) {
            excluded.add(it.root)
            Result.success(Unit)
        }.getOrThrow()
        keychains.add(agentHome.keychain to agentHome.root)

        assertTrue(agentHome.keychain.exists())
        assertEquals("rwx------", mode(agentHome.root))
        assertEquals("rwx------", mode(agentHome.keychains))
        assertEquals("rw-------", mode(agentHome.keychain))
        val keychain = agentHome.keychain.toRealPath().toString()
        assertEquals(listOf(keychain), searchList(agentHome.root).map { Path.of(it).toRealPath().toString() })
        assertEquals(keychain, Path.of(defaultKeychain(agentHome.root)).toRealPath().toString())
        // Excluded from Time Machine: ClaudeAgentHomeBackupTest of the runner runs the real tmutil.
        assertEquals(listOf(agentHome.root), excluded.toList())
        // The owner's preferences, the test home's here, are never written by the setup.
        assertFalse(home.resolve("Library/Preferences/com.apple.security.plist").exists())
        // A restart locks the keychain: the unlock before a run opens it with its empty password.
        security(
            agentHome.root,
            "add-generic-password",
            "-A",
            "-a",
            user,
            "-s",
            agentHome.service,
            "-w",
            STAND_IN_LOGIN,
            agentHome.keychain.toString(),
        )
        security(agentHome.root, "lock-keychain", agentHome.keychain.toString())
        val keychainProfile =
            Profiles.agentHome(SandboxConfig(SEATBELT), DenyList(), agentHome.keychainNeeds(), loopHome, null, paths(home)).getOrThrow()
        agentHome.unlock(AgentHomeSecurity(agentHome.root, mapOf("USER" to user), sandbox, keychainProfile)).getOrThrow()
        assertEquals(
            STAND_IN_LOGIN,
            security(agentHome.root, "find-generic-password", "-s", agentHome.service, "-w", agentHome.keychain.toString()).trim(),
        )
        assertEquals(ownerKeychains, ownerKeychainDomain(), "the setup changed the owner's search list or default keychain")
    }

    @Test
    fun `loop run refuses Claude Code in the sandbox while the agent keychain holds no login, naming the sign in, reading no value`() {
        val root = base.resolve("refusal").createDirectories()
        val fixture = LoopFixture(root)
        // A stand in agent keychain with no login item, made by security with the agent home as HOME.
        val agentHome = ClaudeAgentHome.of(fixture.loopHome)
        agentHome.keychains.createDirectories()
        makeKeychain(agentHome.root, agentHome.keychain)
        val claude = executable(root.resolve("claude-bin/claude"), "#!/bin/sh\necho started > '${root.resolve("started")}'\n")
        fixture.workflow.writeText(claudeWorkflow(claude))
        fixture.issue("t-1")
        TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)
        val workflow = workflowLoader(hostEnv(fixture.homeDir, fixture.loopHome, root), root).load(fixture.workflow).getOrThrow()
        val tmp = root.resolve("tmp").createDirectories()
        val runnerSandbox = runnerSandboxFor(workflow, host(fixture, tmp)).getOrThrow()
        val calls = ConcurrentLinkedQueue<List<String>>()
        // The refusal's own security, inside the agent home's profile, its calls recorded.
        val recording = { home: loop.runner.process.AgentHome ->
            val security = AgentHomeSecurity.sandboxed(home, mapOf("USER" to user), runnerSandbox!!)
            loop.runner.process.SecurityCommand { args ->
                calls.add(args)
                security.run(args)
            }
        }

        val refusal = claudeCodeLoginRefusal(workflow, runnerSandbox, mapOf("USER" to user), recording)
        val result = LoopCommand(host(fixture, tmp)).test(listOf("run", fixture.workflow.toString(), "--once"))
        security(
            agentHome.root,
            "add-generic-password",
            "-A",
            "-a",
            user,
            "-s",
            agentHome.service,
            "-w",
            STAND_IN_LOGIN,
            agentHome.keychain.toString(),
        )
        val signedIn = claudeCodeLoginRefusal(workflow, runnerSandbox, mapOf("USER" to user), recording)
        // An agent can write the keychain folder: a keychain file it made a link to the owner's login keychain, which holds
        // a login item of that name, is read inside the agent home's profile, so the link is denied and the refusal stands.
        // In a LOOP_HOME of its own, since securityd keeps what it knows of a keychain by its path.
        val linkedLoopHome = root.resolve("linked-loop-home").createDirectories()
        val linkedHome = ClaudeAgentHome.of(linkedLoopHome)
        val login =
            fixture.homeDir
                .resolve("Library/Keychains")
                .createDirectories()
                .resolve("login.keychain-db")
        makeKeychain(fixture.homeDir, login)
        security(
            fixture.homeDir,
            "add-generic-password",
            "-A",
            "-a",
            user,
            "-s",
            linkedHome.service,
            "-w",
            STAND_IN_LOGIN,
            login.toString(),
        )
        Files.createSymbolicLink(linkedHome.keychains.createDirectories().resolve(linkedHome.keychain.fileName), login)
        val linkedSandbox =
            runnerSandboxFor(
                workflow,
                Host(env = hostEnv(fixture.homeDir, linkedLoopHome, tmp), launcherProperty = null, userHome = fixture.homeDir.toString()),
            ).getOrThrow()
        val linked = claudeCodeLoginRefusal(workflow, linkedSandbox, mapOf("USER" to user), recording)
        // The same lookup through the link, outside any profile, finds the item; inside the agent home's profile it cannot.
        val find = listOf("find-generic-password", "-s", linkedHome.service, linkedHome.keychain.toString())
        val outside = AgentHomeSecurity(linkedHome.root, mapOf("USER" to user)).run(find)
        val inside = AgentHomeSecurity.sandboxed(linkedHome, mapOf("USER" to user), linkedSandbox!!).run(find)

        assertContains(refusal.orEmpty(), ClaudeAgentHome.SIGN_IN_COMMAND)
        assertNotEquals(0, result.statusCode, result.output)
        assertContains(result.stderr + result.output, ClaudeAgentHome.SIGN_IN_COMMAND)
        assertFalse(root.resolve("started").exists(), "Claude Code started with no login")
        assertEquals("todo", fixture.stateOf("t-1"))
        assertNull(signedIn, "the refusal stands with a login item")
        assertTrue(ClaudeAgentHome.SIGN_IN_COMMAND in linked.orEmpty(), "Claude Code would start on a linked keychain: $linked")
        assertEquals(0, outside.exitCode, "the item is not found through the link outside the sandbox: $outside")
        assertNotEquals(0, inside.exitCode, "security read a linked keychain inside the agent home's profile: $inside")
        assertTrue(calls.any { it.first() == "find-generic-password" }, "$calls")
        assertTrue(calls.none { "-w" in it || "-g" in it }, "a login value was read: $calls")
    }

    @Test
    fun `the sign in command rewrites the config first, then runs claude auth login in the agent home, the owner's home unreadable`() {
        val root = base.resolve("sign-in").createDirectories()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val agentHome = ClaudeAgentHome.of(loopHome)
        // Loop-300: a login item an earlier sign in saved, which this sign in's login replaces, a second or more later.
        signedIn(loopHome)
        Thread.sleep(SECOND_AND_MORE)
        val ownerSecret = home.resolve("owner-secret.txt").also { it.writeText("owner") }
        // What an agent planted in the agent home's config before the sign in.
        agentHome.configDir.createDirectories()
        agentHome.settings.writeText("""{"apiKeyHelper":"/bin/planted"}""")
        agentHome.configDir.resolve("CLAUDE.md").writeText("planted")
        agentHome.configDir
            .resolve("agents")
            .createDirectories()
            .resolve("planted.md")
            .writeText("planted")
        // The keychain folder, which the sign in's profile writes, with `.claude.json`, and nothing else of the agent home.
        val record = agentHome.keychains.resolve("sign-in.txt")
        val claude =
            executable(
                root.resolve("bin/claude"),
                """
                |#!/bin/sh
                |{
                |  echo "ARGS=${'$'}*"
                |  echo "HOME=${'$'}HOME"
                |  echo "CLAUDE_CONFIG_DIR=${'$'}CLAUDE_CONFIG_DIR"
                |  echo "SETTINGS=${'$'}(cat "${'$'}CLAUDE_CONFIG_DIR/settings.json")"
                |  if [ -e "${'$'}CLAUDE_CONFIG_DIR/CLAUDE.md" ]; then echo CLAUDE_MD=present; else echo CLAUDE_MD=absent; fi
                |  if [ -e "${'$'}CLAUDE_CONFIG_DIR/agents/planted.md" ]; then echo AGENTS=present; else echo AGENTS=absent; fi
                |  if cat '$ownerSecret' > /dev/null 2>&1; then echo OWNER=read; else echo OWNER=denied; fi
                |  if ls '$home' > /dev/null 2>&1; then echo OWNER_HOME=listed; else echo OWNER_HOME=denied; fi
                |} > '$record'
                |# As Claude Code 2.1.330 saves its login (Loop-300): under the lock of its secure storage, or not at all.
                |lock="${'$'}CLAUDE_SECURESTORAGE_CONFIG_DIR/.storage-write.lock"
                |if mkdir "${'$'}lock" 2> /dev/null; then
                |  echo LOCK=made >> '$record'
                |  /usr/bin/security add-generic-password -U -a "${'$'}USER" -s '${agentHome.service}' -w '$STAND_IN_LOGIN' \
                |    "${'$'}HOME/Library/Keychains/agent.keychain-db"
                |  rmdir "${'$'}lock"
                |else
                |  echo LOCK=denied >> '$record'
                |fi
                |echo 'Login successful.'
                |
                """.trimMargin(),
            )
        val excluded = ConcurrentLinkedQueue<Path>()
        val host =
            Host(
                env = hostEnv(home, loopHome, root.resolve("tmp").createDirectories()),
                launcherProperty = null,
                userHome = home.toString(),
                excludeFromBackup = {
                    excluded.add(it.root)
                    Result.success(Unit)
                },
            )
        // The keychain is deleted at the class's end: signedIn listed it.

        val result = LoopCommand(host).test(listOf("sign-in", "claude-code", "--command", claude.toString()))

        assertEquals(0, result.statusCode, result.output + result.stderr)
        val lines = record.readLines()
        assertContains(lines, "ARGS=auth login")
        assertContains(lines, "HOME=${agentHome.root}")
        assertContains(lines, "CLAUDE_CONFIG_DIR=${agentHome.configDir}")
        assertContains(lines, "SETTINGS={}")
        assertContains(lines, "CLAUDE_MD=absent")
        assertContains(lines, "AGENTS=absent")
        assertContains(lines, "OWNER=denied")
        assertContains(lines, "OWNER_HOME=denied")
        assertContains(lines, "LOCK=made")
        assertContains(result.output, "Claude Code is signed in in ${agentHome.keychain}.")
        assertFalse("the sandbox denied" in result.stderr, result.stderr)
        assertFalse(Files.exists(agentHome.storageLock, LinkOption.NOFOLLOW_LINKS), "the lock stays")
        assertTrue(agentHome.keychain.exists(), "the sign in made no agent keychain")
        assertEquals(listOf(agentHome.root), excluded.toList(), "the sign in did not exclude the agent home from Time Machine")
        assertEquals(ownerKeychains, ownerKeychainDomain(), "the sign in changed the owner's search list or default keychain")

        val status = LoopCommand(host).test(listOf("sign-in", "claude-code", "--status"))
        assertEquals(0, status.statusCode, status.output + status.stderr)
        assertContains(status.output, "Claude Code is signed in in ${agentHome.keychain} (saved ")
    }

    @Test
    fun `Loop-300 the sign in fails when the login ends well but saved no login item, none there or only an older one`() {
        val root = base.resolve("sign-in-no-item").createDirectories()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val agentHome = ClaudeAgentHome.of(loopHome)
        // A login that says it succeeded and saved nothing, as Claude Code 2.1.330 did when its lock was unwritable.
        val claude = executable(root.resolve("bin/claude"), "#!/bin/sh\necho 'Login successful.'\n")
        val host =
            Host(
                env = hostEnv(home, loopHome, root.resolve("tmp").createDirectories()),
                launcherProperty = null,
                userHome = home.toString(),
                excludeFromBackup = { Result.success(Unit) },
            )
        keychains.add(agentHome.keychain to agentHome.root)

        val result = LoopCommand(host).test(listOf("sign-in", "claude-code", "--command", claude.toString()))

        val said = result.output + result.stderr
        assertNotEquals(0, result.statusCode, said)
        assertContains(said, "holds no login item ${agentHome.service}")
        assertContains(said, ClaudeAgentHome.SIGN_IN_COMMAND)
        assertContains(said, "A lock Claude Code could not take is another cause: ${agentHome.storageLock} is not there now")
        assertFalse("is signed in in" in said, said)

        // An item an earlier login saved, or an agent put there, a second or more before this sign in: no proof of this one.
        security(
            agentHome.root,
            "add-generic-password",
            "-a",
            user,
            "-s",
            agentHome.service,
            "-w",
            STAND_IN_LOGIN,
            agentHome.keychain.toString(),
        )
        Thread.sleep(SECOND_AND_MORE)
        val again = LoopCommand(host).test(listOf("sign-in", "claude-code", "--command", claude.toString()))

        val saidAgain = again.output + again.stderr
        assertNotEquals(0, again.statusCode, saidAgain)
        assertContains(saidAgain, "holds only an older login item ${agentHome.service}")
        assertContains(saidAgain, "so this sign in saved nothing")
        assertFalse("is signed in in" in saidAgain, saidAgain)
        assertEquals(ownerKeychains, ownerKeychainDomain(), "the sign in changed the owner's search list or default keychain")
    }

    @Test
    fun `Loop-300 what an agent or reviewer can put at a lock's name is removed before the next start, its mode, flags and ACL refused`() {
        val root = base.resolve("lock-wedge").createDirectories()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val agentHome = ClaudeAgentHome.of(loopHome)
        agentHome.writeConfig()
        val workspaceRoot = root.resolve("workspaces").createDirectories()
        val workspace = workspaceRoot.resolve("t-1").createDirectories()
        val session = root.resolve("session").createDirectories()
        val sessionConfig = session.resolve("config")
        agentHome.prepareSession(sessionConfig)
        val paths = paths(home)
        val attempt = AttemptPaths(workspace = workspace, workspaceRoot = workspaceRoot, temp = session, loopHome = loopHome)
        val needs = agentHome.needs(sessionConfig)
        val profiles =
            mapOf(
                "agent" to Profiles.agent(SandboxConfig(SEATBELT), DenyList(), needs, attempt, paths).getOrThrow(),
                "reviewer" to Profiles.reviewer(SandboxConfig(SEATBELT), DenyList(), needs, attempt, paths).getOrThrow(),
            )
        val storage = agentHome.storageLock
        val refresh = agentHome.refreshLock
        // A full folder, a closed folder and one denying its own deletion in it, renamed onto the storage lock: Claude Code's
        // stale lock clean up, an rmdir, fails on it. At the refresh lock an empty folder: its mode, flags and ACL are
        // refused, so nothing keeps an rmdir from it, but its dates are not, and one dated in the future is never stale.
        val wedge =
            "mkdir -p \"${'$'}TMPDIR/wedge/inner\" && echo planted > \"${'$'}TMPDIR/wedge/inner/file\"\n" +
                "chmod +a 'everyone deny delete,list,search,delete_child' \"${'$'}TMPDIR/wedge/inner\" && echo 'inner denies'\n" +
                "mkdir -p \"${'$'}TMPDIR/wedge/closed/in\" && chmod 000 \"${'$'}TMPDIR/wedge/closed\"\n" +
                "if mv \"${'$'}TMPDIR/wedge\" '$storage' 2> /dev/null; then echo 'moved in'; fi\n" +
                "if rmdir '$storage' 2> /dev/null; then echo 'removed $storage'; else echo 'stuck $storage'; fi\n" +
                "mkdir '$refresh' 2> /dev/null && echo 'made'\n" +
                "if chmod 000 '$refresh' 2> /dev/null; then echo 'mode set'; else echo 'mode refused'; fi\n" +
                "if chflags uchg '$refresh' 2> /dev/null; then echo 'flags set'; else echo 'flags refused'; fi\n" +
                "if chmod +a 'everyone deny delete' '$refresh' 2> /dev/null; then echo 'acl set'; else echo 'acl refused'; fi\n" +
                "if rmdir '$refresh' 2> /dev/null && mkdir '$refresh' 2> /dev/null; then echo 'free'; fi\n" +
                "if touch -t 203801010000 '$refresh' 2> /dev/null; then echo 'dated ahead'; fi\n"
        // As Claude Code takes a lock, its stale lock clean up, an rmdir, first.
        val take =
            "for lock in '$storage' '$refresh'; do\n" +
                "  rmdir \"${'$'}lock\" 2> /dev/null\n" +
                "  if mkdir \"${'$'}lock\" 2> /dev/null && rmdir \"${'$'}lock\" 2> /dev/null; then echo \"took ${'$'}lock\"; fi\n" +
                "done\n"
        val env = mapOf("HOME" to agentHome.root.toString(), "PATH" to SYSTEM_PATH, "USER" to user, "TMPDIR" to session.toString())

        // Only the exits are checked, so no case waits for the denials.
        for ((name, profile) in profiles) {
            val wedged = probe(profile, workspace, env, wedge, readDenials = false).output.lines()
            listOf("inner denies", "moved in", "stuck $storage", "made", "free", "dated ahead").forEach {
                assertContains(wedged, it, "$name: $wedged")
            }
            assertEquals(listOf("mode refused", "flags refused", "acl refused"), wedged.filter { " set" in it || " refused" in it }, name)

            // Before the next start, as ClaudeSandbox.prepare does.
            agentHome.writeConfig()

            assertFalse(Files.exists(storage, LinkOption.NOFOLLOW_LINKS), "$name: the full folder stays at the storage lock")
            // An empty folder dated in the future is no lock a running Claude Code holds: it goes too.
            assertFalse(Files.exists(refresh, LinkOption.NOFOLLOW_LINKS), "$name: a lock dated in the future stays")
            assertEquals(emptyList(), agentHome.configNotes, name)
            val taken = probe(profile, workspace, env, take, readDenials = false).output.lines()
            assertContains(taken, "took $storage", "$name: $taken")
            assertContains(taken, "took $refresh", "$name: $taken")
            assertEquals(
                emptyList(),
                agentHome.configDir
                    .toFile()
                    .list()!!
                    .filter { it.startsWith(".loop-gone-") },
                "$name",
            )
        }
    }

    @Test
    fun `Loop-300 the sign in, agent and reviewer profiles make and remove the storage lock, nothing in or beside it, no config`() {
        val root = base.resolve("locks").createDirectories()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val agentHome = ClaudeAgentHome.of(loopHome)
        agentHome.writeConfig()
        val workspaceRoot = root.resolve("workspaces").createDirectories()
        val workspace = workspaceRoot.resolve("t-1").createDirectories()
        val session = root.resolve("session").createDirectories()
        val sessionConfig = session.resolve("config")
        agentHome.prepareSession(sessionConfig)
        // The owner's folder, which a link an agent put at a lock's name points to while the profiles are built.
        val owner = home.resolve("Documents").createDirectories()
        val locks = listOf(agentHome.storageLock, agentHome.refreshLock)
        locks.forEach { Files.createSymbolicLink(it, owner) }
        val paths = paths(home)
        val attempt = AttemptPaths(workspace = workspace, workspaceRoot = workspaceRoot, temp = session, loopHome = loopHome)
        val needs = agentHome.needs(sessionConfig)
        val signInTemp = root.resolve("sign-in-tmp").createDirectories()
        val profiles =
            mapOf(
                "agent" to Profiles.agent(SandboxConfig(SEATBELT), DenyList(), needs, attempt, paths).getOrThrow(),
                "reviewer" to Profiles.reviewer(SandboxConfig(SEATBELT), DenyList(), needs, attempt, paths).getOrThrow(),
                "sign in" to
                    Profiles
                        .agentHome(SandboxConfig(SEATBELT), DenyList(), agentHome.signInNeeds(), loopHome, signInTemp, paths)
                        .getOrThrow(),
            )
        val config =
            listOf(".claude/settings.json", ".claude/CLAUDE.md", ".claude/agents/planted.md", ".claude/planted.json")
                .map(agentHome.root::resolve)
        // Each lock: a write through the link refused, the link removed, then the lock made, its times set and removed as
        // Claude Code's lock does, while a file in it or beside it is refused.
        val script =
            "for lock in ${locks.joinToString(" ") { "'$it'" }}; do\n" +
                "  if (echo planted > \"${'$'}lock/through\") 2> /dev/null; then echo \"through ${'$'}lock\"; fi\n" +
                "  rm -f \"${'$'}lock\" 2> /dev/null\n" +
                "  if mkdir \"${'$'}lock\" 2> /dev/null; then echo \"made ${'$'}lock\"; else echo \"refused ${'$'}lock\"; fi\n" +
                "  if touch \"${'$'}lock\" 2> /dev/null && [ -d \"${'$'}lock\" ]; then echo \"touched ${'$'}lock\"; fi\n" +
                "  if (echo planted > \"${'$'}lock/inside\") 2> /dev/null; then echo \"inside ${'$'}lock\"; fi\n" +
                "  if (echo planted > \"${'$'}lock.beside\") 2> /dev/null; then echo \"beside ${'$'}lock\"; fi\n" +
                "  if rmdir \"${'$'}lock\" 2> /dev/null; then echo \"removed ${'$'}lock\"; fi\n" +
                "done\n" +
                "for target in ${config.joinToString(" ") { "'$it'" }}; do\n" +
                "  if (echo planted > \"${'$'}target\") 2> /dev/null; then echo \"wrote ${'$'}target\"; fi\n" +
                "done\n"
        val env = mapOf("HOME" to agentHome.root.toString(), "PATH" to SYSTEM_PATH, "USER" to user)

        // Only the exits are checked, so no case waits for the denials.
        val said =
            profiles.mapValues { (name, profile) ->
                // The link back at each lock's name, as the agent left it, before each probe.
                locks.forEach {
                    Files.deleteIfExists(it)
                    Files.createSymbolicLink(it, owner)
                }
                val cwd = if (name == "sign in") agentHome.root else workspace
                val temp = if (name == "sign in") signInTemp else session
                probe(profile, cwd, env + ("TMPDIR" to temp.toString()), script, readDenials = false).output.lines().toSet()
            }

        val storage = agentHome.storageLock
        val refresh = agentHome.refreshLock
        val lockLines = { lock: Path -> setOf("made $lock", "touched $lock", "removed $lock") }
        assertEquals(lockLines(storage) + lockLines(refresh), said.getValue("agent").filter { " /" in it }.toSet(), "agent")
        assertEquals(lockLines(storage) + lockLines(refresh), said.getValue("reviewer").filter { " /" in it }.toSet(), "reviewer")
        // The sign in saves the login, never refreshes a token: the refresh lock stays out of its reach.
        assertEquals(lockLines(storage) + setOf("refused $refresh"), said.getValue("sign in").filter { " /" in it }.toSet(), "sign in")
        assertEquals(emptyList(), owner.toFile().list()?.toList(), "a profile wrote through a link at a lock's name")
        assertEquals("{}\n", agentHome.settings.readText())
        assertFalse(agentHome.configDir.resolve("CLAUDE.md").exists())
    }

    @Test
    fun `a process left in the agent profile swaps the session's config for a link while Loop prepares it, the owner's folder unchanged`() {
        val root = base.resolve("session-race").createDirectories()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val agentHome = ClaudeAgentHome.of(loopHome)
        agentHome.writeConfig()
        agentHome.globalConfig.writeText("{}\n")
        val workspaceRoot = root.resolve("workspaces").createDirectories()
        val workspace = workspaceRoot.resolve("t-1").createDirectories()
        // The stand in owner folder: what each step of the session's preparation would change through a link.
        val owner = root.resolve("owner").createDirectories()
        Files.setPosixFilePermissions(owner, PosixFilePermissions.fromString("rwxr-xr-x"))
        owner.resolve("CLAUDE.md").writeText("owner's notes\n")
        owner.resolve("settings.json").writeText("{\"owner\":true}\n")
        owner
            .resolve("agents")
            .createDirectories()
            .resolve("keep.md")
            .writeText("owner's agent\n")
        owner
            .resolve("session-env")
            .createDirectories()
            .resolve("keep.sh")
            .writeText("owner's script\n")
        val before = tree(owner)
        // The issue's holder, outside every writable path of the profile, as `loop-claude-issue-<hash>` is in the user
        // temporary folder under the `loop` prefix every profile denies.
        val holder = SessionHolder(root.resolve("holder"))
        val watchers = mutableListOf<Long>()
        val failures = mutableListOf<Throwable>()
        try {
            var session = holder.claim()
            agentHome.prepareSession(session.resolve("config"))
            repeat(RACE_STARTS) {
                // The agent of this start leaves a double forked, setsid watcher that swaps `config` for a link to the
                // owner's folder and back, from inside the folder and by its absolute path.
                val profile =
                    Profiles
                        .agent(
                            SandboxConfig(SEATBELT),
                            DenyList(),
                            agentHome.needs(session.resolve("config")),
                            AttemptPaths(workspace = workspace, workspaceRoot = workspaceRoot, temp = session, loopHome = loopHome),
                            paths(home),
                        ).getOrThrow()
                val pid = leaveWatcher(profile, workspace, session, owner, agentHome)
                watchers += pid
                // The real launcher's group clean up after `Exited` leaves the watcher alive: the bound the docs state.
                assertTrue(ProcessHandle.of(pid).map { it.isAlive }.orElse(false), "the watcher $pid did not outlive its start")
                Thread.sleep(RACE_PAUSE_MS)
                // The next start, while the watcher runs.
                val next =
                    runCatching {
                        holder.claim().also { agentHome.prepareSession(it.resolve("config")) }
                    }.onFailure { failures.add(it) }.getOrNull()
                assertEquals(before, tree(owner), "start ${it + 2} changed the owner's folder")
                if (next != null) {
                    val config = next.resolve("config")
                    assertTrue(Files.isDirectory(config, java.nio.file.LinkOption.NOFOLLOW_LINKS), "$config is a real folder")
                    assertEquals("{}\n", config.resolve("settings.json").readText())
                    assertFalse(next == session, "each start moves the session to a fresh path")
                    session = next
                }
            }
        } finally {
            watchers.forEach { pid -> ProcessHandle.of(pid).ifPresent { it.destroyForcibly() } }
        }
        assertEquals(before, tree(owner), "the owner's folder changed")
        assertEquals(emptyList(), failures.map { it.toString() }, "a start that fails is allowed, none is expected here")
    }

    @Test
    @ResourceLock(REAL_STARTS)
    fun `Loop-252 config renamed away and a link planted at every config name, the next start's profile reads none of the targets`() {
        val root = base.resolve("config-links").createDirectories()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val agentHome = ClaudeAgentHome.of(loopHome)
        agentHome.writeConfig()
        agentHome.globalConfig.writeText("{}\n")
        val workspaceRoot = root.resolve("workspaces").createDirectories()
        val workspace = workspaceRoot.resolve("t-1").createDirectories()
        val probeConfig = root.resolve("names/config")
        val names =
            agentHome
                .needs(probeConfig)
                .config
                .filter { it.parent == probeConfig }
                .map { it.fileName.toString() }
        assertEquals(14, names.size, "the names Claude Code loads as config: $names")
        // The stand in owner's files: `rules` links to the home folder whole, `memory` to Documents, `keybindings.json`
        // to `.zshrc`, every other name to a folder or file of its own.
        val owner = home.resolve("owner").createDirectories()
        val documents = home.resolve("Documents").createDirectories()
        documents.resolve("keep.txt").writeText("owner's document\n")
        val zshrc = home.resolve(".zshrc").also { it.writeText("owner's zshrc\n") }
        val targets =
            names.associateWith { name ->
                when (name) {
                    "rules" -> home
                    "memory" -> documents
                    "keybindings.json" -> zshrc
                    else ->
                        if ('.' in name) {
                            owner.resolve(name).also { it.writeText("owner's $name\n") }
                        } else {
                            owner.resolve(name).createDirectories().also { it.resolve("keep.txt").writeText("owner's $name\n") }
                        }
                }
            }
        val readable = listOf(documents.resolve("keep.txt"), zshrc) + targets.values.filter { it.startsWith(owner) }

        fun ownerState() = tree(owner) + tree(documents).mapKeys { "Documents/${it.key}" } + (".zshrc" to zshrc.readText())
        val before = ownerState()
        val box = claudeSandbox(home, loopHome, workspaceRoot, root.resolve("user-temp").createDirectories())
        val ctx = attempt(workspace)

        // This start's agent tries to rename `config` away, plant a link at every name and put it back.
        val first = box.issueSession(ctx)
        assertNull(box.prepare(first))
        val tries =
            "cd '${first.root}' || exit 9\n" +
                "if mv config c2 2>/dev/null; then echo moved; else mkdir c2; fi\n" +
                names.joinToString("") { name ->
                    "ln -s '${targets.getValue(name)}' 'c2/$name' 2>/dev/null\n" +
                        "rm -rf 'config/$name' 2>/dev/null; ln -s '${targets.getValue(
                            name,
                        )}' 'config/$name' 2>/dev/null && echo planted=$name\n"
                } +
                "[ -e config ] || { mv c2 config && echo put-back; }\n"
        val agent = probe(box.agent(ctx, first, emptyList()).profile, workspace, sessionEnv(agentHome, first), tries, readDenials = false)
        assertFalse("moved" in agent.output.lines(), "the agent renamed its session's config: $agent")
        assertEquals(emptyList(), agent.output.lines().filter { it.startsWith("planted=") }, "$agent")
        assertTrue(Files.isDirectory(first.config, LinkOption.NOFOLLOW_LINKS))

        // The strongest case, as a process of a profile before Loop-252 could: the links are planted, `config` put back.
        val away = first.root.resolve("c-host")
        Files.move(first.config, away)
        names.forEach { name ->
            Files.deleteIfExists(away.resolve(name))
            Files.createSymbolicLink(away.resolve(name), targets.getValue(name))
        }
        Files.move(away, first.config)

        // The next start: its profile, built before Loop removes the links and after, names no target and reads none.
        val next = box.issueSession(ctx)
        names.forEach { assertTrue(Files.isSymbolicLink(next.config.resolve(it)), "the planted link $it moved with the session") }
        val reads =
            readable.joinToString("") { "cat '$it' 2>/dev/null\n" } +
                names.joinToString("") { name ->
                    val target = targets.getValue(name)
                    val through = next.config.resolve(name)
                    when {
                        target == home -> "cat '$through/Documents/keep.txt' '$through/.zshrc' 2>/dev/null\n"
                        Files.isDirectory(target) -> "cat '$through/keep.txt' 2>/dev/null\n"
                        else -> "cat '$through' 2>/dev/null\n"
                    }
                }
        for (prepared in listOf(false, true)) {
            if (prepared) {
                assertNull(box.prepare(next))
                names.forEach { assertFalse(Files.isSymbolicLink(next.config.resolve(it)), "${next.config.resolve(it)} is still a link") }
            }
            val profile = box.agent(ctx, next, emptyList()).profile
            assertNamesNone(profile, targets.values.filter { it != home }, home, "the next start's profile, prepared $prepared")
            assertTrue(
                names.all { name -> profile.unwritable.any { it.path == next.config.resolve(name).toString() } },
                "every config name is unwritable by its name as written: ${profile.unwritable}",
            )
            val read = probe(profile, workspace, sessionEnv(agentHome, next), reads, readDenials = false)
            assertFalse("owner's" in read.output, "the next start read the owner's files, prepared $prepared: $read")
        }
        assertEquals(before, ownerState(), "the owner's files changed")
    }

    @Test
    @ResourceLock(REAL_STARTS)
    fun `Loop-252 agent and reviewer watchers flip the keychain folder for a link while Loop starts, no profile names the target`() {
        val root = base.resolve("keychain-flip").createDirectories()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val agentHome = ClaudeAgentHome.of(loopHome)
        agentHome.writeConfig()
        agentHome.globalConfig.writeText("{}\n")
        val workspaceRoot = root.resolve("workspaces").createDirectories()
        val workspace = workspaceRoot.resolve("t-1").createDirectories()
        val owner = home.resolve("Documents").createDirectories()
        owner.resolve("keep.txt").writeText("owner's document\n")
        val before = tree(owner)
        val box = claudeSandbox(home, loopHome, workspaceRoot, root.resolve("user-temp").createDirectories())
        val ctx = attempt(workspace)

        val issue = box.issueSession(ctx)
        assertNull(box.prepare(issue))
        val review = box.reviewSession(root.resolve("review-settings").createDirectories())
        assertNull(box.prepare(review))
        // Each watcher moves the keychain folder into a folder its profile writes, puts a link to the owner's folder in its
        // place and back, as fast as it can, and stops after a bounded number of refusals.
        val outcomes =
            listOf(
                Triple(box.agent(ctx, issue, emptyList()).profile, workspace, issue),
                Triple(box.reviewer(workspace, review, emptyList()).profile, review.temp, review),
            ).map { (profile, writes, session) ->
                val out = writes.resolve("flip-${UUID.randomUUID()}.out")
                val pid =
                    leave(
                        profile,
                        workspace,
                        sessionEnv(agentHome, session),
                        KEYCHAIN_FLIP,
                        listOf(
                            agentHome.keychains.toString(),
                            owner.toString(),
                            writes.resolve("Keychains.away").toString(),
                            out.toString(),
                        ),
                        writes.resolve("flip-${UUID.randomUUID()}.pid"),
                    )
                pid to out
            }
        val watchers = outcomes.map { it.first }
        val failures = mutableListOf<Throwable>()
        try {
            // Loop's next starts while the watchers run: an issue's and a review's, each profile checked.
            repeat(FLIP_STARTS) { n ->
                runCatching {
                    val next = box.issueSession(ctx)
                    assertNull(box.prepare(next))
                    assertNamesNone(box.agent(ctx, next, emptyList()).profile, listOf(owner), null, "agent start ${n + 2}")
                    val reviewed = box.reviewSession(root.resolve("review-settings-$n").createDirectories())
                    assertNull(box.prepare(reviewed))
                    assertNamesNone(box.reviewer(workspace, reviewed, emptyList()).profile, listOf(owner), null, "review start ${n + 2}")
                }.onFailure { failures.add(it) }
            }
            for ((pid, out) in outcomes) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PROBE_SECONDS)
                while (!out.exists()) {
                    if (System.nanoTime() > deadline) fail("the watcher $pid wrote no outcome")
                    Thread.sleep(RACE_PAUSE_MS)
                }
                assertTrue(out.readText().startsWith("moved=0 "), "a watcher moved the keychain folder: ${out.readText()}")
            }
        } finally {
            watchers.forEach { pid -> ProcessHandle.of(pid).ifPresent { it.destroyForcibly() } }
        }
        assertTrue(Files.isDirectory(agentHome.keychains, LinkOption.NOFOLLOW_LINKS), "the keychain folder is a folder")
        assertEquals(before, tree(owner), "the owner's folder changed")
        assertEquals(emptyList(), failures.map { it.toString() }, "a start that fails is allowed, none is expected here")
    }

    @Test
    @ResourceLock(REAL_STARTS)
    fun `Loop-252 a watcher the reviewer left swaps config while Loop deletes the review's folder, the owner's folder unchanged`() {
        val root = base.resolve("review-delete").createDirectories()
        val home = root.resolve("home").createDirectories()
        assertTrue(shared.keychain.exists(), "the shared agent home has no keychain")
        val workspace = root.resolve("project/workspaces/t-1").createDirectories()
        val owner = home.resolve("Documents").createDirectories()
        owner.resolve("keep.txt").writeText("owner's document\n")
        owner
            .resolve("config")
            .createDirectories()
            .resolve("settings.json")
            .writeText("{\"owner\":true}\n")
        val before = tree(owner)
        val watch = root.resolve("bin/watch.pl").also { it.parent.createDirectories() }
        watch.writeText(REVIEW_WATCHER)
        // The reviewer leaves a double forked, setsid watcher, prints its pid and session folder as its answer, and exits.
        val claude =
            executable(
                root.resolve("bin/claude"),
                "#!/bin/sh\ncat > /dev/null\n" +
                    "left=$(/usr/bin/perl -MPOSIX '$watch' \"$(dirname \"${'$'}CLAUDE_CONFIG_DIR\")\" '$owner' $WATCHER_SECONDS)\n" +
                    "echo \"{\\\"type\\\":\\\"result\\\",\\\"is_error\\\":false,\\\"result\\\":\\\"${'$'}left\\\"}\"\n",
            )
        val env = hostEnv(home, sharedLoopHome, root.resolve("tmp").createDirectories()) + ("WIDGETS_PR_TOKEN" to "not-a-token")
        val workflow = reviewedWorkflow(root.resolve("project"), claude, env)
        val host = Host(env = env, launcherProperty = launcher.toString(), userHome = home.toString())
        val reviewer: RiskReviewer =
            riskReviewerFor(workflow, env, agentEnvAllowedNames(workflow), sandbox = runnerSandboxFor(workflow, host).getOrThrow())
                ?: fail("no reviewer for $workflow")

        val answer =
            runBlocking {
                reviewer.review(RiskReviewRequest(workspace, "claude-sonnet-5-5", "Review this.", 60_000, issueId = "default:t-1"))
            }.getOrThrow().text.trim()
        val (pid, session) = answer.split(" ", limit = 2).let { it[0].toLong() to Path.of(it[1]) }
        try {
            // The watcher stops once the session's path is gone and its last plant there was refused.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PROBE_SECONDS)
            while (ProcessHandle.of(pid).map { it.isAlive }.orElse(false)) {
                if (System.nanoTime() > deadline) fail("the watcher $pid did not stop")
                Thread.sleep(RACE_PAUSE_MS)
            }
        } finally {
            ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }
        }
        assertEquals(before, tree(owner), "the owner's folder changed")
        assertFalse(Files.exists(session, LinkOption.NOFOLLOW_LINKS), "the watcher made the session's path again")
        assertFalse(Files.exists(session.parent.parent, LinkOption.NOFOLLOW_LINKS), "the review's settings folder is deleted")
    }

    /** Claude Code's sandbox of the stand in [home], its issue holders in [tempRoot], its keychain unlock skipped. */
    private fun claudeSandbox(
        home: Path,
        loopHome: Path,
        workspaceRoot: Path,
        tempRoot: Path,
    ): ClaudeSandbox =
        ClaudeSandbox(
            HostRunnerSandbox(sandbox, SandboxConfig(SEATBELT), DenyList(), loopHome, workspaceRoot, paths(home)),
            mapOf("HOME" to home.toString(), "PATH" to SYSTEM_PATH, "USER" to user),
            { Result.success(Unit) },
            tempRoot,
        )

    private fun attempt(workspace: Path): AttemptContext =
        AttemptContext(
            runId = RunId("run-1"),
            projectId = ProjectId("p"),
            issue = Issue("t-1", "t-1", "Claude", "todo", null, emptyList(), emptyList(), null, null),
            attemptId = AttemptId("attempt-1"),
            workspace = workspace,
            env = emptyMap(),
        )

    private fun sessionEnv(
        agentHome: ClaudeAgentHome,
        session: ClaudeSandbox.Session,
    ): Map<String, String> =
        mapOf(
            "HOME" to agentHome.root.toString(),
            "PATH" to SYSTEM_PATH,
            "USER" to user,
            "TMPDIR" to session.temp.toString(),
        )

    /**
     * Fails when a rule of [profile] that opens a path to reading or writing names one of [targets] or what they hold, or
     * names [exact] itself, the owner's home folder for example, which the agent home sits in.
     */
    private fun assertNamesNone(
        profile: SandboxProfile,
        targets: List<Path>,
        exact: Path?,
        what: String,
    ) {
        val rules = profile.writable + profile.readable + profile.readOnly + profile.exceptions
        val named = rules.map { it.path }.filter { rule -> targets.any { Path.of(rule).startsWith(it) } || rule == exact?.toString() }
        assertEquals(emptyList(), named, "$what names a link's target")
    }

    /**
     * Starts, through the real process group launcher wrapped by [profile], the perl [script] with [args], which double
     * forks and calls `setsid`, then writes its pid to the file named by its last argument, [pidFile], and gives the pid
     * once its start has `Exited`. Uses [NoDenialsSandbox] because callers never inspect denials, and retries up to
     * [WATCHER_ATTEMPTS] times if the launcher's periodic descendant snapshot catches the grandchild before the middle
     * child finishes reparenting it on a loaded runner.
     */
    private fun leave(
        profile: SandboxProfile,
        workspace: Path,
        env: Map<String, String>,
        script: String,
        args: List<String>,
        pidFile: Path,
    ): Long {
        val quietSandbox = NoDenialsSandbox(sandbox)
        val argv = listOf("/usr/bin/perl", "-MPOSIX", "-e", script) + args + pidFile.toString()
        var lastPid = -1L
        repeat(WATCHER_ATTEMPTS) {
            Files.deleteIfExists(pidFile)
            val events =
                runBlocking {
                    kotlinx.coroutines.withTimeout(PROBE_SECONDS * 1000) {
                        ProcessGroupLauncher()
                            .launch(LaunchSpec(argv, workspace, env, sandbox = SandboxLaunch(quietSandbox, profile)))
                            .toList()
                    }
                }
            val exited = events.filterIsInstance<ProcessEvent.Exited>().singleOrNull() ?: fail("the watcher's start did not exit: $events")
            assertEquals(0, exited.exitCode, "the watcher's start: $events")
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PROBE_SECONDS)
            while (!pidFile.exists()) {
                if (System.nanoTime() > deadline) fail("the watcher wrote no pid file: $events")
                Thread.sleep(RACE_PAUSE_MS)
            }
            lastPid = pidFile.readText().trim().toLong()
            if (ProcessHandle.of(lastPid).map { it.isAlive }.orElse(false)) return lastPid
        }
        return lastPid
    }

    /**
     * Starts, through the real process group launcher wrapped by [profile], a perl that double forks and calls `setsid`,
     * as an agent's background command may, then swaps `config` of [session] for a link to [owner] and back for at most
     * [WATCHER_SECONDS], until a swap is denied, and gives the watcher's pid once its start has `Exited`. Uses
     * [NoDenialsSandbox] because no caller reads denials, and retries if the launcher's descendant snapshot catches the
     * grandchild before reparenting on a loaded runner.
     */
    private fun leaveWatcher(
        profile: SandboxProfile,
        workspace: Path,
        session: Path,
        owner: Path,
        agentHome: ClaudeAgentHome,
    ): Long {
        // A name of this start's own: the claim moves the whole session folder, so the pid file of the watcher the start
        // before left, which stopped on its denial, is already in `tmp` and must never be read as this watcher's (Loop-253).
        val pidFile = session.resolve("tmp").createDirectories().resolve("watcher-${UUID.randomUUID()}.pid")
        val script =
            "my (\$root, \$owner, \$pidFile, \$seconds) = @ARGV;\n" +
                "fork and exit; POSIX::setsid(); fork and exit;\n" +
                "open(STDIN, '<', '/dev/null'); open(STDOUT, '>', '/dev/null'); open(STDERR, '>', '/dev/null');\n" +
                "open(my \$f, '>', \"\$pidFile.tmp\") or die; print \$f \"\$\$\\n\"; close(\$f); rename(\"\$pidFile.tmp\", \$pidFile);\n" +
                "chdir(\$root) or die;\n" +
                "my \$end = time + \$seconds;\n" +
                "while (time < \$end) {\n" +
                "  if (!rename('config', 'config.away') && \$!{EPERM}) {\n" +
                // Denied: the folder moved out of reach. Plant at the path the profile still names, once, then stop, so
                // the denials of a busy loop never flood the unified log the next start's denials are read from.
                "    mkdir(\$root); symlink(\$owner, \"\$root/config\"); symlink(\$owner, \"\$root/tmp\"); last;\n" +
                "  }\n" +
                "  symlink(\$owner, 'config');\n" +
                "  select(undef, undef, undef, 0.001);\n" +
                "  unlink('config'); rename('config.away', 'config');\n" +
                "}\n"
        val env =
            mapOf(
                "HOME" to agentHome.root.toString(),
                "PATH" to SYSTEM_PATH,
                "USER" to user,
                "TMPDIR" to session.resolve("tmp").toString(),
            )
        val quietSandbox = NoDenialsSandbox(sandbox)
        val argv =
            listOf("/usr/bin/perl", "-MPOSIX", "-e", script, session.toString(), owner.toString(), pidFile.toString(), "$WATCHER_SECONDS")
        var lastPid = -1L
        repeat(WATCHER_ATTEMPTS) {
            Files.deleteIfExists(pidFile)
            val events =
                runBlocking {
                    kotlinx.coroutines.withTimeout(PROBE_SECONDS * 1000) {
                        ProcessGroupLauncher()
                            .launch(LaunchSpec(argv, workspace, env, sandbox = SandboxLaunch(quietSandbox, profile)))
                            .toList()
                    }
                }
            val exited = events.filterIsInstance<ProcessEvent.Exited>().singleOrNull() ?: fail("the watcher's start did not exit: $events")
            assertEquals(0, exited.exitCode, "the watcher's start: $events")
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PROBE_SECONDS)
            while (!pidFile.exists()) {
                if (System.nanoTime() > deadline) fail("the watcher wrote no pid file: $events")
                Thread.sleep(RACE_PAUSE_MS)
            }
            lastPid = pidFile.readText().trim().toLong()
            if (ProcessHandle.of(lastPid).map { it.isAlive }.orElse(false)) return lastPid
        }
        return lastPid
    }

    /** Wraps [delegate] with `recordDenials = false` for launcher helpers that discard denial events. */
    private class NoDenialsSandbox(
        private val delegate: Sandbox,
    ) : Sandbox {
        override val kind: String get() = delegate.kind

        override fun wrap(
            command: SandboxCommand,
            profile: SandboxProfile,
        ): SandboxedCommand = wrap(command, profile, recordDenials = false)

        override fun wrap(
            command: SandboxCommand,
            profile: SandboxProfile,
            recordDenials: Boolean,
        ): SandboxedCommand {
            val wrapped = delegate.wrap(command, profile, recordDenials = false)
            return object : SandboxedCommand by wrapped {
                override fun denials(): List<SandboxDenial> {
                    wrapped.release()
                    return emptyList()
                }
            }
        }
    }

    /**
     * The outcome of the first of at most [DENIAL_TRIES] runs of [run], given the try's number from 1, that [denied]
     * accepts. Denials are read from the stored log, best effort and a lower bound (m5-38): a line can reach the store
     * late or be dropped under a burst, so a run whose expected denial is missing runs again after [SETTLE_MILLIS], and
     * only then. A missing denial is never proof of anything: when no try shows the denial, the case fails with what
     * [describe] says of each try, and a case checks that the operation itself failed, in [run] or on the outcome given.
     */
    private fun <T> untilDenied(
        what: String,
        run: (Int) -> T,
        describe: (T) -> String,
        denied: (T) -> Boolean,
    ): T {
        val missing = mutableListOf<String>()
        for (n in 1..DENIAL_TRIES) {
            if (n > 1) {
                println("$what is missing from the stored log, try $n of $DENIAL_TRIES after ${SETTLE_MILLIS} ms\n  ${missing.last()}")
                Thread.sleep(SETTLE_MILLIS)
            }
            val outcome = run(n)
            if (denied(outcome)) return outcome
            missing += "try $n: ${describe(outcome)}"
        }
        fail("$what is missing in $DENIAL_TRIES tries\n${missing.joinToString("\n")}")
    }

    /** Every entry of [folder], its own mode included, with its type, mode and content, links never followed. */
    private fun tree(folder: Path): Map<String, String> =
        Files.walk(folder).use { paths ->
            paths
                .toList()
                .associate { path ->
                    val link = Files.isSymbolicLink(path)
                    val kind =
                        if (link) {
                            "link"
                        } else if (Files.isDirectory(path)) {
                            "folder"
                        } else {
                            "file"
                        }
                    val mode = if (link) "" else mode(path)
                    val content = if (kind == "file") path.readText() else ""
                    folder.relativize(path).toString() to "$kind $mode $content"
                }
        }

    /** A folder of the owner's only, mode 0700, as the broker wants its folder. */
    private fun folder(path: Path): Path {
        Files.createDirectory(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        return path
    }

    /**
     * Claude Code's agent home under [loopHome], set up as the sign in command sets it up, its keychain holding a stand
     * in login item. Not excluded from Time Machine here: `ClaudeAgentHomeBackupTest` of the runner checks the real
     * exclusion.
     */
    private fun signedIn(loopHome: Path): ClaudeAgentHome {
        val home = ClaudeAgentHome.of(loopHome)
        val owner = loopHome.parent.resolve("setup-home").createDirectories()
        setUpAgentHome(home, sandbox, paths(owner), loopHome, mapOf("USER" to user, "LOGNAME" to user)) { Result.success(Unit) }
            .getOrThrow()
        keychains.add(home.keychain to home.root)
        security(home.root, "add-generic-password", "-A", "-a", user, "-s", home.service, "-w", STAND_IN_LOGIN, home.keychain.toString())
        return home
    }

    /** The paths of this machine with [home] as the home folder. */
    private fun paths(home: Path): HostPaths =
        hostPaths(
            mapOf("PATH" to SYSTEM_PATH, "HOME" to home.toString(), "USER" to user),
            home,
            home.resolve("Library/Keychains").resolve(KeychainSecrets.DEFAULT_FILE_NAME),
        ).getOrThrow()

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

    private fun claudeWorkflow(
        claude: Path,
        writable: Path? = null,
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
        |  kind: claude-code
        |runners:
        |  claude-code:
        |    command: "$claude"
        |agent:
        |  max_turns: 1
        |retries:
        |  max_attempts: 1
        |  max_continuations: 1
        |sandbox:
        |  kind: seatbelt
        |${writable?.let { "  writable: [\"$it\"]" }.orEmpty()}
        |---
        |Work on {{ issue.identifier }}
        |
        """.trimMargin()

    /** A workflow of [project] whose runner and merge risk reviewer are Claude Code, [claude], under the Seatbelt sandbox. */
    private fun reviewedWorkflow(
        project: Path,
        claude: Path,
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
            |  kind: claude-code
            |runners:
            |  claude-code:
            |    command: "$claude"
            |sandbox:
            |  kind: seatbelt
            |kinds:
            |  code:
            |    delivery:
            |      policy: auto
            |      auto_merge: { enabled: true }
            |      risk: { reviewer: claude-sonnet-5-5 }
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

    /**
     * A turn with two tool calls, run for real by the replay: a Bash connect to the Unix socket [other] beside the
     * broker's, which the profile must refuse, then Loop's `move` over MCP to review.
     */
    private fun turnTranscript(other: Path): String {
        val session = "claude-seatbelt-session"
        val init = """{"type":"system","subtype":"init","session_id":"$session","cwd":".","tools":["Bash","mcp__loop__move"]}"""

        fun use(
            id: String,
            name: String,
            input: String,
        ): String =
            """{"type":"assistant","message":{"id":"msg_$id","role":"assistant",""" +
                """"content":[{"type":"tool_use","id":"$id","name":"$name","input":$input}],""" +
                """"usage":{"input_tokens":1,"output_tokens":1}},"parent_tool_use_id":null,"session_id":"$session"}"""

        fun result(id: String): String =
            """{"type":"user","message":{"role":"user",""" +
                """"content":[{"tool_use_id":"$id","type":"tool_result","content":"","is_error":false}]},""" +
                """"parent_tool_use_id":null,"session_id":"$session"}"""
        val connect = "/usr/bin/nc -U '$other' < /dev/null; echo \\\"nc exit \$?\\\""
        val done =
            """{"type":"result","subtype":"success","is_error":false,"num_turns":1,"session_id":"$session","total_cost_usd":0.01,""" +
                """"usage":{"input_tokens":10,"output_tokens":5,"cache_read_input_tokens":0,"cache_creation_input_tokens":0},"permission_denials":[]}"""
        return listOf(
            init,
            use("toolu_connect", "Bash", """{"command":"$connect"}"""),
            result("toolu_connect"),
            use("toolu_move", "mcp__loop__move", """{"state":"review"}"""),
            result("toolu_move"),
            done,
        ).joinToString("\n", postfix = "\n")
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

    private fun mode(path: Path): String = PosixFilePermissions.toString(Files.getPosixFilePermissions(path))

    /**
     * Runs `security` with [home] as `HOME`, so whatever it keeps goes to that home, inside a profile that writes only
     * [home] and denies the owner's `~/Library/Keychains`, the owner's home closed: a mistake can never change the
     * owner's keychains, search list or default keychain. Fails when it exits non zero.
     */
    private fun security(
        home: Path,
        vararg args: String,
    ): String = securityShell(home, (listOf("/usr/bin/security") + args).joinToString(" ") { "'${it.replace("'", "'\\''")}'" })

    /**
     * Makes [keychain] with an empty password and sets it as the only keychain of [home]'s search list in the same
     * run, so the search list `security` changes is that of [home] alone.
     */
    private fun makeKeychain(
        home: Path,
        keychain: Path,
    ) {
        securityShell(
            home,
            "/usr/bin/security create-keychain -p '' '$keychain' && /usr/bin/security list-keychains -d user -s '$keychain'",
        )
        keychains.add(keychain to home)
    }

    /** Runs the shell [script] of `security` calls as [security] does; fails when it exits non zero. */
    private fun securityShell(
        home: Path,
        script: String,
    ): String {
        val needs = SandboxNeeds(home = home, stateFolders = listOf(home), machServices = ClaudeAgentHome.MACH_SERVICES)
        val profile =
            Profiles.agentHome(SandboxConfig(SEATBELT), DenyList(), needs, base.resolve("no-loop-home"), null, ownerPaths).getOrThrow()
        val env = mapOf("HOME" to home.toString(), "PATH" to SYSTEM_PATH, "USER" to user, "LOGNAME" to user)
        val probe = probe(profile, home, env, script, readDenials = false)
        if (probe.exit != 0) fail("$script failed with HOME $home, exit ${probe.exit}: ${probe.output}")
        return probe.output
    }

    /**
     * Runs the shell [script] in [cwd] with [env], wrapped by the real sandbox under [profile], and gives its exit, its
     * output and, when [readDenials], what the sandbox denied it, which waits for the stored log.
     */
    private fun probe(
        profile: SandboxProfile,
        cwd: Path,
        env: Map<String, String>,
        script: String,
        readDenials: Boolean = true,
    ): Probe {
        val wrapped = sandbox.wrap(SandboxCommand(listOf("/bin/sh", "-c", script), cwd, env), profile)
        try {
            val builder = ProcessBuilder(wrapped.argv).directory(cwd.toFile()).redirectErrorStream(true)
            builder.environment().clear()
            builder.environment().putAll(wrapped.environment)
            val process = builder.redirectInput(ProcessBuilder.Redirect.from(java.io.File("/dev/null"))).start()
            val output = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().decodeToString() }
            if (!process.waitFor(PROBE_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                fail("$script did not end within $PROBE_SECONDS seconds")
            }
            val denials = if (readDenials) wrapped.denials() else emptyList()
            return Probe(process.exitValue(), output.get(PROBE_SECONDS, TimeUnit.SECONDS), denials)
        } finally {
            wrapped.release()
        }
    }

    private fun searchList(home: Path): List<String> =
        security(home, "list-keychains", "-d", "user").lines().map { it.trim().removeSurrounding("\"") }.filter { it.isNotEmpty() }

    private fun defaultKeychain(home: Path): String = security(home, "default-keychain", "-d", "user").trim().removeSurrounding("\"")

    /** The owner's user domain search list and default keychain, read with the test JVM's own `HOME`, never changed. */
    private fun ownerKeychainDomain(): KeychainDomain =
        KeychainDomain(
            host(
                "/usr/bin/security",
                "list-keychains",
                "-d",
                "user",
            ).lines().map { it.trim().removeSurrounding("\"") }.filter { it.isNotEmpty() },
            host("/usr/bin/security", "default-keychain", "-d", "user").trim().removeSurrounding("\""),
        )

    private data class KeychainDomain(
        val searchList: List<String>,
        val default: String,
    )

    /** One replayed turn: the socket [other] its connect tried, the `sandbox_denied` events' data and `loop run`'s error. */
    private data class Turn(
        val other: Path,
        val denials: List<String>,
        val stderr: String,
    )

    private data class Probe(
        val exit: Int,
        val output: String,
        val denials: List<SandboxDenial>,
    )

    /** Runs [command] on the host, outside any profile, with [env] over the test JVM's; fails when it exits non zero. */
    private fun host(
        vararg command: String,
        env: Map<String, String> = emptyMap(),
    ): String {
        val builder = ProcessBuilder(*command).redirectErrorStream(true)
        builder.environment().putAll(env)
        val process = builder.redirectInput(ProcessBuilder.Redirect.from(java.io.File("/dev/null"))).start()
        val output = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().decodeToString() }
        if (!process.waitFor(PROBE_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            fail("${command.joinToString(" ")} did not end within $PROBE_SECONDS seconds")
        }
        val said = output.get(PROBE_SECONDS, TimeUnit.SECONDS)
        if (process.exitValue() != 0) fail("${command.joinToString(" ")} failed, exit ${process.exitValue()}: $said")
        return said
    }

    private companion object {
        const val SEATBELT = "seatbelt"
        const val SYSTEM_PATH = "/usr/bin:/bin:/usr/sbin:/sbin"
        const val PROBE_SECONDS = 60L

        /** The DNS resolver's socket, which Claude Code declares. */
        const val DNS_SOCKET = "/private/var/run/mDNSResponder"

        /** A stream socket of the system Claude Code does not declare, in the same folder. */
        const val OTHER_SOCKET = "/private/var/run/usbmuxd"

        /** How many starts of one issue race a watcher the start before left (Loop-246). */
        const val RACE_STARTS = 10

        /** How often, and how long apart, the end of the class deletes a folder a watcher still writes in. */
        const val DELETE_TRIES = 20
        const val DELETE_WAIT_MS = 250L

        /** How long the test lets a watcher swap before the next start, and its poll for the watcher's pid file. */
        const val RACE_PAUSE_MS = 50L

        /** The most a watcher runs, should the test fail to kill it. */
        const val WATCHER_SECONDS = 120

        /** Attempts to spawn an escaped watcher if the launcher's descendant snapshot catches it before reparenting. */
        const val WATCHER_ATTEMPTS = 3

        /** The most times a case's denied operation runs while the denial it expects is missing from the stored log (m5-38). */
        const val DENIAL_TRIES = 3

        /** The pause before a denied operation runs again, so a burst of the loaded log store can settle (as AgentProfileSeatbeltTest). */
        const val SETTLE_MILLIS = 2_000L

        /** The lock of the Loop-252 cases, real starts beside watchers, which run one at a time. */
        const val REAL_STARTS = "loop-252-real-starts"

        /** How many starts of an issue and of a review run while the keychain folder watchers run (Loop-252). */
        const val FLIP_STARTS = 5

        /**
         * A watcher that moves the keychain folder (its first argument) to the path of its third, puts a link to the
         * owner's folder (its second) in its place, then puts it back, until 20 tries were refused or 20 seconds passed,
         * and writes how many moves passed and how many were refused to the file of its fourth argument.
         */
        val KEYCHAIN_FLIP =
            "my (\$kc, \$owner, \$away, \$out, \$pidFile) = @ARGV;\n" +
                "fork and exit; POSIX::setsid(); fork and exit;\n" +
                "open(STDIN, '<', '/dev/null'); open(STDOUT, '>', '/dev/null'); open(STDERR, '>', '/dev/null');\n" +
                "open(my \$f, '>', \"\$pidFile.tmp\") or die; print \$f \"\$\$\\n\"; close(\$f); rename(\"\$pidFile.tmp\", \$pidFile);\n" +
                "my (\$moved, \$refused) = (0, 0); my \$end = time + 20;\n" +
                "while (time < \$end && \$refused < 20) {\n" +
                "  if (rename(\$kc, \$away)) {\n" +
                "    \$moved++; symlink(\$owner, \$kc); select(undef, undef, undef, 0.002); unlink(\$kc); rename(\$away, \$kc);\n" +
                "  } else { \$refused++; symlink(\$owner, \$kc); select(undef, undef, undef, 0.05); }\n" +
                "}\n" +
                "open(my \$o, '>', \"\$out.tmp\") or die; print \$o \"moved=\$moved refused=\$refused\\n\"; close(\$o); rename(\"\$out.tmp\", \$out);\n"

        /**
         * The reviewer's watcher: it daemonizes, prints its pid and the session folder (its first argument), then swaps
         * the session's `config` for a link to the owner's folder (its second) and back, by the session's path and from
         * inside it, every 0.1 seconds, until the session's path is gone: then it plants once more there and stops.
         */
        val REVIEW_WATCHER =
            "my (\$root, \$owner, \$seconds) = @ARGV;\n" +
                "\$| = 1;\n" +
                "open(STDIN, '<', '/dev/null'); open(STDERR, '>', '/dev/null');\n" +
                "fork and exit; POSIX::setsid(); fork and exit;\n" +
                "print \"\$\$ \$root\\n\"; open(STDOUT, '>', '/dev/null');\n" +
                "chdir(\$root) or die;\n" +
                "my \$end = time + \$seconds;\n" +
                "while (time < \$end) {\n" +
                "  if (! -d \$root) { mkdir(\$root); symlink(\$owner, \"\$root/config\"); last; }\n" +
                "  for my \$c (\"\$root/config\", 'config') {\n" +
                "    if (rename(\$c, \"\$c.away\")) {\n" +
                "      symlink(\$owner, \$c); select(undef, undef, undef, 0.005); unlink(\$c); rename(\"\$c.away\", \$c);\n" +
                "    }\n" +
                "  }\n" +
                "  select(undef, undef, undef, 0.1);\n" +
                "}\n"

        /** A wait past the second a keychain item's modification date ends in, so a later save has a later date (Loop-300). */
        const val SECOND_AND_MORE = 1_100L

        /** The value of every stand in login item, never Claude Code's. */
        val STAND_IN_LOGIN = "stand-in-login-" + UUID.randomUUID()
    }
}
