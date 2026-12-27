package loop.cli

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import loop.api.IncompleteDenialsException
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import loop.runner.process.KillSwitch
import loop.runner.process.LaunchSpec
import loop.runner.process.ProcessEvent
import loop.runner.process.ProcessGroupLauncher
import loop.runner.process.SandboxLaunch
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** `loop run` stops while the denials of a killed process are still being read: the read ends, with what it had. */
class DenialReadsTest {
    @TempDir
    lateinit var dir: Path

    private val denial = SandboxDenial("file-read-data", "/Users/me/.ssh/id_ed25519")
    private val reading = CountDownLatch(1)

    private fun sandbox(read: () -> List<SandboxDenial>) =
        object : Sandbox {
            override val kind = "slow"

            override fun wrap(
                command: SandboxCommand,
                profile: SandboxProfile,
            ): SandboxedCommand =
                object : SandboxedCommand {
                    override val argv = command.argv
                    override val environment = command.environment

                    override fun denials(): List<SandboxDenial> = read()
                }
        }

    /** A read that never ends by itself and hands back [denial] when it is interrupted, as the unified log's does. */
    private val endless =
        sandbox {
            reading.countDown()
            try {
                Thread.sleep(60_000)
                emptyList()
            } catch (e: InterruptedException) {
                throw IncompleteDenialsException("interrupted", listOf(denial))
            }
        }

    private fun Sandbox.wrapped() = wrap(SandboxCommand(listOf("true"), dir, emptyMap()), SandboxProfile())

    @Test
    fun `before the end a read hands back what the sandbox does, and its failure as it is`() {
        val reads = DenialReads()

        assertEquals(listOf(denial), reads.of(sandbox { listOf(denial) }).wrapped().denials())
        val failure = assertFailsWith<IllegalStateException> { reads.of(sandbox { error("no log") }).wrapped().denials() }
        assertEquals("no log", failure.message)
    }

    @Test
    fun `a read after the end is not started, and says it is incomplete`() {
        val reads = DenialReads().apply { end() }

        val failure = assertFailsWith<IncompleteDenialsException> { reads.of(endless).wrapped().denials() }

        assertEquals(emptyList(), failure.denials)
        assertTrue("stopping" in failure.message.orEmpty(), failure.message)
        assertEquals(1, reading.count, "the sandbox was asked")
    }

    @Test
    fun `the end stops the read of a killed process, which keeps what it had read`() {
        val reads = DenialReads()
        val kill = KillSwitch()
        val spec =
            LaunchSpec(
                listOf("sh", "-c", "echo ready; exec sleep 30"),
                dir,
                mapOf("PATH" to "/usr/bin:/bin"),
                sandbox = SandboxLaunch(reads.of(endless), SandboxProfile()),
                kill = kill,
            )

        val events =
            runBlocking {
                withTimeout(40.seconds) {
                    val events =
                        async(Dispatchers.IO) {
                            ProcessGroupLauncher().launch(spec).onEach { if (it is ProcessEvent.Line) kill.kill() }.toList()
                        }
                    withContext(Dispatchers.IO) { assertTrue(reading.await(30, TimeUnit.SECONDS), "the denials were never read") }
                    reads.end()
                    events.await()
                }
            }

        val exited = assertIs<ProcessEvent.Exited>(events.last())
        assertEquals(listOf(denial), exited.denials)
        assertTrue("Loop is stopping" in exited.incomplete?.reason.orEmpty(), exited.toString())
    }

    @Test
    fun `the end interrupts no thread that finished its read`() {
        val reads = DenialReads()
        reads.of(sandbox { listOf(denial) }).wrapped().denials()

        reads.end()

        assertFalse(Thread.currentThread().isInterrupted)
    }
}
