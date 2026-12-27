package loop.sandbox.seatbelt

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import loop.api.SandboxPath
import loop.api.SandboxProfile
import loop.runner.process.KillSwitch
import loop.runner.process.LaunchSpec
import loop.runner.process.ProcessEvent
import loop.runner.process.ProcessGroupLauncher
import loop.runner.process.SandboxLaunch
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * The denials of a process that Loop killed, read from the real unified log of macOS. The log is best effort: on a loaded
 * Mac it can lose the last lines of a burst with no sign of it, so a run that misses the forbidden read runs again, at most
 * [RETRIES] times, as the probes of `AgentProfileSeatbeltTest` do. A kill that lost the denials would miss it every time.
 */
@ExtendWith(FailuresOnConsole::class)
class KilledProcessSeatbeltTest {
    @TempDir
    lateinit var folder: Path

    @BeforeEach
    fun realSeatbelt() = RealSeatbelt.require()

    @Test
    fun `a forbidden read right before the kill, after a burst of others, is among the denials`() {
        val runs = mutableListOf<String>()
        repeat(1 + RETRIES) { run ->
            val (secret, exited) = killed(folder.toRealPath().resolve("run-$run"))
            if (exited.denials.any { it.target == secret.toString() }) return
            runs += "${exited.denials.size} denials: ${exited.copy(denials = emptyList())}"
        }
        fail("the forbidden read is missing from every run: $runs")
    }

    /** The forbidden file of a process killed right after it read it, and the end of the process. */
    private fun killed(root: Path): Pair<Path, ProcessEvent.Exited> {
        val workspace = root.resolve("workspace").createDirectories()
        val closed = root.resolve("closed").createDirectories()
        (1..BURST).forEach { closed.resolve("f$it").writeText("x") }
        val secret = closed.resolve("secret").also { it.writeText("x") }
        val script =
            "i=1; while [ \$i -le $BURST ]; do read x < '$closed'/f\$i; i=\$((i+1)); done; " +
                "read x < '$secret'; : > ready; while true; do sleep 1; done"
        val kill = KillSwitch()
        val spec =
            LaunchSpec(
                listOf("/bin/sh", "-c", script),
                workspace,
                mapOf("PATH" to "/usr/bin:/bin"),
                sandbox =
                    SandboxLaunch(
                        SeatbeltProvider().create(),
                        SandboxProfile(
                            writable = listOf(SandboxPath(workspace.toString())),
                            closed = listOf(SandboxPath(closed.toString())),
                        ),
                    ),
                kill = kill,
            )

        val events =
            runBlocking(Dispatchers.IO) {
                withTimeout(3.minutes) {
                    launch {
                        while (!workspace.resolve("ready").exists()) delay(5.milliseconds)
                        kill.kill()
                    }
                    ProcessGroupLauncher().launch(spec).toList()
                }
            }

        return secret to events.filterIsInstance<ProcessEvent.Exited>().single()
    }

    private companion object {
        const val BURST = 300
        const val RETRIES = 2
    }
}
