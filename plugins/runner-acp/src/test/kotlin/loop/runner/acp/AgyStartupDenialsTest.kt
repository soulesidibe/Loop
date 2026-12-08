package loop.runner.acp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import loop.api.AttemptContext
import loop.api.AttemptId
import loop.api.FakeRunnerSandbox
import loop.api.Issue
import loop.api.ProjectId
import loop.api.RunId
import loop.api.RunnerEvent
import loop.api.RunnerEvent.Output.Stream
import loop.api.SandboxDenial
import loop.runner.process.LaunchSpec
import loop.runner.process.ProcessEvent
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Loop-316: when `agy` fails during startup (`initialize`, `session/new`, `session/load`, `session/set_model`), the
 * runner closes stdin and drains up to `stopGrace` so sandbox denials are recorded instead of `DENIALS_UNREAD`. Safety
 * refusals (`guardFail`) and mid turn stops keep the immediate hard kill.
 */
class AgyStartupDenialsTest {
    @TempDir
    lateinit var workspace: Path

    @TempDir
    lateinit var dir: Path

    @Test
    fun `session set_model failure closes stdin and records the agent sandbox denials`() {
        val denial = SandboxDenial("file-read-data", "/Users/owner/.local/bin/agy")
        val events =
            runStartupError(
                denial = denial,
                failAt = "session/set_model",
                errorJson = """{"jsonrpc":"2.0","id":3,"error":{"code":-32602,"message":"Unknown model ID: gemini-4-neon-high"}}""",
            )

        val denied = events.filterIsInstance<RunnerEvent.SandboxDenied>()
        assertEquals(listOf(denial.operation to denial.target), denied.map { it.operation to it.target })
        assertTrue(events.filterIsInstance<RunnerEvent.SandboxDenialsIncomplete>().isEmpty(), "unexpected incomplete: $events")
        val failed = assertIs<RunnerEvent.TurnFailed>(events.last())
        assertTrue("Unknown model ID" in failed.reason, failed.reason)
    }

    @Test
    fun `session new failure closes stdin and records the agent sandbox denials`() {
        val denial = SandboxDenial("file-read-data", "/Users/owner/.local/bin/agy")
        val events =
            runStartupError(
                denial = denial,
                failAt = "session/new",
                errorJson = """{"jsonrpc":"2.0","id":2,"error":{"code":-32000,"message":"session init failed"}}""",
            )

        val denied = events.filterIsInstance<RunnerEvent.SandboxDenied>()
        assertEquals(listOf(denial.operation to denial.target), denied.map { it.operation to it.target })
        assertTrue(events.filterIsInstance<RunnerEvent.SandboxDenialsIncomplete>().isEmpty(), "unexpected incomplete: $events")
        assertIs<RunnerEvent.TurnFailed>(events.last())
    }

    @Test
    fun `session load failure closes stdin and records the agent sandbox denials`() {
        val denial = SandboxDenial("file-read-data", "/Users/owner/.local/bin/agy")
        val runner =
            sandboxedRunner(
                stopGrace = 2.seconds,
                launch = { spec ->
                    channelFlow {
                        send(ProcessEvent.Started(42))
                        val stdin = checkNotNull(spec.stdinLines)
                        for (line in stdin) {
                            when {
                                "\"initialize\"" in line ->
                                    send(
                                        ProcessEvent.Line(
                                            Stream.Stdout,
                                            """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true},"agentInfo":{"name":"Antigravity ACP Server","version":"1.5.26"}}}""",
                                        ),
                                    )
                                "\"session/load\"" in line -> {
                                    send(
                                        ProcessEvent.Line(
                                            Stream.Stdout,
                                            """{"jsonrpc":"2.0","id":2,"error":{"code":-32000,"message":"load failed"}}""",
                                        ),
                                    )
                                    // Wait for stdin EOF from graceful stop, then exit with the denials.
                                    while (!stdin.receiveCatching().isClosed) {
                                        // Wait for stdin EOF.
                                    }
                                    send(ProcessEvent.Exited(0, denials = listOf(denial)))
                                    return@channelFlow
                                }
                            }
                        }
                    }
                },
            )
        val session = runner.resumeSession(context(), "missing-session")
        // Non-agy preset resumes without a kept dir; verify via generic ACP session/load.
        val generic =
            sandboxedRunner(
                preset = null,
                stopGrace = 2.seconds,
                launch = { spec ->
                    channelFlow {
                        send(ProcessEvent.Started(42))
                        val stdin = checkNotNull(spec.stdinLines)
                        for (line in stdin) {
                            when {
                                "\"initialize\"" in line ->
                                    send(
                                        ProcessEvent.Line(
                                            Stream.Stdout,
                                            """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true}}}""",
                                        ),
                                    )
                                "\"session/load\"" in line -> {
                                    send(
                                        ProcessEvent.Line(
                                            Stream.Stdout,
                                            """{"jsonrpc":"2.0","id":2,"error":{"code":-32000,"message":"load failed"}}""",
                                        ),
                                    )
                                    while (!stdin.receiveCatching().isClosed) {
                                        // Wait for stdin EOF.
                                    }
                                    send(ProcessEvent.Exited(0, denials = listOf(denial)))
                                    return@channelFlow
                                }
                            }
                        }
                    }
                },
            )
        assertTrue(session == null, "no kept folder exists for agy resume")
        val resumed = checkNotNull(generic.resumeSession(context(), "s-old"))
        val events =
            runBlocking {
                withTimeout(5.seconds) {
                    try {
                        resumed.runTurn("hi", 1).toList()
                    } finally {
                        resumed.stop()
                    }
                }
            }

        val denied = events.filterIsInstance<RunnerEvent.SandboxDenied>()
        assertEquals(listOf(denial.operation to denial.target), denied.map { it.operation to it.target })
        assertTrue(events.filterIsInstance<RunnerEvent.SandboxDenialsIncomplete>().isEmpty(), "unexpected incomplete: $events")
        assertIs<RunnerEvent.TurnFailed>(events.last())
    }

