package loop.cli

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals

/** Loop-645: what `loop init` prints, whole, in a pipe. */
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
        assertEquals(1, init().statusCode)
        PipedOutput.assertSame("init-refused", init(), root)
    }
}
