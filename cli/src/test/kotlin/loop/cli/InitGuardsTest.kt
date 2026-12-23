package loop.cli

import loop.core.workflow.CheckConfig
import loop.core.workflow.DenyGuard
import loop.core.workflow.KindConfig
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

/** The readiness section, the checks and the guards that `loop init` writes on macOS, and the remote of the pull request. */
internal class InitGuardsTest : InitCommandFixture() {
    /** Init on [files], committed, with the default answers or these. */
    private fun initOn(
        vararg files: Pair<String, String>,
        remote: String? = null,
        stdin: String? = null,
    ): String {
        files(*files)
        gitRepository(remote)
        keychainFileExists()
        val result = if (stdin == null) init("--yes") else init(stdin = stdin)
        assertEquals(0, result.statusCode, result.output)
        return written()
    }

    private fun code(): KindConfig {
        assertLoads(MAC)
        val config =
            host(MAC)
                .workflowLoader()
                .load(workflow)
                .getOrThrow()
                .config
        return assertNotNull(config.kinds).code
    }

    /** The lines from `kinds:` to `delivery:`. */
    private fun verifyBlock(): String = written().substringAfter("\nkinds:\n").substringBefore("    delivery:\n")

    /** The written file with the `#` of the commented `deny` and `languages` removed, as its comment says. */
    private fun denyTurnedOn(): String =
        written().replace("        #deny:", "        deny:").replace("        #languages:", "        languages:")

    @Test
    fun `a Go project with a test gets the whole block, which loads`() {
        initOn("go.mod" to GO_MOD, "add_test.go" to GO_TEST)

        assertEquals(
            """
            |  code:
            |    # An issue without this section gets a comment and waits.
            |    ready: { require_sections: [Acceptance criteria] }
            |    verify:
            |      checks:
            |        - { type: diff_policy }
            |        - { type: command, run: "go build -o /dev/null ./... && go test ./..." }
            |        # The command of each acceptance criterion, such as: - [ ] `test -f hello.txt` passes
            |        - { type: acceptance_commands }
            |      guards:
            |        base: main
            |        # A change to one of these stops the issue.
            |        protect: [WORKFLOW.md, .github/workflows/, .github/actions/]
            |        # A result that deletes, skips or weakens a test is refused. loop doctor shows the tests that Loop finds.
            |        deny: [deleted_tests, added_skips, weaker_assertions]
            |        languages: [go]
            |
            """.trimMargin(),
            verifyBlock(),
        )
        val code = code()
        assertEquals(listOf("Acceptance criteria"), code.ready?.requireSections)
        assertEquals(DenyGuard.entries.toList(), code.guards?.deny)
        assertEquals(
            listOf(CheckConfig.DiffPolicy::class, CheckConfig.Command::class, CheckConfig.AcceptanceCommands::class),
            code.checks.map { it::class },
        )
    }

    @Test
    fun `a Go service with a JavaScript test gets both languages`() {
        val jest = "test('adds', () => {\n  expect(1).toBe(1)\n})\n"
        val text = initOn("go.mod" to GO_MOD, "add_test.go" to GO_TEST, "web/add.test.ts" to jest)

        assertContains(text, "        languages: [javascript, go]\n")
        assertLoads(MAC)
    }

    @Test
    fun `with no test the deny guards are a comment, which loads when its marks are removed`() {
        val text = initOn("go.mod" to GO_MOD, "main.go" to "package main\n\nfunc main() {}\n")

        assertContains(
            text,
            """
            |        protect: [WORKFLOW.md, .github/workflows/, .github/actions/]
            |        # The test guards are off: Loop found no test that it can read. When the project has tests, remove the # of the
            |        # next two lines, name the language, and run loop doctor. Names and patterns: docs/custom-language.md
            |        #deny: [deleted_tests, added_skips, weaker_assertions]
            |        #languages: [go]
            |    delivery:
            |
            """.trimMargin(),
        )
        assertEquals(emptyList(), code().guards?.deny)

        workflow.writeText(denyTurnedOn())
        assertEquals(DenyGuard.entries.toList(), code().guards?.deny)
        assertEquals(listOf("go"), code().guards?.namedLanguages)
    }

    @Test
    fun `a test that git does not track is not counted`() {
        initOn("go.mod" to GO_MOD)
        files("add_test.go" to GO_TEST)

        init("--force", "--yes")

        assertContains(written(), "        #deny:")
        assertLoads(MAC)
    }

    @Test
    fun `an empty repository gets the guards of the files, and an example that loads`() {
        val text = initOn()

        assertContains(text, "        #languages: [python]\n")
        assertLoads(MAC)
        workflow.writeText(denyTurnedOn())
        assertLoads(MAC)
    }

    @Test
    fun `a folder that is no git repository gets the guards with no base`() {
        assertEquals(0, init("--yes").statusCode)

        assertFalse("        base:" in written(), written())
        assertContains(verifyBlock(), "        #base: main\n")
        assertContains(verifyBlock(), "        #deny:")
    }

    @Test
    fun `with no base branch known the guards name none, and the file loads`() {
        gitRepository("git@github.com:acme/widgets.git")
        keychainFileExists()
        repo.git("branch", "-m", "trunk")
        repo.git("checkout", "--quiet", "--detach")

        init(stdin = "\n\n\npull-request\n")

        assertFalse(Regex("(?m)^ +base:").containsMatchIn(written()), written())
        assertContains(
            written(),
            """
            |        # Loop could not tell your main branch. Before the first run, remove the # of the next line and name the branch.
            |        # Without a name Loop takes main, and every issue stops when this repository has no main.
            |        #base: main
            |
            """.trimMargin(),
        )
        assertEquals("main", code().guards?.base)
    }

