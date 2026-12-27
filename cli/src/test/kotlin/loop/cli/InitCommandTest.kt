package loop.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.testing.CliktCommandTestResult
import loop.api.Issue
import loop.core.template.TemplateEngine
import loop.core.workflow.PromptVariables
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.isDirectory
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import java.nio.file.attribute.PosixFilePermissions.fromString as permissions

/**
 * r1-08: `loop init` writes a commented starter `WORKFLOW.md` from what it finds in the folder, the git remote, the agent
 * CLIs on the `PATH` and the build files, then runs `loop doctor` on it. One test runs the real doctor. The tests of each
 * project type are in the `starter` package.
 */
internal class InitCommandTest : InitCommandFixture() {
    private fun assertNoAutoMerge() {
        val text = written()
        assertFalse(Regex("""policy:\s*auto""").containsMatchIn(text), text)
        assertFalse("auto_merge" in text, text)
    }

    @Test
    fun `a GitHub remote gives the github tracker of its repository, which loads`() {
        project.resolve("settings.gradle.kts").writeText("rootProject.name = \"widgets\"\n")
        gitRepository("git@github.com:acme/widgets.git")
        keychainFileExists()

        val result = init("--yes", "--no-auto-merge")

        assertEquals(0, result.statusCode, result.output)
        val text = written()
        assertContains(text, "  kind: github\n")
        assertContains(text, "    repo: acme/widgets\n")
        assertContains(text, "    token: keychain:github-token\n")
        assertContains(text, "  required_labels: [ready-for-agent]\n")
        assertContains(text, "      policy: human\n")
        assertContains(text, "      pull_request:\n")
        assertLoads(MAC)
        assertNoAutoMerge()
    }

    @Test
    fun `an https GitHub remote is read too`() {
        gitRepository("https://github.com/acme/widgets.git")

        init("--yes")

        assertContains(written(), "    repo: acme/widgets\n")
    }

    @Test
    fun `no remote gives the files tracker under loop issues, and the folder`() {
        gitRepository()

        val result = init("--yes")

        assertEquals(0, result.statusCode, result.output)
        val text = written()
        assertContains(text, "  kind: files\n")
        assertContains(text, "    dir: .loop/issues\n")
        assertFalse("kind: github" in text, text)
        assertFalse("pull_request" in text, text)
        assertTrue(project.resolve(".loop/issues").isDirectory())
        assertLoads(MAC)
        assertNoAutoMerge()
    }

    @Test
    fun `a remote off GitHub gives the files tracker`() {
        gitRepository("git@gitlab.com:acme/widgets.git")

        init("--yes")

        assertContains(written(), "  kind: files\n")
    }

    @Test
    fun `no build file gets the placeholder too`() {
        gitRepository()

        val result = init("--yes")

        assertContains(written(), PLACEHOLDER)
        assertLoads(MAC)
        // The next steps say to set it first, so the first run does not end in a failed check.
        assertContains(result.stdout, SET_CHECK)
        assertTrue(result.stdout.indexOf(SET_CHECK) < result.stdout.indexOf("then loop run."), result.output)
    }

    @Test
    fun `codex on the PATH gives the codex app server runner`() {
        gitRepository()

        init("--yes", tools = setOf("codex", "agy"))

        val text = written()
        assertContains(text, "  kind: codex-app-server\n")
        assertContains(text, "    command: codex app-server\n")
        assertLoads(MAC)
    }

    @Test
    fun `agy alone on the PATH gives the acp runner with the agy preset`() {
        gitRepository()

        init("--yes", tools = setOf("agy"))

        val text = written()
        assertContains(text, "  kind: acp\n")
        assertContains(text, "    preset: agy\n")
        assertLoads(MAC)
    }

    @Test
    fun `read_home leaves out the folder of a native claude, whose name changes at each update`() {
        gitRepository()
        val claude = linked(home.resolve(".local/bin/claude"), home.resolve(".local/share/claude/versions/2.1.330"), MACH_O)

        init("--yes", toolPaths = mapOf("claude" to claude))

        assertEquals(listOf("~/.local/bin"), readHome())
        assertContains(sandboxBlock(), "may read: the agent CLI.\n")
        assertLoads(MAC)
    }

