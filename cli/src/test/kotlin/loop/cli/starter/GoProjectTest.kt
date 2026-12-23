package loop.cli.starter

import loop.cli.InitCommandFixture
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** What `loop init` writes for a project of [GoProject]. */
internal class GoProjectTest : InitCommandFixture() {
    @Test
    fun `a Go module builds and tests every package, with a Go folder of its own and the Go hosts`() {
        goMod()

        val result = init("--yes")

        assertEquals(0, result.statusCode, result.output)
        assertFalse(SET_CHECK in result.stdout, result.output)
        val text = written()
        assertContains(text, """- { type: command, run: "$CHECK" }""")
        assertContains(sandboxBlock(), "  env:\n    GOPATH: ~/.go-loop\n    GOCACHE: ~/.go-loop/build\n")
        // git stops on the ~/.gitconfig the sandbox closes, and go build with it.
        assertContains(sandboxBlock(), "    GOFLAGS: \"-buildvcs=false\"\n")
        // Go gets its own versions from a host that stays closed.
        assertContains(sandboxBlock(), "    GOTOOLCHAIN: \"local\"\n")
        assertContains(sandboxBlock(), "  writable:\n    - ~/.go-loop\n")
        assertContains(sandboxBlock(), "      - proxy.golang.org:443\n      - sum.golang.org:443")
        assertFalse("read_home" in sandboxBlock(), "a Go outside the home folder needs nothing there")
        assertLoads(MAC)
    }

    @Test
    fun `the host of the large modules stays closed, and a vendor folder needs none`() {
        goMod()

        init("--yes")
        assertContains(sandboxBlock(), "  # - storage.googleapis.com:443\n")
        assertFalse("      - storage.googleapis.com" in sandboxBlock())

        project.resolve("vendor").createDirectories()
        init("--force", "--yes")
        assertFalse("storage.googleapis.com" in sandboxBlock())
    }

    @Test
    fun `on Linux a Go module gets the check and no sandbox setup`() {
        goMod()

        init("--yes", osName = LINUX)

        assertContains(written(), """- { type: command, run: "$CHECK" }""")
        assertFalse("GOPATH" in written())
    }

    @Test
    fun `a Go workspace checks every module it uses, with a go mod at the top or none`() {
        project.resolve("go.work").writeText("go 1.27\n\nuse (\n\t./api\n\t./web\n)\n")
        gitRepository()

        init("--yes")

        // ./... would leave out the other modules, and fails with no go.mod at the top.
        assertContains(written(), """- { type: command, run: "$WORKSPACE_CHECK" }""")
        assertContains(written(), "GOPATH: ~/.go-loop")
        assertLoads(MAC)

        project.resolve("go.mod").writeText("module example.com/widgets\n")
        init("--force", "--yes")
        assertContains(written(), """- { type: command, run: "$WORKSPACE_CHECK" }""")
    }

    @Test
    fun `a module replaced by a folder outside the repository gets the placeholder, since no workspace holds that folder`() {
        listOf(
            "replace example.com/kit => ../kit\n",
            "replace (\n\texample.com/kit v1.0.0 => ../kit // local\n)\n",
            "replace example.com/kit => /opt/kit\n",
            "replace example.com/kit => `../kit`\n",
            "replace example.com/kit => \"../kit\"\n",
            "replace example.com/kit => ./../kit\n",
            "replace example.com/kit => ./kit/../../kit\n",
        ).forEach { replace ->
            goMod(replace)

            val result = init("--force", "--yes")

            assertContains(written(), PLACEHOLDER, message = replace)
            assertContains(written(), "# $CHECK\n")
            assertContains(result.stdout, SET_CHECK)
            assertLoads(MAC)
        }
    }

    @Test
    fun `a module replaced by a folder of the repository or another module keeps the check`() {
        listOf(
            "replace example.com/kit => ./kit\n",
            "replace example.com/kit => ./web/../kit\n",
            "replace example.com/kit => example.com/fork v1.2.0\n",
            "// replace example.com/kit => ../kit\n",
        ).forEach { replace ->
            goMod(replace)

            init("--force", "--yes")

            assertContains(written(), """- { type: command, run: "$CHECK" }""", message = replace)
        }
    }

    @Test
    fun `a Go workspace that uses a module outside the repository gets the placeholder`() {
        gitRepository()
        listOf("use (\n\t.\n\t../kit\n)\n", "use ../kit\n", "use `./../kit`\n").forEach { use ->
            project.resolve("go.work").writeText("go 1.27\n$use")

            init("--force", "--yes")

            assertContains(written(), PLACEHOLDER, message = use)
            assertContains(written(), "# $WORKSPACE_CHECK\n")
        }
    }

    @Test
    fun `a Go under the home folder is readable as a whole, and a script in its place opens only its own folder`() {
        goMod()
        val sdk = home.resolve("sdk/go1.27.5").createDirectories()
        sdk.resolve("VERSION").writeText("go1.27.5\n")
        val go =
            sdk
                .resolve("bin")
                .createDirectories()
                .resolve("go")
                .createFile()

        init("--yes", toolPaths = mapOf("go" to go))
        assertContains(sandboxBlock(), "    - ~/sdk/go1.27.5\n")
        assertContains(sandboxBlock(), "the agent CLI and Go.")

        val link = home.resolve("bin").createDirectories().resolve("go")
        Files.createSymbolicLink(link, go)
        init("--force", "--yes", toolPaths = mapOf("go" to link))
        assertContains(sandboxBlock(), "    - ~/bin\n")
        assertContains(sandboxBlock(), "    - ~/sdk/go1.27.5\n")

        val shim: Path =
            home
                .resolve(".local/bin")
                .createDirectories()
                .resolve("go")
                .createFile()
        init("--force", "--yes", toolPaths = mapOf("go" to shim))
        assertContains(sandboxBlock(), "    - ~/.local/bin\n")
        assertFalse("- ~/.local\n" in sandboxBlock(), sandboxBlock())
        assertLoads(MAC)
    }

    @Test
    fun `a typed go command keeps the Go sandbox setup, and another one does not`() {
        val returned = answered("go.mod", "\n\n")

        assertEquals(returned.replace(CHECK, "go test -race ./..."), answered("go.mod", "\ngo test -race ./...\n"))
        assertFalse("GOPATH" in answered("go.mod", "\nmake test\n"))
    }

    private fun goMod(more: String = "") {
        project.resolve("go.mod").writeText("module example.com/widgets\n\ngo 1.27\n\n$more")
        gitRepository()
    }

    @Test
    fun `a change to what steers the build or the tests of a Go project holds an auto merge`() {
        val check = starterCheck("go.mod" to "module example.com/widgets\n")
        assertProtects(
            check,
            held =
                heldInAnyProject +
                    listOf(
                        "go.mod",
                        "api/go.mod",
                        "go.sum",
                        "go.work",
                        "go.work.sum",
                        "vendor/modules.txt",
                        "api/vendor/example.com/kit/kit.go",
                    ),
            free =
                listOf(
                    "main.go",
                    "internal/widget/widget.go",
                    "internal/widget/widget_test.go",
                    "internal/vendors/vendor.go",
                    "internal/widget/testdata/golden.txt",
                ),
        )
        val outside = starterCheck("go.mod" to "module example.com/widgets\nreplace example.com/kit => ../kit\n")
        assertNull(outside.command)
        assertEquals(check.protectedPaths, outside.protectedPaths)
    }

    private companion object {
        const val CHECK = "go build -o /dev/null ./... && go test ./..."
        const val WORKSPACE_CHECK = "go build -o /dev/null work && go test work"
    }
}
