package loop.cli

import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.terminal.Terminal
import com.github.ajalt.mordant.terminal.TerminalRecorder
import loop.api.SecretRedactor
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** Loop-645: the layout and the styles of a text at a terminal, and the secrets that stay hidden in it. */
class TerminalTextTest {
    private fun shown(
        level: AnsiLevel = AnsiLevel.NONE,
        width: Int = 60,
        redact: (String) -> String = { it },
        symbols: Boolean = true,
        write: TerminalText.() -> Unit,
    ): String {
        val recorder = TerminalRecorder(level, width, inputInteractive = true, outputInteractive = true)
        val terminal = Terminal(ansiLevel = level, terminalInterface = recorder)
        TerminalText(terminal, redact, symbols) { terminal.println(it) }.write()
        return recorder.stdout()
    }

    private fun line(
        found: String,
        fix: String? = null,
        apart: Boolean = false,
        oneLine: Boolean = false,
    ) = StateLine(Sign.WARN, "git", found, fix, apart, oneLine)

    /** What a color terminal shows of [fix], as the pieces that look like a command. */
    private fun commands(fix: String): List<String> {
        val text = shown(AnsiLevel.TRUECOLOR, width = 100) { states(listOf(line("x", fix))) }.substringAfter(Look.COMMAND("→"))
        val (start, end) = Look.COMMAND("|").split("|")
        return Regex(Regex.escape(start) + "(.*?)" + Regex.escape(end)).findAll(text).map { it.groupValues[1] }.toList()
    }

    @Test
    fun `a long line breaks between words, under its name`() {
        val text = shown(width = 40) { states(listOf(line("one two three four five six seven eight nine", "do this"))) }

        assertEquals("  ▲ git  one two three four five six\n    seven eight nine\n    → do this.\n", text)
    }

    @Test
    fun `a command and a link never break, and a link ends before the mark of the sentence`() {
        val link = "https://github.com/settings/personal-access-tokens/new"
        val text = shown(width = 40) { states(listOf(line("see $link.", "now run loop keychain set github-token, then loop run --once"))) }

        assertEquals(
            "  ▲ git  see\n    $link.\n    → now run\n      loop keychain set github-token,\n      then loop run --once.\n",
            text,
        )
        val color = shown(AnsiLevel.TRUECOLOR) { states(listOf(line("see $link."))) }
        // mordant joins the codes of two styles side by side.
        assertContains(color, Look.LINK(link).removeSuffix("\u001b[39;24m") + "\u001b[38;5;243;24m.")
    }

    @Test
    fun `the loop commands of a fix look like commands, with their options and items`() {
        assertEquals(listOf("loop keychain set gh-token"), commands("run loop keychain set gh-token with the token itself"))
        assertEquals(listOf("loop keychain init", "loop keychain set x"), commands("run loop keychain init, then loop keychain set x"))
        assertEquals(listOf("loop init --force"), commands("run loop init --force, which replaces WORKFLOW.md"))
        assertEquals(listOf("loop sign-in claude-code"), commands("run loop sign-in claude-code"))
        assertEquals(listOf("loop approve <issue>"), commands("read it, then loop approve <issue>"))
        assertEquals(listOf("loop run"), commands("put it where loop run finds it"))
        assertEquals(listOf("mise install", "a"), commands("run `mise install` and `a`"))
        assertEquals(listOf("loop approve default:bl-47"), commands("run loop approve default:bl-47."))
        assertEquals(listOf("loop keychain set gh-token"), commands("run loop keychain set gh-token. Then run it again"))
        assertEquals(listOf("git config --global user.name <value>"), commands("run git config --global user.name <value>"))
        assertEquals(emptyList(), commands("add kinds.code, as the loop does in bin/loop run"))
    }

    @Test
    fun `an empty line stands on each side of a line that needs the user, once, and none at the end`() {
        val text =
            shown {
                states(listOf(line("a"), line("b", apart = true), line("c", apart = true), line("d")))
                paragraph("The end.")
            }

        assertEquals("  ▲ git  a\n\n  ▲ git  b\n\n  ▲ git  c\n\n  ▲ git  d\n\n  The end.\n", text)
    }

