package loop.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.github.ajalt.clikt.testing.test
import loop.api.Issue
import loop.core.secrets.KeychainSecrets
import loop.core.template.TemplateEngine
import loop.core.workflow.PromptVariables
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.isDirectory
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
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
 * CLIs on the `PATH` and the build files, then runs `loop doctor` on it. The `PATH` is a fake lookup and the doctor a
 * stand in, so no test depends on the machine that runs it; one test runs the real doctor.
 */
class InitCommandTest {
    @TempDir
    lateinit var root: Path

    private val project: Path by lazy { root.resolve("widgets").createDirectories() }
    private val home: Path by lazy { root.resolve("home").createDirectories() }
    private val loopHome: Path by lazy { root.resolve("loop-home").createDirectories() }
    private val keychainFile: Path by lazy { home.resolve("Library/Keychains/${KeychainSecrets.DEFAULT_FILE_NAME}") }

    private val token = "github_pat_r108InitToken0123456789abcdefghijkl"

    private val repo by lazy { TestRepo(project, home) }

    private val gitEnv: Map<String, String> by lazy { repo.env + ("PATH" to (System.getenv("PATH") ?: "/usr/bin:/bin")) }

    private fun gitRepository(remote: String? = null) {
        repo.init(seed = false)
        if (remote != null) repo.git("remote", "add", "origin", remote)
    }

    /** The fake `security`: unlocks any file and answers every item with [token], or with no item when [itemExists] is false. */
    private fun security(itemExists: Boolean = true): Path =
        root.resolve("fake-security-$itemExists").also { script ->
            script.writeText(
                """
                |#!/bin/sh
                |if [ "${'$'}1" = unlock-keychain ]; then exit 0; fi
                |if [ "$itemExists" = true ]; then printf '%s\n' "$token"; exit 0; fi
                |echo "security: The specified item could not be found in the keychain." >&2
                |exit 44
                |
                """.trimMargin(),
            )
            script.setPosixFilePermissions(permissions("rwx------"))
        }

    private fun keychainFileExists() {
        keychainFile.parent.createDirectories()
        if (!Files.exists(keychainFile)) keychainFile.createFile()
    }

    private fun host(
        osName: String,
        env: Map<String, String> = emptyMap(),
        security: Path = security(),
    ): Host {
        val processEnv = gitEnv + mapOf("LOOP_HOME" to loopHome.toString()) + env
        return Host(
            env = processEnv,
            launcherProperty = null,
            userHome = home.toString(),
            loopVersion = "0.5.0",
            workingDir = project,
            keychain = KeychainSecrets(security = security, env = processEnv, file = keychainFile),
            osName = osName,
        )
    }

    /** What the doctor stand in got, the path of the workflow, once per run. */
    private val doctorRuns = mutableListOf<String>()

    private inner class FakeDoctor(
        override val runnerSignedIn: Boolean = false,
    ) : CliktCommand(name = "doctor"),
        RunnerSignInReport {
        private val path by argument()

        override fun run() {
            doctorRuns += path
            echo("doctor checked $path")
        }
    }

    private fun init(
        vararg args: String,
        osName: String = MAC,
        tools: Set<String> = setOf("claude"),
        env: Map<String, String> = emptyMap(),
        stdin: String = "",
        security: Path = security(),
        doctor: ((Host) -> CliktCommand)? = null,
        gitTimeout: kotlin.time.Duration = 10.seconds,
        toolPaths: Map<String, Path> = emptyMap(),
    ): CliktCommandTestResult {
        val host = host(osName, env, security)
        val command =
            InitCommand(
                host,
                tool = { name -> toolPaths[name] ?: if (name in tools) Path.of("/usr/local/bin/$name") else null },
                doctor = doctor?.let { { it(host) } } ?: { FakeDoctor() },
                gitTimeout = gitTimeout,
            )
        return command.test(args.toList(), stdin = stdin)
    }

