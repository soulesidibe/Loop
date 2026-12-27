package loop.cli

import com.github.ajalt.colormath.model.Ansi256
import com.github.ajalt.mordant.rendering.TextColors.Companion.color
import com.github.ajalt.mordant.rendering.TextStyle
import com.github.ajalt.mordant.rendering.TextStyles.bold
import com.github.ajalt.mordant.rendering.TextStyles.underline
import com.github.ajalt.mordant.terminal.Terminal
import loop.core.events.PrintableText
import java.util.Locale
import kotlin.time.Duration
import kotlin.time.DurationUnit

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

    /** A part that is on. */
    ON(color(GREEN)),

    /** A check that passed. */
    GOOD(color(GREEN) + bold),
    WARNING(color(Ansi256(166)) + bold),
    FAILURE(color(Ansi256(196)) + bold),
    OFF(color(Ansi256(134)) + bold),

    /** What nobody has to read, such as the details of a check that passed. */
    QUIET(color(Ansi256(243))),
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

/** The state that a line starts with: its [symbol], or its [word] in a column of [width] where the terminal has no symbols. */
internal enum class Sign(
    val symbol: String,
    val word: String,
    val width: Int,
    val look: Look,
) {
    OK("✓", "ok", 6, Look.GOOD),
    WARN("▲", "warn", 6, Look.WARNING),
    FAIL("✗", "fail", 6, Look.FAILURE),
    ON("●", "on", 9, Look.ON),
    OFF("○", "off", 9, Look.OFF),
    UNKNOWN("?", "unknown", 9, Look.QUIET),
}

