package loop.cli

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.github.ajalt.mordant.rendering.AnsiLevel
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Loop-645: what `loop init` prints, whole in a pipe, and its layout at a terminal. */
internal class InitOutputTest : InitCommandFixture() {
    private fun assertPiped(
        name: String,
        result: CliktCommandTestResult,
    ) {
        assertEquals(0, result.statusCode, result.output)
        PipedOutput.assertSame(name, result, root)
    }

    private fun goProject(remote: String? = "git@github.com:octocat/widgets.git") {
        files("go.mod" to "module example.com/widgets\n\ngo 1.24\n", "add_test.go" to "package widgets\n\nfunc TestAdd(t *testing.T) {}\n")
        gitRepository(remote)
    }

    @Test
    fun `the output of each answer in a pipe stays as it was before it had a layout`() {
        goProject()

        assertPiped("init-yes", init("--yes", security = security(itemExists = false)))
        assertPiped("init-no", init("--force", stdin = "what\ngithub\ncodex\n\nperhaps\nno\n", security = security(itemExists = false)))
        assertPiped("init-no-auto-merge", init("--force", "--yes", "--no-auto-merge", "--no-github-app"))
        assertPiped("init-end-of-input", init("--force"))
        assertPiped("init-linux", init("--force", "--yes", osName = LINUX))
        assertPiped("init-linux-answers", init("--force", stdin = "files\nclaude\nmake check\npr\n", osName = LINUX))
    }

    @Test
    fun `the output on the file before and on a project that Loop does not know stays as it was`() {
        workflow.writeText("---\ntracker: [\n---\n")
        assertPiped("init-unreadable", init("--force", "--yes", tools = emptySet()))
        workflow.writeText(
            "---\ntracker:\n  kind: github\n  provider:\n    repo: octocat/widgets\n    app_client_id: Iv23liExample\n" +
                "    app_private_key: literal-key\n---\nPrompt\n",
        )
        assertPiped("init-app-before", init("--force", "--yes"))
        files("main.zig" to "pub fn main() void {}\n")
        gitRepository("git@github.com:octocat/widgets.git")
        assertPiped("init-custom", init("--force", stdin = "\n\nzig build test\nyes\n"))
        // A person types, and the output goes to a file.
        assertPiped(
            "init-custom-typed",
            init(
                "--force",
                stdin = "\n\nzig build test\nnot a host\nziglang.org\nZIG_GLOBAL_CACHE_DIR\nyes\n",
                terminal = true,
                outputTerminal = false,
            ),
        )
        assertEquals(1, init().statusCode)
        PipedOutput.assertSame("init-refused", init(), root)
    }

    @Test
    fun `at a terminal the output has titles, questions and numbered steps, and each page part once`() {
        goProject()

        val text = init("--force", stdin = "\n\n\nno\nno\n", terminal = true, security = security(itemExists = false)).stdout

        // The typed answers do not show in a test, so a text after an answer has one line break less.
        val parts =
            listOf(
                "\n  loop init  widgets\n",
                "\n\n  Sandbox\n\n  Loop runs a coding agent",
                "\n\n  ? Tracker, github for the issues",
                "\n  ? Runner, from the agent CLIs",
                "\n  ? Check command, which builds",
                "\n  Auto merge\n\n  Loop can merge into main of octocat/widgets",
                "\n\n  - your check passes",
                "\n\n  The risk: a wrong change",
                "\n\n  ? Let Loop merge low risk changes",
                "\n  Notifications\n\n  GitHub does not notify you",
                "\n\n  ? Let GitHub notify you when Loop needs you",
                "\n\n  Wrote ",
                "\n\n  Running loop doctor on it.\n",
                "\n\n  Next steps\n\n  1. The GitHub token is not stored yet.",
                "\n\n  2. ",
                "\n\n  Each verified result waits for loop approve <issue>",
            )
        val places = parts.map { part -> text.indexOf(part).also { assertTrue(it >= 0, "$part is missing: $text") } }
        assertEquals(places.sorted(), places, text)
        for (part in parts) assertEquals(1, text.split(part).size - 1, part)
        assertFalse("\n\n\n" in text, text)
    }

    @Test
    fun `the same answers write the same file in a pipe, at a terminal and in color, and the color changes no text`() {
        goProject()
        val answers = "\n\nmake check\nno\nno\n"
        val written =
            listOf(
                { init("--force", stdin = answers) },
                { init("--force", stdin = answers, terminal = true) },
                { init("--force", stdin = answers, terminal = true, colors = AnsiLevel.TRUECOLOR) },
            ).map { run -> run().stdout to written() }

        assertEquals(1, written.map { it.second }.distinct().size)
        val color = written[2].first
        assertTrue("\u001b[" in color, color)
        assertEquals(written[1].first, color.replace(Regex("\u001b\\[[0-9;]*m"), ""))

        init("--force", "--yes")
        val piped = written()
        init("--force", "--yes", terminal = true, colors = AnsiLevel.TRUECOLOR)
        assertEquals(piped, written())
    }
}