    private val workflow: Path get() = project.resolve("WORKFLOW.md")

    private fun written(): String = workflow.readText()

    /** The workflow, loaded with the startup checks `loop run` makes, the same [StartupChecks]; fails the test with the reason. */
    private fun assertLoads(
        osName: String,
        env: Map<String, String> = emptyMap(),
    ) {
        val host = host(osName, env)
        val loaded = StartupChecks(host, TemplateEngine()).load(host.workflowLoader(), workflow)
        loaded.exceptionOrNull()?.let { fail("${(it as? StartupFailure)?.sentence ?: it}\n${written()}") }
    }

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

        val result = init("--yes")

        assertEquals(0, result.statusCode, result.output)
        val text = written()
        assertContains(text, "  kind: github\n")
        assertContains(text, "    repo: acme/widgets\n")
        assertContains(text, "    token: keychain:github-token\n")
        assertContains(text, "  required_labels: [ready-for-agent]\n")
        assertContains(text, "      policy: human\n")
        assertFalse("pull_request:" in text, text)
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
        assertFalse("github" in text, text)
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
    fun `a Gradle project checks with gradlew build`() {
        project.resolve("build.gradle.kts").writeText("")
        gitRepository()

        val result = init("--yes")

        val text = written()
        assertContains(text, """- { type: command, run: "./gradlew build" }""")
        // A check command found needs no setting first.
        assertFalse(SET_CHECK in result.stdout, result.output)
        // The sandboxed builds get a Gradle home of their own and reach the Gradle hosts.
        assertContains(text, "GRADLE_USER_HOME: ~/.gradle-loop")
        assertContains(text, "repo.maven.apache.org:443")
        assertLoads(MAC)
    }

    /** A `package.json` whose `test` script is [test], none when null, with [more] keys after it. */
    private fun packageJson(
        test: String? = "node --test",
        more: String = "",
    ) {
        val scripts = if (test == null) "{}" else """{"test": "${test.replace("\"", "\\\"")}"}"""
        project.resolve("package.json").writeText("""{"name": "widgets", "scripts": $scripts$more}""" + "\n")
    }

    @Test
    fun `an npm project with a lock file installs its dependencies, then runs npm test`() {
        packageJson()
        project.resolve("package-lock.json").writeText("{}\n")
        gitRepository()

        init("--yes")

        val text = written()
        assertContains(text, """- { type: command, run: "npm ci --prefer-offline && npm test" }""")
        assertContains(text, "registry.npmjs.org:443")
        // The sandbox denies ~/.npm, where npm keeps its cache, so npm installs nothing without a cache of its own.
        assertContains(sandboxBlock(text), "    NPM_CONFIG_CACHE: ~/.npm-loop\n")
        assertContains(sandboxBlock(text), "  writable:\n    - ~/.npm-loop\n")
        assertLoads(MAC)
    }

    @Test
    fun `an npm project with no lock file installs without writing one in the workspace`() {
        packageJson()
        gitRepository()

        init("--yes")

        assertContains(written(), """- { type: command, run: "npm install --no-package-lock --prefer-offline && npm test" }""")
        assertLoads(MAC)
    }

    @Test
    fun `an npm project with no test script gets the placeholder and keeps the npm sandbox setup`() {
        val scripts =
            mapOf(
                "no script" to null,
                "the script npm init writes" to "echo \"Error: no test specified\" && exit 1",
                "a blank script" to " ",
            )
        gitRepository()
        scripts.forEach { (name, script) ->
            packageJson(script)

            val result = init("--force", "--yes")

            assertEquals(0, result.statusCode, "$name: ${result.output}")
            val text = written()
            assertContains(text, PLACEHOLDER, message = name)
            assertContains(text, "package.json has no test script")
            // npm ci fails with no lock file, so the comment names the command that fits the project.
            assertContains(text, "# npm install --no-package-lock --prefer-offline && npm test\n")
            assertContains(text, "NPM_CONFIG_CACHE: ~/.npm-loop")
            assertContains(result.stdout, SET_CHECK)
            assertLoads(MAC)
        }
    }