    @Test
    fun `a line break of a value stays under the name, or goes where one line is asked for`() {
        val two = shown { states(listOf(line("bad yaml:\r\n  at line 2"))) }
        val one = shown { states(listOf(line("bad yaml:\n  at line 2", oneLine = true))) }

        assertEquals("  ▲ git  bad yaml:\n      at line 2\n", two)
        assertEquals("  ▲ git  bad yaml: at line 2\n", one)
    }

    @Test
    fun `a width that the terminal does not know, or a very small one, still gives lines to read`() {
        val words = List(40) { "word" }.joinToString(" ")

        // Each word but the last of a line needs 5 columns, after a margin of 2.
        assertEquals(76, shown(width = 0) { paragraph(words) }.lines().maxOf { it.length })
        assertEquals(36, shown(width = 5) { paragraph(words) }.lines().maxOf { it.length })
        assertEquals(96, shown(width = 300) { paragraph(words) }.lines().maxOf { it.length })
    }

    @Test
    fun `no color leaves the text and the space`() {
        val write: TerminalText.() -> Unit = {
            states(listOf(line("a", "run loop run", apart = true)))
            paragraph("The end.", Look.FAILURE)
        }

        assertFalse("\u001b" in shown(AnsiLevel.NONE, write = write))
        assertEquals("\n  ▲ git  a\n    → run loop run.\n\n  The end.\n", shown(AnsiLevel.NONE, write = write))
    }

    @Test
    fun `an escape code of a value reaches no terminal`() {
        val value = "a\u001b[31mred\u001b[0m \u001b]8;;https://evil.example\u0007link\u001b]8;;\u0007 back\b\rover\u202e"

        val text = shown(AnsiLevel.TRUECOLOR) { states(listOf(line(value))) }

        assertEquals("  " + Look.WARNING("▲") + " " + Look.STRONG("git") + "  " + Look.QUIET("ared link back over") + "\n", text)
    }

    /** mordant changes an rgb color to a brighter one of the 256, so the colors are named by their number. */
    @Test
    fun `a terminal of 256 colors gets the colors that are readable on white and on black`() {
        val codes =
            Look.entries.associateWith { look ->
                val text = shown(AnsiLevel.ANSI256) { paragraph("word", look) }
                Regex("[34]8;5;([0-9]+)").findAll(text).map { it.groupValues[1].toInt() }.toList()
            }

        assertEquals(emptyList(), codes.getValue(Look.STRONG))
        assertEquals(setOf(32, 28, 166, 196, 134, 243), codes.values.flatten().toSet())
    }

    @Test
    fun `words side by side with one look have one style code`() {
        assertEquals("\n  " + Look.FAILURE("two words") + "\n", shown(AnsiLevel.TRUECOLOR) { paragraph("two words", Look.FAILURE) })
    }

    @Test
    fun `an escape code with no end takes no text with it`() {
        val text = shown { states(listOf(line("it said \u001b]0;title then more\nand more", "do this"))) }

        assertEquals("  ▲ git  it said ]0;title then more\n    and more\n    → do this.\n", text)
    }

    @Test
    fun `a space or a line break that goes takes no style and no fix line with it`() {
        for (found in listOf("npm test  &&  lint", "npm test\t&& lint", "npm test && lint\n")) {
            val text = shown(AnsiLevel.TRUECOLOR) { states(listOf(line(found, "do this", oneLine = true))) }

            val first = "  " + Look.WARNING("▲") + " " + Look.STRONG("git") + "  " + Look.QUIET("npm test && lint")
            assertEquals("$first\n    ${Look.COMMAND("→")} do this.\n", text)
        }
    }

    @Test
    fun `a very long fix of a plugin does not stop the command`() {
        val text = shown { states(listOf(line("x", "loop run" + " <a>".repeat(20_000)))) }

        assertContains(text, "→ ")
    }

