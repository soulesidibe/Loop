package loop.resource.ios

import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class HostCommandTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `a command gets its whole input while it writes, and only the given environment`() {
        val input = ByteArray(1_000_000) { 'x'.code.toByte() }
        assertEquals(input.size, HostCommand.run(listOf("/bin/cat"), stdin = input).out.length)
        assertEquals("a", HostCommand.run(listOf("/bin/sh", "-c", "echo \$ONE\$HOME"), environment = mapOf("ONE" to "a")).out.trim())
    }

    @Test
    fun `a failure gives the exit code and stderr, else stdout`() {
        val ended = HostCommand.run(listOf("/bin/sh", "-c", "echo out; echo err >&2; exit 3"))
        assertEquals(3 to "err", ended.exitCode to ended.reason)
        assertEquals("out", HostCommand.run(listOf("/bin/sh", "-c", "echo out; exit 3")).reason)
    }

    @Test
    fun `a command that writes without end, or does not end, is stopped`() {
        val writes =
            assertFailsWith<IOException> { HostCommand.run(listOf("/bin/sh", "-c", "while :; do echo yes; done"), maxBytes = 10_000) }
        assertContains(writes.message.orEmpty(), "sh wrote more than 10000 bytes")
        val pid = root.resolve("sleep.pid")
        val script = "sleep 30 & echo \$! >$pid; while :; do echo yes; done"
        assertFailsWith<IOException> { HostCommand.run(listOf("/bin/sh", "-c", script), maxBytes = 1_000) }
        ProcessHandle.of(pid.readText().trim().toLong()).ifPresent { it.onExit().get(5, TimeUnit.SECONDS) }
        // It reads none of an input larger than a pipe holds.
        val sleeps =
            assertFailsWith<IOException> {
                HostCommand.run(
                    listOf("/bin/sleep", "30"),
                    timeout = 300.milliseconds,
                    stdin = ByteArray(1_000_000),
                )
            }
        assertContains(sleeps.message.orEmpty(), "sleep timed out")
    }

    @Test
    fun `a cancelled command leaves no child`() {
        val pid = root.resolve("pid")
        val thread =
            Thread { runCatching { HostCommand.run(listOf("/bin/sh", "-c", "sleep 30 & echo \$! >$pid.part; mv $pid.part $pid; wait")) } }
        thread.start()
        val started = System.nanoTime()
        while (!pid.exists() && System.nanoTime() - started < 20.seconds.inWholeNanoseconds) Thread.sleep(10)
        val child = ProcessHandle.of(pid.readText().trim().toLong()).orElseThrow()

        thread.interrupt()

        thread.join(5_000L)
        assertFalse(thread.isAlive)
        child.onExit().get(5, TimeUnit.SECONDS)
        assertTrue(!child.isAlive)
    }
}
