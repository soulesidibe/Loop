package loop.runner.process

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import loop.api.IncompleteDenialsException
import loop.api.RunnerEvent.Output.Stream
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A process killed with [LaunchSpec.kill]: its collection goes on, so what the sandbox denied it is not lost. */
class KillSwitchTest {
    @TempDir
    lateinit var workspace: Path

    private val environment = mapOf("PATH" to "/usr/bin:/bin")
    private val denial = SandboxDenial("file-read-data", "/Users/me/.ssh/id_ed25519")

    /** Records the calls to the commands it wrapped; their denials are [read]. */
    private class Recording(
        private val read: () -> List<SandboxDenial>,
    ) : Sandbox {
        override val kind = "recording"
        val calls = CopyOnWriteArrayList<String>()

        override fun wrap(
            command: SandboxCommand,
            profile: SandboxProfile,
        ): SandboxedCommand =
            object : SandboxedCommand {
                override val argv = command.argv
                override val environment = command.environment

                override fun denials(): List<SandboxDenial> {
                    calls += "denials"
                    return read()
                }

                override fun release() {
                    calls += "release"
                }
            }
    }

    private fun spec(
        kill: KillSwitch,
        sandbox: Sandbox,
        script: String = "echo ready; while true; do sleep 1; done",
    ) = LaunchSpec(listOf("sh", "-c", script), workspace, environment, sandbox = SandboxLaunch(sandbox, SandboxProfile()), kill = kill)

    /** Every event of [spec], with [act] run once the process wrote its first line. */
    private fun launchAll(
        spec: LaunchSpec,
        launcher: ProcessGroupLauncher = ProcessGroupLauncher(),
        act: suspend () -> Unit,
    ): List<ProcessEvent> =
        runBlocking {
            withTimeout(20.seconds) {
                val ready = CompletableDeferred<Unit>()
                val events =
                    async(Dispatchers.IO) {
                        launcher.launch(spec).onEach { if (it is ProcessEvent.Line) ready.complete(Unit) }.toList()
                    }
                ready.await()
                act()
                events.await()
            }
        }

    @Test
    fun `a killed process still hands back its last output and its denials, then its end`() {
        val kill = KillSwitch()
        val sandbox = Recording { listOf(denial) }
        val script = "trap 'echo last; exit 3' TERM; echo ready; while true; do sleep 0.1; done"

        val events = launchAll(spec(kill, sandbox, script)) { kill.kill() }

        assertEquals(ProcessEvent.Exited(3, listOf(denial)), events.last())
        assertEquals(
            listOf("ready", "last"),
            events.filterIsInstance<ProcessEvent.Line>().filter { it.stream == Stream.Stdout }.map { it.text },
        )
        assertEquals(listOf("denials", "release"), sandbox.calls)
    }

    /** [act] on the ending of a launched `sh -c [script]` that wrote its first line, each signal to its group [slow] late. */
    private fun <T> ending(
        script: String,
        slow: Duration,
        act: suspend (ProcessEnding, Channel<String>) -> T,
    ): T =
        runBlocking {
            withTimeout(60.seconds) {
                val events = Channel<ProcessEvent>(Channel.UNLIMITED)
                val stdin = Channel<String>(Channel.UNLIMITED)
                val ending = ProcessEnding(events, sandboxed = true)
                val late =
                    GroupSignaller { pgid, signal ->
                        Thread.sleep(slow.inWholeMilliseconds)
                        ShellGroupSignaller.signal(pgid, signal)
                    }
                val ready = CompletableDeferred<Unit>()
                val spec = spec(ending.switch, Recording { listOf(denial) }, script).copy(stdinLines = stdin)
                ending.job =
                    launch(Dispatchers.IO) {
                        ProcessGroupLauncher(signaller = late).launch(spec).collect {
                            ending.observe(it)
                            events.send(it)
                            if (it is ProcessEvent.Line) ready.complete(Unit)
                        }
                    }
                ready.await()
                act(ending, stdin)
            }
        }