    @Test
    fun `a universal binary of claude is native too`() {
        val claude = linked(home.resolve(".local/bin/claude"), home.resolve("apps/2.1.358/claude"), UNIVERSAL)

        init("--yes", toolPaths = mapOf("claude" to claude))

        assertEquals(listOf("~/.local/bin"), readHome())
    }

    @Test
    fun `with no folder of the agent CLI, the comment of read_home names only the folders of the project`() {
        gitRepository()
        files("build.gradle.kts" to "")
        val claude = linked(root.resolve("opt/bin/claude"), home.resolve("apps/2.1.358/claude"), MACH_O)

        init("--yes", toolPaths = mapOf("claude" to claude))

        assertEquals(listOf("~/Library/Java/JavaVirtualMachines"), readHome())
        assertContains(sandboxBlock(), "  # Folders of your home the sandboxed processes may read: the JDKs.\n")
        assertLoads(MAC)
    }

    @Test
    fun `read_home keeps the folder of a claude that is a script, which reads the files beside it`() {
        val script = "#!/usr/bin/env node\n".toByteArray()
        val claude = linked(home.resolve(".npm/bin/claude"), home.resolve(".npm/lib/node_modules/claude-code/cli.js"), script)

        init("--yes", toolPaths = mapOf("claude" to claude))

        assertEquals(listOf("~/.npm/bin", "~/.npm/lib/node_modules/claude-code"), readHome())
        files("build.gradle.kts" to "")
        init("--force", "--yes", toolPaths = mapOf("claude" to claude))
        assertContains(sandboxBlock(), "may read: the agent CLI and the JDKs.\n")
    }

    @Test
    fun `read_home keeps the folder of a native codex and of a native agy`() {
        listOf("codex", "agy").forEach { name ->
            val cli = linked(home.resolve(".local/bin/$name"), home.resolve("apps/$name/1.5.26/$name"), MACH_O)

            init("--force", "--yes", tools = emptySet(), toolPaths = mapOf(name to cli))

            assertEquals(listOf("~/.local/bin", "~/apps/$name/1.5.26"), readHome(), name)
        }
    }

    /** The file [real] with [content], and [link] to it, as an installer leaves an agent CLI. */
    private fun linked(
        link: Path,
        real: Path,
        content: ByteArray,
    ): Path {
        real.parent.createDirectories()
        real.writeBytes(content)
        link.parent.createDirectories()
        return Files.createSymbolicLink(link, real)
    }

    /** The folders of `read_home` in the written workflow, in its order. */
    private fun readHome(): List<String> =
        Regex("""(?m)^    - (.+)$""")
            .findAll(sandboxBlock().substringAfter("  read_home:\n", "").substringBefore("\n  #"))
            .map { it.groupValues[1] }
            .toList()

    @Test
    fun `no agent CLI on the PATH names claude code with a comment to install it`() {
        gitRepository()

        val result = init("--yes", tools = emptySet())

        assertEquals(0, result.statusCode, result.output)
        val text = written()
        assertContains(text, "  kind: claude-code\n")
        assertContains(text, "No agent CLI was found on the PATH")
        assertLoads(MAC)
    }

    @Test
    fun `macOS writes keychain references and the seatbelt sandbox with clone workspaces`() {
        gitRepository("git@github.com:acme/widgets.git")

        init("--yes")

        val text = written()
        assertContains(text, "token: keychain:github-token")
        assertFalse("\$GITHUB_TOKEN" in text, text)
        assertContains(text, "sandbox:\n  kind: seatbelt\n")
        assertContains(text, "  git: clone\n")
    }

    @Test
    fun `Linux writes NAME references and no sandbox, with a comment, and loads`() {
        gitRepository("git@github.com:acme/widgets.git")

        // Pull request delivery, to check its token is a variable too.
        val result = init(osName = LINUX, stdin = "\n\n\npull-request\n")

        assertEquals(0, result.statusCode, result.output)
        val text = written()
        assertContains(text, "    token: \$GITHUB_TOKEN\n")
        assertContains(text, "        token: \$GITHUB_TOKEN\n")
        assertFalse("keychain:" in text, text)
        assertContains(text, "sandbox:\n  kind: none\n")
        assertContains(text, "unsandboxed")
        assertLoads(LINUX, env = mapOf("GITHUB_TOKEN" to token))
        assertNoAutoMerge()
    }

