package loop.cli

import com.github.ajalt.colormath.model.Ansi256
import com.github.ajalt.mordant.rendering.TextColors.Companion.color
import com.github.ajalt.mordant.rendering.TextStyle
import com.github.ajalt.mordant.rendering.TextStyles.bold
import com.github.ajalt.mordant.rendering.TextStyles.underline
import com.github.ajalt.mordant.terminal.Terminal
import loop.core.events.PrintableText

/**
 * Loop-645: how a piece of text looks at a terminal, the one place of the CLI that names a color. The colors are fixed ones
 * of the 256, with a contrast of 3 or more on white and on black, since a terminal can draw a bold color of its theme in a
 * bright shade that nobody reads on white. A look is never the only sign of a state: the text says it too.
 */
internal enum class Look(
    private val style: TextStyle,
) {
    /** A title, or the name of a line. */
    STRONG(bold.style),

    /** A command to run. */
    COMMAND(color(BLUE) + bold),
    LINK(color(BLUE) + underline),
    OK(color(GREEN)),

    /** A part that is on, or a success. */
    GOOD(color(GREEN) + bold),
    WARNING(color(Ansi256(166)) + bold),

    /** The word of a line that failed. */
    FAIL((color(Ansi256(231)) on color(Ansi256(160))) + bold),

    /** A sentence on a failure. */
    FAILURE(color(Ansi256(196)) + bold),
    OFF(color(Ansi256(134)) + bold),
    ;

    operator fun invoke(text: String): String = style(text)
}

private val BLUE = Ansi256(32)
private val GREEN = Ansi256(28)

/** A piece of a text, with its [look], or null as the terminal writes it. */
internal class Span(
    val text: String,
    val look: Look? = null,
)

/** A line that starts with a [state] word in a column of [width]: the [name] of what it is on, what is [found] and its [fix]. */
internal class StateLine(
    val state: Span,
    val width: Int,
    val name: String,
    val found: String,
    val fix: String?,
    /** Whether the line needs the user, so an empty line stands on each side of it. */
    val apart: Boolean = false,
    /** Whether a line break in a value becomes a space. */
    val oneLine: Boolean = false,
)

/**
 * Loop-645: prints a command's text with space and color for a person at a terminal. A command uses it only when
 * [laidOut], and prints its plain lines otherwise, so a pipe or a file gets no empty line, no wrap and no style, whatever
 * the environment says. With `NO_COLOR` or on a `dumb` terminal, mordant leaves the styles out and the space stays.
 *
 * A text goes through [redact] whole, before it is split, styled or wrapped, since a secret matches only as it is. What is
 * printed comes from the redacted text alone: when [redact] or the removal of control characters changes a line, it
 * prints with no style but its state word.
 */
