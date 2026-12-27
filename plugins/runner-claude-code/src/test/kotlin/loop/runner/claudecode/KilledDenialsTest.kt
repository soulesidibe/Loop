package loop.runner.claudecode

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import loop.api.AttemptContext
import loop.api.AttemptId
import loop.api.FakeRunnerSandbox
import loop.api.Issue
import loop.api.ProjectId
import loop.api.RunId
import loop.api.RunnerEvent
import loop.api.RunnerSandbox
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import loop.runner.process.ProcessGroupLauncher
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** What becomes of the sandbox denials of a Claude Code process that Loop ends before it ends by itself. */
class KilledDenialsTest {
    private val root: Path = createTempDirectory("loop-claude-killed").toRealPath()
    private val workspace: Path = root.resolve("workspace").createDirectories()
    private val loopHome: Path = root.resolve("loop-home").createDirectories()
    private val host = mapOf("PATH" to System.getenv("PATH").orEmpty(), "HOME" to root.resolve("owner").createDirectories().toString())
    private val denial = SandboxDenial("file-read-data", "/Users/me/.ssh/id_ed25519")

    private fun runner(
        claude: FakeClaude,
        sandbox: RunnerSandbox,
        turnTimeout: Duration = 1.minutes,
        stopGrace: Duration = 5.seconds,
    ) = ClaudeCodeRunner(
        ClaudeCodeSettings(command = claude.script.toString(), strictMcp = false, turnTimeout = turnTimeout),
        hostEnv = host,
        allowedEnvNames = emptySet(),
        launchProcess = ProcessGroupLauncher()::launch,
        stopGrace = stopGrace,
        sandbox = ClaudeSandbox(sandbox, host, { Result.success(Unit) }, root.resolve("tmp").createDirectories()),
    )

    private fun context() =
        AttemptContext(
            runId = RunId("run-1"),
            projectId = ProjectId("project-1"),
            issue = Issue("t-1", "t-1", "Claude", "todo", null, emptyList(), emptyList(), null, null),
            attemptId = AttemptId("attempt-1"),
            workspace = workspace,
            env = emptyMap(),
        )

    private fun List<RunnerEvent>.sandboxReports(): List<String> =
        mapNotNull {
            when (it) {
                is RunnerEvent.SandboxDenied -> "denied ${it.target}"
                is RunnerEvent.SandboxDenialsIncomplete -> "incomplete ${it.reason}"
                else -> null
            }
        }

    /**
     * The fake sandbox, its denials handed back after [delay], as a read of the unified log of a loaded Mac. [onRead] hears
     * each read begin.
     */
    private fun slow(
        delay: Duration,
        onRead: () -> Unit = {},
    ): RunnerSandbox {
        val fake = FakeRunnerSandbox(loopHome)
        return object : RunnerSandbox by fake {
            override val sandbox =
                object : Sandbox {
                    override val kind = "slow"

                    override fun wrap(
                        command: SandboxCommand,
                        profile: SandboxProfile,
                    ) = object : SandboxedCommand {
                        override val argv = command.argv
                        override val environment = command.environment

                        override fun denials(): List<SandboxDenial> {
                            onRead()
                            Thread.sleep(delay.inWholeMilliseconds)
                            return listOf(denial)
                        }
                    }
                }
        }
    }

    @Test
    fun `a cancelled turn's denials are reported at the stop`() =
        runBlocking {
            val claude = FakeClaude(root.resolve("claude").createDirectories(), fixture = null)
            val session = runner(claude, FakeRunnerSandbox(loopHome, listOf(denial))).openSession(context())
            val reports = mutableListOf<RunnerEvent>()
            withTimeout(30.seconds) {
                val turn = launch { session.runTurn("Work", 1).collect { reports += it } }
                while (!claude.record.resolve("stdin").exists()) delay(20.milliseconds)
                turn.cancelAndJoin()
                session.stop { reports += it }
            }
            assertEquals(listOf("denied ${denial.target}"), reports.sandboxReports())
        }

    @Test
    fun `a turn past its timeout reports its denials`() =
        runBlocking {
            val claude = FakeClaude(root.resolve("claude").createDirectories(), fixture = null)
            val session =
                runner(claude, FakeRunnerSandbox(loopHome, listOf(denial)), turnTimeout = 2.seconds).openSession(context())
            val events = withTimeout(30.seconds) { session.runTurn("Work", 1).toList() }
            session.stop()
            assertEquals(listOf("denied ${denial.target}"), events.sandboxReports())
        }

