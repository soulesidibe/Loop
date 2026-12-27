package loop.cli

import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.terminal.Terminal
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** Loop-645: the line that says what a command does while it works. */
class LiveLineTest {
    private enum class Step(
        override val text: String,
        override val slow: String,
    ) : LiveStep {
        FIRST("Asking GitHub", "GitHub is slow"),
        SECOND("Counting the tests", "there are many"),
    }

    private val time = TestTimeSource()

    private fun terminal(
        width: Int = 60,
        interactive: Boolean = true,
        level: AnsiLevel = AnsiLevel.NONE,
    ): Pair<Terminal, LiveRecorder> = LiveRecorder(level, width, interactive).let { it.terminal to it }

    /** The last thing drawn, without the spinner. The thread of the line can draw at any time, but only the present step. */
    private fun LiveRecorder.last(): String = stdout().substringAfterLast("\r").substringBefore("$ESC[K").drop(4)

    @Test
    fun `it says the step, then the seconds after one, then what is slow after five`() {
        val (terminal, recorder) = terminal()
        LiveLine(terminal, moves = true, symbols = true, time).use { live ->
            fun after(step: () -> Unit): String {
                step()
                live.above {}
                return recorder.last()
            }

            assertEquals("Asking GitHub", after { live.show(Step.FIRST) })
            assertEquals("Asking GitHub", after { time += 900.milliseconds })
            assertEquals("Asking GitHub  1s", after { time += 200.milliseconds })
            assertEquals("Asking GitHub  5s, GitHub is slow", after { time += 4.seconds })
            assertEquals("Counting the tests", after { live.show(Step.SECOND) })
        }
    }

    @Test
    fun `the lines that stay are written with the live line erased, which is drawn again after them`() {
        val (terminal, recorder) = terminal()
        LiveLine(terminal, moves = true, symbols = true, time).use { live ->
            live.show(Step.FIRST)
            live.above {
                terminal.println("one")
                terminal.println("two")
            }

            assertContains(recorder.stdout(), "\r$ESC[2Kone\ntwo\n\r  ")
            assertEquals("Asking GitHub", recorder.last())
        }
    }

    @Test
    fun `Enter leaves no copy of the line, and nothing is erased when no line is drawn`() {
        val (terminal, recorder) = terminal()
        LiveLine(terminal, moves = true, symbols = true, time).use { live ->
            live.entered()
            assertEquals("", recorder.stdout())

            live.show(Step.FIRST)
            live.entered()

            assertContains(recorder.stdout(), "$ESC[K\r$ESC[2K$ESC[1A\r$ESC[2K\r  ")
            assertEquals("Asking GitHub", recorder.last())
        }
    }

    @Test
    fun `it hides the cursor, gives it back at the end, and draws nothing after`() {
        val (terminal, recorder) = terminal()
        val live = LiveLine(terminal, moves = true, symbols = true, time)
        live.show(Step.FIRST)
        live.close()
        val closed = recorder.stdout()

        live.show(Step.SECOND)
        live.above { terminal.println("after") }
        live.close()
        Thread.sleep(200)

        assertTrue(closed.startsWith("$ESC[?25l"), closed)
        assertTrue(closed.endsWith("\r$ESC[2K$ESC[?25h"), closed)
        assertEquals(closed + "after\n", recorder.stdout())
    }

    @Test
    fun `it moves by itself`() {
        val (terminal, recorder) = terminal()
        LiveLine(terminal, moves = true, symbols = true, time).use { live ->
            live.show(Step.FIRST)
            val end = System.nanoTime() + 10_000_000_000
            while (recorder.stdout().count { it == '\r' } < 4 && System.nanoTime() < end) Thread.sleep(20)
        }

        val frames = Regex("\r {2}(.) Asking").findAll(recorder.stdout()).map { it.groupValues[1] }.toList()
        assertTrue(frames.distinct().size >= 3, frames.toString())
    }

    @Test
    fun `it is never wider than the terminal, where it could not be erased`() {
        for (width in listOf(3, 10, 20, 30)) {
            val (terminal, recorder) = terminal(width)
            LiveLine(terminal, moves = true, symbols = true, time).use { live ->
                live.show(Step.FIRST)
                time += 6.seconds
                live.above {}
                assertTrue(recorder.last().length <= maxOf(width - 5, 0), "$width: ${recorder.last()}")
            }
        }
    }

    @Test
    fun `a width that the terminal does not know still gives the whole text`() {
        val (terminal, recorder) = terminal(width = 0)
        LiveLine(terminal, moves = true, symbols = true, time).use { live ->
            live.show(Step.FIRST)
            live.above {}
            assertEquals("Asking GitHub", recorder.last())
        }
    }