    @Test
    fun `a no on macOS keeps the human policy with a pull request, and loads`() {
        gitRepository("git@github.com:acme/widgets.git")
        keychainFileExists()

        val result = init(stdin = "\n\n\nno\n")

        assertEquals(0, result.statusCode, result.output)
        val text = written()
        assertContains(text, "      policy: human\n")
        assertContains(
            text,
            "      pull_request:\n        repo: acme/widgets\n        token: keychain:github-token\n" +
                "        # The branch the pull request targets.\n        base: main\n",
        )
        assertLoads(MAC)
        assertNoAutoMerge()
    }

    /** The `base:` of the pull request delivery that init writes, or null when it writes none. */
    private fun pullRequestBase(): String? {
        val result = init("--force", stdin = "\n\n\nno\n")
        assertEquals(0, result.statusCode, result.output)
        assertLoads(MAC)
        return Regex("""(?m)^        base: (.+)$""").find(written().substringAfter("pull_request:"))?.groupValues?.get(1)
    }

    @Test
    fun `the pull request targets the current branch of a repository with no fetched branch`() {
        gitRepository("git@github.com:acme/widgets.git")
        keychainFileExists()
        repo.git("branch", "-m", "master")

        assertEquals("master", pullRequestBase())
    }

    @Test
    fun `the pull request targets the default branch of the remote, whatever branch is checked out`() {
        gitRepository("git@github.com:acme/widgets.git")
        keychainFileExists()
        repo.git("update-ref", "refs/remotes/origin/develop", "HEAD")
        repo.git("update-ref", "refs/remotes/origin/main", "HEAD")
        repo.git("symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/develop")
        repo.git("checkout", "--quiet", "-b", "feature/one")

        assertEquals("develop", pullRequestBase())
    }

    @Test
    fun `with no default branch known, a fetched main or master wins over a feature branch`() {
        gitRepository("git@github.com:acme/widgets.git")
        keychainFileExists()
        repo.git("checkout", "--quiet", "-b", "feature/one")
        repo.git("update-ref", "refs/remotes/origin/master", "HEAD")
        assertEquals("master", pullRequestBase())

        repo.git("update-ref", "refs/remotes/origin/main", "HEAD")
        assertEquals("main", pullRequestBase())
    }

    @Test
    fun `a repository with no remote reads no remote branch for the base`() {
        gitRepository()
        repo.git("update-ref", "refs/remotes/null/main", "HEAD")
        repo.git("checkout", "--quiet", "-b", "feature/one")

        assertEquals("feature/one", StarterFound.read(project, host(MAC), tool = { null }).baseBranch)
    }

    @Test
    fun `a branch name YAML would not read as a string is quoted, and a detached HEAD writes no base`() {
        gitRepository("git@github.com:acme/widgets.git")
        keychainFileExists()
        repo.git("branch", "-m", "2.0")
        assertEquals("\"2.0\"", pullRequestBase())

        repo.git("checkout", "--quiet", "--detach")
        assertEquals(null, pullRequestBase())
    }

    /** The prompt of the written workflow, rendered for an attempt with [findings] and [retryKind]. */
    private fun prompt(
        findings: String? = null,
        retryKind: String? = null,
    ): String {
        val issue =
            Issue(
                id = "t-1",
                identifier = "t-1",
                title = "Add a page",
                state = "open",
                priority = null,
                labels = emptyList(),
                blockedBy = emptyList(),
                description = "The page.",
                createdAt = null,
            )
        return TemplateEngine()
            .parse(written().substringAfter("\n---\n"))
            .getOrThrow()
            .render(PromptVariables.of(issue, attempt = findings?.let { 1 }, verifyFindings = findings, retryKind = retryKind))
            .getOrThrow()
    }

    @Test
    fun `the prompt gives a new attempt why the last one failed, a human's reason too, and a first run neither`() {
        gitRepository()
        init("--yes")

        val refuted = prompt(findings = "npm test exited 1")
        assertContains(refuted, "Your last result was not accepted. Fix what is named below")
        assertContains(refuted, "npm test exited 1")
        assertFalse("A human" in refuted, refuted)

        val sentBack = prompt(findings = "Rename the page", retryKind = "sent_back")
        assertContains(sentBack, "A human read your last result and sent it back for the reason below.")
        assertContains(sentBack, "Rename the page")
        assertFalse("was not accepted" in sentBack, sentBack)

        val first = prompt()
        assertFalse("last result" in first, first)
    }