/** A line that starts with a [sign]: the [name] of what it is on, what is [found] and its [fix]. */
internal class StateLine(
    val sign: Sign,
    val name: String,
    val found: String,
    val fix: String?,
    /** Whether the line needs the user, so an empty line stands on each side of it and its text is not quiet. */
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
 * prints with no style but its sign.
 */
internal class TerminalText(
    private val terminal: Terminal,
    /** Called for each text, never kept as a value, since a command can learn a secret while it runs. */
    private val redact: (String) -> String,
    /** Whether the terminal can show a [Sign.symbol], [canShowSymbols]. */
    private val symbols: Boolean = true,
    /** The line under the text while the command works, if there is one now. */
    private val live: () -> LiveLine? = { null },
    /** Prints with no line break after it, for a question. */
    private val prompt: (String) -> Unit = {},
    private val print: (String) -> Unit,
) {
    /** Whether a person reads the output. mordant alone would also color a pipe, with `FORCE_COLOR` for example. */
    val laidOut: Boolean get() = terminal.terminalInfo.outputInteractive

    private var spaced = false

    /** One empty line before the next text, however often it is asked for, and none after the last text. */
    fun space() {
        spaced = true
    }

    /** The name of the command, and of what it works on. */
    fun header(
        command: String,
        on: String?,
    ) = paragraph(listOf(Span(command, Look.STRONG)) + on?.let { listOf(Span("  "), Span(safe(it), Look.QUIET)) }.orEmpty())

    /** [text] as a paragraph of its own. */
    fun paragraph(
        text: String,
        look: Look? = null,
    ) = paragraph(listOf(Span(safe(text), look)))

    /** [text] as a paragraph, its links and its commands styled, and with [label] the start of it: up to a colon, a comma or a period. */
    fun sentence(
        text: String,
        label: Look? = null,
    ) = paragraph(spans(text, label))

    /** [text] right under what the user typed. */
    fun under(text: String) = put(Block(MARGIN + 2, Span(""), spans(text)))

    fun list(items: List<String>) {
        space()
        put(*items.map { Block(MARGIN, Span("- "), spans(it)) }.toTypedArray())
        space()
    }

    /** [steps] with a number each. */
    fun steps(steps: List<Step>) {
        val width = "${steps.size}. ".length
        steps.forEachIndexed { index, step ->
            space()
            val first = Block(MARGIN, Span("${index + 1}. ".padStart(width)), spans(step.text, Look.STRONG.takeIf { step.named }))
            put(first, *step.under.map { Block(MARGIN + width, Span(""), spans(it)) }.toTypedArray())
            step.copy?.let { copy(listOf(it)) }
        }
        space()
    }

    /** [lines] as they are, from the first column and never broken, since the user copies them. */
    fun copy(lines: List<String>) {
        space()
        put(lines.map { safe(it) })
        space()
    }

    /** [question] with its [default], and the cursor after it. */
    fun ask(
        question: String,
        default: String?,
    ) {
        val end = default?.let { " [$it]" }.orEmpty() + ":"
        val whole = question + end
        val spans =
            if (changes(
                    whole,
                )
            ) {
                listOf(Span(safe(whole)))
            } else {
                listOf(Span(flat(visible(question), false), Look.STRONG), Span(flat(visible(end), false)))
            }
        val lines = lines(listOf(Block(MARGIN, Span("? ", Look.COMMAND), spans)))
        space()
        if (lines.size > 1) put(lines.dropLast(1))
        if (spaced) print("")
        spaced = false
        prompt(lines.last() + " ")
    }

    /** [text] for a sentence, or as one text with no style when the redactor changes it. */
    private fun spans(
        text: String,
        label: Look? = null,
    ): List<Span> {
        if (changes(text)) return listOf(Span(safe(text)))
        val shown = flat(visible(text), false)
        val end = if (label == null) 0 else LABEL_END.find(shown)?.let { it.range.first + 1 } ?: shown.length
        return listOf(Span(shown.take(end), label)) +
            marked(shown.drop(end), null, LINK, BACKQUOTED, SHELL, GIT_CONFIG, LOOP, BUTTON, ANSWER)
    }

    /** Whether the redactor finds a secret in [text], as it is or as a terminal would show it. */
    private fun changes(
        text: String,
        oneLine: Boolean = false,
    ): Boolean = visible(text).let { seen -> listOf(text, seen, flat(seen, oneLine)) }.any { redact(it) != it }

    /** How many checks failed, warned and passed, none of them named when it is 0, and how long they [took]. */
    fun result(
        failed: Int,
        warned: Int,
        passed: Int,
        took: Duration,
    ) {
        val counts =
            listOf(
                Triple(Sign.FAIL, failed, "failed"),
                Triple(Sign.WARN, warned, if (warned == 1) "warning" else "warnings"),
                Triple(Sign.OK, passed, "passed"),
            ).filter { (_, count) -> count > 0 }
                .flatMap { (sign, count, word) ->
                    listOf(Span((if (symbols) "${sign.symbol} " else "") + "$count $word", sign.look), Span("   "))
                }
        paragraph(counts + Span(String.format(Locale.ROOT, "in %.1fs", took.toDouble(DurationUnit.SECONDS)), Look.QUIET))
    }

    private fun paragraph(spans: List<Span>) {
        space()
        put(Block(MARGIN, Span(""), spans))
        space()
    }

    fun states(lines: List<StateLine>) {
        for (line in lines) {
            if (line.apart) space()
            put(*blocks(line).toTypedArray())
            if (line.apart) space()
        }
    }

    /** A text [at] a column, after its [lead], under which its next lines start. */
    private class Block(
        val at: Int,
        val lead: Span,
        val spans: List<Span>,
    ) {
        val textAt = at + lead.text.length
    }

    /** What was found, after the sign, then the fix under it. */
    private fun blocks(line: StateLine): List<Block> {
        val sign = if (symbols) "${line.sign.symbol} " else line.sign.word.padEnd(line.sign.width)
        val (found, fix) = body(line)
        val first = Block(MARGIN, Span(sign, line.sign.look), found)
        val arrow = if (symbols) Span("→ ", Look.COMMAND) else Span("Fix: ", Look.STRONG)
        return listOfNotNull(first, fix?.let { Block(first.textAt, arrow, it) })
    }

    private fun put(vararg blocks: Block) = put(lines(blocks.toList()))

    private fun lines(blocks: List<Block>): List<String> {
        val width = width()
        return blocks.flatMap { block ->
            lines(block.spans, width - block.textAt).mapIndexed { index, line ->
                if (index > 0) return@mapIndexed " ".repeat(block.textAt) + line
                val lead = block.lead.text.trimEnd()
                " ".repeat(block.at) + (block.lead.look?.invoke(lead) ?: lead) + block.lead.text.drop(lead.length) + line
            }
        }
    }

    private fun put(lines: List<String>) {
        // The terminal gets them at once, so the live line is drawn again only after the last one.
        val print = {
            if (spaced) print("")
            spaced = false
            lines.forEach { print(it) }
        }
        live()?.above(print) ?: print()
    }

    /**
     * What was found, then the fix. A text that the redactor changes is one text with no style, since the secret can start in
     * one part and end in the next.
     */
    private fun body(line: StateLine): Pair<List<Span>, List<Span>?> {
        val raw = whole(line.name, line.found, line.fix)
        val (name, found, fix) =
            listOf(line.name, line.found, line.fix).map { it?.let { text -> flat(visible(text), line.oneLine) } }
        val shown = whole(name, found, fix)
        if (listOf(raw, visible(raw), shown).any { redact(it) != it }) return listOf(Span(safe(raw, line.oneLine))) to null
        val quiet = if (line.apart) null else Look.QUIET
        return Pair(
            listOf(Span(name.orEmpty(), Look.STRONG), Span("  ")) + marked(found.orEmpty(), quiet, LINK),
            fix?.let { marked(it, null, LINK, BACKQUOTED, LOOP, GIT_CONFIG) + Span(".") },
        )
    }

    private fun whole(
        name: String?,
        found: String?,
        fix: String?,
    ) = "$name: $found" + fix?.let { ". Fix: $it." }.orEmpty()

    /**
     * [text] with no secret and nothing that moves the cursor or styles the text. It is redacted after each change, since a
     * secret matches only as it is: a hidden character in it hides it from the first pass, and a changed space from the last.
     */
    private fun safe(
        text: String,
        oneLine: Boolean = false,
    ): String = redact(flat(redact(visible(redact(text))), oneLine))

    /** [text] with no escape code and no hidden character. */
    private fun visible(text: String): String = text.replace(ESCAPE_CODE, "").replace(HIDDEN, "")

    /** [text] with no control character but a line break, and none of these with [oneLine]. */
    private fun flat(
        text: String,
        oneLine: Boolean,
    ): String = if (oneLine) PrintableText.oneLine(text) else text.replace("\r\n", "\n").replace(CONTROL, " ").trimEnd()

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

    /** [text] with the look of the mark that matches first, then of the next one after it, and [plain] between them. */
    private fun marked(
        text: String,
        plain: Look?,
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
            spans += Span(text.substring(from, range.first), plain)
            spans += Span(text.substring(range), mark.look)
            spans += Span(text.substring(range.last + 1, match.range.last + 1), plain)
            from = match.range.last + 1
        }
        return spans + Span(text.substring(from), plain)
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

    companion object {
        /** Whether the output has every symbol of a [Sign] and of a [LiveLine]: without UTF-8 it shows a question mark for each. */
        fun canShowSymbols(): Boolean =
            System.out
                .charset()
                .newEncoder()
                .canEncode("✓▲✗●○→⠋")

        private const val DEFAULT_WIDTH = 80

        /** The columns before each line. */
        private const val MARGIN = 2
        private const val MIN_WIDTH = 40

        /** Longer lines are hard to read, however wide the window is. */
        private const val MAX_WIDTH = 100

        private val PIECE = Regex("\n| +|[^ \n]+")

        /** The escape codes that style text, move the cursor or make a link. One with no end is not a code, and keeps its text. */
        private val ESCAPE_CODE = Regex("\u001b(?:\\[[0-?]*[ -/]*[@-~]|][^\u0007\u001b]*(?:\u0007|\u001b\\\\))")

        /** The characters that show nothing and can split a secret, so they go and leave no space. */
        private val HIDDEN = Regex("[[\\p{Cf}\\p{Cc}\uFE00-\uFE0F\u034F\u115F\u1160\u2800\u3164\uFFA0]&&[^\\s\u0085]]")

        /** Every control, format or separator character but a space and a line break. */
        private val CONTROL = Regex("[[\\p{C}\\p{Z}]&&[^ \n]]")

        private val LINK = Mark(Look.LINK, Regex("""https?://[^\s<>"'`]*[^\s<>"'`.,;:!?)]"""))
        private val BACKQUOTED = Mark(Look.COMMAND, Regex("`([^`\n]+)`"), group = 1)

        /**
         * A `loop` command in a sentence, with the item of `loop keychain`, its options, an issue id and a `<placeholder>`. The fix that a
         * runner plugin gives is plain text, so a pattern finds the command there too.
         */
        private val LOOP =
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

        /** Where the label of a sentence ends, before the space. */
        private val LABEL_END = Regex("[:,.] ")

        /** The commands of other tools in the texts of `loop init`, which a person copies. */
        private val SHELL = Mark(Look.COMMAND, Regex("sudo add-apt-repository .* install git|export [A-Z_]+=<token>"))

        /** What the user clicks on GitHub. */
        private val BUTTON =
            Mark(Look.STRONG, Regex("(?<=[Cc]lick )(?:Create GitHub App|Install|Save)|(?<=Choose )Only select repositories"))

        /** The answers that the text of a question explains. */
        private val ANSWER = Mark(Look.STRONG, Regex("^(?:yes|existing)(?= (?:makes|keeps|takes) )|(?<=[.] )no(?= keeps your token)"))

        /** The command of the fix of the git identity line. */
        private val GIT_CONFIG = Mark(Look.COMMAND, Regex("git config --global [a-zA-Z.]+ <[a-z]+>"))

        private fun Set<String>.anyOf() = joinToString("|", "(?:", ")")
    }
}
