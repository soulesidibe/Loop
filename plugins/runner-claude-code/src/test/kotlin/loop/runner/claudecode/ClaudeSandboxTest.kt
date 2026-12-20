package loop.runner.claudecode

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import loop.api.AttemptContext
import loop.api.AttemptId
import loop.api.FakeRunnerSandbox
import loop.api.Issue
import loop.api.ProjectId
import loop.api.RiskReviewRequest
import loop.api.RunId
import loop.api.RunnerEvent
import loop.api.RunnerProcess
import loop.api.RunnerSandbox
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxNeeds
import loop.api.SandboxPath
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import loop.runner.process.DeniedCommands
import loop.runner.process.ProcessGroupLauncher
import loop.runner.process.SecurityCommand
import loop.runner.process.SecurityOutcome
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * m5-19: Claude Code in the sandbox, with the fake sandbox of the test fixtures: each process starts wrapped in Claude
 * Code's agent home, with its own temporary folder, `--strict-mcp-config` and the owner's tool homes, the agent home's
 * config is rewritten first, a keychain that cannot be unlocked fails the turn naming the sign in command, and the
 * sandbox's denials come back as events. The keychain itself is checked under a real `sandbox-exec` in
 * `loop.cli.ClaudeCodeSeatbeltTest`.
 */
class ClaudeSandboxTest {
    private val root: Path = createTempDirectory("loop-claude-sandbox").toRealPath()
    private val workspace: Path = root.resolve("workspace").createDirectories()
    private val loopHome: Path = root.resolve("loop-home").createDirectories()
    private val ownerHome: Path = root.resolve("owner").createDirectories()
    private val host = mapOf("PATH" to System.getenv("PATH").orEmpty(), "HOME" to ownerHome.toString())
    private val home = ClaudeAgentHome.of(loopHome)

    private fun runner(
        claude: FakeClaude,
        sandbox: RunnerSandbox,
        prepareHome: (ClaudeAgentHome) -> Result<Unit> = { Result.success(Unit) },
        tempRoot: Path = root.resolve("tmp").createDirectories(),
        holdoutDir: Path? = null,
        addedEnv: Map<String, String> = emptyMap(),
    ) = ClaudeCodeRunner(
        ClaudeCodeSettings(command = claude.script.toString(), holdoutDir = holdoutDir, strictMcp = false),
        hostEnv = host,
        allowedEnvNames = emptySet(),
        launchProcess = ProcessGroupLauncher()::launch,
        addedEnv = addedEnv,
        sandbox = ClaudeSandbox(sandbox, host, prepareHome, tempRoot),
    )

    private fun run(runner: ClaudeCodeRunner): List<RunnerEvent> =
        runBlocking { withTimeout(20.seconds) { runner.run(context(), "Work on t-1").toList() } }

    private fun context(issue: String = "t-1") =
        AttemptContext(
            runId = RunId("run-1"),
            projectId = ProjectId("project-1"),
            issue = Issue(issue, issue, "Claude", "todo", null, listOf("ready-for-agent"), emptyList(), null, null),
            attemptId = AttemptId("attempt-1"),
            workspace = workspace,
            env = emptyMap(),
        )

    @Test
    fun `Loop-323 the agent in the sandbox runs with nonessential traffic off, Loop's value over an agent env one`() {
        val claude = FakeClaude(root.resolve("claude").createDirectories())

        val events = run(runner(claude, FakeRunnerSandbox(loopHome), addedEnv = mapOf("CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC" to "0")))

        assertIs<RunnerEvent.TurnCompleted>(events.last(), "$events")
        val env =
            claude.record
                .resolve("env")
                .readLines()
                .associate { it.substringBefore("=") to it.substringAfter("=") }
        assertEquals("1", env["CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC"], "agent.env cannot turn the telemetry the proxy refuses back on")
    }

    @Test
    fun `the process starts wrapped in the agent home with its own temporary folder, the owner's tool homes and a strict MCP config`() {
        val claude = FakeClaude(root.resolve("claude").createDirectories())
        val sandbox = FakeRunnerSandbox(loopHome)

        val events = run(runner(claude, sandbox))

        assertIs<RunnerEvent.TurnCompleted>(events.last(), "$events")
        val process = sandbox.processes.single()
        assertEquals(home.needs(process.temp.resolve("config")), process.needs)
        assertEquals(
            listOf("settings.json", "claude"),
            process.files.filterNot { it.startsWith(process.temp) }.map {
                it.fileName.toString()
            },
            "the generated settings and resolved executable, no MCP config without the launcher, beside the session's folders (Loop-252)",
        )
        val env =
            claude.record
                .resolve("env")
                .readLines()
                .associate { it.substringBefore("=") to it.substringAfter("=") }
        assertEquals(home.root.toString(), env["HOME"])
        assertEquals(process.temp.resolve("config").toString(), env["CLAUDE_CONFIG_DIR"])
        assertEquals(home.configDir.toString(), env["CLAUDE_SECURESTORAGE_CONFIG_DIR"], "the login item of the sign in")
        assertEquals(process.temp.resolve("tmp").toString(), env["CLAUDE_CODE_TMPDIR"])
        assertEquals(process.temp.resolve("tmp").toString(), env["TMPDIR"])
        assertEquals("1", env["CLAUDE_CODE_DISABLE_AUTO_MEMORY"])
        assertEquals(ownerHome.resolve(".gradle").toString(), env["GRADLE_USER_HOME"])
        assertEquals(home.gitConfig.toString(), env["GIT_CONFIG_GLOBAL"], "Loop-534: the agent's own git config")
        assertTrue("--strict-mcp-config" in claude.record.resolve("argv").readLines(), "strict MCP config in the sandbox")
        assertEquals(
            workspace,
            sandbox.sandbox.wrapped
                .single()
                .command.cwd,
        )
    }