    @Test
    fun `with nothing fetched the guards take the local main before the current branch, and the pull request does not`() {
        gitRepository("git@github.com:acme/widgets.git")
        keychainFileExists()
        repo.git("checkout", "--quiet", "-b", "add-loop")

        init(stdin = "\n\n\npull-request\n")

        assertEquals("main", code().guards?.base)
        assertEquals("add-loop", code().delivery.pullRequest?.base)
    }

    @Test
    fun `with nothing fetched and no main the guards take the local master, then the current branch`() {
        gitRepository()
        repo.git("branch", "-m", "master")
        repo.git("checkout", "--quiet", "-b", "add-loop")

        init("--yes")
        assertEquals("master", code().guards?.base)

        repo.git("branch", "--quiet", "-m", "master", "trunk")
        init("--force", "--yes")
        assertEquals("add-loop", code().guards?.base)
    }

    @Test
    fun `a default branch that the remote no longer has is not the base of the guards`() {
        gitRepository("git@github.com:acme/widgets.git")
        keychainFileExists()
        repo.git("symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/master")

        init("--yes")

        assertEquals("main", code().guards?.base)
    }

    @Test
    fun `on a detached HEAD the guards take the local main`() {
        gitRepository()
        repo.git("checkout", "--quiet", "--detach")

        init("--yes")

        assertContains(verifyBlock(), "        base: main\n")
        assertLoads(MAC)
    }

    @Test
    fun `the tests of a vendored library do not turn the test guards on`() {
        val text = initOn("go.mod" to GO_MOD, "vendor/example.com/lib/add_test.go" to GO_TEST)

        assertContains(text, "        #deny:")
        assertLoads(MAC)
    }

    @Test
    fun `the last lines show the section that an issue needs on macOS, and not on Linux`() {
        gitRepository()
        val section =
            "Write an issue with a section \"## Acceptance criteria\". Give each criterion a command, such as: " +
                "- [ ] `test -f hello.txt` passes"

        val mac = init("--yes").stdout.trimEnd().lines()
        val linux = init("--force", "--yes", osName = LINUX).stdout

        assertEquals(listOf(section, "Then label an issue ready-for-agent and run loop run --once."), mac.takeLast(2))
        assertFalse("Acceptance criteria" in linux, linux)
    }

    @Test
    fun `the base is the branch of the remote when no local branch has its name`() {
        gitRepository("git@github.com:acme/widgets.git")
        keychainFileExists()
        repo.git("update-ref", "refs/remotes/origin/develop", "HEAD")
        repo.git("symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/develop")

        init(stdin = "\n\n\npull-request\n")
        assertEquals("origin/develop", code().guards?.base)
        assertEquals("develop", code().delivery.pullRequest?.base)

        repo.git("branch", "develop")
        init("--force", "--yes")
        assertEquals("develop", code().guards?.base)
    }

    @Test
    fun `a branch name YAML would not read as a string is quoted in the guards`() {
        gitRepository()
        repo.git("branch", "-m", "2.0")

        init("--yes")

        assertContains(written(), "        base: \"2.0\"\n")
        assertEquals("2.0", code().guards?.base)
    }

    @Test
    fun `a GitHub remote with another name than origin is named, on Linux too`() {
        gitRepository()
        repo.git("remote", "add", "upstream", "git@github.com:acme/widgets.git")
        keychainFileExists()

        for (osName in listOf(MAC, LINUX)) {
            init("--force", osName = osName, stdin = "\n\n\npull-request\n")

            assertContains(
                written(),
                "        base: main\n        # The git remote of this repository on GitHub.\n        remote: upstream\n",
            )
            assertLoads(osName, env = mapOf("GITHUB_TOKEN" to token))
        }
    }

    @Test
    fun `the remote named origin is not written`() {
        val text = initOn(remote = "git@github.com:acme/widgets.git", stdin = "\n\n\npull-request\n")

        assertContains(text, "pull_request:")
        assertFalse("remote:" in text, text)
        assertLoads(MAC)
    }

    @Test
    fun `an unknown tool with tests that Loop knows gets the guards, and no example`() {
        files("go.mod" to GO_MOD, "add_test.go" to GO_TEST)
        gitRepository()

        val result = init(stdin = "\nmake check\n\n\n", terminal = true)

        val block = verifyBlock()
        assertContains(block, "        # For tests in a language that Loop does not know, see https://github.com/soulesidibe/Loop")
        assertContains(block, "        languages: [go]\n")
        assertFalse("#deny" in block, block)
        assertContains(result.stdout, "Not set up yet for this project: the package hosts and the cache folder.")
        assertFalse("To turn on the test guards" in result.stdout, result.output)
        assertLoads(MAC)

        val all = init("--force", stdin = "\nmake check\nexample.com\nTOOL_CACHE_DIR\n", terminal = true)
        assertFalse("Not set up yet" in all.stdout, all.output)
    }

    @Test
    fun `the prompt names the protected files on macOS`() {
        val text = initOn()

        assertContains(
            text,
            "\n\nDo not change WORKFLOW.md or a file under .github/workflows/ or .github/actions/: Loop stops the issue when you do. " +
                "Do not delete, skip or weaken a test.\n\n",
        )
    }

    private companion object {
        const val GO_MOD = "module example.com/widgets\n\ngo 1.24\n"
        const val GO_TEST = "package widgets\n\nimport \"testing\"\n\nfunc TestAdd(t *testing.T) {\n\tt.Error(\"no\")\n}\n"
    }
}
