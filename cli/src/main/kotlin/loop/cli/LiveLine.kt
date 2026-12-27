package loop.cli

import com.github.ajalt.mordant.terminal.Terminal
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * What a command does now, for its [LiveLine]: a fixed [text], never a value of the project, and what the line adds when the
 * step is [slow]. The line is drawn while the command still reads its secrets, so nothing of it goes through a redactor.
 */
internal interface LiveStep {
    val text: String
    val slow: String
}

/**
 * Loop-645: the last line of a terminal while a command works, a spinner and what the command does now, so a wait never looks
 * like a command that hangs. The seconds come after [SECONDS_AFTER], and what is slow after [SLOW_AFTER]. The lines that stay
 * go [above] it.
 *
 * It only draws when [moves]. It hides the cursor while it draws, and gives it back when it closes, by Ctrl-C too.
 */
internal class LiveLine(
    private val terminal: Terminal,
    private val moves: Boolean,
    private val symbols: Boolean,
    private val time: TimeSource = TimeSource.Monotonic,
) : AutoCloseable {
    private val lock = ReentrantLock()
    private val ended = lock.newCondition()
    private var step: LiveStep? = null
    private var since: TimeMark = time.markNow()
    private var width = 0
    private var frame = 0
    private var drawn = false
    private var closed = false
    private val hook = Thread { erase() }

    /** Shows [step] from now on, with its own count of seconds. */
    fun show(step: LiveStep) {
        if (!moves) return
        lock.withLock {
            if (closed) return
            val first = this.step == null
            this.step = step
            since = time.markNow()
            measure()
            if (first && !start()) return
            draw()
        }
    }

    /** Runs [print], whose lines stay, with the live line out of their way. */
    fun above(print: () -> Unit) =
        lock.withLock {
            if (drawn) terminal.rawPrint(ERASE)
            drawn = false
            print()
            draw()
        }

    /** The user pressed Enter, which moved the cursor to a new line: the old one goes too, and the cursor is back on it. */
    fun entered() =
        lock.withLock {
            if (drawn) terminal.rawPrint(ERASE + UP + ERASE)
            drawn = false
            draw()
        }

    /** The line goes, and the cursor is back. */
    override fun close() {
        erase()
        // Refused once the JVM shuts down, when the hook runs.
        runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
    }

    private fun erase() =
        lock.withLock {
            if (step != null && !closed) terminal.rawPrint(ERASE + SHOW_CURSOR)
            closed = true
            drawn = false
            ended.signalAll()
        }

    /** False, with nothing drawn from then on, when the JVM already shuts down and could not give the cursor back. */
    private fun start(): Boolean {
        if (runCatching { Runtime.getRuntime().addShutdownHook(hook) }.isFailure) {
            closed = true
            return false
        }
        terminal.rawPrint(HIDE_CURSOR)
        thread(isDaemon = true, name = "loop-live-line") {
            lock.withLock {
                while (!closed) {
                    ended.await(TICK.inWholeMilliseconds, TimeUnit.MILLISECONDS)
                    frame++
                    if (frame % FRAMES_PER_MEASURE == 0) measure()
                    draw()
                }
            }
        }
        return true
    }

    /** Reads the width, which changes when the user resizes the window. Not at each frame, since mordant can start a program for it. */
    private fun measure() {
        width = terminal.updateSize().width.takeIf { it > 0 } ?: UNKNOWN_WIDTH
    }

    private fun draw() {
        val now = step?.takeIf { !closed } ?: return
        terminal.rawPrint("\r" + line(now, since.elapsedNow()) + ERASE_REST)
        drawn = true
    }

    /** The line of [step] after [elapsed], cut to the width, since a line that wraps is not erased whole. */
    private fun line(
        step: LiveStep,
        elapsed: Duration,
    ): String {
        val frames = if (symbols) FRAMES else ASCII_FRAMES
        val seconds = if (elapsed >= SECONDS_AFTER) "  ${elapsed.inWholeSeconds}s" else ""
        val slow = if (elapsed >= SLOW_AFTER) ", ${step.slow}" else ""
        val room = (width - 1 - LEAD).coerceAtLeast(0)
        val text = step.text.take(room)
        val quiet = (seconds + slow).take(room - text.length)
        val spinner = Look.COMMAND(frames[frame % frames.length].toString())
        // Through the terminal, which leaves the styles out with NO_COLOR.
        return terminal.render("  $spinner $text" + if (quiet.isEmpty()) "" else Look.QUIET(quiet))
    }

    companion object {
        private const val FRAMES = "⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏"
        private const val ASCII_FRAMES = "|/-\\"

        /** The columns before the text: the margin, the spinner and a space. */
        private const val LEAD = 4
        private val TICK = 80.milliseconds

        /** About one second. */
        private const val FRAMES_PER_MEASURE = 12

        /** For a terminal that says 0. */
        private const val UNKNOWN_WIDTH = 80
        private val SECONDS_AFTER = 1.seconds
        private val SLOW_AFTER = 5.seconds
        private const val ERASE = "\r\u001b[2K"
        private const val UP = "\u001b[1A"
        private const val ERASE_REST = "\u001b[K"
        private const val HIDE_CURSOR = "\u001b[?25l"
        private const val SHOW_CURSOR = "\u001b[?25h"

        /**
         * Whether a line can move on [terminal]: a person reads it, and it can move its cursor, so not a `dumb` one. A CI job
         * can say that its log is a terminal, and there each frame would stay.
         */
        fun movesOn(
            terminal: Terminal,
            env: Map<String, String>,
        ): Boolean =
            terminal.terminalInfo.outputInteractive &&
                env["TERM"].orEmpty() !in setOf("", "dumb") &&
                env["CI"].orEmpty() in setOf("", "false")
    }
}