    @Test
    fun `a process that exits within the grace is in time though the cleanup of its group outlasts it, with its denials`() {
        val (inTime, events) =
            ending("echo ready; read line", slow = 3.seconds) { ending, stdin ->
                stdin.close()
                ending.exit(2.seconds) to ending.drain()
            }

        assertTrue(inTime)
        assertEquals(listOf(denial), events.filterIsInstance<ProcessEvent.Exited>().single().denials)
    }

    @Test
    fun `a process that stays past the grace is killed, however slow its signals, with its denials`() {
        val (inTime, events) =
            ending("echo ready; while true; do sleep 1; done", slow = 3.seconds) { ending, stdin ->
                stdin.close()
                ending.exit(1.seconds) to ending.drain()
            }

        assertFalse(inTime)
        assertEquals(listOf(denial), events.filterIsInstance<ProcessEvent.Exited>().single().denials)
    }

    @Test
    fun `a process ended before its start was heard is kept for the stop, with its denials`() {
        val ending = ProcessEnding(Channel(Channel.UNLIMITED), sandboxed = true)
        val unreported = UnreportedEndings<String>()

        unreported.add(ending, "turn-1")
        ending.observe(ProcessEvent.Started(1))

        val (kept, ids) = unreported.take().single()
        assertEquals("turn-1", ids)
        assertTrue(kept.unsettled)
    }

    @Test
    fun `a process that ignores SIGTERM is killed, with its denials`() {
        val kill = KillSwitch()

        val events =
            launchAll(
                spec(kill, Recording { listOf(denial) }, "trap '' TERM; echo ready; while true; do sleep 0.1; done"),
                ProcessGroupLauncher(gracePeriod = 300.milliseconds),
            ) { kill.kill() }

        assertEquals(ProcessEvent.Exited(137, listOf(denial)), events.last())
    }

    @Test
    fun `a kill before the start starts nothing, and the wrapped command is released`() {
        val kill = KillSwitch().apply { kill() }
        val sandbox = Recording { listOf(denial) }

        val events =
            runBlocking {
                withTimeout(10.seconds) {
                    ProcessGroupLauncher().launch(spec(kill, sandbox, "touch started")).toList().also { kill.awaitGone() }
                }
            }

        assertEquals(emptyList(), events)
        assertEquals(listOf("release"), sandbox.calls)
        assertFalse(workspace.resolve("started").exists())
    }

    @Test
    fun `a kill during the start kills the process as soon as it exists`() {
        val kill = KillSwitch()
        val launcher = ProcessGroupLauncher(start = { builder -> kill.kill().let { builder.start() } })

        val events = runBlocking { withTimeout(10.seconds) { launcher.launch(spec(kill, Recording { listOf(denial) })).toList() } }

        assertIs<ProcessEvent.Started>(events.first())
        assertEquals(listOf(denial), assertIs<ProcessEvent.Exited>(events.last()).denials)
    }

    @Test
    fun `a second kill, and one after the end, change nothing`() {
        val kill = KillSwitch()
        val sandbox = Recording { listOf(denial) }

        val events = launchAll(spec(kill, sandbox)) { repeat(2) { kill.kill() } }
        kill.kill()

        assertEquals(1, events.count { it is ProcessEvent.Exited })
        assertEquals(listOf("denials", "release"), sandbox.calls)
    }

    @Test
    fun `a switch that is never used changes nothing, and says when the process is gone`() {
        val kill = KillSwitch()

        val events =
            runBlocking {
                withTimeout(10.seconds) {
                    ProcessGroupLauncher().launch(spec(kill, Recording { listOf(denial) }, "exit 4")).toList().also { kill.awaitGone() }
                }
            }

        assertEquals(ProcessEvent.Exited(4, listOf(denial)), events.last())
    }

