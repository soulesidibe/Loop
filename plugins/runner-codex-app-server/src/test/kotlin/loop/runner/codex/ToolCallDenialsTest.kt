package loop.runner.codex

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import loop.api.AgentSession
import loop.api.AttemptContext
import loop.api.AttemptId
import loop.api.FakeRunnerSandbox
import loop.api.IncompleteDenialsException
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
import loop.runner.process.ProcessEnding
import loop.runner.process.ProcessGroupLauncher
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What becomes of the sandbox denials of the `loop tool mcp` child of a client tool call, however the call, the turn or
 * the session ends: each is reported, or a gap is, never nothing.
 */
class ToolCallDenialsTest {
    private val root = createTempDirectory("loop-codex-tool-denials").toRealPath()
    private val denial = SandboxDenial("file-read-data", "/Users/me/.ssh/id_ed25519")
    private val denied = "denied ${denial.target}"
    private val pid = root.resolve("tool-pid")
    private val received = root.resolve("server-received.jsonl")

    /** Completed once the denials of the child are asked for, with whether the child was still alive then. */
    private val asked = CompletableDeferred<Boolean>()
    private val released = CopyOnWriteArrayList<String>()

    private val reports = CopyOnWriteArrayList<RunnerEvent>()

    /** A `loop` launcher that writes its pid, then never answers. */
    private val hanging = launcher("exec sleep 1000")

    /** One that exits before it answers, as `loop tool mcp` does outside an attempt. */
    private val refusing = launcher("echo 'loop tool mcp: run this inside an attempt.' >&2\nexit 4")

    private fun launcher(script: String): Path =
        createTempDirectory(root, "launcher").resolve("loop").also {
            it.writeText("#!/bin/bash\necho \$\$ > '$pid.new'\nmv '$pid.new' '$pid'\n$script\n")
            it.toFile().setExecutable(true)
        }

    /** A read that takes far longer than a test, and hands back [denial] when it is stopped, as the unified log's does. */
    private fun endless(): List<SandboxDenial> =
        try {
            Thread.sleep(600_000)
            emptyList()
        } catch (e: InterruptedException) {
            throw IncompleteDenialsException("the read was stopped", listOf(denial))
        }

    /** The sandbox of the session: the denials of the child are [tool]'s, those of the app server [server]'s. */
    private inner class Scripted(
        private val tool: () -> List<SandboxDenial>,
        private val server: () -> List<SandboxDenial>,
        private val wrap: () -> Unit,
    ) : Sandbox {
        override val kind = "fake"

        override fun wrap(
            command: SandboxCommand,
            profile: SandboxProfile,
        ): SandboxedCommand {
            val child = command.argv.takeLast(2) == listOf("tool", "mcp")
            if (child) wrap()
            return object : SandboxedCommand {
                override val argv = command.argv
                override val environment = command.environment

                override fun denials(): List<SandboxDenial> {
                    if (!child) return server()
                    val alive = pid.exists() && ProcessHandle.of(pid.readText().trim().toLong()).map { it.isAlive }.orElse(false)
                    asked.complete(alive)
                    return tool()
                }

                override fun release() {
                    if (child) released += "child"
                }
            }
        }
    }