    @Test
    fun `it follows a window that gets smaller during a step`() {
        val (terminal, recorder) = terminal()
        LiveLine(terminal, moves = true, symbols = true, time).use { live ->
            live.show(Step.FIRST)
            recorder.width = 12
            val end = System.nanoTime() + 20_000_000_000
            while (recorder.last() != "Asking " && System.nanoTime() < end) Thread.sleep(20)
            assertEquals("Asking ", recorder.last())
        }
    }

    @Test
    fun `a command that throws, or that a signal stops, gives the cursor back`() {
        val (terminal, recorder) = terminal()
        runCatching {
            LiveLine(terminal, moves = true, symbols = true, time).use { live ->
                live.show(Step.FIRST)
                error("it broke")
            }
        }
        assertTrue(recorder.stdout().endsWith("\r$ESC[2K$ESC[?25h"), recorder.stdout())

        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process =
            ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), StoppedCommand::class.java.name)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        try {
            val output = process.inputStream.bufferedReader()
            val started = StringBuilder()
            while ("Asking GitHub" !in started) started.append(output.read().also { check(it >= 0) { "it ended: $started" } }.toChar())
            // SIGTERM, which runs the same hook as Ctrl-C. Not by the process itself, which would close its output.
            process.toHandle().destroy()

            assertTrue(output.readText().endsWith("\r$ESC[2K$ESC[?25h"))
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    fun `a step that starts while the process already stops shows nothing and does not fail`() {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process =
            ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), LateCommand::class.java.name)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()

        assertEquals("one\nno failure\n", process.inputStream.bufferedReader().readText())
    }

    /** A command whose first step comes after its process started to stop. */
    object LateCommand {
        @JvmStatic
        fun main(args: Array<String>) {
            val terminal = Terminal(ansiLevel = AnsiLevel.NONE, width = 60, interactive = true)
            val late = {
                LiveLine(terminal, moves = true, symbols = false).use { live ->
                    live.show(Step.FIRST)
                    live.above { println("one") }
                }
            }
            Runtime.getRuntime().addShutdownHook(Thread { println(runCatching(late).exceptionOrNull() ?: "no failure") })
        }
    }

    /** A command that a signal stops while its live line moves. */
    object StoppedCommand {
        @JvmStatic
        fun main(args: Array<String>) {
            val terminal = Terminal(ansiLevel = AnsiLevel.NONE, width = 60, interactive = true)
            LiveLine(terminal, moves = true, symbols = false).use { live ->
                live.show(Step.FIRST)
                Thread.sleep(60_000)
            }
        }
    }

    @Test
    fun `it writes nothing where it does not move, and the lines still print`() {
        val (terminal, recorder) = terminal()
        LiveLine(terminal, moves = false, symbols = true, time).use { live ->
            live.show(Step.FIRST)
            live.above { terminal.println("one") }
        }

        assertEquals("one\n", recorder.stdout())
    }

    @Test
    fun `with no symbols its spinner is ASCII, and with no color it has no style`() {
        val (plain, ascii) = terminal()
        LiveLine(plain, moves = true, symbols = false, time).use { it.show(Step.FIRST) }
        val (colored, color) = terminal(level = AnsiLevel.ANSI256)
        LiveLine(colored, moves = true, symbols = true, time).use { it.show(Step.FIRST) }

        assertTrue(ascii.stdout().all { it.code < 128 }, ascii.stdout())
        assertFalse(Regex("$ESC\\[[0-9;]*m") in ascii.stdout(), ascii.stdout())
        assertContains(color.stdout(), "$ESC[38;5;32;1m")
    }

    @Test
    fun `it moves only at a terminal that can, and in no CI job`() {
        val (terminal, _) = terminal()
        val (pipe, _) = terminal(interactive = false)
        val xterm = mapOf("TERM" to "xterm-256color")

        assertTrue(LiveLine.movesOn(terminal, xterm))
        assertTrue(LiveLine.movesOn(terminal, xterm + ("CI" to "false")))
        assertFalse(LiveLine.movesOn(pipe, xterm))
        assertFalse(LiveLine.movesOn(terminal, mapOf("TERM" to "dumb")))
        assertFalse(LiveLine.movesOn(terminal, emptyMap()))
        assertFalse(LiveLine.movesOn(terminal, xterm + ("CI" to "true")))
        assertFalse(LiveLine.movesOn(terminal, xterm + ("CI" to "1")))
    }

    private companion object {
        const val ESC = "\u001b"
    }
}