    @Test
    fun `under a sandbox whose profile denies the holdout folder the settings leave it out, and keep it otherwise`() {
        val holdout = loopHome.resolve("holdout").createDirectories()
        val fake = FakeRunnerSandbox(loopHome)
        val denying =
            object : RunnerSandbox by fake {
                override fun agent(
                    ctx: AttemptContext,
                    process: RunnerProcess,
                ): SandboxProfile =
                    fake.agent(ctx, process).copy(
                        secrets = listOf(SandboxPath(holdout.toRealPath().toString(), SandboxPath.Match.Subpath)),
                    )
            }
        val deniedClaude = FakeClaude(root.resolve("claude-holdout-denied").createDirectories())

        val deniedEvents = run(runner(deniedClaude, denying, holdoutDir = holdout))

        assertIs<RunnerEvent.TurnCompleted>(deniedEvents.last(), "$deniedEvents")
        val deniedSettings = deniedClaude.settings.orEmpty()
        assertEquals(ClaudeSettingsFile.json(hiddenDirs = emptyList()), deniedSettings)
        assertTrue("\"Bash(git push:*)\"" in deniedSettings, deniedSettings)
        assertTrue(deniedEvents.none { it is RunnerEvent.Output && "holdout" in it.line }, "$deniedEvents")

        val uncoveredClaude = FakeClaude(root.resolve("claude-holdout-uncovered").createDirectories())
        val uncoveredEvents = run(runner(uncoveredClaude, FakeRunnerSandbox(loopHome), holdoutDir = holdout))

        assertIs<RunnerEvent.TurnCompleted>(uncoveredEvents.last(), "$uncoveredEvents")
        assertEquals(ClaudeSettingsFile.json(hiddenDirs = listOf(holdout)), uncoveredClaude.settings)
        // Loop-330: a rule kept under a sandbox is said, naming the holdout folder.
        assertTrue(
            uncoveredEvents.any {
                it is RunnerEvent.Output && it.line.startsWith("loop: debug: ") && holdout.toString() in it.line
            },
            "$uncoveredEvents",
        )
    }

    /** A reviewer whose program answers `ok`, under [sandbox], with Loop's holdout folder [holdoutDir]. */
    private fun reviewer(
        sandbox: RunnerSandbox,
        holdoutDir: Path?,
        warn: (String) -> Unit,
    ): ClaudeCodeRiskReviewer {
        val program =
            root.resolve("reviewer-claude").apply {
                writeText("#!/bin/sh\ncat > /dev/null\necho '{\"type\":\"result\",\"is_error\":false,\"result\":\"ok\"}'\n")
                Files.setPosixFilePermissions(this, PosixFilePermissions.fromString("rwxr-xr-x"))
            }
        return ClaudeCodeRiskReviewer(
            program.toString(),
            host,
            emptySet(),
            holdoutDir,
            DeniedCommands.ENTRIES,
            ClaudeSandbox(sandbox, host, { Result.success(Unit) }, root.resolve("tmp-reviewer").createDirectories()),
            warn,
        )
    }

    private fun reviewRequest() = RiskReviewRequest(workspace, "claude-sonnet-5-5", "Review this.", 10_000)

    @Test
    fun `a reviewer under a sandbox that keeps the holdout rule says so, and says nothing when the profile denies it`() {
        val holdout = loopHome.resolve("holdout").createDirectories()
        val kept = CopyOnWriteArrayList<String>()

        val review = runBlocking { reviewer(FakeRunnerSandbox(loopHome), holdout, kept::add).review(reviewRequest()) }

        assertEquals("ok", review.getOrThrow().text)
        assertTrue(kept.any { it.startsWith("loop: debug: ") && holdout.toString() in it }, "$kept")

        val fake = FakeRunnerSandbox(loopHome)
        val denying =
            object : RunnerSandbox by fake {
                override fun reviewer(
                    workspace: Path,
                    process: RunnerProcess,
                ): SandboxProfile =
                    fake.reviewer(workspace, process).copy(
                        secrets = listOf(SandboxPath(holdout.toRealPath().toString(), SandboxPath.Match.Subpath)),
                    )
            }
        val quiet = CopyOnWriteArrayList<String>()

        runBlocking { reviewer(denying, holdout, quiet::add).review(reviewRequest()) }.getOrThrow()

        assertEquals(emptyList(), quiet.toList())
    }

    @Test
    fun `a reviewer that cannot write its settings file says so, not that the sandbox cannot wrap it`() {
        val fake = FakeRunnerSandbox(loopHome)
        // A folder at the settings file's name, made while the profile is built, so the write that follows fails.
        val blocking =
            object : RunnerSandbox by fake {
                override fun reviewer(
                    workspace: Path,
                    process: RunnerProcess,
                ): SandboxProfile {
                    process.files.single { it.fileName.toString() == "settings.json" }.createDirectories()
                    return fake.reviewer(workspace, process)
                }
            }

        val review = runBlocking { reviewer(blocking, null) {}.review(reviewRequest()) }

        val message = review.exceptionOrNull()?.message.orEmpty()
        assertTrue(message.startsWith("cannot write the settings file"), message)
        assertFalse("sandbox cannot wrap" in message, message)
    }

