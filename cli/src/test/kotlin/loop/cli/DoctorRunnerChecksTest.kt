package loop.cli

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.github.ajalt.clikt.testing.test
import com.github.ajalt.mordant.rendering.AnsiLevel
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
import loop.api.SandboxDenial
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
        launcher: Path? = null,
        sandboxOf: (WorkflowFile) -> Result<RunnerSandbox?> = { Result.success(runnerSandbox) },
        atTerminal: Boolean = false,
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
                launcherProperty = launcher?.toString(),
                userHome = fixture.homeDir.toString(),
                loopVersion = "0.5.0",
                workingDir = fixture.projectDir,
                keychain = KeychainSecrets(env = env, file = root.resolve("no-keychain")),
                osName = "Mac OS X",
                runners = runners,
            )
        val command = DoctorCommand(host, { machine() }, sandboxOf)
        lastDoctor = command
        return command.test(emptyList(), ansiLevel = AnsiLevel.NONE, width = 200, outputInteractive = atTerminal)
    }

    /** The doctor the last [doctor] call ran, for what it reports to `loop init`. */
    private var lastDoctor: DoctorCommand? = null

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
    fun `Loop-545 the doctor reports the agent home's login to loop init, and changes nothing to check it`() {
        workflow("codex-app-server", "codex: {}", sandbox = "seatbelt")
        fakeCodex(loggedIn = true)
        val sandbox = StubRunnerSandbox(fixture.loopHome)
        val home = CodexAgentHome.of(fixture.loopHome)

        doctor(runnerSandbox = sandbox)
        assertEquals(false, lastDoctor?.runnerSignedIn, "a missing login is no sign in")
        assertFalse(Files.exists(home.root), "the check does not make the agent home")

        home.root.createDirectories()
        Files.writeString(home.login, "{}")
        doctor(runnerSandbox = sandbox)

        assertEquals(true, lastDoctor?.runnerSignedIn, "the agent home has a login")
        assertEquals("{}", home.login.readText(), "the check does not change the login")
        assertEquals(listOf(home.login), Files.list(home.root).use { it.toList() }, "the check adds nothing to the agent home")
        assertTrue(cliCalls().all { it == "codex --version" }, "the check makes no model request: ${cliCalls()}")
    }

    @Test
    fun `Loop-545 a sign in the doctor cannot check is not reported as signed in`() {
        claudeCode()
        fakeClaude()

        doctor(sandboxOf = { Result.failure(IllegalStateException("no seatbelt here")) })

        assertEquals(false, lastDoctor?.runnerSignedIn)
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

    @Test
    fun `Loop-429 a CLI that sits only beside the launcher passes, as the launcher folder is first on the agent PATH`() {
        claudeCode()
        val launcherBin = root.resolve("install/bin").createDirectories()
        val launcher =
            launcherBin.resolve("loop").apply {
                writeText("#!/bin/sh\nexit 0\n")
                setPosixFilePermissions(permissions("rwx------"))
            }
        fakeClaude()
        Files.move(bin.resolve("claude"), launcherBin.resolve("claude"))

        val result = doctor(launcher = launcher)

        assertEquals("ok    runner claude-code cli: ${launcherBin.resolve("claude")}", result.line("runner claude-code cli"))
        assertTrue(result.line("runner claude-code sign in").startsWith("ok    "), result.output)
    }

    @Test
    fun `Loop-429 a runner hook that throws gives a fail line naming the plugin's section`() {
        workflow("legacy", "legacy: {}")
        val plugins = RunnerPlugins.of(listOf(RunnerPlugins.Found(ThrowingProvider(IllegalStateException("boom")), "legacy.jar")))

        val result = doctor(runners = plugins)

        assertEquals(1, result.statusCode, result.output)
        assertEquals(
            "fail  runner legacy: the checks of the runner plugin failed: boom. Fix: check runners.legacy.",
            result.line("runner legacy"),
        )
    }

    @Test
    fun `Loop-429 a LinkageError of a broken runner plugin gives a fail line, not an internal error`() {
        workflow("legacy", "legacy: {}")
        val broken = ThrowingProvider(NoClassDefFoundError("com/example/Missing"))
        val plugins = RunnerPlugins.of(listOf(RunnerPlugins.Found(broken, "legacy.jar")))

        val result = doctor(runners = plugins)

        assertEquals(1, result.statusCode, result.output)
        assertEquals(
            "fail  runner legacy: the checks of the runner plugin failed: com/example/Missing. Fix: check runners.legacy.",
            result.line("runner legacy"),
        )
    }

    @Test
    fun `Loop-429 a sandbox that cannot be built gives one fail line and runs no runner check`() {
        claudeCode()
        fakeClaude()

        val result = doctor(sandboxOf = { Result.failure(IllegalStateException("no seatbelt here")) })

        assertEquals(1, result.statusCode, result.output)
        assertEquals(
            "fail  runner claude-code: cannot build the sandbox of the runner, so its sign in cannot be checked: no seatbelt here. " +
                "Fix: fix the sandbox settings of ${fixture.workflow} as the workflow line says.",
            result.line("runner claude-code"),
        )
        assertEquals(emptyList(), cliCalls())
    }

    /** A runner plugin whose hook throws [error]. */
    private class ThrowingProvider(
        private val error: Throwable,
    ) : RunnerProvider {
        override val kind: String = "legacy"

        override fun validate(config: Map<String, Any?>) = Unit

        override fun create(
            config: Map<String, Any?>,
            env: AgentEnvPolicy,
            holdoutDir: Path?,
        ): AgentRunner = error("not built by loop doctor")

        override fun doctor(
            config: Map<String, Any?>,
            env: AgentEnvPolicy,
            sandbox: RunnerSandbox?,
        ): List<loop.api.RunnerDoctorCheck> = throw error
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

    @Test
    fun `the merge risk part is off when its reviewer has no login in the sandbox, with the sign in as its fix`() {
        workflow("codex-app-server", "codex: {}", sandbox = "seatbelt")
        val kinds =
            """
            |kinds:
            |  code:
            |    delivery:
            |      policy: auto
            |      auto_merge: { enabled: true }
            |      risk: { reviewer: gpt-5.5 }
            |      on_delivered: { move_to: done }
            |      pull_request: { repo: acme/widgets, token: ${'$'}UNSET_TOKEN, merge: { method: merge, ci: none } }
            |    verify:
            |      checks: [{ type: command, run: "true" }]
            |---
            |Work
            """.trimMargin()
        fixture.workflow.writeText(
            fixture.workflow
                .readText()
                .replaceAfterLast("---\n", "")
                .removeSuffix("---\n") + kinds + "\n",
        )
        fakeCodex()
        val risk = { result: CliktCommandTestResult -> result.stdout.lines().single { it.drop(9).startsWith("Merge risk:") } }

        val signedOut = risk(doctor(runnerSandbox = StubRunnerSandbox(fixture.loopHome)))
        val login = CodexAgentHome.of(fixture.loopHome).login
        assertEquals(
            "off      Merge risk: Codex has no agent login at $login to run in the sandbox. " +
                "Fix: run `loop sign-in codex` and sign in.",
            signedOut,
        )

        login.parent.createDirectories()
        Files.writeString(login, "{}")
        assertEquals(
            "on       Merge risk: gpt-5.5 rates each change before an auto merge",
            risk(doctor(runnerSandbox = StubRunnerSandbox(fixture.loopHome))),
        )

        val unbuilt = risk(doctor(sandboxOf = { Result.failure(IllegalStateException("no seatbelt here")) }))
        assertContains(unbuilt, "unknown  Merge risk: Loop cannot build the sandbox")
    }

    @Test
    fun `the agent tools line says whether an agent can start the launcher in the sandbox, with the folders to open as its fix`() {
        workflow("codex-app-server", "codex: {}", sandbox = "seatbelt")
        fakeCodex()
        val launcher = root.resolve("install/bin").createDirectories().resolve("loop")
        val runs = { script: String ->
            launcher.writeText("#!/bin/sh\n$script\n")
            launcher.toFile().setExecutable(true)
            doctor(launcher = launcher, runnerSandbox = StubRunnerSandbox(fixture.loopHome, runs = true))
        }

        val started = runs("[ -n \"\$LOOP_JAVA_HOME\" ] && [ \"\$1\" = --version ] && echo loop 1.2.3")
        assertEquals("ok    agent tools: an agent can start $launcher in the sandbox", started.line("agent tools"))

        val refused = runs("echo 'java: Operation not permitted'; exit 126")
        assertEquals(1, refused.statusCode, refused.output)
        assertContains(
            refused.line("agent tools"),
            "fail  agent tools: an agent cannot start $launcher in the sandbox, so it has none of Loop's tools: " +
                "java: Operation not permitted. Fix: add the folder Loop is installed in and its Java, ",
        )
    }

    @Test
    fun `Loop-645 the step of the agent tools comes before the one of the agent CLI, and their lines keep the order of before`() {
        workflow("codex-app-server", "codex: {}", sandbox = "seatbelt")
        fakeCodex()
        val launcher = root.resolve("install/bin").createDirectories().resolve("loop")
        launcher.writeText("#!/bin/sh\necho loop 1.2.3\n")
        launcher.toFile().setExecutable(true)
        val sandbox = StubRunnerSandbox(fixture.loopHome, runs = true)

        val piped = doctor(launcher = launcher, runnerSandbox = sandbox)
        val shown = doctor(launcher = launcher, runnerSandbox = sandbox, extraEnv = mapOf("TERM" to "xterm"), atTerminal = true)

        val lines = listOf("workflow", "runner codex-app-server cli", "runner codex-app-server sign in", "agent tools", "disk")
        for (output in listOf(piped.stdout, shown.stdout)) {
            // After its sign, so the text of a live line is no match.
            val names = lines.joinToString("|") { Regex.escape(it) }
            val found = Regex("(?:ok|warn|fail|[✓▲✗]) +($names)(?::|  )").findAll(output).map { it.groupValues[1] }.toList()
            assertEquals(lines, found, output)
        }
        val steps =
            listOf(
                "Checking the workflow",
                "Starting Loop in the sandbox",
                "Checking the agent CLI",
            ).map { shown.stdout.indexOf(it) }
        assertEquals(steps.sorted(), steps, shown.stdout)
        assertFalse(-1 in steps, shown.stdout)
    }

    @Test
    fun `Loop-645 an error of the agent tools check stops the doctor as before, with the cursor back`() {
        workflow("codex-app-server", "codex: {}", sandbox = "seatbelt")
        fakeCodex()
        val launcher = root.resolve("install/bin").createDirectories().resolve("loop")
        launcher.writeText("#!/bin/sh\n")
        launcher.toFile().setExecutable(true)

        val result =
            doctor(
                launcher = launcher,
                extraEnv = mapOf("TERM" to "xterm"),
                atTerminal = true,
                sandboxOf = {
                    check(Thread.currentThread().name != "loop-doctor-agent") { "the check broke" }
                    Result.success(StubRunnerSandbox(fixture.loopHome))
                },
            )

        assertEquals(1, result.statusCode, result.output)
        assertContains(result.stderr, "the check broke")
        assertTrue(result.stdout.endsWith("\r\u001b[2K\u001b[?25h"), result.stdout.takeLast(80))
    }

    @Test
    fun `without a sandbox or a launcher there is no agent tools line`() {
        workflow("codex-app-server", "codex: {}", sandbox = "seatbelt")
        fakeCodex()
        val noLauncher = doctor(runnerSandbox = StubRunnerSandbox(fixture.loopHome))
        assertFalse("agent tools" in noLauncher.stdout, noLauncher.stdout)

        workflow("codex-app-server", "codex: {}")
        val launcher = root.resolve("install/bin").createDirectories().resolve("loop")
        launcher.writeText("#!/bin/sh\n")
        launcher.toFile().setExecutable(true)
        val noSandbox = doctor(launcher = launcher)
        assertFalse("agent tools" in noSandbox.stdout, noSandbox.stdout)
    }

    /** A sandbox the runner checks get, only its [loopHome] read. It starts no process, or with [runs] any command as it is. */
    private class StubRunnerSandbox(
        override val loopHome: Path,
        private val runs: Boolean = false,
    ) : RunnerSandbox {
        override val userTemp: Path = loopHome.resolve("user-temp")

        override val sandbox: Sandbox =
            object : Sandbox {
                override val kind: String = "seatbelt"

                override fun wrap(
                    command: SandboxCommand,
                    profile: SandboxProfile,
                ): SandboxedCommand {
                    check(runs) { "not run" }
                    return object : SandboxedCommand {
                        override val argv = command.argv
                        override val environment = command.environment

                        override fun denials(): List<SandboxDenial> = emptyList()
                    }
                }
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
