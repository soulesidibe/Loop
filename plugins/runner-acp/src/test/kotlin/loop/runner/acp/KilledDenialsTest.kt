package loop.runner.acp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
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
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What becomes of the sandbox denials of an ACP agent that Loop ends before it ends by itself. */
class KilledDenialsTest {
    private val root = createTempDirectory("loop-acp-killed").toRealPath()

    /** An agent that reads its first request, writes [asked] and never answers, in [sandbox]; it then does [next]. */
    private fun silent(
        asked: Path,
        sandbox: RunnerSandbox,
        next: String = "sleep 1000",
    ): AcpRunner {
        val agent = root.resolve("agent.sh")
        agent.writeText("#!/bin/sh\nIFS= read -r line\n: > '$asked'\n$next\n")
        agent.setPosixFilePermissions(PosixFilePermissions.fromString("rwxr-xr-x"))
        return AcpRunner(
            settings = AcpSettings(command = agent.toString(), preset = null, model = null, strictMcp = false),
            hostEnv = mapOf("PATH" to System.getenv("PATH"), "HOME" to root.resolve("home").createDirectories().toString()),
            allowedEnvNames = emptySet(),
            addedEnv = emptyMap(),
            launchProcess = ProcessGroupLauncher()::launch,
            runnerSandbox = sandbox,
            unlockAgentHome = { Result.success(Unit) },
        )
    }

    private fun context() =
        AttemptContext(
            runId = RunId("run-1"),
            projectId = ProjectId("project-1"),
            issue = Issue("t-1", "t-1", "Acp", "todo", null, emptyList(), emptyList(), null, null),
            attemptId = AttemptId("attempt-1"),
            workspace = root.resolve("workspace").createDirectories(),
            env = emptyMap(),
        )

    /** The Gemini reviewer collects [AcpRunner.run] this way; its own test cannot run in a sandbox, which needs a login. */
    @Test
    fun `the denials of a run given up at a time limit are read, as those of a reviewer`() =
        runBlocking {
            val asked = root.resolve("asked")
            val reads = AtomicInteger()
            val fake = FakeRunnerSandbox(root.resolve("loop-home").createDirectories())
            val sandbox =
                object : RunnerSandbox by fake {
                    override val sandbox =
                        object : Sandbox by fake.sandbox {
                            override fun wrap(
                                command: SandboxCommand,
                                profile: SandboxProfile,
                            ): SandboxedCommand {
                                val wrapped = fake.sandbox.wrap(command, profile)
                                return object : SandboxedCommand by wrapped {
                                    override fun denials(): List<SandboxDenial> = wrapped.denials().also { reads.incrementAndGet() }
                                }
                            }
                        }
                }
            withTimeout(30.seconds) {
                assertNull(withTimeoutOrNull(3.seconds) { silent(asked, sandbox).run(context(), "Review").collect {} })
            }
            assertTrue(asked.exists(), "the agent started")
            assertEquals(1, reads.get())
        }

    @Test
    fun `a cancelled turn's denials are reported at the stop`() =
        runBlocking {
            val denial = SandboxDenial("file-read-data", "/Users/me/.ssh/id_ed25519")
            val asked = root.resolve("asked")
            val sandbox = FakeRunnerSandbox(root.resolve("loop-home").createDirectories(), listOf(denial))
            val session = checkNotNull(silent(asked, sandbox).openSession(context()))
            val reports = mutableListOf<RunnerEvent>()
            withTimeout(30.seconds) {
                val turn = launch { session.runTurn("Work", 1).collect { reports += it } }
                while (!asked.exists()) delay(20.milliseconds)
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

    @Test
    fun `a turn cancelled while it hands over the denials of an ended agent leaves them to the stop`() =
        runBlocking {
            val denial = SandboxDenial("file-read-data", "/Users/me/.ssh/id_ed25519")
            val sandbox = FakeRunnerSandbox(root.resolve("loop-home").createDirectories(), listOf(denial))
            val session = checkNotNull(silent(root.resolve("asked"), sandbox, next = "exit 3").openSession(context()))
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
            assertEquals(listOf(denial.target), reports.filterIsInstance<RunnerEvent.SandboxDenied>().map { it.target })
            assertEquals(emptyList(), reports.filterIsInstance<RunnerEvent.SandboxDenialsIncomplete>())
        }
}