    /** A session whose app server calls the tool `comment`, before the turn starts with [early]. */
    private fun session(
        launcher: Path,
        tool: () -> List<SandboxDenial> = { listOf(denial) },
        server: () -> List<SandboxDenial> = { emptyList() },
        wrap: () -> Unit = {},
        early: Boolean = false,
        toolTimeout: Duration = LoopToolCall.TIMEOUT,
        readLimit: Duration = ProcessEnding.READ_LIMIT,
    ): AgentSession {
        val params =
            buildJsonObject {
                put("callId", "call-1")
                put("threadId", FakeAppServer.THREAD_ID)
                put("turnId", FakeAppServer.TURN_ID)
                put("tool", "comment")
                putJsonObject("arguments") { put("text", "Hello") }
            }
        val appServer =
            FakeAppServer.write(root.resolve("server")) {
                if (early) {
                    awaitClient()
                    response(1, FakeAppServer.initializeResult())
                    awaitClient()
                    awaitClient()
                    response(2, FakeAppServer.threadStartResult(FakeAppServer.THREAD_ID))
                    awaitClient()
                    serverRequest(7, "item/tool/call", params)
                    awaitClient()
                    response(3, FakeAppServer.turnStartResult(FakeAppServer.TURN_ID))
                } else {
                    handshake()
                    serverRequest(7, "item/tool/call", params)
                    awaitClient()
                }
                shell("printf '%s\\n' \"\$line\" > '$received'")
                turnCompleted()
            }
        val fake = FakeRunnerSandbox(root.resolve("loop-home").createDirectories())
        val sandbox =
            object : RunnerSandbox by fake {
                override val sandbox: Sandbox = Scripted(tool, server, wrap)
            }
        val config = root.resolve("tool-config.json")
        config.writeText(
            """{"version":1,"project_id":"project-1","workflow_dir":"$root","tracker_kind":"files",""" +
                """"defined_states":["todo","review","needs_info"],"provider":{}}""",
        )
        val runner =
            CodexAppServerRunner(
                CodexAppServerSettings(appServer.command, readTimeout = 60.seconds, strictMcp = false),
                hostEnv = mapOf("PATH" to System.getenv("PATH"), "HOME" to root.resolve("home").createDirectories().toString()),
                allowedEnvNames = emptySet(),
                addedEnv = emptyMap(),
                launchProcess = ProcessGroupLauncher()::launch,
                sandbox = CodexSandbox(sandbox, tempRoot = root.resolve("tmp").createDirectories()),
                toolTimeout = toolTimeout,
                readLimit = readLimit,
            )
        val context =
            AttemptContext(
                runId = RunId("run-1"),
                projectId = ProjectId("project-1"),
                issue = Issue("t-1", "t-1", "Codex", "todo", null, emptyList(), emptyList(), null, null),
                attemptId = AttemptId("attempt-1"),
                workspace = root.resolve("workspace").createDirectories(),
                env = mapOf("LOOP_LAUNCHER" to launcher.toString(), "LOOP_TOOL_CONFIG" to config.toString()),
            )
        return checkNotNull(runner.openSession(context))
    }

    private fun sandboxReports(): List<String> =
        reports.mapNotNull {
            when (it) {
                is RunnerEvent.SandboxDenied -> "denied ${it.target}"
                is RunnerEvent.SandboxDenialsIncomplete -> "incomplete ${it.reason}"
                else -> null
            }
        }

    private fun test(act: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(120.seconds) { act() } }

    private suspend fun AgentSession.turn() = runTurn("Work", 1).collect { reports += it }

    private suspend fun AgentSession.end() = stop { reports += it }

    private suspend fun await(file: Path) {
        while (!file.exists()) delay(20.milliseconds)
    }

    /** The runner's answer to the call, as the app server read it. */
    private fun answer(): String = received.readLines().single()

    @Test
    fun `a turn cancelled during a tool call leaves the denials of the child to the stop, killed first`() =
        test {
            val session = session(hanging)
            val turn = launch { session.turn() }
            await(pid)
            turn.cancelAndJoin()
            assertEquals(emptyList(), sandboxReports())

            session.end()

            assertEquals(listOf(denied), sandboxReports())
            assertEquals(false, asked.await(), "the child was alive when its denials were read")
            assertEquals(listOf("child"), released)
        }

    @Test
    fun `a turn cancelled while the denials of the child are read does not wait for them, and the stop reports them`() =
        test {
            val go = CompletableDeferred<Unit>()
            val session =
                session(
                    FakeLoopTool.write(root).launcher,
                    tool = {
                        runBlocking { go.await() }
                        listOf(denial)
                    },
                )
            val turn = launch { session.turn() }
            asked.await()
            // Would never end if it waited for the read.
            turn.cancelAndJoin()
            assertEquals(emptyList(), sandboxReports())
            go.complete(Unit)

            session.end()

            assertEquals(listOf(denied), sandboxReports())
        }

    @Test
    fun `a turn cancelled while it hands over the denials of the child leaves them to the stop`() =
        test {
            val session = session(FakeLoopTool.write(root).launcher)
            val handed = CompletableDeferred<Unit>()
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

            session.end()

            assertEquals(listOf(denied), sandboxReports())
        }

    @Test
    fun `a session stopped during a tool call, whose answer cannot be sent, reports the denials of the child`() =
        test {
            val session = session(hanging)
            val turn = launch { runCatching { session.turn() } }
            await(pid)

            session.end()
            turn.join()

            assertEquals(listOf(denied), sandboxReports())
            assertEquals(listOf("child"), released)
        }

