package loop.runner.codex

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import loop.api.AgentSession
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
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What becomes of the sandbox denials of a Codex app server that Loop ends before it ends by itself. */
class KilledDenialsTest {
    private val root = createTempDirectory("loop-codex-killed").toRealPath()
    private val denial = SandboxDenial("file-read-data", "/Users/me/.ssh/id_ed25519")

    /** A session on the fake app server of [steps], each of its processes denied [denial]. */
    private fun session(steps: FakeAppServer.Script.() -> Unit): AgentSession {
        val runner =
            CodexAppServerRunner(
                CodexAppServerSettings(
                    FakeAppServer.write(root.resolve("server"), steps).command,
                    readTimeout = FakeAppServer.READ_TIMEOUT,
                    strictMcp = false,
                ),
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
        return checkNotNull(runner.openSession(context))
    }

    private fun List<RunnerEvent>.sandboxReports(): List<String> =
        mapNotNull {
            when (it) {
                is RunnerEvent.SandboxDenied -> "denied ${it.target}"
                is RunnerEvent.SandboxDenialsIncomplete -> "incomplete ${it.reason}"
                else -> null
            }
        }

    @Test
    fun `a cancelled turn's denials are reported at the stop`() =
        runBlocking {
            val session = session { handshake() }
            val reports = mutableListOf<RunnerEvent>()
            withTimeout(30.seconds) {
                val turn = launch { session.runTurn("Work", 1).collect { reports += it } }
                while (reports.none { it is RunnerEvent.SessionStarted }) delay(20.milliseconds)
                turn.cancelAndJoin()
                session.stop { reports += it }
            }
            assertEquals(listOf("denied ${denial.target}"), reports.sandboxReports())
        }

    @Test
    fun `a turn cancelled while it hands over the denials of an ended app server leaves them to the stop`() =
        runBlocking {
            val session =
                session {
                    handshake()
                    exit(3)
                }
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
    fun `the denials of an app server that a turn replaces reach the stop when the new one never answers`() =
        runBlocking {
            val first = root.resolve("first")
            val second = root.resolve("second")
            val session =
                session {
                    shell("if [ -e '$first' ]; then : > '$second'; sleep 1000; fi; : > '$first'")
                    handshake()
                    turnCompleted()
                    exit(0)
                }
            val reports = mutableListOf<RunnerEvent>()
            withTimeout(60.seconds) {
                session.runTurn("Work", 1).collect { reports += it }
                val hung = launch { session.runTurn("More", 2).collect { reports += it } }
                while (!second.exists()) delay(20.milliseconds)
                hung.cancelAndJoin()
                assertEquals(emptyList(), reports.sandboxReports())
                session.stop { reports += it }
            }
            assertEquals(List(2) { "denied ${denial.target}" }, reports.sandboxReports(), "one for each app server")
        }
}