    @Test
    fun `the answers replace the defaults`() {
        project.resolve("build.gradle.kts").writeText("")
        gitRepository("git@github.com:acme/widgets.git")
        keychainFileExists()

        val result = init(stdin = "files\ncodex\nmake check\nno\n", tools = setOf("claude", "codex"))

        assertEquals(0, result.statusCode, result.output)
        val text = written()
        assertContains(text, "  kind: files\n")
        assertContains(text, "  kind: codex-app-server\n")
        assertContains(text, """- { type: command, run: "make check" }""")
        assertLoads(MAC)
    }

    @Test
    fun `Loop-544 an unrelated typed command gets no npm or Gradle sandbox setup`() {
        val npm = answered("package.json", "\nmake check\n")
        assertContains(npm, """- { type: command, run: "make check" }""")
        assertFalse("registry.npmjs.org" in npm, npm)

        val gradle = answered("build.gradle.kts", "\nmake check\n")
        assertFalse("GRADLE_USER_HOME" in gradle, gradle)
        assertFalse("repo.maven.apache.org" in gradle, gradle)
        assertLoads(MAC)
    }

    @Test
    fun `an answer that is not an option is asked again`() {
        gitRepository("git@github.com:acme/widgets.git")

        val result = init(stdin = "jira\nfiles\n")

        assertEquals(0, result.statusCode, result.output)
        assertContains(result.output, "Answer github or files.")
        assertContains(written(), "  kind: files\n")
    }

    @Test
    fun `an existing WORKFLOW md is refused and kept`() {
        gitRepository()
        workflow.writeText("mine\n")

        val result = init("--yes")

        assertEquals(1, result.statusCode, result.output)
        assertContains(result.stderr, "loop init: $workflow exists, give --force to replace it.")
        assertEquals("mine\n", written())
        assertTrue(doctorRuns.isEmpty())
    }

    @Test
    fun `--force replaces an existing WORKFLOW md`() {
        gitRepository()
        workflow.writeText("mine\n")

        val result = init("--yes", "--force")

        assertEquals(0, result.statusCode, result.output)
        assertContains(written(), "tracker:\n")
        assertLoads(MAC)
    }

    @Test
    fun `it ends with loop doctor on the new file, then the keychain command of a missing token on macOS`() {
        gitRepository("git@github.com:acme/widgets.git")
        keychainFileExists()

        val result = init("--yes", security = security(itemExists = false))

        assertEquals(listOf(workflow.toString()), doctorRuns)
        assertContains(result.stdout, "doctor checked $workflow")
        assertContains(result.stdout, "loop keychain set github-token")
        assertTrue(result.stdout.indexOf("doctor checked") < result.stdout.indexOf("loop keychain set"), result.output)
    }

    @Test
    fun `Loop-545 on macOS a runner whose agent home has a login gets no sign in step`() {
        gitRepository()

        val result = init("--yes", doctor = { FakeDoctor(runnerSignedIn = true) })

        assertEquals(0, result.statusCode, result.output)
        assertFalse("loop sign-in" in result.stdout, result.output)
        assertContains(result.stdout, "Put the label ready-for-agent on the issue, run loop doctor, then loop run.")
    }

    @Test
    fun `Loop-545 on macOS a runner whose agent home has no login gets the sign in step`() {
        gitRepository()

        val result = init("--yes", doctor = { FakeDoctor(runnerSignedIn = false) })

        assertContains(result.stdout, "Sign the agent in for the sandbox with loop sign-in claude-code.")
    }

    @Test
    fun `Loop-545 a sign in the doctor cannot check gets the sign in step`() {
        gitRepository()
        val failing =
            object : CliktCommand(name = "doctor") {
                private val path by argument()

                override fun run() {
                    echo("doctor failed on $path")
                    throw ProgramResult(1)
                }
            }

        val result = init("--yes", doctor = { failing })

        assertEquals(0, result.statusCode, result.output)
        assertContains(result.stdout, "Sign the agent in for the sandbox with loop sign-in claude-code.")
    }