    @Test
    fun `the denials of a child killed at its timeout are reported in the turn, after the answer`() =
        test {
            val session = session(hanging, toolTimeout = 1.seconds)

            session.turn()

            assertEquals(listOf(denied), sandboxReports())
            assertEquals(false, asked.await(), "the child was alive when its denials were read")
            assertContains(answer(), "did not answer within 1 s")
            assertIs<RunnerEvent.TurnCompleted>(reports.last())
            session.end()
            assertEquals(listOf(denied), sandboxReports(), "reported once")
        }

    @Test
    fun `a child that exits before it answers is answered for at once, however slow its denials`() =
        test {
            val go = CompletableDeferred<Unit>()
            val session =
                session(
                    refusing,
                    tool = {
                        runBlocking { go.await() }
                        listOf(denial)
                    },
                )
            val turn = launch { session.turn() }
            // The app server has the answer while the denials are still being read.
            await(received)
            assertTrue(asked.await().not())
            assertContains(answer(), "exited 4 before answering: loop tool mcp: run this inside an attempt.")
            assertEquals(emptyList(), sandboxReports())
            go.complete(Unit)
            turn.join()

            assertEquals(listOf(denied), sandboxReports())
            session.end()
        }

    @Test
    fun `a read of the child's denials that reaches its limit keeps what it had and says it is incomplete`() =
        test {
            val session = session(FakeLoopTool.write(root).launcher, tool = ::endless, readLimit = 500.milliseconds)

            session.turn()

            val gap = "incomplete the fake sandbox handed back only some of its denials before Loop stopped waiting"
            assertEquals(listOf(denied, gap), sandboxReports())
            assertIs<RunnerEvent.TurnCompleted>(reports.last())
            session.end()
        }

    @Test
    fun `a read of the child's denials that the end of loop run stops is reported as incomplete`() =
        test {
            // What the cli's DenialReads throws at the shutdown.
            val session =
                session(
                    FakeLoopTool.write(root).launcher,
                    tool = { throw IncompleteDenialsException("Loop is stopping", listOf(denial)) },
                )

            session.turn()

            assertEquals(
                listOf(denied, "incomplete the fake sandbox read only some of its denials: Loop is stopping"),
                sandboxReports(),
            )
            session.end()
        }

    @Test
    fun `two endless reads at the stop, the child's and the app server's, are both reported`() =
        test {
            val session = session(hanging, tool = ::endless, server = ::endless, readLimit = 1.seconds)
            val turn = launch { session.turn() }
            await(pid)
            turn.cancelAndJoin()

            session.end()

            val gap = "incomplete the fake sandbox handed back only some of its denials before Loop stopped waiting"
            assertEquals(listOf(denied, gap, denied, gap), sandboxReports())
        }

    @Test
    fun `a call before the turn starts reports the child's denials after the start, with the ids of the turn`() =
        test {
            val session = session(FakeLoopTool.write(root).launcher, early = true)

            session.turn()

            assertEquals(listOf(denied), sandboxReports())
            val started = reports.indexOfFirst { it is RunnerEvent.SessionStarted }
            val report = reports.filterIsInstance<RunnerEvent.SandboxDenied>().single()
            assertTrue(reports.indexOf(report) > started, "$reports")
            assertEquals(FakeAppServer.TURN_ID, report.turnId.value)
            assertEquals((reports[started] as RunnerEvent.SessionStarted).sessionId, report.sessionId)
            session.end()
            assertEquals(listOf(denied), sandboxReports(), "reported once")
        }

    @Test
    fun `a turn cancelled before it starts leaves the child's denials to the stop`() =
        test {
            val session = session(hanging, early = true)
            val turn = launch { session.turn() }
            await(pid)
            turn.cancelAndJoin()
            assertEquals(emptyList(), reports)

            session.end()

            assertEquals(listOf(denied), sandboxReports())
        }

    @Test
    fun `a child the sandbox cannot wrap says why and leaves no gap`() =
        test {
            val session = session(hanging, wrap = { error("no profile") })

            session.turn()
            session.end()

            assertContains(answer(), "the sandbox cannot wrap loop tool mcp (no profile)")
            assertEquals(emptyList(), sandboxReports())
        }

    @Test
    fun `a child that cannot be run says why, and its denials are still read`() =
        test {
            val session = session(root.resolve("no-such-loop"))

            session.turn()
            session.end()

            assertContains(answer(), "loop tool mcp could not start (No such file or directory)")
            assertEquals(listOf(denied), sandboxReports())
        }
}