    @Test
    fun `the process is gone before its denials are read, and the read can be ended with what it has`() {
        val kill = KillSwitch()
        val sandbox =
            Recording {
                try {
                    Thread.sleep(60_000)
                    emptyList()
                } catch (e: InterruptedException) {
                    throw IncompleteDenialsException("stopped", listOf(denial))
                }
            }

        val events =
            launchAll(spec(kill, sandbox)) {
                kill.kill()
                kill.awaitGone()
                while (sandbox.calls.isEmpty()) delay(10)
                kill.endRead()
            }

        val reason = "the recording sandbox handed back only some of its denials before Loop stopped waiting"
        val exited = assertIs<ProcessEvent.Exited>(events.last())
        assertEquals(listOf(denial), exited.denials)
        assertEquals(IncompleteDenials(null, reason), exited.incomplete)
        assertEquals(listOf("denials", "release"), sandbox.calls)
    }

    @Test
    fun `the end of the process comes with its exit code after its last line and before its denials are read`() {
        val read = CompletableDeferred<Unit>()
        val spec = spec(KillSwitch(), Recording { runBlocking { read.await() }.let { listOf(denial) } }, "echo why >&2; exit 4")

        val events =
            runBlocking {
                // The read ends only once the end was heard, so this never ends when it comes after the read.
                withTimeout(20.seconds) {
                    ProcessGroupLauncher().launch(spec).onEach { if (it is ProcessEvent.Ended) read.complete(Unit) }.toList()
                }
            }

        assertEquals(
            listOf(ProcessEvent.Line(Stream.Stderr, "why"), ProcessEvent.Ended(4), ProcessEvent.Exited(4, listOf(denial))),
            events.drop(1),
        )
    }

    @Test
    fun `without a switch only the exit is told`() {
        val spec = spec(KillSwitch(), Recording { emptyList() }, "exit 4").copy(kill = null)

        val events = runBlocking { withTimeout(20.seconds) { ProcessGroupLauncher().launch(spec).toList() } }

        assertEquals(listOf<ProcessEvent>(ProcessEvent.Exited(4)), events.drop(1))
    }

    @Test
    fun `the read limit of an ending ends the read with what it had`() {
        val stopped = { throw IncompleteDenialsException("stopped", listOf(denial)) }
        val sandbox =
            Recording {
                try {
                    Thread.sleep(600_000)
                    emptyList()
                } catch (e: InterruptedException) {
                    stopped()
                }
            }

        val events =
            runBlocking {
                withTimeout(30.seconds) {
                    val events = Channel<ProcessEvent>(Channel.UNLIMITED)
                    val ending = ProcessEnding(events, sandboxed = true, readLimit = 300.milliseconds)
                    ending.job =
                        launch(Dispatchers.IO) {
                            ProcessGroupLauncher().launch(spec(ending.switch, sandbox, "exit 0")).collect {
                                ending.observe(it)
                                events.send(it)
                            }
                        }
                    ending.exit(20.seconds)
                    ending.drain()
                }
            }

        val exited = assertIs<ProcessEvent.Exited>(events.last())
        assertEquals(listOf(denial), exited.denials)
        assertTrue("before Loop stopped waiting" in exited.incomplete?.reason.orEmpty(), exited.toString())
    }

    @Test
    fun `a read ended before it began leaves the denials unknown, and the end still comes`() {
        val kill = KillSwitch()

        val events =
            launchAll(spec(kill, Recording { Thread.sleep(60_000).let { emptyList() } })) {
                kill.endRead()
                kill.kill()
            }

        val exited = assertIs<ProcessEvent.Exited>(events.last())
        assertEquals(emptyList(), exited.denials)
        assertEquals("the recording sandbox did not hand back its denials before Loop stopped waiting", exited.incomplete?.reason)
    }

    @Test
    fun `a process that not even SIGKILL ends does not hold the flow`() {
        val kill = KillSwitch()
        val signals = CopyOnWriteArrayList<String>()
        // The group looks alive for ever, and the process handle below ignores every kill.
        val signaller =
            GroupSignaller { _, signal ->
                signals += signal
                GroupSignalResult.Members
            }
        val real = CompletableDeferred<Process>()
        val launcher =
            ProcessGroupLauncher(
                gracePeriod = 200.milliseconds,
                signaller = signaller,
                start = { builder -> Unkillable(builder.start().also { real.complete(it) }) },
            )

        val events =
            try {
                launchAll(spec(kill, Recording { listOf(denial) }, "trap '' TERM; echo ready; while true; do sleep 0.1; done"), launcher) {
                    kill.kill()
                }
            } finally {
                runBlocking { real.await() }.destroyForcibly()
            }

        assertEquals(ProcessEvent.Exited(ProcessGroupLauncher.SURVIVED, listOf(denial)), events.last())
        assertTrue(events.any { it is ProcessEvent.Line && "still alive after SIGKILL" in it.text }, events.toString())
        assertEquals(listOf("TERM", "KILL"), signals.filter { it != "0" }, "one kill, not a second one for the end")
    }