    @Test
    fun `a turn cancelled while the denials of its timed out process are read leaves them to the stop`() =
        runBlocking {
            val claude = FakeClaude(root.resolve("claude").createDirectories(), fixture = null)
            val reading = CompletableDeferred<Unit>()
            val session =
                runner(claude, slow(3.seconds) { reading.complete(Unit) }, turnTimeout = 2.seconds).openSession(context())
            val reports = mutableListOf<RunnerEvent>()
            withTimeout(30.seconds) {
                val turn = launch { session.runTurn("Work", 1).collect { reports += it } }
                reading.await()
                turn.cancelAndJoin()
                assertEquals(emptyList(), reports.sandboxReports(), "the turn ended before the read")
                session.stop { reports += it }
            }
            assertEquals(listOf("denied ${denial.target}"), reports.sandboxReports())
        }

    @Test
    fun `the denials of a process an earlier turn killed reach the stop, after a later turn ran in a new one`() =
        runBlocking {
            // The first process answers turn 1, then hangs; the second one resumes the session.
            val claude = FakeClaude(root.resolve("claude").createDirectories(), after = "if [ \"\$n\" = 0 ]; then sleep 1000; fi")
            val session = runner(claude, FakeRunnerSandbox(loopHome, listOf(denial))).openSession(context())
            val reports = mutableListOf<RunnerEvent>()
            withTimeout(60.seconds) {
                session.runTurn("Work", 1).collect { reports += it }
                val hung = launch { session.runTurn("More", 2).collect { reports += it } }
                while (reports.none { it is RunnerEvent.TurnStarted }) delay(20.milliseconds)
                hung.cancelAndJoin()
                session.runTurn("Again", 3).collect { reports += it }
                assertEquals(2, claude.invocations, "turn 3 ran in a new process")
                assertEquals(emptyList(), reports.sandboxReports())
                session.stop { reports += it }
            }
            assertEquals(List(2) { "denied ${denial.target}" }, reports.sandboxReports(), "one for each process")
        }

    @Test
    fun `a turn cancelled while its collector handles the denials of an ended process leaves them to the stop`() =
        runBlocking {
            val claude = FakeClaude(root.resolve("claude").createDirectories(), before = "exit 3")
            val session = runner(claude, FakeRunnerSandbox(loopHome, listOf(denial))).openSession(context())
            val handed = CompletableDeferred<Unit>()
            val reports = mutableListOf<RunnerEvent>()
            withTimeout(60.seconds) {
                val turn =
                    launch {
                        session.runTurn("Work", 1).collect {
                            if (it is RunnerEvent.SandboxDenied) {
                                handed.complete(Unit)
                                awaitCancellation()
                            }
                        }
                    }
                handed.await()
                turn.cancelAndJoin()
                session.stop { reports += it }
            }
            assertEquals(listOf("denied ${denial.target}"), reports.sandboxReports())
        }

    @Test
    fun `the denials of a process that a turn replaces reach the stop when the new one never answers`() =
        runBlocking {
            // The first process ends after turn 1; the second one starts, reads nothing and hangs.
            val second = root.resolve("second")
            val claude =
                FakeClaude(
                    root.resolve("claude").createDirectories(),
                    before = "if [ \"\$n\" = 1 ]; then : > '$second'; sleep 1000; fi",
                    after = "exit 0",
                )
            val read = CompletableDeferred<Unit>()
            val session = runner(claude, slow(Duration.ZERO) { read.complete(Unit) }).openSession(context())
            val reports = mutableListOf<RunnerEvent>()
            withTimeout(60.seconds) {
                session.runTurn("Work", 1).collect { reports += it }
                // Turn 2 then finds the process ended before it writes its input.
                read.await()
                delay(500.milliseconds)
                val hung = launch { session.runTurn("More", 2).collect { reports += it } }
                while (!second.exists()) delay(20.milliseconds)
                hung.cancelAndJoin()
                session.stop { reports += it }
            }
            assertEquals(List(2) { "denied ${denial.target}" }, reports.sandboxReports(), "one for each process")
        }

    @Test
    fun `a process that exits at once at the stop reports its denials though their read outlasts the stop grace`() =
        runBlocking {
            val claude = FakeClaude(root.resolve("claude").createDirectories())
            val session = runner(claude, slow(3.seconds), stopGrace = 2.seconds).openSession(context())
            val reports = mutableListOf<RunnerEvent>()
            withTimeout(30.seconds) {
                session.runTurn("Work", 1).toList()
                session.stop { reports += it }
            }
            assertEquals(listOf("denied ${denial.target}"), reports.sandboxReports())
        }
}
