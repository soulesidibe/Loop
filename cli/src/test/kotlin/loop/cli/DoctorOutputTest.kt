package loop.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.core.terminal
import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.github.ajalt.clikt.testing.test
import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.terminal.Terminal
import com.github.ajalt.mordant.terminal.TerminalRecorder
import loop.api.AgentEnvPolicy
import loop.api.AgentRunner
import loop.api.RunnerDoctorCheck
import loop.api.RunnerProvider
import loop.api.RunnerSandbox
import loop.core.secrets.KeychainSecrets
import loop.tracker.github.BranchRules
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Loop-645: the whole output of `loop doctor`, in a pipe as scripts read it and at a terminal as a person does. */
class DoctorOutputTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    private fun doctor(
        env: Map<String, String> = emptyMap(),
        rules: BranchRules = BranchRules.Unreadable("GitHub did not answer"),
        /** The colors of the terminal that shows the output, null for a pipe. */
        terminal: AnsiLevel? = null,
        /** Whether another command runs the doctor and asks for the parts later, as `loop init` does. */
        held: Boolean = false,
        security: Path = root.resolve("no-security"),
        runners: Result<RunnerPlugins>? = null,
        symbols: Boolean = true,
    ): CliktCommandTestResult {
        val doctor = command(env, rules, security, runners, symbols = symbols)
        val command = if (held) PartsHolder(doctor) else doctor
        return command.test(emptyList(), ansiLevel = terminal ?: AnsiLevel.NONE, width = WIDTH, outputInteractive = terminal != null)
    }

    private fun command(
        env: Map<String, String> = emptyMap(),
        rules: BranchRules = BranchRules.Unreadable("GitHub did not answer"),
        security: Path = root.resolve("no-security"),
        runners: Result<RunnerPlugins>? = null,
        freeBytes: (Path) -> Long? = { 100L * 1024 * 1024 * 1024 },
        symbols: Boolean = true,
    ): DoctorCommand {
        val processEnv =
            mapOf(
                "HOME" to fixture.homeDir.toString(),
                "LOOP_HOME" to fixture.loopHome.toString(),
                "PATH" to "/usr/bin:/bin",
                "GIT_CONFIG_NOSYSTEM" to "1",
            ) + env
        val host =
            Host(
                env = processEnv,
                launcherProperty = null,
                userHome = fixture.homeDir.toString(),
                loopVersion = "0.5.0",
                workingDir = fixture.projectDir,
                keychain = KeychainSecrets(security = security, env = processEnv, file = root.resolve("no-keychain")),
                osName = "Mac OS X",
                runners = runners,
            )
        val machine =
            DoctorMachine(
                javaVersion = "25.0.1",
                javaFeature = 25,
                javaHome = root.resolve("install/runtime").createDirectories(),
                installHome = root.resolve("install"),
                tool = { name -> if (name == "git") Path.of("/usr/bin/git") else null },
                toolVersion = { "git version 2.50.0" },
                freeBytes = freeBytes,
            )
        return DoctorCommand(host, { machine }, branchRules = { _, _, _ -> rules }, symbols = { symbols })
    }

    /** Runs [doctor] as `loop init` does, with a line of its own before the parts. */
    private class PartsHolder(
        private val doctor: DoctorCommand,
    ) : CliktCommand(name = "holder") {
        override fun run() {
            doctor.partsHeld = true
            doctor.context { terminal = this@PartsHolder.terminal }
            try {
                doctor.parse(emptyList())
            } catch (e: ProgramResult) {
                // The lines say what failed.
            }
            echo("the steps of init")
            doctor.printParts()
        }
    }

    /** A runner whose check [says] something, a value that Loop read included. */
    private class SayingProvider(
        private val says: String,
    ) : RunnerProvider {
        override val kind: String = "command"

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
        ): List<RunnerDoctorCheck> = listOf(RunnerDoctorCheck(RunnerDoctorCheck.Status.WARN, "said", says, "do not say $says"))
    }

    private fun project(
        token: String = "\$LOOP_DOCTOR_TOKEN",
        sandbox: String? = "none",
    ) {
        fixture.writeWorkflow(
            sandbox = sandbox,
            extra =
                """
                |kinds:
                |  code:
                |    delivery:
                |      pull_request:
                |        repo: acme/widgets
                |        token: $token
                |        allow_classic_token: true
                |    verify:
                |      checks:
                |        - { type: command, run: "npm test" }
                """.trimMargin(),
        )
        if (Files.exists(fixture.projectDir.resolve(".git"))) return
        TestRepo(fixture.projectDir, fixture.homeDir).also {
            it.init(seed = false)
            it.git("remote", "add", "origin", "git@github.com:acme/widgets.git")
        }
    }

    /** [text] with the folders of this run named. */
    private fun named(text: String): String =
        listOf(root.toRealPath(), root).fold(text) { named, folder -> named.replace(folder.toString(), "ROOT") }

    @Test
    fun `the output in a pipe stays as it was before it had a layout`() {
        project()

        val result = doctor()

        assertEquals("", result.stderr)
        assertEquals(PIPED, named(result.stdout))
    }

    @Test
    fun `the output in a pipe with no workflow stays as it was too`() {
        Files.delete(fixture.workflow)

        assertEquals(PIPED_WITH_NO_WORKFLOW, named(doctor().stdout))
    }

    @Test
    fun `a terminal gets space, a line for each fix, and no line wider than it`() {
        project()

        val result = doctor(terminal = AnsiLevel.NONE)

        assertEquals("", result.stderr)
        assertEquals(1, result.statusCode)
        assertTrue(result.stdout.startsWith("\n  loop doctor  acme/widgets\n\n  ✓ loop  version 0.5.0\n"), result.stdout)
        assertContains(
            result.stdout,
            """
            |  ✓ git  git version 2.50.0 at /usr/bin/git
            |
            |  ✗ ${'$'}LOOP_DOCTOR_TOKEN  is not set
            |    → export LOOP_DOCTOR_TOKEN in the shell that starts loop run.
            |
            |  ✗ workflow  kinds.code.delivery.pull_request.token uses ${'$'}LOOP_DOCTOR_TOKEN,
            |    which is not set
            |    → fix the secret lines above first.
            |
            |  ✓ runner command  runs runners.command.command with sh -c, with no CLI,
            |    version or sign in of its own to check
            |
            """.trimMargin(),
        )
        assertContains(result.stdout, "\n\n  What is on in this project\n\n  ● Issues  ")
        assertContains(
            result.stdout,
            """
            |
            |  ● Checks  npm test
            |  ○ Issue criteria  Loop does not check the acceptance criteria of an issue
            |    → add { type: acceptance_commands } to kinds.code.verify.checks.
            |
            """.trimMargin(),
        )
        assertTrue(
            Regex("\n  \\? Branch rules  GitHub did not answer\n\n  ✗ 2 failed   ▲ 1 warning   ✓ 5 passed   in [0-9.]+s\n$") in
                result.stdout,
            result.stdout,
        )
        assertFalse("\n\n\n" in result.stdout, result.stdout)
        val tooWide = result.stdout.lines().filter { it.length > WIDTH && root.toString() !in it }
        assertEquals(emptyList(), tooWide)
    }

    @Test
    fun `at a terminal with color each state has its own style, and the text without the styles is the same`() {
        project()

        val color = doctor(terminal = AnsiLevel.ANSI256).stdout
        val plain = doctor(terminal = AnsiLevel.NONE).stdout

        assertEquals(plain.replace(TOOK, ""), color.replace(STYLE, "").replace(TOOK, ""))
        for (sign in Sign.entries) assertContains(color, "\n  " + sign.look(sign.symbol) + " ", message = sign.name)
        assertContains(color, Look.COMMAND("loop run") + ".")
        assertContains(color, Look.FAILURE("✗ 2 failed") + "   " + Look.WARNING("▲ 1 warning") + "   " + Look.GOOD("✓ 5 passed"))
        assertContains(color, Look.STRONG("What is on in this project"))
    }

    @Test
    fun `at a terminal each line prints as soon as its check ends, over a line that says what the doctor does`() {
        project()
        val recorder = TerminalRecorder(AnsiLevel.NONE, WIDTH, inputInteractive = true, outputInteractive = true)
        var before = ""

        val command = command(env = mapOf("TERM" to "xterm"), freeBytes = { 1L.also { before = recorder.stdout() } })
        command.context { terminal = Terminal(ansiLevel = AnsiLevel.NONE, terminalInterface = recorder) }
        try {
            command.parse(emptyList())
        } catch (e: ProgramResult) {
            assertEquals(1, e.statusCode)
        }

        // The disk is one of the last checks.
        assertContains(before, "  ✓ git  git version 2.50.0 at /usr/bin/git\n")
        assertContains(before, "  ✓ runner command  ")
        val steps =
            Regex("\r {2}[⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏] ([A-Z][^$ESC]*)")
                .findAll(before)
                // Without the seconds, which a slow machine adds.
                .map { it.groupValues[1].substringBefore("  ") }
                .distinct()
                .toList()
        val expected = listOf("Reading the workflow", "Checking the tools", "Checking the secrets", "Checking the workflow")
        assertEquals(expected + listOf("Checking the agent CLI", "Counting the tests"), steps)
        val all = recorder.stdout()
        // The live line is gone and the cursor is back before the last part prints.
        assertContains(all, "Checking what is on in this project")
        assertContains(all, "\r$ESC[2K$ESC[?25h\n  What is on in this project\n")
        assertFalse(ESC in all.substringAfter("$ESC[?25h"), all)
    }

    @Test
    fun `a pipe gets no live line, whatever terminal the environment names`() {
        project()

        assertEquals(PIPED, named(doctor(env = mapOf("TERM" to "xterm-256color")).stdout))
    }

    @Test
    fun `a CI job gets the layout with no live line, and a terminal with no symbols gets ASCII`() {
        project()
        val term = mapOf("TERM" to "xterm")

        val job = doctor(env = term + ("CI" to "true"), terminal = AnsiLevel.NONE).stdout
        val plain = doctor(env = term, terminal = AnsiLevel.NONE, symbols = false).stdout

        assertContains(job, "\n  ✓ git  git version 2.50.0 at /usr/bin/git\n")
        assertFalse(ESC in job, job)
        assertContains(plain, "\r  | Reading the workflow$ESC[K")
        assertContains(plain, "  ok    git  git version 2.50.0 at /usr/bin/git\n")
        assertTrue(plain.all { it.code < 128 }, plain)
    }

    @Test
    fun `a check that throws leaves no live line and gives the cursor back`() {
        project()
        val recorder = TerminalRecorder(AnsiLevel.NONE, WIDTH, inputInteractive = true, outputInteractive = true)
        val command = command(env = mapOf("TERM" to "xterm"), freeBytes = { error("the disk broke") })
        command.context { terminal = Terminal(ansiLevel = AnsiLevel.NONE, terminalInterface = recorder) }

        runCatching { command.parse(emptyList()) }

        assertContains(recorder.stdout(), "Counting the tests")
        assertTrue(recorder.stdout().endsWith("\r$ESC[2K$ESC[?25h"), recorder.stdout().takeLast(80))
    }

    @Test
    fun `a variable of the workflow is hidden from the first line on, whatever check says it`() {
        val runners = RunnerPlugins.of(listOf(RunnerPlugins.Found(SayingProvider("it said $SECRET"), "saying.jar")))

        // Without a sandbox block the startup checks fail, so no redactor learns the values of a loaded workflow.
        for (sandbox in listOf("none", null)) {
            project(token = "\$LOOP_OTHER_NAME", sandbox = sandbox)
            val env = mapOf("LOOP_OTHER_NAME" to SECRET, "TERM" to "xterm")

            val shown = doctor(env = env, terminal = AnsiLevel.ANSI256, runners = runners).output.replace(STYLE, "")

            assertContains(shown, "runner command said: it said [redacted:LOOP_OTHER_NAME]")
            assertFalse(SECRET in shown, shown)
        }
    }

    @Test
    fun `a secret of the Keychain is hidden in the lines that print after its read, whether the workflow passes or not`() {
        val security =
            root.resolve("security").also {
                it.writeText("#!/bin/sh\n[ \"$1\" = unlock-keychain ] || echo '$SECRET'\n")
                it.setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))
            }
        Files.createFile(root.resolve("no-keychain"))
        val runners = RunnerPlugins.of(listOf(RunnerPlugins.Found(SayingProvider("it said $SECRET"), "saying.jar")))

        // Without a sandbox block the startup checks fail.
        for ((env, sandbox) in listOf(emptyMap<String, String>() to "none", mapOf("TERM" to "xterm") to null)) {
            project(token = "keychain:doctor-item", sandbox = sandbox)
            val result = doctor(env = env, terminal = AnsiLevel.ANSI256, security = security, runners = runners)

            val shown = result.output.replace(STYLE, "")
            assertContains(shown, "✓ keychain:doctor-item  is in Loop's keychain file")
            assertContains(shown, "runner command said: it said [redacted:")
            assertFalse(SECRET in shown, shown)
        }
    }

    /** Through the launcher, since a test terminal never reads these variables, which make mordant color a pipe. */
    @Test
    fun `a pipe gets no style and no layout, whatever the environment says`() {
        for (env in listOf(mapOf("FORCE_COLOR" to "1"), mapOf("TERM_PROGRAM" to "vscode"))) {
            val result = fixture.loop("doctor", env = env + ("NO_COLOR" to null))

            assertContains(result.stdout, "What is on in this project:\non       Issues: ", message = "$env $result")
            assertFalse(ESC in result.stdout, "$env $result")
        }
    }

    @Test
    fun `a secret that only the doctor read stays hidden in the styled lines, its own and those that init asks for`() {
        project()
        val env = mapOf("LOOP_DOCTOR_TOKEN" to SECRET)
        // The second one holds a style code, as a name that GitHub sends could.
        for (reason in listOf("it said $SECRET to the request", "it said $ESC[1m$SECRET")) {
            val rules = BranchRules.Unreadable(reason)
            val own = doctor(env = env, rules = rules, terminal = AnsiLevel.ANSI256)
            val held = doctor(env = env, rules = rules, terminal = AnsiLevel.ANSI256, held = true)

            for (result in listOf(own, held)) {
                val shown = result.output.replace(STYLE, "")
                assertContains(shown, "[redacted:LOOP_DOCTOR_TOKEN]")
                assertFalse(SECRET in shown, shown)
            }
        }
    }

    @Test
    fun `init asks for the parts after its own lines, once, on its terminal`() {
        project()

        val piped = doctor(held = true).stdout
        val shown = doctor(terminal = AnsiLevel.NONE, held = true).stdout

        assertContains(named(piped), "\n2 checks failed, 1 warning.\nthe steps of init\nWhat is on in this project:\non       Issues: ")
        assertContains(shown, "s\nthe steps of init\n\n  What is on in this project\n\n  ● Issues  ")
        assertFalse("loop doctor  " in shown, shown)
        assertEquals(1, Regex(" failed .* passed ").findAll(shown).count(), shown)
        for (output in listOf(piped, shown)) assertEquals(2, output.split("What is on in this project").size)
    }

    private companion object {
        const val WIDTH = 79
        const val ESC = "\u001b"

        /** Matches no token pattern, so only a redactor that learned it hides it. */
        const val SECRET = "l645-doctor-value-Zq81Lm4Xc0Pv"
        val TOOK = Regex("in [0-9.]+s")
        val STYLE = Regex("$ESC\\[[0-9;]*m")

        /** Captured on the code before the layout. A script can read these lines, so they do not change. */
        val PIPED =
            """
            |ok    loop: version 0.5.0
            |ok    java: Java 25.0.1 at ROOT/install/runtime, from runtime
            |ok    git: git version 2.50.0 at /usr/bin/git
            |fail  ${'$'}LOOP_DOCTOR_TOKEN: is not set. Fix: export LOOP_DOCTOR_TOKEN in the shell that starts loop run.
            |fail  workflow: kinds.code.delivery.pull_request.token uses ${'$'}LOOP_DOCTOR_TOKEN, which is not set. Fix: fix the secret lines above first.
            |ok    runner command: runs runners.command.command with sh -c, with no CLI, version or sign in of its own to check
            |ok    disk: 100.0 GB free under ROOT/project/workspaces
            |warn  caffeinate: not found on the PATH. Fix: put /usr/bin on the PATH of the shell that starts loop run, so caffeinate keeps the Mac awake during a run.
            |2 checks failed, 1 warning.
            |What is on in this project:
            |on       Issues: the issue files under ROOT/project/.loop/issues, with the label ready-for-agent
            |off      Sandbox: sandbox.kind is none, so the agents and the checks run with the access of your user. Fix: set sandbox.kind: seatbelt.
            |on       Checks: npm test
            |off      Issue criteria: Loop does not check the acceptance criteria of an issue. Fix: add { type: acceptance_commands } to kinds.code.verify.checks.
            |off      Test guards: guards.deny is not set, so Loop does not see a lost test. Fix: set kinds.code.verify.guards.deny, and name the language of your tests in guards.languages.
            |on       Pull request: Loop opens it on acme/widgets, into main
            |off      Merge risk: only an auto merge needs it. Fix: fix the Test guards line first.
            |off      CI wait: Loop does not merge the pull request. Fix: fix the Test guards line first.
            |off      Auto merge: each result waits for you. Fix: fix the Test guards line first.
            |unknown  Branch rules: GitHub did not answer
            |
            """.trimMargin()

        val PIPED_WITH_NO_WORKFLOW =
            """
            |No WORKFLOW.md in ROOT/project, so only the machine wide checks run.
            |ok    loop: version 0.5.0
            |ok    java: Java 25.0.1 at ROOT/install/runtime, from runtime
            |ok    git: git version 2.50.0 at /usr/bin/git
            |ok    disk: 100.0 GB free under ROOT/loop-home
            |warn  caffeinate: not found on the PATH. Fix: put /usr/bin on the PATH of the shell that starts loop run, so caffeinate keeps the Mac awake during a run.
            |No check failed, 1 warning.
            |
            """.trimMargin()
    }
}
