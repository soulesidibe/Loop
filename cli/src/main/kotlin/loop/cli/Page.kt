package loop.cli

import com.github.ajalt.mordant.terminal.Terminal

/** Something the user does: its [text], what belongs [under] it, and a line to [copy]. A [note] has no number and comes last. */
internal class Step(
    val text: String,
    val under: List<String> = emptyList(),
    val copy: String? = null,
    val note: Boolean = false,
    /** Whether the first sentence is the name of the step. */
    val named: Boolean = false,
)

/**
 * Loop-645: what a command that asks and explains says. In a pipe each text is the plain line that it always was, since a
 * script can read it. At a terminal, [TerminalText] gives it space and styles, and titles that a pipe does not get.
 */
internal class Page(
    private val terminal: Terminal,
    private val env: Map<String, String>,
    /** The redactor of the moment, since a command can learn a secret while it runs. */
    private val redact: (String) -> String,
    /** Whether the terminal can show the symbols of a [LiveLine]. */
    private val symbols: Boolean = TerminalText.canShowSymbols(),
    /** Prints with no line break after it, for a question. */
    private val prompt: (String) -> Unit,
    private val print: (String) -> Unit,
) {
    /** The line of a wait, which stays under what is printed meanwhile. */
    @Volatile private var live: LiveLine? = null
    private val shown = TerminalText(terminal, redact, symbols, { live }, prompt, print)
    private val laidOut get() = shown.laidOut

    private fun plain(line: String) = print(redact(line))

    /** The name of the command and of its project, at a terminal only. */
    fun header(
        command: String,
        on: String?,
    ) {
        if (laidOut) shown.header(command, on)
    }

    /** A title, at a terminal only. */
    fun title(text: String) {
        if (laidOut) shown.paragraph(text, Look.STRONG)
    }

    /** An empty line in a pipe. At a terminal, each text has its own. */
    fun gap() {
        if (!laidOut) print("")
    }

    fun say(line: String) = labelled(line, null)

    /** A [line] that says what does not work as the user may think. */
    fun warn(line: String) = labelled(line, Look.WARNING)

    /** A [line] on something that failed, where the command goes on. */
    fun failed(line: String) = labelled(line, Look.FAILURE)

    /** A [line] on something that worked. */
    fun done(line: String) = labelled(line, Look.GOOD)

    private fun labelled(
        line: String,
        label: Look?,
    ) = if (laidOut) shown.sentence(line, label) else plain(line)

    /** A [line] that the user can skip. */
    fun quiet(line: String) = if (laidOut) shown.paragraph(line, Look.QUIET) else plain(line)

    /** What to answer, right under an answer that Loop does not take. */
    fun again(line: String) = if (laidOut) shown.under(line) else plain(line)

    /**
     * [lines], where the ones that start with [ITEM] are a list. With [titled], the first one starts with its title and a
     * colon. The one that starts with [risk] is a warning.
     */
    fun text(
        lines: List<String>,
        titled: Boolean = false,
        risk: String? = null,
    ) {
        if (!laidOut) return lines.forEach(::plain)
        var left = lines
        // A secret can stand on both sides of the colon, and shows in two parts as no part of it matches.
        if (titled && redact(lines.first()) == lines.first()) {
            title(lines.first().substringBefore(": "))
            left = listOf(lines.first().substringAfter(": ")) + lines.drop(1)
        }
        while (left.isNotEmpty()) {
            val items = left.takeWhile { it.startsWith(ITEM) }
            if (items.isEmpty()) {
                val line = left.first()
                if (risk != null && line.startsWith(risk)) warn(line) else say(line)
            } else {
                shown.list(items.map { it.removePrefix(ITEM) })
            }
            left = left.drop(items.size.coerceAtLeast(1))
        }
    }

    /** [steps] with their numbers at a terminal, the notes after them. */
    fun steps(steps: List<Step>) {
        if (!laidOut) return steps.forEach { step -> (listOf(step.text) + step.under + listOfNotNull(step.copy)).forEach(::plain) }
        val (notes, numbered) = steps.partition { it.note }
        shown.steps(numbered)
        notes.forEach { note -> (listOf(note.text) + note.under).forEach(::say) }
    }

    /** Lines that the user copies: at a terminal, alone and never broken. */
    fun copy(vararg lines: String) = if (laidOut) shown.copy(lines.toList()) else lines.forEach(::plain)

    /** Prints [question] with its [default]; the answer comes on the same line. */
    fun ask(
        question: String,
        default: String? = null,
    ) = if (laidOut) shown.ask(question, default) else prompt(redact("$question${default?.let { " [$it]" }.orEmpty()}: "))

    /** Does [work], with a [LiveLine] that says so while it takes. What [work] prints elsewhere goes [above] it. */
    fun <T> during(
        step: LiveStep,
        work: () -> T,
    ): T =
        LiveLine(terminal, LiveLine.movesOn(terminal, env), symbols).use {
            live = it
            try {
                it.show(step)
                work()
            } finally {
                live = null
            }
        }

    /** The user pressed Enter during a wait. */
    fun entered() {
        live?.entered()
    }

    /** Runs [print], which writes lines to the same terminal, with the live line out of their way. */
    fun above(print: () -> Unit) {
        live?.above(print) ?: print()
    }

    private companion object {
        const val ITEM = "  - "
    }
}