    @Test
    fun `a hidden character in a secret does not show it`() {
        val known = SecretRedactor().apply { learn(mapOf("KEY" to "first-part-second-part")) }

        for (hidden in listOf("\u200b", "\u00ad", "\u0007", "\u001b[1m", "\ufe0f", "\u034f", "\u3164")) {
            for (oneLine in listOf(true, false)) {
                val text =
                    shown(redact = known::redact) { states(listOf(line("it said first-part$hidden-second-part", oneLine = oneLine))) }

                assertEquals("  ▲ git: it said [redacted:KEY]\n", text)
            }
        }
    }

    @Test
    fun `a hidden character in a secret of several lines does not show it where one line is asked for`() {
        val known = SecretRedactor().apply { learn(mapOf("KEY" to "BEGIN KEY\nbody of it\nEND KEY")) }

        val text = shown(redact = known::redact) { states(listOf(line("it said BEGIN KEY\n\u200bbody of it\nEND KEY", oneLine = true))) }

        assertEquals("  ▲ git: it said [redacted:KEY]\n", text)
    }

    @Test
    fun `a terminal with no symbols gets words in a column, and the same text`() {
        val lines =
            listOf(
                StateLine(Sign.OK, "git", "version 2", null),
                StateLine(Sign.FAIL, "gh", "not found", "install gh", apart = true),
                StateLine(Sign.UNKNOWN, "Branch rules", "no answer", null),
            )

        val text =
            shown(symbols = false) {
                states(lines)
                result(failed = 1, warned = 2, passed = 0, took = 1240.milliseconds)
            }

        assertEquals(
            "  ok    git  version 2\n\n  fail  gh  not found\n        Fix: install gh.\n\n  unknown  Branch rules  no answer\n\n" +
                "  1 failed   2 warnings   in 1.2s\n",
            text,
        )
        assertTrue(text.all { it.code < 128 }, text)
    }

    @Test
    fun `each sign has its own symbol, so no state needs its color`() {
        assertEquals(
            Sign.entries.size,
            Sign.entries
                .map { it.symbol }
                .toSet()
                .size,
        )
        assertEquals("\n  ✓ 3 passed   in 0.5s\n", shown { result(failed = 0, warned = 0, passed = 3, took = 500.milliseconds) })
    }

    @Test
    fun `a secret is hidden before the line is split, styled or wrapped`() {
        val secret = "first-part-of-it second-part-of-it"
        val key = "BEGIN KEY\nbody of the key\nEND KEY"
        val known = SecretRedactor().apply { learn(mapOf("TOKEN" to secret, "KEY" to key)) }
        val token = "ghp_" + "a1B2c3D4e5F6g7H8i9J0k1L2m3N4o5P6q7R8"

        for (value in listOf(secret, key, "\u001b[1m$token", "https://x.example/$secret", "run loop run $token")) {
            for (oneLine in listOf(true, false)) {
                val text =
                    shown(
                        AnsiLevel.TRUECOLOR,
                        width = 40,
                        known::redact,
                    ) { states(listOf(line("it said $value", value, oneLine = oneLine))) }
                val seen = text.replace(Regex("\u001b\\[[0-9;]*m"), "")

                for (part in listOf("first-part", "second-part", "body of", "a1B2c3")) assertFalse(part in seen, seen)
                assertContains(seen, "[redacted")
                assertTrue(text.startsWith("  " + Look.WARNING("▲")), text)
            }
        }
    }

    @Test
    fun `a secret that the command learns after the first line is hidden in the next one`() {
        val known = SecretRedactor()
        val text =
            shown(redact = known::redact) {
                states(listOf(line("before")))
                known.learn(mapOf("KEY" to "learned-late"))
                states(listOf(line("it is learned-late")))
                paragraph("It is learned-late.")
            }

        assertFalse("learned-late" in text, text)
        assertEquals(3, text.split("[redacted:KEY]").size, text)
    }
}
