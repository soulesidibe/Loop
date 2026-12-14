package loop.cli

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.github.ajalt.clikt.testing.test
import loop.api.AgentEnvPolicy
import loop.api.AgentRunner
import loop.api.AttemptContext
import loop.api.PluginProfile
import loop.api.ProfileKey
import loop.api.ProfileType
import loop.api.RunnerProcess
import loop.api.RunnerProvider
import loop.api.RunnerSandbox
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxNeeds
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import loop.core.secrets.KeychainSecrets
import loop.core.workflow.WorkflowFile
import loop.runner.codex.CodexAgentHome
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import java.nio.file.attribute.PosixFilePermissions.fromString as permissions

/**
 * r1-10: `loop doctor` prints the CLI, version and sign in lines of the workflow's runner, from the runner plugin's
 * [RunnerProvider.doctor] hook, on fake CLIs on the `PATH` of the agent env. Each fake logs its arguments, so a test sees
 * that only `--version` and the sign in probe ran, never a model turn.
 */
class DoctorRunnerChecksTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    private val bin: Path by lazy { root.resolve("fake-bin").createDirectories() }

    private val calls: Path by lazy { root.resolve("cli-calls.log") }

    private fun machine(): DoctorMachine =
        DoctorMachine(
            javaVersion = "25.0.1",
            javaFeature = 25,
            javaHome = root.resolve("install/runtime"),
            installHome = root.resolve("install"),
            tool = { name -> Path.of("/usr/bin/$name") },
            toolVersion = { "1.0" },
            freeBytes = { 100L * 1024 * 1024 * 1024 },
        )

    /** A fake CLI [name] in [bin]: [script] is the body of a `case "$1 $2"`, each call logged to [calls]. */
    private fun fakeCli(
        name: String,
        script: String,
    ) {
        bin.resolve(name).apply {
            writeText(
                "#!/bin/sh\n" +
                    "echo \"$name \$*\" >> \"$calls\"\n" +
                    "case \"\$1 \$2\" in\n" +
                    script.trimIndent() + "\n" +
                    "*) echo \"unexpected call\" >&2; exit 64;;\n" +
                    "esac\n",
            )
            setPosixFilePermissions(permissions("rwx------"))
        }
    }

    private fun fakeClaude(
        version: String = "2.1.330",
        loggedIn: Boolean = true,
    ) = fakeCli(
        "claude",
        """
        "--version "*) echo "$version (Claude Code)";;
        "auth status") echo '{"loggedIn": $loggedIn, "email": "owner@example.com"}'; [ $loggedIn = true ] || exit 1;;
        """,
    )

    private fun fakeCodex(loggedIn: Boolean = true) =
        fakeCli(
            "codex",
            """
            "--version "*) echo "codex-cli 0.167.0";;
            "login status") if [ $loggedIn = true ]; then echo "Logged in using ChatGPT"; else echo "Not logged in"; exit 1; fi;;
            """,
        )

    private fun workflow(
        runner: String,
        section: String,
        sandbox: String = "none",
    ) {
        fixture.workflow.writeText(
            "---\n" +
                "tracker:\n" +
                "  kind: files\n" +
                "  active_states: [todo]\n" +
                "  required_labels: [ready-for-agent]\n" +
                "workspace:\n" +
                "  root: ./workspaces\n" +
                "  git: hooks\n" +
                "sandbox:\n" +
                "  kind: $sandbox\n" +
                "runner:\n" +
                "  kind: $runner\n" +
                "runners:\n" +
                section.trimIndent().prependIndent("  ") + "\n" +
                "---\n" +
                "Work on {{ issue.identifier }}\n",
        )
    }

    private fun doctor(
        runnerSandbox: RunnerSandbox? = null,
        runners: Result<RunnerPlugins>? = null,
        extraEnv: Map<String, String> = emptyMap(),
    ): CliktCommandTestResult {
        val env =
            mapOf(
                "HOME" to fixture.homeDir.toString(),
                "LOOP_HOME" to fixture.loopHome.toString(),
                "PATH" to "$bin:/usr/bin:/bin",
                "GIT_CONFIG_NOSYSTEM" to "1",
            ) + extraEnv
        val host =
            Host(
                env = env,
                launcherProperty = null,
                userHome = fixture.homeDir.toString(),
                loopVersion = "0.5.0",
                workingDir = fixture.projectDir,
                keychain = KeychainSecrets(env = env, file = root.resolve("no-keychain")),
                osName = "Mac OS X",
                runners = runners,
            )
        val sandboxOf = { _: WorkflowFile -> Result.success(runnerSandbox) }
        return DoctorCommand(host, { machine() }, sandboxOf).test(emptyList())
    }

    private fun CliktCommandTestResult.line(name: String): String =
        stdout.lines().firstOrNull { it.drop(STATUS_WIDTH).startsWith("$name:") } ?: kotlin.test.fail("no line $name in\n$output")

    /** Every call the fake CLIs got, so a test sees that none was a model turn. */
    private fun cliCalls(): List<String> = if (Files.exists(calls)) calls.readText().lines().filter { it.isNotBlank() } else emptyList()

    private fun claudeCode() = workflow("claude-code", "claude-code:\n  command: claude")

    @Test
    fun `a missing runner CLI fails naming the install step, with no version or sign in line`() {
        claudeCode()

        val result = doctor()

        assertEquals(1, result.statusCode, result.output)
        val line = result.line("runner claude-code cli")
        assertTrue(line.startsWith("fail  runner claude-code cli: claude is not found on the PATH Loop gives agents"), result.output)
        assertContains(line, "Fix: install Claude Code")
        assertFalse(result.stdout.contains("runner claude-code version:"), result.output)
        assertFalse(result.stdout.contains("runner claude-code sign in:"), result.output)
    }

    @Test
    fun `a CLI of another major fails its version line`() {
        claudeCode()
        fakeClaude(version = "1.0.44")

        val result = doctor()

        assertEquals(1, result.statusCode, result.output)
        assertEquals("ok    runner claude-code cli: ${bin.resolve("claude")}", result.line("runner claude-code cli"))
        val line = result.line("runner claude-code version")
        assertTrue(
            line.startsWith("fail  runner claude-code version: Claude Code 1.0.44 is not of the pinned major version 2"),
            result.output,
        )
        assertContains(line, "Fix: ")
    }

    @Test
    fun `an unreadable version fails`() {
        claudeCode()
        fakeCli("claude", "\"--version \"*) echo \"no version here\";;")

        val result = doctor()

        assertTrue(result.line("runner claude-code version").startsWith("fail  runner claude-code version: "), result.output)
    }

    @Test
    fun `a CLI not signed in fails its sign in line, and the probe is no model turn`() {
        claudeCode()
        fakeClaude(loggedIn = false)

        val result = doctor()

        assertEquals(1, result.statusCode, result.output)
        val line = result.line("runner claude-code sign in")
        assertTrue(line.startsWith("fail  runner claude-code sign in: "), result.output)
        assertContains(line, "Fix: run claude auth login")
        assertEquals(listOf("claude --version", "claude auth status"), cliCalls())
    }

    @Test
    fun `a signed in CLI passes every runner line, and no account detail is printed`() {
        claudeCode()
        fakeClaude()

        val result = doctor()

        assertEquals("ok    runner claude-code version: Claude Code 2.1.330, pinned major 2", result.line("runner claude-code version"))
        assertTrue(result.line("runner claude-code sign in").startsWith("ok    runner claude-code sign in: "), result.output)
        assertFalse(result.output.contains("owner@example.com"), result.output)
        assertEquals(listOf("claude --version", "claude auth status"), cliCalls())
    }

    @Test
    fun `codex signed in passes, codex not signed in fails naming codex login`() {
        workflow("codex-app-server", "codex: {}")
        fakeCodex()

        val signedIn = doctor()

        assertEquals(
            "ok    runner codex-app-server version: codex 0.167.0, pinned major 0",
            signedIn.line("runner codex-app-server version"),
        )
        assertTrue(signedIn.line("runner codex-app-server sign in").startsWith("ok    "), signedIn.output)

        fakeCodex(loggedIn = false)
        val signedOut = doctor()

        assertContains(signedOut.line("runner codex-app-server sign in"), "Fix: run codex login")
        assertTrue(cliCalls().all { it == "codex --version" || it == "codex login status" }, cliCalls().toString())
    }

    @Test
    fun `under seatbelt the agent home's login is checked, not the user's, with loop sign-in as the fix`() {
        workflow("codex-app-server", "codex: {}", sandbox = "seatbelt")
        fakeCodex(loggedIn = true)
        val sandbox = StubRunnerSandbox(fixture.loopHome)

        val missing = doctor(runnerSandbox = sandbox)

        val line = missing.line("runner codex-app-server sign in")
        assertTrue(line.startsWith("fail  runner codex-app-server sign in: "), missing.output)
        assertContains(line, "Fix: run loop sign-in codex.")
        assertFalse(cliCalls().contains("codex login status"), "the user's own login is not the one checked")

        val home = CodexAgentHome.of(fixture.loopHome)
        home.root.createDirectories()
        Files.writeString(home.login, "{}")
        val signedIn = doctor(runnerSandbox = sandbox)

        assertEquals(
            "ok    runner codex-app-server sign in: signed in in the agent home ${home.root}",
            signedIn.line("runner codex-app-server sign in"),
        )
    }

    @Test
    fun `a runner plugin without the hook gives one warning`() {
        workflow("legacy", "legacy: {}")
        val plugins = RunnerPlugins.of(listOf(RunnerPlugins.Found(LegacyProvider(), "legacy.jar")))

        val result = doctor(runners = plugins)

        assertEquals(
            "warn  runner legacy: the runner plugin has no checks, so its CLI, version and sign in are not checked. " +
                "Fix: check them by hand, or update the runner plugin.",
            result.line("runner legacy"),
        )
        assertEquals(1, result.stdout.lines().count { it.drop(STATUS_WIDTH).startsWith("runner ") }, result.output)
    }

    @Test
    fun `the command runner has nothing to sign in and passes`() {
        fixture.writeWorkflow()

        val result = doctor()

        assertTrue(result.line("runner command").startsWith("ok    runner command: "), result.output)
    }

    @Test
    fun `each NAME secret of the runner section gets a line, ok when set`() {
        workflow("secretive", "secretive:\n  token: \$LOOP_RUNNER_TOKEN")
        val plugins = RunnerPlugins.of(listOf(RunnerPlugins.Found(SecretiveProvider(), "secretive.jar")))

        val set = doctor(runners = plugins, extraEnv = mapOf("LOOP_RUNNER_TOKEN" to "r106-runner-value-Kq2"))
        val unset = doctor(runners = plugins)

        assertEquals("ok    \$LOOP_RUNNER_TOKEN: is set", set.line("\$LOOP_RUNNER_TOKEN"), set.output)
        assertFalse(set.output.contains("r106-runner-value-Kq2"), set.output)
        assertTrue(unset.line("\$LOOP_RUNNER_TOKEN").startsWith("fail  \$LOOP_RUNNER_TOKEN: is not set"), unset.output)
    }

    /** A runner plugin whose profile declares its `token` key a secret. */
    private class SecretiveProvider : RunnerProvider {
        override val kind: String = "secretive"

        override val profile: PluginProfile = PluginProfile(listOf(ProfileKey("token", ProfileType.STRING)), secrets = setOf("token"))

        override fun validate(config: Map<String, Any?>) = Unit

        override fun create(
            config: Map<String, Any?>,
            env: AgentEnvPolicy,
            holdoutDir: Path?,
        ): AgentRunner = error("not built by loop doctor")
    }

    /** A runner plugin built before r1-10: no [RunnerProvider.doctor] of its own. */
    private class LegacyProvider : RunnerProvider {
        override val kind: String = "legacy"

        override fun validate(config: Map<String, Any?>) = Unit

        override fun create(
            config: Map<String, Any?>,
            env: AgentEnvPolicy,
            holdoutDir: Path?,
        ): AgentRunner = error("not built by loop doctor")
    }

    /** A sandbox the runner checks get, which starts no process: only its [loopHome] is read. */
    private class StubRunnerSandbox(
        override val loopHome: Path,
    ) : RunnerSandbox {
        override val userTemp: Path = loopHome.resolve("user-temp")

        override val sandbox: Sandbox =
            object : Sandbox {
                override val kind: String = "seatbelt"

                override fun wrap(
                    command: SandboxCommand,
                    profile: SandboxProfile,
                ): SandboxedCommand = error("not run")
            }

        override fun environment(
            ctx: AttemptContext,
            env: Map<String, String>,
            temp: Path,
        ): Map<String, String> = env

        override fun agent(
            ctx: AttemptContext,
            process: RunnerProcess,
        ): SandboxProfile = SandboxProfile()

        override fun reviewer(
            workspace: Path,
            process: RunnerProcess,
        ): SandboxProfile = SandboxProfile()

        override fun agentHome(needs: SandboxNeeds): SandboxProfile = SandboxProfile()
    }

    private companion object {
        const val STATUS_WIDTH = 6
    }
}
