package loop.cli

import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.rendering.Size
import com.github.ajalt.mordant.terminal.PrintRequest
import com.github.ajalt.mordant.terminal.Terminal
import com.github.ajalt.mordant.terminal.TerminalInterface
import com.github.ajalt.mordant.terminal.TerminalRecorder

/** A [TerminalRecorder] that a test can read while the thread of a [LiveLine] writes, with a window that can change its [width]. */
internal class LiveRecorder(
    private val level: AnsiLevel = AnsiLevel.NONE,
    @Volatile var width: Int = 60,
    interactive: Boolean = true,
    private val recorder: TerminalRecorder = TerminalRecorder(level, width, inputInteractive = true, outputInteractive = interactive),
) : TerminalInterface by recorder {
    val terminal = Terminal(ansiLevel = level, terminalInterface = this)

    override fun completePrintRequest(request: PrintRequest) = synchronized(recorder) { recorder.completePrintRequest(request) }

    override fun getTerminalSize(): Size = Size(width, 24)

    fun stdout(): String = synchronized(recorder) { recorder.stdout() }
}
