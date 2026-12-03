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
import loop.api.RunId
import loop.api.RunnerEvent
import loop.api.SandboxDenial
import loop.runner.process.ProcessGroupLauncher
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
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
        sandbox: FakeRunnerSandbox,
        prepareHome: (ClaudeAgentHome) -> Result<Unit> = { Result.success(Unit) },
    ) = ClaudeCodeRunner(
        ClaudeCodeSettings(command = claude.script.toString(), strictMcp = false),
        hostEnv = host,
        allowedEnvNames = emptySet(),
        launchProcess = ProcessGroupLauncher()::launch,
        sandbox = ClaudeSandbox(sandbox, host, prepareHome),
    )

    private fun run(runner: ClaudeCodeRunner): List<RunnerEvent> =
        runBlocking { withTimeout(20.seconds) { runner.run(context(), "Work on t-1").toList() } }

    private fun context() =
        AttemptContext(
            runId = RunId("run-1"),
            projectId = ProjectId("project-1"),
            issue = Issue("t-1", "t-1", "Claude", "todo", null, listOf("ready-for-agent"), emptyList(), null, null),
            attemptId = AttemptId("attempt-1"),
            workspace = workspace,
            env = emptyMap(),
        )

    @Test
    fun `the process starts wrapped in the agent home with its own temporary folder, the owner's tool homes and a strict MCP config`() {
        val claude = FakeClaude(root.resolve("claude").createDirectories())
        val sandbox = FakeRunnerSandbox(loopHome)

        val events = run(runner(claude, sandbox))

        assertIs<RunnerEvent.TurnCompleted>(events.last(), "$events")
        val process = sandbox.processes.single()
        assertEquals(home.agentNeeds(), process.needs)
        assertEquals(
            listOf("settings.json"),
            process.files.map {
                it.fileName.toString()
            },
            "the generated settings, no MCP config without the launcher",
        )
        val env =
            claude.record
                .resolve("env")
                .readLines()
                .associate { it.substringBefore("=") to it.substringAfter("=") }
        assertEquals(home.root.toString(), env["HOME"])
        assertEquals(home.configDir.toString(), env["CLAUDE_CONFIG_DIR"])
        assertEquals(process.temp.toString(), env["CLAUDE_CODE_TMPDIR"])
        assertEquals(process.temp.toString(), env["TMPDIR"])
        assertEquals("1", env["CLAUDE_CODE_DISABLE_AUTO_MEMORY"])
        assertEquals(ownerHome.resolve(".gradle").toString(), env["GRADLE_USER_HOME"])
        assertEquals(ownerHome.resolve(".gitconfig").toString(), env["GIT_CONFIG_GLOBAL"])
        assertTrue("--strict-mcp-config" in claude.record.resolve("argv").readLines(), "strict MCP config in the sandbox")
        assertEquals(
            workspace,
            sandbox.sandbox.wrapped
                .single()
                .command.cwd,
        )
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
    fun `a keychain that cannot be unlocked fails the turn as runner unavailable naming the sign in command, nothing started`() {
        val claude = FakeClaude(root.resolve("claude").createDirectories())
        val sandbox = FakeRunnerSandbox(loopHome)

        val events = run(runner(claude, sandbox) { Result.failure(IllegalStateException("no keychain")) })

        val failed = assertIs<RunnerEvent.TurnFailed>(events.last())
        assertEquals(RunnerEvent.TurnFailed.Category.RunnerUnavailable, failed.category)
        assertTrue(ClaudeSandbox.SIGN_IN_COMMAND in failed.reason, failed.reason)
        assertTrue(sandbox.sandbox.wrapped.isEmpty(), "nothing started")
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
        for (needs in listOf(home.agentNeeds(), home.reviewerNeeds())) {
            assertEquals(listOf("api.anthropic.com", "platform.claude.com"), needs.hosts)
        }
    }
}
