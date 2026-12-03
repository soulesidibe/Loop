package loop.runner.process

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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

    private fun launchAll(spec: LaunchSpec): List<ProcessEvent> =
        runBlocking { withTimeout(10.seconds) { ProcessGroupLauncher().launch(spec).toList() } }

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
}