    @Test
    fun `a startup process that ignores stdin close is killed once stopGrace expires and reports incomplete denials`() {
        initGitRepo(workspace)
        val cancelled = AtomicBoolean(false)
        val runner =
            sandboxedRunner(
                stopGrace = 150.milliseconds,
                launch = { spec ->
                    channelFlow {
                        send(ProcessEvent.Started(42))
                        val stdin = checkNotNull(spec.stdinLines)
                        try {
                            for (line in stdin) {
                                when {
                                    "\"initialize\"" in line ->
                                        send(
                                            ProcessEvent.Line(
                                                Stream.Stdout,
                                                """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentInfo":{"name":"Antigravity ACP Server","version":"1.5.26"}}}""",
                                            ),
                                        )
                                    "\"session/new\"" in line ->
                                        send(
                                            ProcessEvent.Line(
                                                Stream.Stdout,
                                                """{"jsonrpc":"2.0","id":2,"result":{"sessionId":"s-1"}}""",
                                            ),
                                        )
                                    "\"session/set_model\"" in line -> {
                                        send(
                                            ProcessEvent.Line(
                                                Stream.Stdout,
                                                """{"jsonrpc":"2.0","id":3,"error":{"code":-32602,"message":"Unknown model ID: gemini-4-neon-high"}}""",
                                            ),
                                        )
                                        awaitCancellation()
                                    }
                                }
                            }
                            awaitCancellation()
                        } catch (e: CancellationException) {
                            cancelled.set(true)
                            throw e
                        }
                    }
                },
            )

        val events = runBlocking { withTimeout(5.seconds) { runner.run(context(), "hi").toList() } }

        assertTrue(cancelled.get(), "hung startup process must be killed when stopGrace expires")
        val incomplete = events.filterIsInstance<RunnerEvent.SandboxDenialsIncomplete>()
        assertEquals(listOf(AcpRunner.DENIALS_UNREAD), incomplete.map { it.reason })
        assertIs<RunnerEvent.TurnFailed>(events.last())
    }

    @Test
    fun `a guard failure still kills the process at once without waiting for stopGrace`() {
        initGitRepo(workspace)
        val cancelled = AtomicBoolean(false)
        val stdinClosedBeforeCancel = AtomicBoolean(false)
        val runner =
            sandboxedRunner(
                stopGrace = 30.seconds,
                launch = { spec ->
                    channelFlow {
                        send(ProcessEvent.Started(42))
                        val stdin = checkNotNull(spec.stdinLines)
                        try {
                            for (line in stdin) {
                                when {
                                    "\"initialize\"" in line ->
                                        send(
                                            ProcessEvent.Line(
                                                Stream.Stdout,
                                                """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentInfo":{"name":"Antigravity ACP Server","version":"1.5.26"}}}""",
                                            ),
                                        )
                                    "\"session/new\"" in line ->
                                        send(
                                            ProcessEvent.Line(
                                                Stream.Stdout,
                                                """{"jsonrpc":"2.0","id":2,"result":{"sessionId":"s-guard"}}""",
                                            ),
                                        )
                                    "\"session/set_model\"" in line -> {
                                        // Tamper with a protected workspace root right before session/prompt.
                                        workspace
                                            .resolve(".agents")
                                            .createDirectories()
                                            .resolve("hooks.json")
                                            .writeText("{}")
                                        send(
                                            ProcessEvent.Line(
                                                Stream.Stdout,
                                                """{"jsonrpc":"2.0","id":3,"result":{"modelId":"gemini-4-neon-high"}}""",
                                            ),
                                        )
                                        // Refuse to exit on stdin EOF: a slow drain would hang 30s and fail withTimeout(3s).
                                        awaitCancellation()
                                    }
                                }
                            }
                            stdinClosedBeforeCancel.set(true)
                            awaitCancellation()
                        } catch (e: CancellationException) {
                            cancelled.set(true)
                            throw e
                        }
                    }
                },
            )

        val events = runBlocking { withTimeout(3.seconds) { runner.run(context(), "hi").toList() } }

        assertTrue(cancelled.get(), "guard failure must cancel the process immediately")
        assertFalse(stdinClosedBeforeCancel.get(), "guard failure must not wait for a graceful stdin drain")
        val incomplete = events.filterIsInstance<RunnerEvent.SandboxDenialsIncomplete>()
        assertEquals(listOf(AcpRunner.DENIALS_UNREAD), incomplete.map { it.reason })
        val failed = assertIs<RunnerEvent.TurnFailed>(events.last())
        assertTrue("protected_workspace_root" in failed.reason, failed.reason)
    }

