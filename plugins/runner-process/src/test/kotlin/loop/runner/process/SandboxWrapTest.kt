package loop.runner.process

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import loop.api.IncompleteDenialsException
import loop.api.RunnerEvent.Output.Stream
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxException
import loop.api.SandboxPath
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * m5-18: every runner process start goes through [ProcessGroupLauncher], which wraps the command when the attempt has a
 * sandbox and hands back the sandbox's denials when the process ends. The plugin-api test fixtures are not on this
 * module's test classpath, so the sandbox here is a recording one of its own.
 */
class SandboxWrapTest {
    @TempDir
    lateinit var workspace: Path

    /**
     * Wraps a command in `sh -c 'echo wrapped; exec "$@"'` with `WRAPPED=yes` added to its environment, and records each
     * command, each profile and whether the process had ended when its denials were asked for.
     */
    private class RecordingSandbox(
        private val denials: List<SandboxDenial>,
        private val marker: Path,
    ) : Sandbox {
        override val kind = "recording"
        val commands = mutableListOf<SandboxCommand>()
        val profiles = mutableListOf<SandboxProfile>()
        val endedWhenAsked = mutableListOf<Boolean>()

        override fun wrap(
            command: SandboxCommand,
            profile: SandboxProfile,
        ): SandboxedCommand {
            commands += command
            profiles += profile
            return object : SandboxedCommand {
                override val argv = listOf("sh", "-c", "echo wrapped; exec \"\$@\"", "sh") + command.argv
                override val environment = command.environment + ("WRAPPED" to "yes")

                override fun denials(): List<SandboxDenial> {
                    endedWhenAsked += marker.exists()
                    return denials
                }
            }
        }
    }

    private fun launchAll(
        spec: LaunchSpec,
        launcher: ProcessGroupLauncher = ProcessGroupLauncher(),
    ): List<ProcessEvent> = runBlocking { withTimeout(10.seconds) { launcher.launch(spec).toList() } }

    /** A sandbox that wraps nothing and whose denials are [denials]. */
    private fun handing(denials: () -> List<SandboxDenial>): Sandbox =
        object : Sandbox {
            override val kind = "handing"

            override fun wrap(
                command: SandboxCommand,
                profile: SandboxProfile,
            ): SandboxedCommand =
                object : SandboxedCommand {
                    override val argv = command.argv
                    override val environment = command.environment

                    override fun denials(): List<SandboxDenial> = denials()
                }
        }

    private fun sandboxed(sandbox: Sandbox) =
        LaunchSpec(listOf("true"), workspace, environment, sandbox = SandboxLaunch(sandbox, SandboxProfile()))

    private fun List<ProcessEvent>.stdout(): List<String> =
        filterIsInstance<ProcessEvent.Line>().filter { it.stream == Stream.Stdout }.map { it.text }

    private val environment = mapOf("PATH" to "/usr/bin:/bin")

    @Test
    fun `with a sandbox, the wrapped command starts and the sandbox's denials come back when the process ends`() {
        val marker = workspace.resolve("ended")
        val denials =
            listOf(SandboxDenial("file-read-data", "/Users/me/.ssh/id_ed25519"), SandboxDenial("process-exec", "/opt/homebrew/bin/gh"))
        val sandbox = RecordingSandbox(denials, marker)
        val profile = SandboxProfile(writable = listOf(SandboxPath(workspace.toString())))
        val argv = listOf("sh", "-c", "echo \"inside \$WRAPPED\"; touch ended")

        val events = launchAll(LaunchSpec(argv, workspace, environment, sandbox = SandboxLaunch(sandbox, profile)))

        assertEquals(listOf("wrapped", "inside yes"), events.stdout())
        assertEquals(listOf(SandboxCommand(argv, workspace, environment)), sandbox.commands)
        assertEquals(listOf(profile), sandbox.profiles)
        assertEquals(listOf(true), sandbox.endedWhenAsked, "the denials were asked for once, after the process ended")
        val exited = assertIs<ProcessEvent.Exited>(events.last())
        assertEquals(0, exited.exitCode)
        assertEquals(denials, exited.denials)
        assertNull(exited.incomplete, "every denial is known")
    }

    @Test
    fun `with no sandbox, the command starts as it is and the end carries no denial`() {
        val spec = LaunchSpec(listOf("sh", "-c", "echo \"plain \${WRAPPED:-unset}\""), workspace, environment)

        val events = launchAll(spec)

        assertNull(spec.sandbox)
        assertEquals(listOf("plain unset"), events.stdout())
        assertEquals(ProcessEvent.Exited(0), events.last())
        assertEquals(emptyList(), (events.last() as ProcessEvent.Exited).denials)
    }

    @Test
    fun `a sandbox that cannot apply its profile fails the start, naming its kind`() {
        val failing =
            object : Sandbox {
                override val kind = "broken"

                override fun wrap(
                    command: SandboxCommand,
                    profile: SandboxProfile,
                ): SandboxedCommand = throw SandboxException("no profile today")
            }

        val events = launchAll(LaunchSpec(listOf("true"), workspace, environment, sandbox = SandboxLaunch(failing, SandboxProfile())))

        val failed = assertIs<ProcessEvent.SpawnFailed>(events.single())
        assertTrue("broken" in failed.message && "no profile today" in failed.message, failed.message)
    }