    @Test
    fun `a package json that is not JSON gets the placeholder`() {
        project.resolve("package.json").writeText("{ not json\n")
        gitRepository()

        val result = init("--yes")

        assertEquals(0, result.statusCode, result.output)
        assertContains(written(), PLACEHOLDER)
        assertLoads(MAC)
    }

    @Test
    fun `a pnpm or yarn project gets the placeholder that names its command`() {
        gitRepository()
        val pnpm = "pnpm install --frozen-lockfile && pnpm test"
        val yarn = "yarn install --immutable && yarn test"
        val cases =
            listOf(
                Triple("pnpm-lock.yaml", "", pnpm),
                Triple("yarn.lock", "", "yarn install --frozen-lockfile && yarn test"),
                Triple("yarn.lock", ", \"packageManager\": \"yarn@1.22.22\"", "yarn install --frozen-lockfile && yarn test"),
                Triple(null, ", \"packageManager\": \"pnpm@9.1.0\"", pnpm),
                Triple(null, ", \"packageManager\": \"yarn@4.2.0\"", yarn),
                // packageManager names the tool in use, whatever lock file another one left.
                Triple("yarn.lock", ", \"packageManager\": \"pnpm@9.1.0\"", pnpm),
                Triple("pnpm-lock.yaml", ", \"packageManager\": \"yarn@4.2.0\"", yarn),
                // A tool init does not know says nothing of the Yarn version.
                Triple("yarn.lock", ", \"packageManager\": \"bun@1.1.0\"", "yarn install --frozen-lockfile && yarn test"),
            )
        cases.forEach { (lock, more, command) ->
            packageJson(more = more)
            lock?.let { project.resolve(it).writeText("") }

            init("--force", "--yes")

            assertContains(written(), PLACEHOLDER)
            assertContains(written(), command)
            assertLoads(MAC)
            lock?.let { Files.delete(project.resolve(it)) }
        }
    }

    @Test
    fun `an npm packageManager wins over the lock file another tool left`() {
        gitRepository()
        packageJson(more = ", \"packageManager\": \"npm@10.8.0\"")
        listOf("yarn.lock", "pnpm-lock.yaml").forEach { lock ->
            project.resolve(lock).writeText("")

            init("--force", "--yes")

            assertContains(
                written(),
                """- { type: command, run: "npm install --no-package-lock --prefer-offline && npm test" }""",
                message = lock,
            )
            assertLoads(MAC)
            Files.delete(project.resolve(lock))
        }
    }

    @Test
    fun `a node under the home folder is readable in the sandbox, with its global packages, and one outside adds nothing`() {
        packageJson()
        gitRepository()
        val version = home.resolve(".nvm/versions/node/v22.1.0")
        val node =
            version
                .resolve("bin")
                .createDirectories()
                .resolve("node")
                .createFile()

        init("--yes", toolPaths = mapOf("node" to node))

        val inside = sandboxBlock().substringAfter("  read_home:\n")
        assertContains(inside, "    - ~/.nvm/versions/node/v22.1.0/bin\n")
        assertContains(inside, "    - ~/.nvm/versions/node/v22.1.0/lib/node_modules\n")
        assertLoads(MAC)

        init("--force", "--yes", tools = setOf("claude", "node"))
        assertFalse("read_home" in written(), written())
    }

    @Test
    fun `on Linux an npm project gets the command and no sandbox setup`() {
        packageJson()
        project.resolve("package-lock.json").writeText("{}\n")
        gitRepository()

        init("--yes", osName = LINUX)

        assertContains(written(), """- { type: command, run: "npm ci --prefer-offline && npm test" }""")
        assertFalse("NPM_CONFIG_CACHE" in written(), written())
        assertLoads(LINUX)
    }

