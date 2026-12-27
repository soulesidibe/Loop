package loop.runner.codex

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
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
import loop.api.SandboxDenial
import loop.runner.process.ProcessGroupLauncher
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What becomes of the sandbox denials of a Codex app server that Loop ends before it ends by itself. */
class KilledDenialsTest {
    private val root = createTempDirectory("loop-codex-killed").toRealPath()

    @Test
    fun `a cancelled turn's denials are reported at the stop`() =
        runBlocking {
            val denial = SandboxDenial("file-read-data", "/Users/me/.ssh/id_ed25519")
            val server = FakeAppServer.write(root.resolve("server")) { handshake() }
            val runner =
                CodexAppServerRunner(
                    CodexAppServerSettings(server.command, readTimeout = FakeAppServer.READ_TIMEOUT, strictMcp = false),
                    hostEnv = mapOf("PATH" to System.getenv("PATH"), "HOME" to root.resolve("home").createDirectories().toString()),
                    allowedEnvNames = emptySet(),
                    addedEnv = emptyMap(),
                    launchProcess = ProcessGroupLauncher()::launch,
                    sandbox =
                        CodexSandbox(
                            FakeRunnerSandbox(root.resolve("loop-home").createDirectories(), listOf(denial)),
                            tempRoot = root.resolve("tmp").createDirectories(),
                        ),
                )
            val context =
                AttemptContext(
                    runId = RunId("run-1"),
                    projectId = ProjectId("project-1"),
                    issue = Issue("t-1", "t-1", "Codex", "todo", null, emptyList(), emptyList(), null, null),
                    attemptId = AttemptId("attempt-1"),
                    workspace = root.resolve("workspace").createDirectories(),
                    env = emptyMap(),
                )
            val session = checkNotNull(runner.openSession(context))
            val reports = mutableListOf<RunnerEvent>()
            withTimeout(30.seconds) {
                val turn = launch { session.runTurn("Work", 1).collect { reports += it } }
                while (reports.none { it is RunnerEvent.SessionStarted }) delay(20.milliseconds)
                turn.cancelAndJoin()
                session.stop { reports += it }
            }
            val said =
                reports.mapNotNull {
                    when (it) {
                        is RunnerEvent.SandboxDenied -> "denied ${it.target}"
                        is RunnerEvent.SandboxDenialsIncomplete -> "incomplete ${it.reason}"
                        else -> null
                    }
                }
            assertEquals(listOf("denied ${denial.target}"), said)
        }
}