    @Test
    fun `Loop-545 the real doctor with no runner plugin to check the sign in keeps the sign in step`() {
        gitRepository()

        val result =
            init(
                "--yes",
                env = mapOf("PATH" to "/usr/bin:/bin"),
                doctor = { host ->
                    val machine =
                        DoctorMachine(
                            javaVersion = "25.0.1",
                            javaFeature = 25,
                            javaHome = root.resolve("java"),
                            installHome = null,
                            tool = { name -> if (name == "git") Path.of("/usr/bin/git") else null },
                            toolVersion = { "git version 2.50" },
                            freeBytes = { 100L * 1024 * 1024 * 1024 },
                        )
                    DoctorCommand(host, { machine }, { Result.failure(IllegalStateException("no seatbelt here")) })
                },
            )

        assertEquals(0, result.statusCode, result.output)
        assertContains(result.stdout, "Sign the agent in for the sandbox with loop sign-in claude-code.")
    }

    /** A doctor that has [parts] to say, which it prints itself unless its caller asked it to hold them. */
    private class PartsDoctor(
        private val parts: List<String>,
    ) : CliktCommand(name = "doctor"),
        PartsReport {
        override var partsHeld = false
        private val path by argument()

        override fun run() {
            echo("doctor checked $path")
            if (!partsHeld) printParts()
        }

        override fun printParts() = parts.forEach { echo(it) }
    }

    @Test
    fun `the parts that are on and off are the last lines, once, after the next steps`() {
        gitRepository()

        for (osName in listOf(MAC, LINUX)) {
            val result = init("--force", "--yes", osName = osName, doctor = { PartsDoctor(listOf("the title", "off      Checks: none")) })

            assertEquals(0, result.statusCode, result.output)
            assertTrue(result.stdout.endsWith("\nthe title\noff      Checks: none\n"), result.output)
            assertEquals(1, result.stdout.split("the title").size - 1, result.output)
            assertTrue(result.stdout.indexOf("loop run") in result.stdout.indexOf("doctor checked")..result.stdout.indexOf("the title"))
        }
    }

    @Test
    fun `without the keychain file the hint starts with loop keychain init`() {
        gitRepository("git@github.com:acme/widgets.git")

        val result = init("--yes", security = security(itemExists = false))

        assertContains(result.stdout, "loop keychain init, then loop keychain set github-token")
    }

    @Test
    fun `on macOS a missing token says where to make it and with which permissions`() {
        gitRepository("git@github.com:acme/widgets.git")
        keychainFileExists()

        val result = init("--yes", security = security(itemExists = false))

        assertContains(result.stdout, "limited to acme/widgets.\n")
        assertContains(result.stdout, "Give it Issues, Contents and Pull requests read and write, and Actions read.\n")
        assertTrue(result.stdout.indexOf("loop keychain set") < result.stdout.indexOf("personal-access-tokens/new"), result.output)
    }

    @Test
    fun `on Linux a missing token says where to make it and with which permissions`() {
        gitRepository("git@github.com:acme/widgets.git")

        val result = init("--yes", osName = LINUX)

        assertContains(result.stdout, "https://github.com/settings/personal-access-tokens/new")
        assertContains(result.stdout, "Issues read and write")
        assertContains(result.stdout, "Contents read and write, Pull requests read and write, and Actions read")
    }

    @Test
    fun `on Linux a missing token names the variable to export`() {
        gitRepository("git@github.com:acme/widgets.git")

        val result = init("--yes", osName = LINUX)

        assertContains(result.stdout, "export GITHUB_TOKEN=")
        assertFalse("loop keychain" in result.stdout, result.output)
    }

    @Test
    fun `a token already stored gives no token hint`() {
        gitRepository("git@github.com:acme/widgets.git")
        keychainFileExists()

        val result = init("--yes")

        assertFalse("loop keychain set" in result.stdout, result.output)
        assertFalse("personal-access-tokens" in result.stdout, result.output)
    }