    @Test
    fun `a Swift package on macOS turns off SwiftPM's own sandbox, which cannot start inside Loop's`() {
        project.resolve("Package.swift").writeText("// swift-tools-version:5.9\n")
        gitRepository()

        init("--yes")

        assertContains(written(), """- { type: command, run: "swift test --disable-sandbox" }""")
        assertFalse("github.com" in written(), written())
        assertLoads(MAC)
    }

    @Test
    fun `a Swift package on Linux checks with swift test`() {
        project.resolve("Package.swift").writeText("// swift-tools-version:5.9\n")
        gitRepository()

        init("--yes", osName = LINUX)

        assertContains(written(), """- { type: command, run: "swift test" }""")
        assertLoads(LINUX)
    }

    @Test
    fun `a Swift package with a GitHub dependency reads no git config of the user and says which host to open`() {
        project.resolve("Package.swift").writeText(
            "// swift-tools-version:5.9\n.package(url: \"https://github.com/apple/swift-collections.git\", from: \"1.1.0\")\n",
        )
        gitRepository()

        val result = init("--yes")

        val text = written()
        assertContains(text, """- { type: command, run: "GIT_CONFIG_GLOBAL=/dev/null swift test --disable-sandbox" }""")
        // The GitHub hosts stay off the list (decided 2026-12-20): the user opens the host, told what it costs.
        assertContains(sandboxBlock(text), "  # network: { allow: [github.com:443] }")
        assertFalse(Regex("""(?m)^\s*- github\.com""").containsMatchIn(text), text)
        assertContains(result.stdout, "The packages of Package.swift come from github.com, which the sandbox blocks.")
        assertLoads(MAC)
    }

    /** The check and whether init names github.com, for a `Package.swift` whose lines after the first are [manifest]. */
    private fun swiftCheck(manifest: String): Pair<String?, Boolean> {
        project.resolve("Package.swift").writeText("// swift-tools-version:5.9\n$manifest\n")
        val result = init("--force", "--yes")
        assertEquals(0, result.statusCode, result.output)
        assertLoads(MAC)
        val named = "github.com" in result.stdout
        assertEquals(named, "github.com" in sandboxBlock(), "the last lines and the sandbox block differ")
        return Regex("""run: "(.+)" }""").find(written())?.groupValues?.get(1) to named
    }

    @Test
    fun `only the code of a Package swift says where its packages come from`() {
        gitRepository()
        val local = "swift test --disable-sandbox"
        val remote = "GIT_CONFIG_GLOBAL=/dev/null swift test --disable-sandbox"
        val gitHub = """.package(url: "https://github.com/acme/kit.git", from: "1.0.0")"""
        val gitLab = """.package(url: "https://gitlab.com/acme/kit.git", from: "1.0.0")"""
        val cases =
            listOf(
                "// $gitHub" to (local to false),
                "/* $gitHub */" to (local to false),
                "/* one /* two */\n$gitHub\n*/" to (local to false),
                "// License: https://github.com/acme/widgets/blob/main/LICENSE" to (local to false),
                "$gitLab // was https://github.com/acme/kit.git" to (remote to false),
                """.package(url: "https://github.com.example.org/kit.git", from: "1.0.0")""" to (remote to false),
                gitHub to (remote to true),
                """.package(url: "git@github.com:acme/kit.git", from: "1.0.0")""" to (remote to true),
                "let host = \"https://github.com/acme\"\n.package(url: host + \"/kit.git\", from: \"1.0.0\")" to (remote to true),
                "let quote = \"\\\"\" // a quote\n$gitHub" to (remote to true),
                "let glob = \"Sources/*\"\n$gitHub" to (remote to true),
            )
        cases.forEach { (manifest, expected) -> assertEquals(expected, swiftCheck(manifest), manifest) }
    }

