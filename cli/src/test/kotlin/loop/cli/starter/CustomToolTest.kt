package loop.cli.starter

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import loop.cli.InitCommandFixture
import loop.core.workflow.CheckConfig
import loop.core.workflow.DenyGuard
import org.junit.jupiter.api.BeforeEach
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What `loop init` asks and writes for a tool that no [ProjectType] knows, see [CustomTool]. */
internal class CustomToolTest : InitCommandFixture() {
    @BeforeEach
    fun repository() = gitRepository()

    /** Init at a terminal with these answers: the check command, the hosts, then the cache. The runner takes its default. */
    private fun typed(
        vararg answers: String,
        osName: String = MAC,
        toolPaths: Map<String, Path> = emptyMap(),
    ): CliktCommandTestResult {
        val stdin = (listOf("") + answers).joinToString("\n", postfix = "\n")
        val result = init("--force", stdin = stdin, osName = osName, toolPaths = toolPaths, terminal = true)
        assertEquals(0, result.statusCode, result.output)
        return result
    }

    /** An executable of the home folder, by its path under it. */
    private fun homeTool(path: String): Path =
        home.resolve(path).also {
            it.parent.createDirectories()
            it.createFile()
        }

    /** The written example with one `#` removed from each of its lines, as the user turns it on. */
    private fun turnedOn(text: String): String {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.trimStart().startsWith("#deny:") || it.trimStart().startsWith("#guards:") }
        assertTrue(start >= 0, text)
        val end = (start until lines.size).first { !lines[it].trimStart().startsWith("#") }
        return lines.mapIndexed { at, line -> if (at in start until end) line.replaceFirst("#", "") else line }.joinToString("\n")
    }

    @Test
    fun `an unknown project is asked for the hosts and the cache of its tool, and gets a sandbox that has them`() {
        val result = typed("zig build test", "codeberg.org:443, ziglang.org", "ZIG_GLOBAL_CACHE_DIR")

        assertEquals(
            """
            |  kind: seatbelt
            |  # The sandboxed processes get a cache of their own. The check after an attempt has no network and reads it.
            |  env:
            |    ZIG_GLOBAL_CACHE_DIR: ~/.zig-loop
            |  writable:
            |    - ~/.zig-loop
            |  # The hosts the sandboxed processes reach, beside the model API of the runner. Add the registries your build uses.
            |  network:
            |    allow:
            |      - codeberg.org:443
            |      - ziglang.org:443
            """.trimMargin(),
            sandboxBlock().trimEnd(),
        )
        assertContains(result.stdout, "Package hosts")
        assertContains(result.stdout, "Cache variable")
        assertLoads(MAC)
    }

    @Test
    fun `a typed command of another tool than the project's is asked too`() {
        packageJson()

        val result = typed("zig build test", "ziglang.org:443", "")

        assertContains(result.stdout, "Package hosts")
        assertContains(sandboxBlock(), "      - ziglang.org:443")
        assertLoads(MAC)
    }

    @Test
    fun `a known project asks nothing more, with its own command or a typed one of its tool`() {
        packageJson()

        for (answer in listOf("", "npm run check")) {
            val result = typed(answer)

            assertFalse("Package hosts" in result.stdout, result.output)
            assertFalse("Cache variable" in result.stdout, result.output)
            assertFalse("my-language" in written(), written())
            assertFalse("custom-language" in result.stdout, result.output)
        }
    }

    @Test
    fun `empty answers skip the questions and leave the sandbox as it is with no terminal`() {
        init("--force", stdin = "\nzig build test\n")
        val piped = sandboxBlock()

        typed("zig build test", "", "")

        assertEquals(piped, sandboxBlock())
        assertLoads(MAC)
    }

    @Test
    fun `with no terminal, with --yes and at the end of input nothing more is asked or written`() {
        val runs =
            listOf(
                init("--force", "--yes", terminal = true),
                init("--force", stdin = "\n\n"),
                init("--force", stdin = "\nzig build test\nziglang.org:443\n", toolPaths = mapOf("zig" to homeTool("tools/zig/zig"))),
                // The fixture gives one empty line, for the runner, then the end of input.
                init("--force", stdin = "", terminal = true),
            )

        for (result in runs) {
            assertEquals(0, result.statusCode, result.output)
            assertFalse("Package hosts" in result.stdout, result.output)
        }
        val text = written()
        assertFalse("my-language" in text, text)
        assertFalse("read_home" in text, text)
        assertFalse("ziglang.org" in text, text)
        assertLoads(MAC)
    }

    @Test
    fun `the end of input at the first question more writes what no terminal writes`() {
        init("--force", stdin = "\nzig build test\n")
        val piped = written()

        init("--force", stdin = "\nzig build test", terminal = true)

        assertEquals(piped, written())
    }

    @Test
    fun `the end of input at the cache question keeps the hosts`() {
        init("--force", stdin = "\nzig build test\nziglang.org:443", terminal = true)

        assertContains(sandboxBlock(), "      - ziglang.org:443")
        assertLoads(MAC)
    }

    @Test
    fun `an answer that is not a host is asked again with the reason`() {
        val result = typed("zig build test", "https://ziglang.org", "ziglang", "10.0.0.1:443", "ziglang.org:99999", "ziglang.org:443", "")

        for (wrong in listOf("https://ziglang.org", "ziglang", "10.0.0.1:443", "ziglang.org:99999")) {
            assertContains(result.stdout, "$wrong is not a host name. Write it as registry.example.com:443.")
        }
        assertContains(sandboxBlock(), "    allow:\n      - ziglang.org:443")
    }

    @Test
    fun `github com is opened when the user asks for it, with what it costs`() {
        typed("zig build test", "github.com, *.hex.pm:443", "")

        assertContains(
            sandboxBlock(),
            "      # Through it an agent can reach any public repository there.\n      - github.com:443\n      - \"*.hex.pm:443\"",
        )
        assertLoads(MAC)
    }

    @Test
    fun `several cache variables and folders of the user's choice`() {
        typed("mix test", "", "MIX_HOME, HEX_HOME=~/caches/hex, OTHER=${home.resolve("a b")}")

        val block = sandboxBlock()
        assertContains(block, "    MIX_HOME: ~/.mix-loop\n    HEX_HOME: ~/caches/hex\n    OTHER: \"${home.resolve("a b")}\"\n")
        assertContains(block, "  writable:\n    - ~/.mix-loop\n    - ~/caches/hex\n    - \"${home.resolve("a b")}\"\n")
        assertLoads(MAC)
    }

    @Test
    fun `a cache answer that cannot work is asked again with the reason`() {
        val reasons =
            mapOf(
                "~/.zig-loop" to "~/.zig-loop names no variable. Write the variable that the tool reads, such as TOOL_CACHE_DIR",
                "HOME" to "HOME is set by Loop for every sandboxed process and cannot be set here",
                "LOOP_CACHE" to "LOOP_CACHE is set by Loop for every sandboxed process and cannot be set here",
                "Z=cache" to "cache is not a full path. Write it as ~/.z-loop",
                "Z=\$HOME/.z" to "\$HOME/.z is not a full path. Write it as ~/.z-loop",
                "Z=~" to "~ is or holds your home folder. Give the cache a folder of its own, such as ~/.z-loop",
                "Z=$home" to "$home is or holds your home folder. Give the cache a folder of its own, such as ~/.z-loop",
                "Z=/" to "/ is or holds your home folder. Give the cache a folder of its own, such as ~/.z-loop",
                "Z=~/x/.." to "~/x/.. is or holds your home folder. Give the cache a folder of its own, such as ~/.z-loop",
                "Z=~/.ssh/z" to "~/.ssh/z can hold a login. Give the cache a folder of its own, such as ~/.z-loop",
                "Z=~/.config" to "~/.config can hold a login. Give the cache a folder of its own, such as ~/.z-loop",
                "Z=~/.cargo" to "~/.cargo can hold a login. Give the cache a folder of its own, such as ~/.z-loop",
                "Z=$loopHome/z" to "$loopHome/z can hold a login. Give the cache a folder of its own, such as ~/.z-loop",
                "Z=$project/z" to "$project/z is in or holds this project. Give the cache a folder of its own, such as ~/.z-loop",
                "Z=$root" to "$root is or holds your home folder. Give the cache a folder of its own, such as ~/.z-loop",
            )

        val result = typed("zig build test", "", *reasons.keys.toTypedArray(), "")

        for (reason in reasons.values) assertContains(result.stdout, "$reason.\n")
        assertFalse("writable:" in written(), written())
    }

    @Test
    fun `a cache folder that a link leads to a login is refused`() {
        home.resolve(".ssh").createDirectories()
        home.resolve("cache").createSymbolicLinkPointingTo(home.resolve(".ssh"))

        val result = typed("zig build test", "", "Z=~/cache/z", "")

        assertContains(result.stdout, "~/cache/z can hold a login.")
    }

    @Test
    fun `a tool under the home folder is readable, with its real folder and the lib folder beside it`() {
        val real = homeTool("installs/elixir/1.19/bin/mix")
        home.resolve("installs/elixir/1.19/lib").createDirectories()
        val link = home.resolve("shims/mix").also { it.parent.createDirectories() }.createSymbolicLinkPointingTo(real)

        typed("MIX_ENV=test mix test", "", "", toolPaths = mapOf("mix" to link))

        assertContains(
            sandboxBlock(),
            """
            |  # Folders of your home the sandboxed processes may read: the agent CLI and mix.
            |  read_home:
            |    - ~/shims
            |    - ~/installs/elixir/1.19/bin
            |    - ~/installs/elixir/1.19/lib
            |
            """.trimMargin(),
        )
        assertLoads(MAC)
    }

    @Test
    fun `a tool outside the home folder opens nothing`() {
        typed("zig build test", "", "", toolPaths = mapOf("zig" to Path.of("/opt/zig/zig")))

        assertFalse("read_home" in written(), written())
    }

    @Test
    fun `a tool in the home folder itself or beside a login stays closed, and the last lines say so`() {
        for (path in listOf("zig", ".docker/zig", ".aws/bin/zig")) {
            val tool = homeTool(path)

            val result = typed("zig build test", "", "", toolPaths = mapOf("zig" to tool))

            assertFalse("read_home" in written(), written())
            assertContains(result.stdout, "zig is in ${tool.parent}, which the sandbox keeps closed. Move it to a folder of its own.")
        }
    }

    @Test
    fun `the example of the test patterns is a comment that loads as it is when its marks are removed`() {
        typed("zig build test", "", "")
        val text = written()
        assertLoads(MAC)
        // Two guards keys in one file are an error.
        assertEquals(1, Regex("(?m)^[ #]*guards:").findAll(text).count(), text)

        workflow.writeText(turnedOn(text))

        assertLoads(MAC)
        val policy =
            host(MAC)
                .workflowLoader()
                .load(workflow)
                .getOrThrow()
                .config.kinds!!
                .code
                .checks
                .filterIsInstance<CheckConfig.DiffPolicy>()
                .single()
        assertEquals(DenyGuard.entries.toSet(), policy.deny.toSet())
        val language = policy.languages.single { it.name == "my-language" }
        assertTrue(language.files.isNotEmpty())
        assertEquals("adds", Regex(language.test!!).find("test \"adds\" {")!!.groupValues[1])
        assertTrue(Regex(language.skip!!).containsMatchIn("  skip()"))
        assertTrue(Regex(language.assertion!!).containsMatchIn("  assertEqual(3, add(1, 2))"))
        assertEquals("//", language.lineComments.single().start)
        assertContains(text, "https://github.com/soulesidibe/Loop/blob/main/docs/custom-language.md")
    }

    @Test
    fun `the guards name the base branch, and on Linux the example does when it is not main`() {
        repo.git("checkout", "-b", "trunk")

        typed("zig build test", "", "")
        assertContains(written(), "        base: trunk\n")

        typed("zig build test", osName = LINUX)
        assertContains(written(), "      #  base: trunk\n")
        workflow.writeText(turnedOn(written()))
        assertLoads(LINUX)
    }

    @Test
    fun `Linux has no sandbox, so it asks for no host or cache and still writes the example`() {
        val result = typed("zig build test", osName = LINUX)

        assertFalse("Package hosts" in result.stdout, result.output)
        assertContains(written(), "      #guards:\n")
        assertContains(result.stdout, "Not set up yet for this project: the test guards.")
        assertLoads(LINUX)
    }

    @Test
    fun `the last lines say what is not set up, and that the doctor counts the tests`() {
        val nothing = typed("zig build test", "", "")

        assertContains(nothing.stdout, "Not set up yet for this project: the package hosts, the cache folder and the test guards.")
        assertContains(nothing.stdout, "loop doctor then shows how many tests your patterns find")
        assertContains(nothing.stdout, "docs/custom-language.md")

        val hosts = typed("zig build test", "ziglang.org:443", "")
        assertContains(hosts.stdout, "Not set up yet for this project: the cache folder and the test guards.")

        val all = typed("zig build test", "ziglang.org:443", "ZIG_GLOBAL_CACHE_DIR")
        assertContains(all.stdout, "Not set up yet for this project: the test guards.")

        val yes = init("--force", "--yes")
        assertContains(yes.stdout, "Not set up yet for this project: the package hosts, the cache folder and the test guards.")
    }

    @Test
    fun `the folders of an agent CLI alone are not named after the JDKs`() {
        val claude = homeTool(".local/bin/claude")

        init("--yes", toolPaths = mapOf("claude" to claude))

        assertContains(sandboxBlock(), "  # Folders of your home the sandboxed processes may read: the agent CLI.\n")
        assertFalse(Files.exists(home.resolve(".zig-loop")))
    }
}
