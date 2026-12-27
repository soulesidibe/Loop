package loop.cli

import com.github.ajalt.mordant.rendering.AnsiLevel
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Loop-645: what a command that asks and explains prints, the plain lines in a pipe and the layout at a terminal. */
class PageTest {
    private var secret = "none learned yet"

    private fun shown(
        level: AnsiLevel = AnsiLevel.NONE,
        width: Int = 60,
        interactive: Boolean = true,
        env: Map<String, String> = emptyMap(),
        write: Page.() -> Unit,
    ): String {
        val recorder = LiveRecorder(level, width, interactive)
        val page =
            Page(recorder.terminal, env, { it.replace(secret, "***") }, symbols = true, prompt = { recorder.terminal.print(it) }) {
                recorder.terminal.println(it)
            }
        page.write()
        return recorder.stdout()
    }

    private val steps =
        listOf(
            Step("Each result waits for loop approve <issue>.", note = true),
            Step("Store the token with loop keychain set github-token.", listOf("Give it Issues read and write.")),
            Step(
                "Run this line in the shell that starts loop run.",
                copy = "  export KEY=\"$(cat \"/a/folder with a long name/key.pem\")\"",
            ),
        )

    private val everyText: Page.() -> Unit = {
        header("loop init", "widgets")
        title("Sandbox")
        text(
            listOf("Auto merge: Loop can merge.", "Only when:", "  - one", "  - two", "The risk: a change."),
            titled = true,
            risk = "The risk: ",
        )
        gap()
        ask("Merge, yes or no", "yes")
        again("Answer yes or no.")
        warn("Auto merge is off: no remote.")
        steps(steps)
        copy("  a: 1", "  b: 2")
        quiet("Loop waits.")
    }

    @Test
    fun `in a pipe each text is its plain line, with no title and in the given order`() {
        assertEquals(
            """
            |Auto merge: Loop can merge.
            |Only when:
            |  - one
            |  - two
            |The risk: a change.
            |
            |Merge, yes or no [yes]: Answer yes or no.
            |Auto merge is off: no remote.
            |Each result waits for loop approve <issue>.
            |Store the token with loop keychain set github-token.
            |Give it Issues read and write.
            |Run this line in the shell that starts loop run.
            |  export KEY="$(cat "/a/folder with a long name/key.pem")"
            |  a: 1
            |  b: 2
            |Loop waits.
            |
            """.trimMargin(),
            shown(AnsiLevel.TRUECOLOR, interactive = false, write = everyText),
        )
    }

    @Test
    fun `at a terminal the texts get titles, numbers and space, the notes come last and what a person copies is never broken`() {
        assertEquals(
            """
            |
            |  loop init  widgets
            |
            |  Sandbox
            |
            |  Auto merge
            |
            |  Loop can merge.
            |
            |  Only when:
            |
            |  - one
            |  - two
            |
            |  The risk: a change.
            |
            |  ? Merge, yes or no [yes]:     Answer yes or no.
            |
            |  Auto merge is off: no remote.
            |
            |  1. Store the token with
            |     loop keychain set github-token.
            |     Give it Issues read and write.
            |
            |  2. Run this line in the shell that
            |     starts loop run.
            |
            |  export KEY="$(cat "/a/folder with a long name/key.pem")"
            |
            |  Each result waits for
            |  loop approve <issue>.
            |
            |  a: 1
            |  b: 2
            |
            |  Loop waits.
            |
            """.trimMargin(),
            shown(width = 40, write = everyText),
        )
    }

    @Test
    fun `the start of a line says by its color what it is on, and the button to click is bold`() {
        val text =
            shown(AnsiLevel.TRUECOLOR) {
                warn("Auto merge is off: no remote.")
                failed("The App is not set up: no answer.")
                done("Wrote a.b/WORKFLOW.md: the files tracker.")
                say("Check the name and click Create GitHub App.")
                ask("Merge", "yes")
            }

        assertContains(text, "  ${Look.WARNING("Auto merge is off:")} no remote.\n")
        assertContains(text, "  ${Look.FAILURE("The App is not set up:")} no answer.\n")
        assertContains(text, "  ${Look.GOOD("Wrote a.b/WORKFLOW.md:")} the files tracker.\n")
        assertContains(text, "click ${Look.STRONG("Create GitHub App")}.\n")
        assertTrue(text.endsWith("  ${Look.COMMAND("?")} ${Look.STRONG("Merge")} [yes]: "), text)
    }

    @Test
    fun `a long question wraps under itself, and the answer comes after its last line`() {
        val text = shown(width = 40) { ask("Check command, which builds and tests the project", "npm test") }

        assertEquals("\n  ? Check command, which builds and\n    tests the project [npm test]: ", "\n" + text.trimStart('\n'))
    }

    @Test
    fun `a secret learned after the page was made is hidden in every text, in a pipe and at a terminal`() {
        for (interactive in listOf(true, false)) {
            val text =
                shown(AnsiLevel.TRUECOLOR, interactive = interactive) {
                    secret = "s3cret: with a space"
                    header("loop init", secret)
                    say(secret)
                    warn("It is $secret")
                    done(secret)
                    failed(secret)
                    quiet(secret)
                    again(secret)
                    text(listOf("  - $secret", "The risk: $secret"), risk = "The risk: ")
                    steps(listOf(Step(secret, listOf(secret), copy = secret, named = true), Step(secret, listOf(secret), note = true)))
                    copy(secret)
                    ask(secret, secret)
                }

            assertFalse("s3cret" in text, text)
            assertFalse("with a space" in text, text)
            assertContains(text, "***")
        }
    }

    @Test
    fun `a value in a default does not move the cursor, and a title does not cut a secret in two`() {
        val asked = shown { ask("Check command", "npm \u001b[2Jtest\u0007") }
        assertEquals("  ? Check command [npm test]: ", asked.trimStart('\n'))

        secret = "first: second"
        val titled = shown { text(listOf("It is first: second here."), titled = true) }
        assertEquals("  It is *** here.\n", titled.trimStart('\n'))
    }

    @Test
    fun `a secret over a line break of the layout or with a hidden character in it stays hidden at a terminal`() {
        secret = "first second"

        val text =
            shown(width = 40) {
                say("This text is as long as the line, first second.")
                say("It is fir\u0007st second here.")
                ask("Is it fi\u200brst", "second")
            }

        assertFalse("second here" in text || Regex("first\\s+second").containsMatchIn(text), text)
    }

    @Test
    fun `what the work of a wait prints goes above its live line, and the cursor comes back`() {
        val step =
            object : LiveStep {
                override val text = "Waiting for the App"
                override val slow = "click"
            }

        val text = shown(env = mapOf("TERM" to "xterm")) { during(step) { say("Stored the key.") } }

        val erase = "\r\u001b[2K"
        assertContains(text, "Waiting for the App\u001b[K$erase")
        assertContains(text, "$erase\n") // The empty line before the text.
        assertContains(text, "  Stored the key.\n")
        assertTrue(text.endsWith("$erase\u001b[?25h"), text)
        assertFalse("Waiting" in shown { during(step) { say("Stored the key.") } }, "a terminal that cannot move its cursor")
    }
}