    @Test
    fun `an Xcode project gets the placeholder that fails`() {
        project
            .resolve("Widgets.xcodeproj")
            .createDirectories()
            .resolve("project.pbxproj")
            .writeText("")
        gitRepository()

        init("--yes")

        val text = written()
        assertContains(text, PLACEHOLDER)
        assertContains(text, "xcodebuild test")
        assertLoads(MAC)
        // The placeholder fails, naming what to do, so a first run never passes by accident.
        val run = ProcessBuilder("sh", "-c", "echo 'set the check command' >&2; exit 1").redirectErrorStream(true).start()
        assertEquals(
            "set the check command",
            run.inputStream
                .bufferedReader()
                .readText()
                .trim(),
        )
        assertEquals(1, run.waitFor())
    }

    @Test
    fun `no build file gets the placeholder too`() {
        gitRepository()

        val result = init("--yes")

        assertContains(written(), PLACEHOLDER)
        assertLoads(MAC)
        // The next steps say to set it first, so the first run does not end in a failed check.
        assertContains(result.stdout, SET_CHECK)
        assertTrue(result.stdout.indexOf(SET_CHECK) < result.stdout.indexOf("loop run --once"), result.output)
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
    fun `pull request delivery is offered on a GitHub remote, keeps the human policy and loads`() {
        gitRepository("git@github.com:acme/widgets.git")
        keychainFileExists()

        val result = init(stdin = "\n\n\npull-request\n")

        assertEquals(0, result.statusCode, result.output)
        assertContains(result.output, "pull-request")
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
        val result = init("--force", stdin = "\n\n\npull-request\n")
        assertEquals(0, result.statusCode, result.output)
        assertLoads(MAC)
        return Regex("""(?m)^        base: (.+)$""").find(written())?.groupValues?.get(1)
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

        val result = init(stdin = "files\ncodex\nmake check\nhuman\n", tools = setOf("claude", "codex"))

        assertEquals(0, result.statusCode, result.output)
        val text = written()
        assertContains(text, "  kind: files\n")
        assertContains(text, "  kind: codex-app-server\n")
        assertContains(text, """- { type: command, run: "make check" }""")
        assertLoads(MAC)
    }

    /** The workflow written with [stdin] as the answers, runner then check, on a project with [buildFile] and no remote. */
    private fun answered(
        buildFile: String,
        stdin: String,
    ): String {
        if (buildFile == "package.json") packageJson() else project.resolve(buildFile).writeText("{}\n")
        if (!project.resolve(".git").isDirectory()) gitRepository()
        val result = init("--force", stdin = stdin)
        assertEquals(0, result.statusCode, result.output)
        return written()
    }

    @Test
    fun `Loop-544 typing the detected npm check gives the same workflow as Return`() {
        val returned = answered("package.json", "\n\n")
        val typed = answered("package.json", "\n  npm install --no-package-lock --prefer-offline && npm test  \n")

        assertEquals(returned, typed)
        assertContains(typed, "registry.npmjs.org:443")
    }

    @Test
    fun `Loop-544 typing the detected Gradle check gives the same workflow as Return`() {
        val returned = answered("build.gradle.kts", "\n\n")
        val typed = answered("build.gradle.kts", "\n./gradlew build\n")

        assertEquals(returned, typed)
        assertContains(typed, "GRADLE_USER_HOME: ~/.gradle-loop")
    }

    @Test
    fun `Loop-544 a typed npm variant keeps the npm network allow list`() {
        val text = answered("package.json", "\nnpm run test\n")

        assertContains(text, """- { type: command, run: "npm run test" }""")
        assertContains(text, "      - registry.npmjs.org:443\n")
        assertLoads(MAC)
    }

    @Test
    fun `Loop-544 a typed gradlew variant keeps the Gradle sandbox setup`() {
        val returned = answered("build.gradle.kts", "\n\n")
        val typed = answered("build.gradle.kts", "\n./gradlew check\n")

        assertContains(typed, """- { type: command, run: "./gradlew check" }""")
        assertEquals(returned.replace("./gradlew build", "./gradlew check"), typed)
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

    /** Loop-552: writes [files], each a path under the project and its text, then a git repository. */
    private fun androidProject(vararg files: Pair<String, String>) {
        project.resolve("settings.gradle.kts").writeText("rootProject.name = \"widgets\"\ninclude(\":app\")\n")
        project.resolve("build.gradle.kts").writeText("")
        files.forEach { (path, text) ->
            val file = project.resolve(path)
            file.parent.createDirectories()
            file.writeText(text)
        }
        gitRepository()
    }

    /** Loop-552: the `sandbox:` block of the written workflow, up to the `agent:` key. */
    private fun sandboxBlock(text: String = written()): String = text.substringAfter("\nsandbox:\n").substringBefore("\nagent:\n")

    /** Loop-552: asserts the four Android parts, with [sdk] as the SDK folder written. */
    private fun assertAndroidSetup(
        sdk: String,
        text: String = written(),
    ) {
        val sandbox = sandboxBlock(text)
        assertContains(sandbox, "    ANDROID_HOME: $sdk\n")
        assertContains(sandbox, "    ANDROID_USER_HOME: ~/.android-loop\n")
        assertContains(sandbox.substringAfter("  writable:\n").substringBefore("  read_only:"), "    - ~/.android-loop\n")
        assertContains(sandbox.substringAfter("  read_home:\n"), "    - $sdk\n")
        assertContains(sandbox, "      - dl.google.com:443\n")
        assertContains("$sandbox\n", "      - maven.google.com:443\n")
        // On top of the Gradle setup.
        assertContains(sandbox, "    GRADLE_USER_HOME: ~/.gradle-loop\n")
        assertContains(sandbox, "      - repo.maven.apache.org:443\n")
        assertContains(text, """- { type: command, run: "./gradlew --no-daemon testDebugUnitTest" }""")
        assertFalse("run: \"./gradlew build\"" in text, text)
    }

    @Test
    fun `Loop-552 an Android app module gets the Android setup on top of Gradle, which loads`() {
        androidProject("app/build.gradle.kts" to "plugins {\n    id(\"com.android.application\")\n}\n")

        val result = init("--yes", env = mapOf("ANDROID_HOME" to home.resolve("Android/sdk").toString()))

        assertEquals(0, result.statusCode, result.output)
        assertAndroidSetup("~/Android/sdk")
        assertContains(result.stdout, "the check ./gradlew --no-daemon testDebugUnitTest")
        assertLoads(MAC)
    }

    @Test
    fun `Loop-552 an Android library module in Groovy, with no SDK variable, gets the default SDK folder`() {
        androidProject("lib/build.gradle" to "apply plugin: 'com.android.library'\n")

        init("--yes")

        assertAndroidSetup("~/Library/Android/sdk")
        assertLoads(MAC)
    }

    @Test
    fun `Loop-552 a version catalog alias of the Android plugin is followed, and ANDROID_SDK_ROOT outside the home is kept whole`() {
        androidProject(
            "gradle/libs.versions.toml" to
                "[versions]\nagp = \"8.7.0\"\n\n[plugins]\n" +
                "android-application = { id = \"com.android.application\", version.ref = \"agp\" }\n" +
                "kotlin-android = { id = \"org.jetbrains.kotlin.android\", version = \"2.1.0\" }\n",
            "app/build.gradle.kts" to "plugins {\n    alias(libs.plugins.android.application)\n}\n",
        )

        init("--yes", env = mapOf("ANDROID_SDK_ROOT" to "/opt/android-sdk"))

        assertAndroidSetup("/opt/android-sdk")
        assertLoads(MAC)
    }

    @Test
    fun `Loop-552 ANDROID_HOME wins over ANDROID_SDK_ROOT`() {
        androidProject("app/build.gradle.kts" to "plugins { id(\"com.android.application\") }\n")

        init("--yes", env = mapOf("ANDROID_HOME" to home.resolve("sdk-a").toString(), "ANDROID_SDK_ROOT" to "/opt/sdk-b"))

        assertAndroidSetup("~/sdk-a")
    }

    @Test
    fun `Loop-552 an Android manifest in a module is enough`() {
        androidProject("app/src/main/AndroidManifest.xml" to "<manifest/>\n")

        init("--yes")

        assertAndroidSetup("~/Library/Android/sdk")
    }

    @Test
    fun `Loop-552 a catalog alias of another plugin keeps the plain Gradle setup`() {
        androidProject(
            "gradle/libs.versions.toml" to "[plugins]\nkotlin-jvm = { id = \"org.jetbrains.kotlin.jvm\", version = \"2.1.0\" }\n",
            "app/build.gradle.kts" to "plugins {\n    alias(libs.plugins.kotlin.jvm)\n}\n",
        )

        init("--yes")

        assertFalse("ANDROID" in written(), written())
        assertContains(written(), """- { type: command, run: "./gradlew build" }""")
    }

    @Test
    fun `Loop-552 a plain Gradle project gets the same workflow as before`() {
        androidProject("app/build.gradle.kts" to "plugins {\n    kotlin(\"jvm\")\n}\n", "app/src/main/kotlin/Main.kt" to "")

        init("--yes")

        val text = written()
        assertEquals(
            """
            |  kind: seatbelt
            |  # The sandboxed builds get a Gradle home of their own, so no agent writes ~/.gradle, which your own builds run.
            |  env:
            |    GRADLE_USER_HOME: ~/.gradle-loop
            |  writable:
            |    - ~/.gradle-loop
            |  read_only:
            |    - ~/.gradle/init.d
            |    - ~/.gradle/gradle.properties
            |    - ~/.gradle-loop/init.d
            |    - ~/.gradle-loop/init.gradle
            |    - ~/.gradle-loop/init.gradle.kts
            |    - ~/.gradle-loop/gradle.properties
            |  # Folders of your home the sandboxed processes may read: the agent CLI and the JDKs.
            |  read_home:
            |    - ~/Library/Java/JavaVirtualMachines
            |  # The hosts the sandboxed processes reach, beside the model API of the runner. Add the registries your build uses.
            |  network:
            |    allow:
            |      - repo.maven.apache.org:443
            |      - "*.gradle.org"
            """.trimMargin(),
            sandboxBlock(text),
        )
        assertContains(text, """- { type: command, run: "./gradlew build" }""")
        assertFalse("ANDROID" in text || "google" in text, text)
    }

    @Test
    fun `Loop-552 Return and the typed detected check keep the Android setup, and a typed gradlew variant does too`() {
        androidProject("app/build.gradle.kts" to "plugins { id(\"com.android.application\") }\n")

        val returned = init("--force", stdin = "\n\n").let { written() }
        val typed = init("--force", stdin = "\n./gradlew --no-daemon testDebugUnitTest\n").let { written() }
        assertEquals(returned, typed)
        assertAndroidSetup("~/Library/Android/sdk", typed)

        val variant = init("--force", stdin = "\n./gradlew build\n").let { written() }
        assertContains(variant, """- { type: command, run: "./gradlew build" }""")
        assertEquals(sandboxBlock(returned), sandboxBlock(variant))

        val other = init("--force", stdin = "\nmake check\n").let { written() }
        assertFalse("ANDROID" in other, other)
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
        assertContains(result.stdout, "Then label an issue ready-for-agent and run loop run --once.")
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

        KeychainSetCommand.TOKEN_HELP.forEach { assertContains(result.stdout, it) }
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
        const val MAC = "Mac OS X"
        const val LINUX = "Linux"
        const val SET_CHECK = "Set the check command in WORKFLOW.md before the first run"
        const val PLACEHOLDER = """- { type: command, run: "echo 'set the check command' >&2; exit 1" }"""
    }
}