internal class TerminalText(
    private val terminal: Terminal,
    /** Called for each text, never kept as a value, since a command can learn a secret while it runs. */
    private val redact: (String) -> String,
    private val print: (String) -> Unit,
) {
    /** Whether a person reads the output. mordant alone would also color a pipe, with `FORCE_COLOR` for example. */
    val laidOut: Boolean get() = terminal.terminalInfo.outputInteractive

    private var spaced = false

    /** One empty line before the next text, however often it is asked for, and none after the last text. */
    fun space() {
        spaced = true
    }

    /** [text] as a paragraph of its own. */
    fun paragraph(
        text: String,
        look: Look? = null,
    ) {
        space()
        val width = width()
        lines(listOf(Span(safe(text), look)), width).forEach(::put)
        space()
    }

    fun states(lines: List<StateLine>) {
        val width = width()
        for (line in lines) {
            if (line.apart) space()
            val body = body(line).flatMap { lines(it, width - line.width) }
            val word = line.state.look?.invoke(line.state.text) ?: line.state.text
            put(word + " ".repeat(line.width - line.state.text.length) + body.first())
            body.drop(1).forEach { put(" ".repeat(line.width) + it) }
            if (line.apart) space()
        }
    }

    /**
     * The paragraphs beside the state word: what was found, then the fix. A text that the redactor changes is one paragraph
     * with no style, since the secret can start in one part and end in the next.
     */
    private fun body(line: StateLine): List<List<Span>> {
        val raw = whole(line.name, line.found, line.fix)
        val redacted = redact(raw)
        if (redacted != raw) return listOf(listOf(Span(redact(clean(redacted, line.oneLine)))))
        val (name, found, fix) = listOf(line.name, line.found, line.fix).map { it?.let { text -> clean(text, line.oneLine) } }
        val shown = whole(name, found, fix)
        redact(shown).let { if (it != shown) return listOf(listOf(Span(it))) }
        return listOfNotNull(
            listOf(Span("$name:", Look.STRONG), Span(" ")) + marked(found.orEmpty(), LINK),
            fix?.let { listOf(Span("Fix:", Look.STRONG), Span(" ")) + marked(it, LINK, BACKQUOTED, LOOP, GIT_CONFIG) + Span(".") },
        )
    }

    private fun whole(
        name: String?,
        found: String?,
        fix: String?,
    ) = "$name: $found" + fix?.let { ". Fix: $it." }.orEmpty()

    /**
     * [text] with no secret and nothing that moves the cursor or styles the text. It is redacted again at the end, since an
     * escape code right before a token hides its start from the first pass.
     */
    private fun safe(text: String): String = redact(clean(redact(text), oneLine = false))

    /** [text] with no escape code, no hidden character and, but for a line break, no other control character. */
    private fun clean(
        text: String,
        oneLine: Boolean,
    ): String {
        val visible = text.replace(ESCAPE_CODE, "").replace(HIDDEN, "")
        return if (oneLine) PrintableText.oneLine(visible) else visible.replace("\r\n", "\n").replace(CONTROL, " ").trimEnd()
    }

    private fun put(line: String) {
        if (spaced) print("")
        spaced = false
        print(line)
    }

    /** The columns to write in, read again each time, since the user can resize the window. A terminal can say 0. */
    private fun width(): Int =
        terminal
            .updateSize()
            .width
            .takeIf { it > 0 }
            ?.coerceIn(MIN_WIDTH, MAX_WIDTH) ?: DEFAULT_WIDTH

    /** The [look] of the [group] of each match of [pattern]. */
    private class Mark(
        val look: Look,
        val pattern: Regex,
        val group: Int = 0,
    )

    /** [text] with the look of the mark that matches first, then of the next one after it. */
    private fun marked(
        text: String,
        vararg marks: Mark,
    ): List<Span> {
        val spans = mutableListOf<Span>()
        var from = 0
        while (from < text.length) {
            val (mark, match) =
                marks
                    .mapNotNull { mark -> mark.pattern.find(text, from)?.let { mark to it } }
                    .minByOrNull { (_, match) -> match.range.first } ?: break
            val range = match.groups[mark.group]?.range ?: match.range
            spans += Span(text.substring(from, range.first))
            spans += Span(text.substring(range), mark.look)
            spans += Span(text.substring(range.last + 1, match.range.last + 1))
            from = match.range.last + 1
        }
        return spans + Span(text.substring(from))
    }

    /** [spans] as lines of [width], broken between words and never inside a span that is a command or a link, which a person copies. */
    private fun lines(
        spans: List<Span>,
        width: Int,
    ): List<String> {
        val lines = mutableListOf(mutableListOf<Span>())
        var used = 0
        var gap = ""
        var word = mutableListOf<Span>()

        fun newLine() {
            lines += mutableListOf<Span>()
            used = 0
            gap = ""
        }

        fun endWord() {
            if (word.isEmpty()) return
            val size = word.sumOf { it.text.codePointCount(0, it.text.length) }
            if (used > 0 && used + gap.length + size > width) newLine()
            // The space between two words of one look has it too, so the look is one piece.
            val look = word.first().look.takeIf { it == lines.last().lastOrNull()?.look }
            lines.last() += Span(gap, look)
            lines.last() += word
            used += gap.length + size
            gap = ""
            word = mutableListOf()
        }
        for (span in spans) {
            if (span.look == Look.COMMAND || span.look == Look.LINK) {
                word += span
                continue
            }
            for (piece in PIECE.findAll(span.text).map { it.value }) {
                when {
                    piece == "\n" -> {
                        endWord()
                        newLine()
                    }
                    piece.isBlank() -> {
                        endWord()
                        gap += piece
                    }
                    else -> word += Span(piece, span.look)
                }
            }
        }
        endWord()
        return lines.map(::styled)
    }

    /** The text of [spans], with one style code around the pieces side by side that have one look. */
    private fun styled(spans: List<Span>): String {
        val line = spans.filter { it.text.isNotEmpty() }
        val text = StringBuilder()
        var from = 0
        while (from < line.size) {
            val look = line[from].look
            val end = (from until line.size).firstOrNull { line[it].look != look } ?: line.size
            val piece = line.subList(from, end).joinToString("") { it.text }
            text.append(look?.invoke(piece) ?: piece)
            from = end
        }
        return text.toString()
    }

    private companion object {
        const val DEFAULT_WIDTH = 80
        const val MIN_WIDTH = 40

        /** Longer lines are hard to read, however wide the window is. */
        const val MAX_WIDTH = 100

        val PIECE = Regex("\n| +|[^ \n]+")

        /** The escape codes that style text, move the cursor or make a link. One with no end is not a code, and keeps its text. */
        val ESCAPE_CODE = Regex("\u001b(?:\\[[0-?]*[ -/]*[@-~]|][^\u0007\u001b]*(?:\u0007|\u001b\\\\))")

        /** The characters that show nothing and can split a secret, so they go and leave no space. */
        val HIDDEN = Regex("[[\\p{Cf}\\p{Cc}]&&[^\\s\u0085]]")

        /** Every control, format or separator character but a space and a line break. */
        val CONTROL = Regex("[[\\p{C}\\p{Z}]&&[^ \n]]")

        val LINK = Mark(Look.LINK, Regex("""https?://[^\s<>"'`]*[^\s<>"'`.,;:!?)]"""))
        val BACKQUOTED = Mark(Look.COMMAND, Regex("`([^`\n]+)`"), group = 1)

        /**
         * A `loop` command in a sentence, with the item of `loop keychain`, its options, an issue id and a `<placeholder>`. The fix that a
         * runner plugin gives is plain text, so a pattern finds the command there too.
         */
        val LOOP =
            Mark(
                Look.COMMAND,
                listOf(
                    "keychain (?:set|remove) [^\\s,;]*[^\\s,;.)]",
                    "tool ${TOOL_SUBCOMMANDS.anyOf()}",
                    "operator ${OPERATOR_SUBCOMMANDS.anyOf()}",
                    "sign-in ${SIGN_IN_SUBCOMMANDS.anyOf()}",
                    "keychain ${KEYCHAIN_SUBCOMMANDS.anyOf()}",
                    "github-app ${GITHUB_APP_SUBCOMMANDS.anyOf()}",
                    "guard ${GUARD_SUBCOMMANDS.anyOf()}",
                    SUBCOMMAND_NAMES.anyOf(),
                ).joinToString(
                    "|",
                    """(?<![\w./-])loop (?:""",
                    """)(?![\w-])(?: --[a-z][a-z-]*| <[a-z-]+>| [a-z][\w-]*:[\w-]*\w)*+""",
                ).let(::Regex),
            )

        /** The command of the fix of the git identity line. */
        val GIT_CONFIG = Mark(Look.COMMAND, Regex("git config --global [a-zA-Z.]+ <[a-z]+>"))

        private fun Set<String>.anyOf() = joinToString("|", "(?:", ")")
    }
}
