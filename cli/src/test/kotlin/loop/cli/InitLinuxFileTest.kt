package loop.cli

import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * The files `loop init` writes on Linux, byte for byte, for a project with a pull request delivery and for a tool that no
 * type knows. What only macOS gets, such as the test guards, must not reach them. A change of a file in `init-linux` is a
 * change for the users of Linux.
 */
internal class InitLinuxFileTest : InitCommandFixture() {
    private fun saved(name: String): String =
        InitLinuxFileTest::class.java
            .getResource("/init-linux/$name")
            ?.toURI()
            ?.let { Path.of(it).readText() }
            ?: fail("no saved file $name")

    @Test
    fun `a Go project with a test, delivered as a pull request, gets the saved file`() {
        files("go.mod" to "module example.com/widgets\n\ngo 1.24\n", "add_test.go" to GO_TEST)
        gitRepository("git@github.com:acme/widgets.git")

        val result = init(osName = LINUX, stdin = "\n\n\npull-request\n")

        assertEquals(0, result.statusCode, result.output)
        assertEquals(saved("go-pull-request.md"), written())
        assertLoads(LINUX, env = mapOf("GITHUB_TOKEN" to token))
    }

    @Test
    fun `an unknown tool with no remote gets the saved file`() {
        gitRepository()
        repo.git("branch", "-m", "trunk")

        val result = init(osName = LINUX, stdin = "\nzig build test\n", terminal = true).joined()

        assertEquals(0, result.statusCode, result.output)
        assertEquals(saved("unknown-tool.md"), written())
        assertLoads(LINUX)
    }

    private companion object {
        const val GO_TEST = "package widgets\n\nimport \"testing\"\n\nfunc TestAdd(t *testing.T) {\n\tt.Error(\"no\")\n}\n"
    }
}