    @Test
    fun `denials past the cap are dropped and counted, so the end says how many the audit lost`() {
        val many = (1..7).map { SandboxDenial("file-read-data", "/Users/me/file-$it") }

        val events = launchAll(sandboxed(handing { many }), ProcessGroupLauncher(maxDenials = 5))

        val exited = assertIs<ProcessEvent.Exited>(events.last())
        assertEquals(many.take(5), exited.denials)
        assertEquals(IncompleteDenials(dropped = 2, reason = "the sandbox handed back 7 denials, more than the 5 kept"), exited.incomplete)
        assertTrue(events.any { it is ProcessEvent.Line && it.stream == Stream.Stderr && "7 denials" in it.text }, events.toString())
    }

    @Test
    fun `a sandbox that does not hand back its denials in time leaves them unknown, and the end still comes`() {
        val events =
            launchAll(
                sandboxed(handing { Thread.sleep(60_000).let { emptyList() } }),
                ProcessGroupLauncher(denialsTimeout = 300.milliseconds),
            )

        val exited = assertIs<ProcessEvent.Exited>(events.last())
        assertEquals(emptyList(), exited.denials)
        assertEquals(
            IncompleteDenials(dropped = null, reason = "the handing sandbox did not hand back its denials within 300ms"),
            exited.incomplete,
        )
    }

    @Test
    fun `a sandbox past its limit still hands back the denials it had read`() {
        val read = listOf(SandboxDenial("file-read-data", "/Users/me/.ssh/id_ed25519"))
        val interrupted =
            handing {
                try {
                    Thread.sleep(60_000)
                    emptyList()
                } catch (e: InterruptedException) {
                    throw IncompleteDenialsException("stopped", read)
                }
            }

        val events = launchAll(sandboxed(interrupted), ProcessGroupLauncher(denialsTimeout = 300.milliseconds))

        val exited = assertIs<ProcessEvent.Exited>(events.last())
        assertEquals(read, exited.denials)
        assertEquals(
            IncompleteDenials(dropped = null, reason = "the handing sandbox handed back only some of its denials within 300ms"),
            exited.incomplete,
        )
    }

    @Test
    fun `a sandbox that read only some of its denials hands back those it read, and the end says they are incomplete`() {
        // m5-38: the Seatbelt provider whose log never showed its end marker within its bound.
        val read = List(7) { SandboxDenial("file-read-data", "/secret/$it") }
        val partial = handing { throw IncompleteDenialsException("the unified log did not show its end marker within 2m", read) }

        val events = launchAll(sandboxed(partial), ProcessGroupLauncher(maxDenials = 5))

        val exited = assertIs<ProcessEvent.Exited>(events.last())
        assertEquals(read.take(5), exited.denials)
        assertEquals(
            IncompleteDenials(
                dropped = null,
                reason = "the handing sandbox read only some of its denials: the unified log did not show its end marker within 2m",
            ),
            exited.incomplete,
        )
        assertTrue(events.any { it is ProcessEvent.Line && it.stream == Stream.Stderr && "end marker" in it.text }, events.toString())
    }

    @Test
    fun `a sandbox that throws an Error, in its wrap or its denials, fails the start or leaves the denials unknown`() {
        val broken = handing { throw NotImplementedError("no log reader") }

        val exited = assertIs<ProcessEvent.Exited>(launchAll(sandboxed(broken)).last())
        assertEquals(null, exited.incomplete?.dropped)
        assertTrue("no log reader" in exited.incomplete?.reason.orEmpty(), exited.toString())

        val failing =
            object : Sandbox {
                override val kind = "erring"

                override fun wrap(
                    command: SandboxCommand,
                    profile: SandboxProfile,
                ): SandboxedCommand = throw NotImplementedError("no render")
            }
        val failed = assertIs<ProcessEvent.SpawnFailed>(launchAll(sandboxed(failing)).single())
        assertTrue("erring" in failed.message && "no render" in failed.message, failed.message)
    }

    /** A sandbox that counts the [SandboxedCommand.release] calls of the commands it wrapped, and whether [denials] ran first. */
    private class Releasing : Sandbox {
        override val kind = "releasing"
        val released =
            java.util.concurrent.atomic
                .AtomicInteger()
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()

        override fun wrap(
            command: SandboxCommand,
            profile: SandboxProfile,
        ): SandboxedCommand =
            object : SandboxedCommand {
                override val argv = command.argv
                override val environment = command.environment

                override fun denials(): List<SandboxDenial> = emptyList<SandboxDenial>().also { events += "denials" }

                override fun release() {
                    released.incrementAndGet()
                    events += "release"
                }
            }
    }

    @Test
    fun `the wrapped command is released once, after its denials, when the process ends`() {
        val sandbox = Releasing()

        launchAll(sandboxed(sandbox))

        assertEquals(listOf("denials", "release"), sandbox.events)
    }

    @Test
    fun `a cancelled collection still releases the wrapped command, though its denials are never asked for`() {
        val sandbox = Releasing()
        val spec = LaunchSpec(listOf("sleep", "30"), workspace, environment, sandbox = SandboxLaunch(sandbox, SandboxProfile()))

        runBlocking {
            withTimeout(10.seconds) {
                ProcessGroupLauncher().launch(spec).first { it is ProcessEvent.Started }
            }
        }

        assertEquals(listOf("release"), sandbox.events)
    }

    @Test
    fun `a start that fails after the wrap still releases the wrapped command`() {
        val sandbox = Releasing()
        val missing = workspace.resolve("gone")

        val events = launchAll(LaunchSpec(listOf("true"), missing, environment, sandbox = SandboxLaunch(sandbox, SandboxProfile())))

        assertIs<ProcessEvent.SpawnFailed>(events.single())
        assertEquals(1, sandbox.released.get())
    }
}
