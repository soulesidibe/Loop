package loop.resource.ios

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.io.InputStream
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.inputStream
import kotlin.io.path.listDirectoryEntries
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@EnabledOnOs(OS.MAC)
class HostTerminalsTest {
    @Test
    fun `the number of a listed terminal that closes stays taken until the end of the run`() {
        val (terminal, name) = newTerminal()
        HostTerminals.open().use { terminals ->
            assertContains(terminals.listed, name)
            terminal.close()
            assertTrue(within5Seconds { name.exists() }, "$name is free")

            val (next, nextName) = newTerminal()
            next.use { assertFalse(nextName in terminals.listed, "$nextName is refused to the simulator") }
        }
        assertTrue(within5Seconds { !name.exists() }, "$name is still taken")
    }

    private fun terminals(): Set<Path> = Path.of("/dev").listDirectoryEntries("ttys[0-9][0-9][0-9]*").toSet()

    private fun newTerminal(): Pair<InputStream, Path> {
        val before = terminals()
        val made = runCatching { Path.of("/dev/ptmx").inputStream() }.getOrNull()
        assumeTrue(made != null, "a sandbox gives no terminal")
        return made!! to (terminals() - before).first()
    }

    private fun within5Seconds(condition: () -> Boolean): Boolean {
        val end = System.nanoTime() + 5_000_000_000L
        while (!condition() && System.nanoTime() < end) Thread.sleep(10)
        return condition()
    }
}