    @Test
    fun `a sandbox that cannot wrap the command says the process is gone`() {
        val kill = KillSwitch()
        val broken =
            object : Sandbox {
                override val kind = "broken"

                override fun wrap(
                    command: SandboxCommand,
                    profile: SandboxProfile,
                ): SandboxedCommand = error("no profile")
            }

        val events =
            runBlocking {
                withTimeout(10.seconds) { ProcessGroupLauncher().launch(spec(kill, broken)).toList().also { kill.awaitGone() } }
            }

        assertIs<ProcessEvent.SpawnFailed>(events.single())
    }

    @Test
    fun `a collection cancelled during a kill waits for it, and never kills beside it`() {
        val kill = KillSwitch()
        val signalling = AtomicInteger()
        val beside = AtomicInteger()
        val killing = CompletableDeferred<Unit>()
        val signaller =
            GroupSignaller { pgid, signal ->
                if (signalling.incrementAndGet() > 1) beside.incrementAndGet()
                killing.complete(Unit)
                Thread.sleep(300)
                ShellGroupSignaller.signal(pgid, signal).also { signalling.decrementAndGet() }
            }

        runBlocking {
            withTimeout(30.seconds) {
                val ready = CompletableDeferred<Unit>()
                val collecting =
                    launch(Dispatchers.IO) {
                        ProcessGroupLauncher(signaller = signaller)
                            .launch(spec(kill, Recording { listOf(denial) }, "trap '' TERM; echo ready; while true; do sleep 0.1; done"))
                            .collect { if (it is ProcessEvent.Line) ready.complete(Unit) }
                    }
                ready.await()
                kill.kill()
                killing.await()
                collecting.cancelAndJoin()
            }
        }

        assertEquals(0, beside.get())
    }

    @Test
    fun `a signal whose shell never ends is given up as failed`() {
        val stuck = workspace.resolve("stuck-sh").also { it.writeText("#!/bin/sh\nexec sleep 60\n") }
        stuck.toFile().setExecutable(true)

        val sent = ShellGroupSignaller.signal(1, "0", shell = stuck.toString(), limit = 500.milliseconds)

        assertEquals("the kill command did not end within 500ms", assertIs<GroupSignalResult.Failed>(sent).message)
    }

    @Test
    fun `a cancelled collection still kills the process, reads nothing and says it is gone`() {
        val kill = KillSwitch()
        val sandbox = Recording { listOf(denial) }

        runBlocking {
            withTimeout(10.seconds) {
                val ready = CompletableDeferred<Unit>()
                val collecting =
                    launch(Dispatchers.IO) {
                        ProcessGroupLauncher().launch(spec(kill, sandbox)).collect { if (it is ProcessEvent.Line) ready.complete(Unit) }
                    }
                ready.await()
                kill.kill()
                delay(1)
                collecting.cancelAndJoin()
                kill.awaitGone()
            }
        }

        assertEquals("release", sandbox.calls.last())
    }

    /** [real], whose every kill does nothing, as a process stuck in the kernel. */
    private class Unkillable(
        private val real: Process,
    ) : Process() {
        override fun getOutputStream() = real.outputStream

        override fun getInputStream() = real.inputStream

        override fun getErrorStream() = real.errorStream

        override fun waitFor() = real.waitFor()

        override fun exitValue() = real.exitValue()

        override fun destroy() = Unit

        override fun destroyForcibly() = this

        override fun isAlive() = real.isAlive

        override fun pid() = real.pid()

        override fun toHandle(): ProcessHandle = real.toHandle()
    }
}
