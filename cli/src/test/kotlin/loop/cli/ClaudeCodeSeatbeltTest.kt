package loop.cli

import com.github.ajalt.clikt.testing.test
import kotlinx.coroutines.runBlocking
import loop.api.AttemptId
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.Redactor
import loop.api.RiskReviewRequest
import loop.api.RiskReviewer
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxProvider
import loop.core.events.SandboxDenied
import loop.core.sandbox.AttemptPaths
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.Profiles
import loop.core.sandbox.SandboxConfig
import loop.core.secrets.KeychainSecrets
import loop.core.workflow.WorkflowFile
import loop.runner.claudecode.AgentHomeSecurity
import loop.runner.claudecode.ClaudeAgentHome
import loop.runner.claudecode.PreflightResult
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import org.junit.jupiter.api.parallel.ResourceAccessMode
import org.junit.jupiter.api.parallel.ResourceLock
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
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
 * Each case that starts a sandboxed process holds [RealSeatbelt.LOG_LOCK] alone, so it never runs beside another real
 * Seatbelt case of the cli, and the turn, the reviewer and the keychain cases share one agent home, set up once by the
 * first of them. `tmutil addexclusion`, about 11 seconds, runs once, in a case that starts no sandboxed process and so
 * holds no lock.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.CONCURRENT)
@ExtendWith(FailuresOnConsole::class)
class ClaudeCodeSeatbeltTest {
    private lateinit var base: Path
    private lateinit var sandbox: Sandbox
    private lateinit var ownerKeychains: KeychainDomain

    /** The `loop` launcher the agent's `loop tool mcp` runs, built from the test's classpath: no `installDist` needed. */
    private lateinit var launcher: Path

    /** The `LOOP_HOME` of the agent home the turn, the reviewer and the keychain cases share. */
    private val sharedLoopHome: Path by lazy { base.resolve("shared/loop-home").createDirectories() }