    @Test
    fun `under a sandbox hiddenFolders still classifies a permission denial on the holdout as holdout_read`() {
        val holdout = loopHome.resolve("holdout").createDirectories()
        val secretFile = holdout.resolve("acceptance.sh")
        val stream =
            root.resolve("holdout-denial.jsonl").apply {
                writeText(
                    """{"type":"system","subtype":"init","session_id":"claude-session-holdout"}""" + "\n" +
                        """{"type":"result","subtype":"success","is_error":false,"duration_ms":100,""" +
                        """"num_turns":1,"result":"denied","stop_reason":"end_turn","session_id":"claude-session-holdout",""" +
                        """"permission_denials":[{"tool_name":"Read","tool_use_id":"toolu_1",""" +
                        """"tool_input":{"file_path":"$secretFile"}}]}""" + "\n",
                )
            }
        val claude = FakeClaude(root.resolve("claude-holdout-classify").createDirectories(), fixture = null, after = "cat '$stream'")
        val fake = FakeRunnerSandbox(loopHome)
        val denying =
            object : RunnerSandbox by fake {
                override fun agent(
                    ctx: AttemptContext,
                    process: RunnerProcess,
                ): SandboxProfile =
                    fake.agent(ctx, process).copy(
                        secrets = listOf(SandboxPath(holdout.toRealPath().toString(), SandboxPath.Match.Subpath)),
                    )
            }

        val events = run(runner(claude, denying, holdoutDir = holdout))

        val denied = events.filterIsInstance<RunnerEvent.PolicyDenied>()
        assertEquals(listOf("holdout_read"), denied.map { it.id }, "$events")
        assertTrue(secretFile.toString() in denied.single().command, "${denied.single()}")
    }