    @Test
    fun `the real doctor runs on the new file and passes its workflow line`() {
        gitRepository()

        val result =
            init(
                "--yes",
                osName = LINUX,
                env = mapOf("PATH" to "/usr/bin:/bin"),
                doctor = { host ->
                    val machine =
                        DoctorMachine(
                            javaVersion = "25.0.1",
                            javaFeature = 25,
                            javaHome = root.resolve("java"),
                            installHome = null,
                            tool = { name -> if (name == "git") Path.of("/usr/bin/git") else null },
                            toolVersion = { "git version 2.50" },
                            freeBytes = { 100L * 1024 * 1024 * 1024 },
                        )
                    DoctorCommand(host, { machine }, { Result.success(null) })
                },
            )

        assertEquals(0, result.statusCode, result.output)
        val line = result.stdout.lines().firstOrNull { it.drop(6).startsWith("workflow:") } ?: fail(result.output)
        assertTrue(line.startsWith("ok    "), result.output)
        assertContains(line, "passes the startup checks of loop run")
        assertContains(result.stdout, "\nWhat is on in this project:\non       Issues: ")
        assertContains(
            result.stdout
                .trimEnd()
                .lines()
                .last(),
            "unknown  Branch rules: ",
        )
        assertContains(result.stdout, "\noff      Checks: the check is a placeholder that fails. Fix: set the check command")
        assertContains(result.stdout, "with the access of your user. The sandbox is macOS only for now\n")
        assertContains(result.stdout, "\noff      Issue criteria: Loop does not check the acceptance criteria of an issue. Fix: add ")
    }

    /** A folder holding a stub `git` that prints `git version [version]` and fails any other command. */
    private fun stubGit(version: String): Path {
        val bin = root.resolve("stub-git-$version").createDirectories()
        bin.resolve("git").also { script ->
            script.writeText(
                """
                |#!/bin/sh
                |if [ "${'$'}1" = version ] || [ "${'$'}1" = --version ]; then echo "git version $version"; exit 0; fi
                |exit 1
                |
                """.trimMargin(),
            )
            script.setPosixFilePermissions(permissions("rwx------"))
        }
        return bin
    }

    @Test
    fun `Loop-511 a git older than 2_45_0 is named with the fix before the first run`() {
        val result = init("--yes", osName = LINUX, env = mapOf("PATH" to "${stubGit("2.43.0")}:/usr/bin:/bin"))

        assertEquals(0, result.statusCode, result.output)
        assertContains(written(), "  git: clone\n")
        assertContains(result.stdout, "Clone workspaces need git 2.45.0 or later, and found git 2.43.0, so loop run would refuse it.")
        assertContains(result.stdout, "sudo add-apt-repository ppa:git-core/ppa")
        assertContains(result.stdout, "sudo apt install git")
    }

    @Test
    fun `Loop-511 a git of 2_45_0 or later says nothing of the version`() {
        val result = init("--yes", osName = LINUX, env = mapOf("PATH" to "${stubGit("2.45.0")}:/usr/bin:/bin"))

        assertEquals(0, result.statusCode, result.output)
        assertFalse("Clone workspaces need git" in result.stdout, result.output)
        assertFalse("ppa:git-core" in result.stdout, result.output)
    }

    @Test
    fun `Loop-511 a git on the PATH that never exits does not block loop init past the timeout`() {
        // A child keeps the standard output open after the stub itself is killed, as a hung git would.
        val bin = root.resolve("stub-git-hangs").createDirectories()
        bin.resolve("git").also { script ->
            script.writeText("#!/bin/sh\nsleep 600 &\nwait\n")
            script.setPosixFilePermissions(permissions("rwx------"))
        }

        val result =
            assertTimeoutPreemptively<CliktCommandTestResult>(Duration.ofSeconds(30)) {
                init("--yes", osName = LINUX, env = mapOf("PATH" to "$bin:/usr/bin:/bin"), gitTimeout = 1.seconds)
            }

        assertEquals(0, result.statusCode, result.output)
        assertContains(written(), "  git: clone\n")
        assertFalse("Clone workspaces need git" in result.stdout, result.output)
    }

    private companion object {
        /** The first bytes of a 64 bit Mach-O file, and of a universal one, as macOS writes them. */
        val MACH_O = byteArrayOf(0xCF.toByte(), 0xFA.toByte(), 0xED.toByte(), 0xFE.toByte(), 0x0C)
        val UNIVERSAL = byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte(), 0x00)
    }
}