    /**
     * The agent home of [sharedLoopHome], set up as the sign in command sets it up and holding a stand in login, made by
     * the first case that needs it, under [RealSeatbelt.LOG_LOCK] like every case that uses it.
     */
    private val shared: ClaudeAgentHome by lazy { signedIn(sharedLoopHome) }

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
    }

    @AfterAll
    fun tearDown() {
        val failures = mutableListOf<Throwable>()
        for ((keychain, home) in keychains.filter { it.first.exists() }) {
            runCatching { host("/usr/bin/security", "delete-keychain", keychain.toString(), env = mapOf("HOME" to home.toString())) }
                .onFailure { failures.add(it) }
        }
        runCatching { if (::base.isInitialized) base.toFile().deleteRecursively() }.onFailure { failures.add(it) }
        runCatching {
            if (::ownerKeychains.isInitialized) {
                assertEquals(
                    ownerKeychains,
                    ownerKeychainDomain(),
                    "the owner's keychains changed",
                )
            }
        }.onFailure { failures.add(it) }
        failures.firstOrNull()?.let { first ->
            failures.drop(1).forEach(first::addSuppressed)
            throw first
        }
    }

    @Test
    @ResourceLock(RealSeatbelt.LOG_LOCK, mode = ResourceAccessMode.READ_WRITE)
    fun `a replayed turn runs in the agent profile, its loop tool mcp call reaches the broker, another socket is an agent denial`() {
        val root = base.resolve("turn").createDirectories()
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
            fixture.issue("t-1")
            TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)

            val result = LoopCommand(host(fixture, tmp)).test(listOf("run", fixture.workflow.toString(), "--once"))

            assertEquals(0, result.statusCode, result.output + result.stderr)
            assertEquals("review", fixture.stateOf("t-1"), result.output + result.stderr)
            val rows = fixture.query("SELECT kind, data FROM events WHERE issue_id = 'default:t-1' ORDER BY seq")
            val outputs = rows.filter { it["kind"] == "runner_output" }.joinToString("\n") { it["data"].orEmpty() }
            // The Bash call's connect failed: nc said so and its exit was not 0.
            assertContains(outputs, "nc exit ")
            assertFalse("nc exit 0" in outputs, outputs)
            val denials = rows.filter { it["kind"] == "sandbox_denied" }.map { it["data"].orEmpty() }
            assertTrue(
                denials.any {
                    "network-outbound" in it &&
                        other.toString() in it &&
                        "\"${SandboxDenied.PROCESS}\":\"${SandboxDenied.AGENT}\"" in it
                },
                "no agent denial of the connect to $other in $denials\n${result.stderr}",
            )
            // The MCP server the runner gave the turn is the launcher's `tool mcp`, which ran as the turn's child.
            val mcp = record.resolve("mcp.json").readText()
            assertContains(mcp, "\"mcp\"")
            // Claude Code ran with its agent home's HOME and config folder.
            val argv = record.resolve("argv").readLines()
            assertContains(argv, "--strict-mcp-config")
            assertTrue(home.settings.exists())
        }
    }

    @Test
    @ResourceLock(RealSeatbelt.LOG_LOCK, mode = ResourceAccessMode.READ_WRITE)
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
        val attempt = AttemptId("attempt-1")

        val review =
            runBlocking {
                reviewer.review(
                    RiskReviewRequest(workspace, "claude-sonnet-5-5", "Review this.", 60_000, issueId = "default:t-1", attemptId = attempt),
                )
            }

        assertTrue(review.isSuccess, "$review")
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

    @Test
    @ResourceLock(RealSeatbelt.LOG_LOCK, mode = ResourceAccessMode.READ_WRITE)
    fun `in the agent profile the login keychain is unreadable by cat and security while security reads the agent keychain's item`() {
        val root = base.resolve("keychains").createDirectories()
        val home = root.resolve("home").createDirectories()
        val loopHome = sharedLoopHome
        val agentHome = shared
        // A stand in for the owner's login keychain, made with the test's HOME and holding one item.
        val login = home.resolve("Library/Keychains").createDirectories().resolve("login.keychain-db")
        security(home, "create-keychain", "-p", "", login.toString())
        keychains.add(login to home)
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
                    agentHome.agentNeeds(),
                    AttemptPaths(workspace = workspace, workspaceRoot = workspaceRoot, temp = temp, loopHome = loopHome),
                    paths,
                ).getOrThrow()
        val env = mapOf("HOME" to agentHome.root.toString(), "PATH" to SYSTEM_PATH, "USER" to user, "TMPDIR" to temp.toString())

        fun probe(script: String): Probe {
            val wrapped = sandbox.wrap(SandboxCommand(listOf("/bin/sh", "-c", script), workspace, env), profile)
            try {
                val builder = ProcessBuilder(wrapped.argv).directory(workspace.toFile()).redirectErrorStream(true)
                builder.environment().clear()
                builder.environment().putAll(wrapped.environment)
                val process = builder.redirectInput(ProcessBuilder.Redirect.from(java.io.File("/dev/null"))).start()
                val output = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().decodeToString() }
                if (!process.waitFor(PROBE_SECONDS, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    fail("$script did not end within $PROBE_SECONDS seconds")
                }
                return Probe(process.exitValue(), output.get(PROBE_SECONDS, TimeUnit.SECONDS), wrapped.denials())
            } finally {
                wrapped.release()
            }
        }

        val cat = probe("cat '$login' > /dev/null")
        val read = probe("/usr/bin/security find-generic-password -s loop-probe -w '$login'")
        val agent = probe("/usr/bin/security find-generic-password -s '${agentHome.service}' -w '${agentHome.keychain}'")

        assertNotEquals(0, cat.exit, "$cat")
        assertTrue(cat.denials.any { it.operation.startsWith("file-read") && it.target == login.toString() }, "$cat")
        assertNotEquals(0, read.exit, "$read")
        assertFalse("owner-secret" in read.output, "$read")
        assertTrue(read.denials.any { it.operation.startsWith("file-read") && it.target == login.toString() }, "$read")
        assertEquals(0, agent.exit, "$agent")
        assertEquals(STAND_IN_LOGIN, agent.output.trim(), "$agent")
    }

    @Test
    @ResourceLock(RealSeatbelt.LOG_LOCK, mode = ResourceAccessMode.READ_WRITE)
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
        // Excluded from Time Machine: the real tmutil runs in the case of its own below.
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
        agentHome.unlock(AgentHomeSecurity(agentHome, mapOf("USER" to user))).getOrThrow()
        assertEquals(
            STAND_IN_LOGIN,
            security(agentHome.root, "find-generic-password", "-s", agentHome.service, "-w", agentHome.keychain.toString()).trim(),
        )
        assertEquals(ownerKeychains, ownerKeychainDomain(), "the setup changed the owner's search list or default keychain")
    }

    @Test
    @ResourceLock(RealSeatbelt.LOG_LOCK, mode = ResourceAccessMode.READ_WRITE)
    fun `loop run refuses Claude Code in the sandbox while the agent keychain holds no login, naming the sign in, reading no value`() {
        val root = base.resolve("refusal").createDirectories()
        val fixture = LoopFixture(root)
        // A stand in agent keychain with no login item, made by security with the agent home as HOME.
        val agentHome = ClaudeAgentHome.of(fixture.loopHome)
        agentHome.keychains.createDirectories()
        security(agentHome.root, "create-keychain", "-p", "", agentHome.keychain.toString())
        keychains.add(agentHome.keychain to agentHome.root)
        val claude = executable(root.resolve("claude-bin/claude"), "#!/bin/sh\necho started > '${root.resolve("started")}'\n")
        fixture.workflow.writeText(claudeWorkflow(claude))
        fixture.issue("t-1")
        TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)
        val workflow = workflowLoader(hostEnv(fixture.homeDir, fixture.loopHome, root), root).load(fixture.workflow).getOrThrow()
        val calls = ConcurrentLinkedQueue<List<String>>()
        val recording =
            ClaudeAgentHome.SecurityCommand { args ->
                calls.add(args)
                AgentHomeSecurity(agentHome, mapOf("USER" to user)).run(args)
            }

        val refusal = claudeCodeLoginRefusal(workflow, fixture.loopHome, mapOf("USER" to user), recording)
        val result =
            LoopCommand(
                host(fixture, root.resolve("tmp").createDirectories()),
            ).test(listOf("run", fixture.workflow.toString(), "--once"))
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
        val signedIn = claudeCodeLoginRefusal(workflow, fixture.loopHome, mapOf("USER" to user), recording)

        assertContains(refusal.orEmpty(), ClaudeAgentHome.SIGN_IN_COMMAND)
        assertNotEquals(0, result.statusCode, result.output)
        assertContains(result.stderr + result.output, ClaudeAgentHome.SIGN_IN_COMMAND)
        assertFalse(root.resolve("started").exists(), "Claude Code started with no login")
        assertEquals("todo", fixture.stateOf("t-1"))
        assertNull(signedIn, "the refusal stands with a login item")
        assertTrue(calls.any { it.first() == "find-generic-password" }, "$calls")
        assertTrue(calls.none { "-w" in it || "-g" in it }, "a login value was read: $calls")
    }

    @Test
    @ResourceLock(RealSeatbelt.LOG_LOCK, mode = ResourceAccessMode.READ_WRITE)
    fun `the sign in command rewrites the config first, then runs claude auth login in the agent home, the owner's home unreadable`() {
        val root = base.resolve("sign-in").createDirectories()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val agentHome = ClaudeAgentHome.of(loopHome)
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
        val record = agentHome.configDir.resolve("debug/sign-in.txt")
        val claude =
            executable(
                root.resolve("bin/claude"),
                """
                |#!/bin/sh
                |mkdir -p "${'$'}CLAUDE_CONFIG_DIR/debug"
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
        keychains.add(agentHome.keychain to agentHome.root)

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
        assertTrue(agentHome.keychain.exists(), "the sign in made no agent keychain")
        assertEquals(listOf(agentHome.root), excluded.toList(), "the sign in did not exclude the agent home from Time Machine")
        assertEquals(ownerKeychains, ownerKeychainDomain(), "the sign in changed the owner's search list or default keychain")
    }

    @Test
    fun `the agent home is excluded from Time Machine with tmutil`() {
        val agentHome = ClaudeAgentHome.of(base.resolve("time-machine/loop-home"))
        agentHome.root.createDirectories()

        agentHome.excludeFromBackup().getOrThrow()

        assertContains(host("/usr/bin/tmutil", "isexcluded", agentHome.root.toString()), "[Excluded]")
    }

    /** A folder of the owner's only, mode 0700, as the broker wants its folder. */
    private fun folder(path: Path): Path {
        Files.createDirectory(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        return path
    }

    /**
     * Claude Code's agent home under [loopHome], set up as the sign in command sets it up, its keychain holding a stand
     * in login item. Not excluded from Time Machine: `tmutil addexclusion` takes about 11 seconds, and a case of its own
     * checks the exclusion.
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

    /** Runs `security` with [home] as `HOME`, so whatever it keeps goes to that home, never the owner's. */
    private fun security(
        home: Path,
        vararg args: String,
    ): String = host("/usr/bin/security", *args, env = mapOf("HOME" to home.toString()))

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

        /** The value of every stand in login item, never Claude Code's. */
        val STAND_IN_LOGIN = "stand-in-login-" + UUID.randomUUID()
    }
}