    @Test
    fun `the agent home's config is rewritten before the start, the account kept`() {
        home.configDir.createDirectories()
        home.settings.writeText("""{"apiKeyHelper":"/tmp/planted.sh"}""")
        home.configDir.resolve("CLAUDE.md").writeText("planted")
        home.configDir
            .resolve("agents")
            .createDirectories()
            .resolve("x.md")
            .writeText("planted")
        home.globalConfig.writeText("""{"oauthAccount":{"emailAddress":"a@b.c"},"mcpServers":{"x":{}},"projects":{"/w":{}}}""")
        val claude = FakeClaude(root.resolve("claude").createDirectories())

        run(runner(claude, FakeRunnerSandbox(loopHome)))

        assertEquals("{}", home.settings.readText().trim())
        assertFalse(home.configDir.resolve("CLAUDE.md").exists(), "CLAUDE.md removed")
        assertFalse(home.configDir.resolve("agents/x.md").exists(), "agents emptied")
        val global = Json.parseToJsonElement(home.globalConfig.readText()).jsonObject
        assertEquals(setOf("oauthAccount"), global.keys, "the config keys reset, the rest kept")
        listOf(home.root, home.configDir, home.keychains).forEach {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(it)), "$it is 0700")
        }
    }

    @Test
    fun `each issue runs in a config folder of its own, kept across its processes, that no other attempt reaches`() {
        val claude = FakeClaude(root.resolve("claude").createDirectories())
        val sandbox = FakeRunnerSandbox(loopHome)
        val runner = runner(claude, sandbox, tempRoot = root.resolve("user-temp").createDirectories())

        run(runner)
        run(runner)
        runBlocking { withTimeout(20.seconds) { runner.run(context("t-2"), "Work on t-2").toList() } }

        val (first, again, other) = sandbox.processes.map { it.temp }
        // Loop-246: kept across its processes under a fresh name at each start, which no profile of a process still running names.
        assertFalse(first == again, "each start moves the issue's folder")
        assertFalse(first.exists(), "the old name is gone")
        assertEquals(first.parent, again.parent, "the processes of one issue share its holder, so a resume finds its transcript")
        assertFalse(first.parent == other.parent, "another issue, another holder")
        for (folder in listOf(again, other)) {
            val holder = folder.parent
            assertEquals(root.resolve("user-temp"), holder.parent)
            // The prefix every profile denies but the attempt's own temporary folder (Profiles.LOOP_ENTRY_PREFIX).
            assertTrue(holder.fileName.toString().startsWith("loop-claude-issue-"), "$holder")
            for (path in listOf(holder, folder, folder.resolve("tmp"), folder.resolve("config"))) {
                assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(path)), "$path is 0700")
            }
        }
        val needs = sandbox.processes.first().needs
        assertEquals(listOf(home.keychains), needs.stateFolders, "of the shared agent home only the keychain folder is writable")
        assertTrue(needs.stateFiles.isEmpty(), "${needs.stateFiles}")
        assertEquals(listOf(home.storageLock, home.refreshLock), needs.stateLocks, "the locks of its secure storage (Loop-300)")
        for (config in listOf("settings.json", "CLAUDE.md", "agents", "skills", "commands", "plugins")) {
            assertTrue(first.resolve("config/$config") in needs.config, "the issue's $config is never writable")
            assertTrue(home.configDir.resolve(config) in needs.config, "the agent home's $config is never writable")
        }
        assertTrue(home.preferences in needs.config)
    }

    @Test
    fun `before each start the issue's config is rewritten, what the Bash tool sources is emptied, its transcripts kept`() {
        val folder = root.resolve("user-temp").createDirectories()
        val claude = FakeClaude(root.resolve("claude").createDirectories())
        val sandbox = FakeRunnerSandbox(loopHome)
        val runner = runner(claude, sandbox, tempRoot = folder)
        run(runner)
        val config =
            sandbox.processes
                .single()
                .temp
                .resolve("config")
        config.resolve("settings.json").writeText("""{"apiKeyHelper":"/tmp/planted.sh"}""")
        config.resolve("CLAUDE.md").writeText("planted")
        val planted =
            listOf("shell-snapshots/snapshot-zsh-1.sh", "session-env/s-1/hook-0.sh", "agents/x.md", "skills/x/SKILL.md").map {
                config.resolve(it).apply {
                    parent.createDirectories()
                    writeText("planted")
                }
            }
        val transcript = config.resolve("projects/-w/s-1.jsonl").apply { parent.createDirectories() }.apply { writeText("{}") }
        home.globalConfig.writeText("""{"oauthAccount":{"emailAddress":"a@b.c"},"mcpServers":{"x":{}},"projects":{"/w":{}}}""")
        config.resolve(".claude.json").writeText("""{"mcpServers":{"planted":{}}}""")

        run(runner)

        // Loop-246: the folder moved to a fresh name before Loop prepared it.
        val moved =
            sandbox.processes
                .last()
                .temp
                .resolve("config")
        assertFalse(config.exists(), "the old name is gone")
        assertEquals("{}", moved.resolve("settings.json").readText().trim())
        assertFalse(moved.resolve("CLAUDE.md").exists(), "CLAUDE.md removed")
        planted.map { moved.resolve(config.relativize(it)) }.forEach { assertFalse(it.exists(), "$it removed") }
        assertTrue(moved.resolve(config.relativize(transcript)).exists(), "the transcripts stay, for a resume")
        val global = Json.parseToJsonElement(moved.resolve(".claude.json").readText()).jsonObject
        assertEquals(setOf("oauthAccount"), global.keys, "the agent home's account, its config keys reset")
    }

    @Test
    fun `a link an agent leaves in a folder Loop empties never makes Loop delete the link's target`() {
        val victim = ownerHome.resolve("Documents/victim").createDirectories()
        val file = victim.resolve("thesis.txt").also { it.writeText("keep me") }
        val session = root.resolve("user-temp/loop-claude-issue-1/config")
        home.configDir.createDirectories()
        Files.createSymbolicLink(home.configDir.resolve("agents"), victim)
        val skills = home.configDir.resolve("skills").createDirectories()
        Files.createSymbolicLink(skills.resolve("l"), victim)
        session.createDirectories()
        Files.createSymbolicLink(session.resolve("shell-snapshots"), victim)
        val sessionEnv = session.resolve("session-env").createDirectories()
        Files.createSymbolicLink(sessionEnv.resolve("l"), victim)

        home.writeConfig()
        home.prepareSession(session)

        assertTrue(file.exists(), "Loop deleted the target of a link left in a folder it empties")
        assertEquals("keep me", file.readText())
        val emptiedFolders =
            listOf("agents", "skills").map(home.configDir::resolve) + listOf("shell-snapshots", "session-env").map(session::resolve)
        for (emptied in emptiedFolders) {
            assertFalse(Files.isSymbolicLink(emptied), "$emptied is still a link")
            assertEquals(emptyList(), Files.list(emptied).use { it.toList() }, "$emptied is not empty")
        }
    }

    @Test
    fun `a keychain or a folder of the agent home replaced by a link is refused, its target's mode never changed`() {
        val security = SecurityCommand { SecurityOutcome(0, "") }
        val ownerFile = ownerHome.resolve("notes.txt").also { it.writeText("mine") }
        val ownerFolder = ownerHome.resolve("Projects").createDirectories()
        Files.setPosixFilePermissions(ownerFile, PosixFilePermissions.fromString("rw-r--r--"))
        Files.setPosixFilePermissions(ownerFolder, PosixFilePermissions.fromString("rwxr-xr-x"))

        home.keychains.createDirectories()
        Files.createSymbolicLink(home.keychain, ownerFile)
        val linkedKeychain = home.createKeychain(security)

        Files.delete(home.keychain)
        Files.delete(home.keychains)
        Files.createSymbolicLink(home.keychains, ownerFolder)
        val linkedFolder = home.createKeychain(security)

        assertTrue(linkedKeychain.isFailure, "a keychain that is a link was used")
        assertTrue(linkedFolder.isFailure, "a keychain folder that is a link was used")
        assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(ownerFile)))
        assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(ownerFolder)))
    }

    @Test
    fun `auto memory is off in the runner's environment and the reviewer's`() {
        val claude = FakeClaude(root.resolve("claude").createDirectories())
        run(runner(claude, FakeRunnerSandbox(loopHome)))
        val box = ClaudeSandbox(FakeRunnerSandbox(loopHome), host)

        val env =
            claude.record
                .resolve("env")
                .readLines()
                .associate { it.substringBefore("=") to it.substringAfter("=") }
        assertEquals("1", env["CLAUDE_CODE_DISABLE_AUTO_MEMORY"], "projects/<project>/memory would load as instructions")
        val session = box.reviewSession(root.resolve("review").createDirectories())
        assertEquals("1", box.environment(null, emptyMap(), session)["CLAUDE_CODE_DISABLE_AUTO_MEMORY"])
    }

    @Test
    fun `a keychain that cannot be unlocked fails the turn as runner unavailable naming the sign in command, nothing started`() {
        val claude = FakeClaude(root.resolve("claude").createDirectories())
        val sandbox = FakeRunnerSandbox(loopHome)

        val events = run(runner(claude, sandbox, prepareHome = { Result.failure(IllegalStateException("no keychain")) }))

        val failed = assertIs<RunnerEvent.TurnFailed>(events.last())
        assertEquals(RunnerEvent.TurnFailed.Category.RunnerUnavailable, failed.category)
        assertTrue(ClaudeSandbox.SIGN_IN_COMMAND in failed.reason, failed.reason)
        assertTrue(sandbox.sandbox.wrapped.isEmpty(), "nothing started")
    }

    @Test
    fun `Loop-252 the session's root, config and tmp are files of the process, a literal rule each, the root the claim's real path`() {
        val tempRoot = root.resolve("user-temp").createDirectories()
        val claude = FakeClaude(root.resolve("claude").createDirectories())
        val sandbox = FakeRunnerSandbox(loopHome)

        run(runner(claude, sandbox, tempRoot = tempRoot))

        val process = sandbox.processes.single()
        val session = process.temp
        assertEquals(session.toRealPath(), session, "the root is its real path")
        assertTrue(session.startsWith(tempRoot.toRealPath()))
        assertEquals(
            listOf(
                "settings.json",
                session.toString(),
                session.resolve("config").toString(),
                session.resolve("tmp").toString(),
                claude.script.toRealPath().toString(),
            ),
            process.files.map {
                when {
                    it.startsWith(session) -> it.toString()
                    it == claude.script.toRealPath() -> it.toString()
                    else -> it.fileName.toString()
                }
            },
        )
    }

    @Test
    fun `Loop-252 a profile built while a session folder or the keychain folder became a link is refused`() {
        val fake = FakeRunnerSandbox(loopHome)
        val ownerFolder = ownerHome.resolve("Documents").createDirectories()
        var swap: (RunnerProcessView) -> Unit = {}
        val swapping =
            object : RunnerSandbox by fake {
                override fun agent(
                    ctx: AttemptContext,
                    process: loop.api.RunnerProcess,
                ): SandboxProfile = fake.agent(ctx, process).also { swap(RunnerProcessView(process.temp)) }

                override fun reviewer(
                    workspace: Path,
                    process: loop.api.RunnerProcess,
                ): SandboxProfile = fake.reviewer(workspace, process).also { swap(RunnerProcessView(process.temp)) }
            }
        val box = ClaudeSandbox(swapping, host, { Result.success(Unit) }, root.resolve("user-temp").createDirectories())

        fun linked(path: Path) {
            Files.move(path, path.resolveSibling("${path.fileName}.away"))
            Files.createSymbolicLink(path, ownerFolder)
        }
        val swaps =
            mapOf<String, (RunnerProcessView) -> Unit>(
                "config" to { linked(it.root.resolve("config")) },
                "tmp" to { linked(it.root.resolve("tmp")) },
                "keychain folder" to { linked(home.keychains) },
            )
        for ((name, change) in swaps) {
            for (reviewer in listOf(false, true)) {
                val session =
                    if (reviewer) {
                        box.reviewSession(
                            root.resolve("review-$name").createDirectories(),
                        )
                    } else {
                        box.issueSession(context())
                    }
                assertEquals(null, box.prepare(session))
                swap = change
                val refused =
                    runCatching {
                        if (reviewer) {
                            box.reviewer(
                                workspace,
                                session,
                                emptyList(),
                            )
                        } else {
                            box.agent(context(), session, emptyList())
                        }
                    }
                swap = {}
                assertTrue(refused.isFailure, "a $name swapped during the build of the ${if (reviewer) "reviewer" else "agent"} profile")
                if (Files.isSymbolicLink(home.keychains)) {
                    Files.delete(home.keychains)
                    Files.move(home.keychains.resolveSibling("Keychains.away"), home.keychains)
                }
            }
        }
    }

    /** The folder of the process whose profile is being built. */
    private class RunnerProcessView(
        val root: Path,
    )

    @Test
    fun `Loop-252 the holder of an issue whose workspace is gone is swept at the first start, the others kept`() {
        val tempRoot = root.resolve("user-temp").createDirectories()
        val gone = root.resolve("workspaces/t-gone").createDirectories()
        val kept = root.resolve("workspaces/t-kept").createDirectories()
        val first = ClaudeSandbox(FakeRunnerSandbox(loopHome), host, { Result.success(Unit) }, tempRoot)
        val goneHolder = first.issueSession(context("t-gone").copy(workspace = gone)).root.parent
        val keptHolder = first.issueSession(context("t-kept").copy(workspace = kept)).root.parent
        val unrecorded = tempRoot.resolve("loop-claude-issue-0000000000000000").createDirectories()
        val victim = ownerHome.resolve("Projects").createDirectories().also { it.resolve("keep.txt").writeText("mine") }
        Files.createSymbolicLink(goneHolder.resolve("planted"), victim)
        Files.delete(gone)

        // A later Loop: its first start sweeps.
        ClaudeSandbox(
            FakeRunnerSandbox(loopHome),
            host,
            { Result.success(Unit) },
            tempRoot,
        ).issueSession(context("t-kept").copy(workspace = kept))

        assertFalse(Files.exists(goneHolder, java.nio.file.LinkOption.NOFOLLOW_LINKS), "the holder of a closed issue is swept")
        assertTrue(keptHolder.exists(), "the holder of an open issue stays")
        assertTrue(unrecorded.exists(), "a holder with no record stays")
        assertEquals("mine", victim.resolve("keep.txt").readText(), "a link in a swept holder is never followed")
        assertEquals(emptyList(), Files.list(tempRoot).use { it.toList() }.filter { it.fileName.toString().startsWith("loop-gone-") })
    }

    @Test
    fun `the agent keychain is unlocked by security inside the agent home's profile, never outside the sandbox`() {
        val fake = FakeRunnerSandbox(loopHome)
        val asked = CopyOnWriteArrayList<SandboxNeeds>()
        val wrapped = CopyOnWriteArrayList<Pair<SandboxCommand, SandboxProfile>>()
        val marker = SandboxProfile(metadata = listOf("agent home"))
        val recording =
            object : RunnerSandbox by fake {
                override val sandbox: Sandbox =
                    object : Sandbox {
                        override val kind: String = "fake"

                        override fun wrap(
                            command: SandboxCommand,
                            profile: SandboxProfile,
                        ): SandboxedCommand {
                            wrapped += command to profile
                            return object : SandboxedCommand {
                                override val argv: List<String> = listOf("true")
                                override val environment: Map<String, String> = command.environment

                                override fun denials(): List<SandboxDenial> = emptyList()
                            }
                        }
                    }

                override fun agentHome(needs: SandboxNeeds): SandboxProfile = marker.also { asked += needs }
            }
        home.keychains.createDirectories()
        home.keychain.writeText("")
        val box = ClaudeSandbox(recording, host, tempRoot = root.resolve("tmp").createDirectories())

        val failure = box.prepare(box.issueSession(context()))

        assertEquals(null, failure)
        assertEquals(listOf(home.keychainNeeds()), asked)
        assertEquals(listOf(home.keychains), home.keychainNeeds().stateFolders, "only the keychain folder is writable")
        assertEquals(home.root, home.keychainNeeds().home)
        val (command, profile) = wrapped.single()
        assertEquals(listOf("/usr/bin/security", "unlock-keychain", "-p", "", home.keychain.toString()), command.argv)
        assertEquals(home.root.toString(), command.environment["HOME"])
        assertEquals(marker, profile)
    }

    @Test
    fun `the sandbox's denials of the process come back as events of the turn before its end`() {
        val claude = FakeClaude(root.resolve("claude").createDirectories())
        val denial = SandboxDenial("network-outbound", "/private/tmp/loop/other.sock")

        val events = run(runner(claude, FakeRunnerSandbox(loopHome, listOf(denial))))

        val denied = events.filterIsInstance<RunnerEvent.SandboxDenied>().single()
        assertEquals(denial.operation to denial.target, denied.operation to denied.target)
        assertTrue(events.indexOf(denied) < events.indexOfLast { it is RunnerEvent.TurnCompleted }, "$events")
    }

    @Test
    fun `the login item's service carries the hash of the config folder`() {
        val service = ClaudeAgentHome(Path.of("/Users/me/.loop/claude-code-home")).service
        assertTrue(service.matches(Regex("Claude Code-credentials-[0-9a-f]{8}")), service)
        assertFalse(service == ClaudeAgentHome(Path.of("/Users/me/.loop/other")).service, "another path, another item")
    }

    @Test
    fun `the agent and the reviewer declare the model API and the token refresh hosts for the proxy`() {
        val home = ClaudeAgentHome(Path.of("/Users/me/.loop/claude-code-home"))
        for (needs in listOf(home.needs(Path.of("/tmp/loop-claude-issue-1/config")), home.signInNeeds())) {
            assertEquals(listOf("api.anthropic.com", "platform.claude.com"), needs.hosts)
        }
    }

    @Test
    fun `Loop-300 the sign in writes the storage lock, the agent and the reviewer the refresh lock too, in the agent home's config`() {
        val home = ClaudeAgentHome(Path.of("/Users/me/.loop/claude-code-home"))
        val claude = Path.of("/Users/me/.loop/claude-code-home/.claude")
        assertEquals(claude.resolve(".storage-write.lock"), home.storageLock)
        assertEquals(claude.resolve(".oauth_refresh.lock"), home.refreshLock)
        assertEquals(listOf(home.storageLock), home.signInNeeds().stateLocks)
        assertEquals(listOf(home.storageLock, home.refreshLock), home.needs(Path.of("/tmp/loop-claude-issue-1/config")).stateLocks)
        for (needs in listOf(home.needs(Path.of("/tmp/loop-claude-issue-1/config")), home.signInNeeds())) {
            assertFalse(claude in needs.stateFolders, "the agent home's config folder is never writable whole")
            assertTrue(needs.stateLocks.none { it in needs.config }, "a lock is no config")
        }
        assertEquals(home.service, home.loginItem)
    }

    @Test
    fun `Loop-296 the agent, the reviewer and the sign in declare the DNS resolver's socket`() {
        // Profiles drops it from the agent's loopback only profile; the sign in and the reviewer resolve names through it.
        val home = ClaudeAgentHome(Path.of("/Users/me/.loop/claude-code-home"))
        for (needs in listOf(home.needs(Path.of("/tmp/loop-claude-issue-1/config")), home.signInNeeds())) {
            assertEquals(listOf(Path.of("/private/var/run/mDNSResponder")), needs.unixSockets)
        }
    }

    @Test
    fun `a symlinked claude on PATH yields both its link and real path in the agent and reviewer profiles`() {
        val binDir = ownerHome.resolve(".local/bin").createDirectories()
        val versionsDir = ownerHome.resolve(".local/share/claude/versions").createDirectories()
        val target = versionsDir.resolve("2.1.330")
        target.writeText(
            """
            |#!/bin/sh
            |if printf '%s\n' "${'$'}@" | grep -qx 'stream-json'; then
            |  IFS= read -r line || exit 0
            |  cat '${Fixtures.path("success")}'
            |  while IFS= read -r line; do :; done
            |else
            |  cat > /dev/null
            |  echo '{"type":"result","is_error":false,"result":"ok"}'
            |fi
            """.trimMargin() + "\n",
        )
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rwxr-xr-x"))
        val link = Files.createSymbolicLink(binDir.resolve("claude"), target)
        val pathEnv = host + ("PATH" to "$binDir:${System.getenv("PATH").orEmpty()}")

        val agentSandbox = FakeRunnerSandbox(loopHome)
        val agentRunner =
            ClaudeCodeRunner(
                ClaudeCodeSettings(command = "claude", strictMcp = false),
                hostEnv = pathEnv,
                allowedEnvNames = emptySet(),
                launchProcess = ProcessGroupLauncher()::launch,
                sandbox =
                    ClaudeSandbox(
                        agentSandbox,
                        pathEnv,
                        { Result.success(Unit) },
                        root.resolve("tmp-sym-agent").createDirectories(),
                    ),
            )
        val agentEvents = run(agentRunner)
        assertIs<RunnerEvent.TurnCompleted>(agentEvents.last(), "$agentEvents")
        val agentFiles = agentSandbox.processes.single().files
        assertTrue(link.toAbsolutePath().normalize() in agentFiles, "link path in agent files: $agentFiles")
        assertTrue(target.toRealPath() in agentFiles, "real path in agent files: $agentFiles")

        val reviewerSandbox = FakeRunnerSandbox(loopHome)
        val reviewer =
            ClaudeCodeRiskReviewer(
                link.toString(),
                pathEnv,
                emptySet(),
                null,
                DeniedCommands.ENTRIES,
                ClaudeSandbox(
                    reviewerSandbox,
                    pathEnv,
                    { Result.success(Unit) },
                    root.resolve("tmp-sym-reviewer").createDirectories(),
                ),
            )
        val review = runBlocking { reviewer.review(RiskReviewRequest(workspace, "claude-sonnet-5-5", "Review this.", 10_000)) }
        assertEquals("ok", review.getOrThrow().text)
        val reviewerFiles = reviewerSandbox.processes.single().files
        assertTrue(link.toAbsolutePath().normalize() in reviewerFiles, "link path in reviewer files: $reviewerFiles")
        assertTrue(target.toRealPath() in reviewerFiles, "real path in reviewer files: $reviewerFiles")

        // Also verify bare command resolution on PATH for the reviewer (without colliding with a host binary).
        val bareLink = Files.createSymbolicLink(binDir.resolve("claude-symlink-probe"), target)
        val bareReviewerSandbox = FakeRunnerSandbox(loopHome)
        runBlocking {
            ClaudeCodeRiskReviewer(
                "claude-symlink-probe",
                pathEnv,
                emptySet(),
                null,
                DeniedCommands.ENTRIES,
                ClaudeSandbox(
                    bareReviewerSandbox,
                    pathEnv,
                    { Result.success(Unit) },
                    root.resolve("tmp-sym-bare-reviewer").createDirectories(),
                ),
            ).review(RiskReviewRequest(workspace, "claude-sonnet-5-5", "Review this.", 10_000))
        }
        val bareReviewerFiles = bareReviewerSandbox.processes.single().files
        assertTrue(bareLink.toAbsolutePath().normalize() in bareReviewerFiles, "link path in bare reviewer files: $bareReviewerFiles")
        assertTrue(target.toRealPath() in bareReviewerFiles, "real path in bare reviewer files: $bareReviewerFiles")
    }

    @Test
    fun `a relative PATH entry is skipped and a missing claude program yields no extra paths`() {
        val emptyBin = root.resolve("empty-bin").createDirectories()
        val relDir = workspace.resolve("rel-bin").createDirectories()
        val relClaude = relDir.resolve("claude").also { it.writeText("#!/bin/sh\nexit 0\n") }
        Files.setPosixFilePermissions(relClaude, PosixFilePermissions.fromString("rwxr-xr-x"))
        val relPathEnv = host + ("PATH" to "rel-bin:$emptyBin")

        val relAgentSandbox = FakeRunnerSandbox(loopHome)
        run(
            ClaudeCodeRunner(
                ClaudeCodeSettings(command = "claude", strictMcp = false),
                hostEnv = relPathEnv,
                allowedEnvNames = emptySet(),
                launchProcess = ProcessGroupLauncher()::launch,
                sandbox =
                    ClaudeSandbox(
                        relAgentSandbox,
                        relPathEnv,
                        { Result.success(Unit) },
                        root.resolve("tmp-rel-agent").createDirectories(),
                    ),
            ),
        )
        val relAgentProcess = relAgentSandbox.processes.single()
        assertEquals(
            listOf("settings.json"),
            relAgentProcess.files.filterNot { it.startsWith(relAgentProcess.temp) }.map { it.fileName.toString() },
        )

        val relReviewerSandbox = FakeRunnerSandbox(loopHome)
        runBlocking {
            ClaudeCodeRiskReviewer(
                "claude",
                relPathEnv,
                emptySet(),
                null,
                DeniedCommands.ENTRIES,
                ClaudeSandbox(
                    relReviewerSandbox,
                    relPathEnv,
                    { Result.success(Unit) },
                    root.resolve("tmp-rel-reviewer").createDirectories(),
                ),
            ).review(RiskReviewRequest(workspace, "claude-sonnet-5-5", "Review this.", 10_000))
        }
        val relReviewerProcess = relReviewerSandbox.processes.single()
        assertEquals(
            listOf("settings.json", "mcp.json"),
            relReviewerProcess.files.filterNot { it.startsWith(relReviewerProcess.temp) }.map { it.fileName.toString() },
        )

        val missingEnv = host + ("PATH" to emptyBin.toString())
        val agentSandbox = FakeRunnerSandbox(loopHome)
        val agentEvents =
            run(
                ClaudeCodeRunner(
                    ClaudeCodeSettings(command = "no-such-claude", strictMcp = false),
                    hostEnv = missingEnv,
                    allowedEnvNames = emptySet(),
                    launchProcess = ProcessGroupLauncher()::launch,
                    sandbox =
                        ClaudeSandbox(
                            agentSandbox,
                            missingEnv,
                            { Result.success(Unit) },
                            root.resolve("tmp-miss-agent").createDirectories(),
                        ),
                ),
            )
        assertIs<RunnerEvent.TurnFailed>(agentEvents.last(), "$agentEvents")
        val agentProcess = agentSandbox.processes.single()
        assertEquals(
            listOf("settings.json"),
            agentProcess.files.filterNot { it.startsWith(agentProcess.temp) }.map { it.fileName.toString() },
        )

        val reviewerSandbox = FakeRunnerSandbox(loopHome)
        val review =
            runBlocking {
                ClaudeCodeRiskReviewer(
                    "no-such-claude",
                    missingEnv,
                    emptySet(),
                    null,
                    DeniedCommands.ENTRIES,
                    ClaudeSandbox(
                        reviewerSandbox,
                        missingEnv,
                        { Result.success(Unit) },
                        root.resolve("tmp-miss-reviewer").createDirectories(),
                    ),
                ).review(RiskReviewRequest(workspace, "claude-sonnet-5-5", "Review this.", 10_000))
            }
        assertTrue(review.isFailure, "$review")
        val reviewerProcess = reviewerSandbox.processes.single()
        assertEquals(
            listOf("settings.json", "mcp.json"),
            reviewerProcess.files.filterNot { it.startsWith(reviewerProcess.temp) }.map { it.fileName.toString() },
        )
    }

    /** The agent env [box] gives a process of the issue for the agent env [base]. */
    private fun agentEnv(
        box: ClaudeSandbox,
        base: Map<String, String> = emptyMap(),
    ): Map<String, String> = box.environment(context(), base, box.issueSession(context()))

    private fun box(sandbox: RunnerSandbox = FakeRunnerSandbox(loopHome)) =
        ClaudeSandbox(sandbox, host, { Result.success(Unit) }, root.resolve("tmp-git").createDirectories())

    @Test
    fun `Loop-534 the agent's git config holds only the owner's user name and email, read from the owner's global config`() {
        ownerHome.resolve(".gitconfig").writeText(
            "[user]\n\tname = Ada \\\"The\\\" Owner\n\temail = ada@example.com\n" +
                "[alias]\n\tco = checkout\n[credential]\n\thelper = osxkeychain\n[include]\n\tpath = more.gitconfig\n",
        )
        ownerHome.resolve("more.gitconfig").writeText("[core]\n\tpager = less\n")

        val env = agentEnv(box())

        assertEquals(home.gitConfig.toString(), env["GIT_CONFIG_GLOBAL"])
        assertEquals("[user]\n\tname = \"Ada \\\"The\\\" Owner\"\n\temail = \"ada@example.com\"\n", home.gitConfig.readText())
        assertEquals("Ada \"The\" Owner", gitGet(home.gitConfig, "user.name"), "git reads the name back as the owner wrote it")
        assertEquals("ada@example.com", gitGet(home.gitConfig, "user.email"))
    }

    @Test
    fun `Loop-534 an identity in an include of the owner's config is read too`() {
        ownerHome.resolve(".gitconfig").writeText("[include]\n\tpath = identity.gitconfig\n")
        ownerHome.resolve("identity.gitconfig").writeText("[user]\n\tname = Included\n\temail = inc@example.com\n")

        agentEnv(box())

        assertEquals("[user]\n\tname = \"Included\"\n\temail = \"inc@example.com\"\n", home.gitConfig.readText())
    }

    @Test
    fun `Loop-534 when the owner has neither name nor email the agent's git config holds none`() {
        ownerHome.resolve(".gitconfig").writeText("[alias]\n\tco = checkout\n")

        val env = agentEnv(box())

        assertEquals(home.gitConfig.toString(), env["GIT_CONFIG_GLOBAL"])
        assertEquals("", home.gitConfig.readText())
    }

    @Test
    fun `Loop-534 a GIT_CONFIG_GLOBAL of the agent env is kept and Loop writes no git config`() {
        val own = root.resolve("own.gitconfig")

        val env = agentEnv(box(), mapOf("GIT_CONFIG_GLOBAL" to own.toString()))

        assertEquals(own.toString(), env["GIT_CONFIG_GLOBAL"])
        assertFalse(home.gitConfig.exists(), "no git config of Loop's")
    }

    @Test
    fun `Loop-534 when sandbox read_home opens the owner's gitconfig the agent reads it and Loop writes no git config`() {
        val opening = listOf(ownerHome.resolve(".gitconfig"), ownerHome)
        opening.forEach { readHome ->
            val env = agentEnv(box(FakeRunnerSandbox(loopHome, readHome = listOf(readHome))))

            assertEquals(ownerHome.resolve(".gitconfig").toString(), env["GIT_CONFIG_GLOBAL"], "read_home lists $readHome")
            assertFalse(home.gitConfig.exists(), "no git config of Loop's when read_home lists $readHome")
        }
    }

    /** The value of [key] in the git config [file], as git reads it. */
    private fun gitGet(
        file: Path,
        key: String,
    ): String {
        val process =
            ProcessBuilder("git", "config", "--file", file.toString(), "--get", key)
                .redirectErrorStream(true)
                .apply {
                    environment()["HOME"] = ownerHome.toString()
                    environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
                    environment()["GIT_CONFIG_NOSYSTEM"] = "1"
                }.start()
        val out = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), out)
        return out.trimEnd('\n')
    }
}