    private fun runStartupError(
        denial: SandboxDenial,
        failAt: String,
        errorJson: String,
    ): List<RunnerEvent> {
        initGitRepo(workspace)
        val runner =
            sandboxedRunner(
                stopGrace = 2.seconds,
                launch = { spec ->
                    channelFlow {
                        send(ProcessEvent.Started(42))
                        val stdin = checkNotNull(spec.stdinLines)
                        for (line in stdin) {
                            when {
                                "\"initialize\"" in line ->
                                    send(
                                        ProcessEvent.Line(
                                            Stream.Stdout,
                                            """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentInfo":{"name":"Antigravity ACP Server","version":"1.5.26"}}}""",
                                        ),
                                    )
                                "\"session/new\"" in line && failAt == "session/new" -> {
                                    send(ProcessEvent.Line(Stream.Stdout, errorJson))
                                    while (!stdin.receiveCatching().isClosed) {
                                        // Wait for stdin EOF.
                                    }
                                    send(ProcessEvent.Exited(0, denials = listOf(denial)))
                                    return@channelFlow
                                }
                                "\"session/new\"" in line ->
                                    send(
                                        ProcessEvent.Line(
                                            Stream.Stdout,
                                            """{"jsonrpc":"2.0","id":2,"result":{"sessionId":"s-1"}}""",
                                        ),
                                    )
                                "\"session/set_model\"" in line && failAt == "session/set_model" -> {
                                    send(ProcessEvent.Line(Stream.Stdout, errorJson))
                                    while (!stdin.receiveCatching().isClosed) {
                                        // Wait for stdin EOF.
                                    }
                                    send(ProcessEvent.Exited(0, denials = listOf(denial)))
                                    return@channelFlow
                                }
                            }
                        }
                    }
                },
            )
        return runBlocking { withTimeout(5.seconds) { runner.run(context(), "hi").toList() } }
    }

    private fun sandboxedRunner(
        preset: String? = "agy",
        stopGrace: Duration,
        launch: (LaunchSpec) -> Flow<ProcessEvent>,
    ): AcpRunner {
        val fakeHome = dir.resolve("home").createDirectories()
        val loopHome = dir.resolve("loop-home").createDirectories()
        val settings =
            if (preset != null) {
                AcpSettings(command = "agy acp", preset = preset, model = "gemini-4-neon-high", strictMcp = true)
            } else {
                AcpSettings(command = "my-acp", preset = null, model = null, strictMcp = false)
            }
        return AcpRunner(
            settings = settings,
            hostEnv = mapOf("HOME" to fakeHome.toString(), "PATH" to System.getenv("PATH"), "LOOP_HOME" to loopHome.toString()),
            allowedEnvNames = emptySet(),
            addedEnv = emptyMap(),
            launchProcess = launch,
            stopGrace = stopGrace,
            runnerSandbox = FakeRunnerSandbox(loopHome),
            unlockAgentHome = { Result.success(Unit) },
        )
    }

    private fun context(): AttemptContext =
        AttemptContext(
            projectId = ProjectId("p"),
            issue =
                Issue(
                    id = "default:t-1",
                    identifier = "t-1",
                    title = "T",
                    state = "todo",
                    priority = 1,
                    labels = emptyList(),
                    blockedBy = emptyList(),
                    description = "",
                    createdAt = kotlin.time.Instant.fromEpochSeconds(0),
                ),
            attemptId = AttemptId("att-1"),
            runId = RunId("run-1"),
            workspace = workspace,
            env = emptyMap(),
        )

    private fun initGitRepo(repo: Path) {
        if (repo.resolve(".git").toFile().exists()) return

        fun git(vararg args: String) {
            val p =
                ProcessBuilder(listOf("git") + args)
                    .directory(repo.toFile())
                    .redirectErrorStream(true)
                    .start()
            val out = p.inputStream.bufferedReader().readText()
            check(p.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $out" }
        }
        git("init", "-b", "main")
        git("config", "user.name", "Test")
        git("config", "user.email", "test@example.com")
        repo.resolve("README.md").writeText("init\n")
        git("add", "README.md")
        git("commit", "-m", "init")
    }
}
