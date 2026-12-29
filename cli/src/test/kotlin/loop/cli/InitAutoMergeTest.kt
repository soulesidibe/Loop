package loop.cli

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import loop.api.MergeMethod
import loop.cli.starter.PROJECT_TYPES
import loop.cli.starter.PROJECT_TYPE_NAMES
import loop.cli.starter.StarterCheck
import loop.core.delivery.AutoMerge
import loop.core.delivery.AutoMergeCondition
import loop.core.delivery.AutoMergeFacts
import loop.core.delivery.CriteriaFacts
import loop.core.delivery.MergeCheck
import loop.core.verify.DiffEntry
import loop.core.workflow.CheckConfig
import loop.core.workflow.CiMode
import loop.core.workflow.CiNoRun
import loop.core.workflow.DeliveryPolicy
import loop.core.workflow.JudgmentCallsMode
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What `loop init` says about auto merge on macOS, its question, and the delivery that each answer writes. */
internal class InitAutoMergeTest : InitCommandFixture() {
    private val question = "Let Loop merge low risk changes into main by itself, yes or no [yes]: "

    /** A committed Go project with a test and a GitHub remote. */
    private fun goProject(
        vararg more: Pair<String, String>,
        remote: String? = REMOTE,
        test: Boolean = true,
    ) {
        files("go.mod" to "module example.com/widgets\n\ngo 1.24\n", *more)
        if (test) files("add_test.go" to GO_TEST)
        gitRepository(remote)
        keychainFileExists()
    }

    /** Init with the defaults of the first three questions, then the lines of [answers], then the end of the input. */
    private fun answer(
        vararg answers: String,
        terminal: Boolean = false,
        tools: Set<String> = setOf("claude"),
    ): CliktCommandTestResult {
        val result = init("--force", stdin = (listOf("", "", "") + answers).joinToString("\n"), terminal = terminal, tools = tools)
        assertEquals(0, result.statusCode, result.output)
        return if (terminal) result.joined() else result
    }

    /** The lines from `delivery:` to the end of the front matter. */
    private fun deliveryBlock(): String = written().substringAfter("\n    delivery:\n").substringBefore("\n---\n") + "\n"

    private fun assertOn() {
        val delivery = code().delivery
        assertEquals(DeliveryPolicy.Auto, delivery.policy)
        assertTrue(delivery.autoMerge.enabled)
        assertNotNull(delivery.pullRequest?.merge)
    }

    private fun assertOff() {
        val delivery = code().delivery
        assertEquals(DeliveryPolicy.Human, delivery.policy)
        assertFalse(delivery.autoMerge.enabled)
        assertNull(delivery.pullRequest?.merge)
        assertFalse("auto_merge:" in written(), written())
    }

    private fun assertNotAsked(result: CliktCommandTestResult) {
        assertFalse("yes or no" in result.stdout, result.output)
        assertFalse("It does that only when" in result.stdout, result.output)
    }

    // The answers.

    @Test
    fun `Return at a terminal, yes and y turn auto merge on`() {
        goProject()

        val runs = listOf(answer("", terminal = true), answer("yes"), answer("y"), answer("YES", terminal = true))

        for (result in runs) {
            assertContains(result.stdout, question)
            assertContains(result.stdout, ", auto merge on for low risk changes into main.\n")
        }
        listOf("", "yes").forEach {
            answer(it, terminal = true)
            assertOn()
        }
    }

    @Test
    fun `no and n turn auto merge off`() {
        goProject()

        for (no in listOf("no", "n", "No")) {
            val result = answer(no, terminal = true)
            assertContains(result.stdout, ", delivered as a pull request on your approval, auto merge off.\n")
            assertOff()
        }
    }

    @Test
    fun `Return is no yes when the output is not a terminal, since nobody saw the text`() {
        goProject()

        val result = init(stdin = "\n\n\n\n", terminal = true, outputTerminal = false)

        assertContains(result.stdout, "No clear yes, so auto merge stays off.\n")
        assertOff()
    }

    @Test
    fun `what a person typed before each question is dropped once, and a pipe is never`() {
        goProject()

        answer("", terminal = true)
        // Auto merge, then the notifications (Loop-641).
        assertEquals(2, typedAheadDrops)

        answer("yes")
        init("--force", "--yes")
        init("--force", "--no-auto-merge", "--no-github-app", stdin = "\n\n\n", terminal = true)
        init("--force", stdin = "\n\n\nyes\n", terminal = true, outputTerminal = false)
        assertEquals(2, typedAheadDrops)
        assertOn()
    }

    @Test
    fun `the drop leaves nothing to read, and what comes later stays`() {
        val input = java.io.PipedInputStream()
        val keys = java.io.PipedOutputStream(input)
        keys.write("\n\nyes\n".toByteArray())

        InitCommand.dropPending(input)
        keys.write("no\n".toByteArray())

        assertEquals("no\n", String(input.readNBytes(3)))
    }

    @Test
    fun `an empty line from a pipe is no clear yes`() {
        goProject()

        val result = answer("")

        assertContains(result.stdout, "No clear yes, so auto merge stays off.\n")
        assertOff()
    }

    @Test
    fun `the end of the input is no answer, at a terminal too`() {
        goProject()

        for (terminal in listOf(false, true)) {
            val result = answer(terminal = terminal)
            assertContains(result.stdout, question)
            assertContains(result.stdout, "No answer, so auto merge stays off.\n")
            assertOff()
        }
    }

    @Test
    fun `an unclear answer is asked again, also the delivery that an old script pipes`() {
        goProject()

        val again = answer("maybe", "yes")
        assertContains(again.stdout, "Answer yes or no.\n$question")
        assertOn()

        val script = answer("pull-request")
        assertContains(script.stdout, "Answer yes or no.\n")
        assertContains(script.stdout, "No answer, so auto merge stays off.\n")
        assertOff()
    }

    @Test
    fun `--yes turns it on after the full text, and --no-auto-merge keeps it off`() {
        goProject()

        val on = init("--yes")
        assertContains(on.stdout, "The risk: a wrong change can pass all of this")
        assertContains(
            on.stdout,
            "Auto merge is on, because --yes agrees to it. To keep it off, run loop init --force --yes --no-auto-merge.\n",
        )
        assertFalse("yes or no" in on.stdout, on.output)
        assertOn()

        val off = init("--force", "--yes", "--no-auto-merge")
        assertContains(off.stdout, "Auto merge is off, because of --no-auto-merge.\n")
        assertNotAsked(off)
        assertOff()

        val asked = init("--force", "--no-auto-merge", stdin = "\n\n\nyes\n", terminal = true).joined()
        assertContains(asked.stdout, "Auto merge is off, because of --no-auto-merge.\n")
        assertNotAsked(asked)
        assertOff()
    }

    // The guesses of init.

    /** The remote has a `main`, and git has the record that it is the default branch, as after a clone. */
    private fun defaultBranchRecorded() {
        repo.git("update-ref", "refs/remotes/origin/main", "HEAD")
        repo.git("symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/main")
    }

    @Test
    fun `--yes turns it on with one type of project, a recorded default branch and a test`() {
        goProject()
        defaultBranchRecorded()

        val result = init("--yes")

        assertEquals(0, result.statusCode, result.output)
        assertContains(result.stdout, ", auto merge on for low risk changes into main.\n")
        assertFalse("Auto merge is off" in result.stdout, result.output)
        assertFalse("has no record" in result.stdout, result.output)
        assertOn()
    }

    @Test
    fun `--yes keeps it off beside a second type of project, and names the type that the check does not test`() {
        goProject(*PYTHON)
        defaultBranchRecorded()

        val result = init("--yes")

        assertEquals(0, result.statusCode, result.output)
        assertContains(
            result.stdout,
            "Auto merge is off: this folder also has a Python project, and the check does not test it. To turn auto merge on, " +
                "run loop init --force, type a check command that also tests it, and answer yes.\n",
        )
        assertNotAsked(result)
        assertContains(result.stdout, ", delivered as a pull request on your approval, auto merge off.\n")
        assertOff()
        assertContains(checkCommand().orEmpty(), "go test")
        assertFalse("python" in checkCommand().orEmpty(), written())
    }

    @Test
    fun `--yes turns it on when git has no record of the default branch, and the fetched main is the current branch`() {
        goProject()
        // As after git init and git push.
        repo.git("update-ref", "refs/remotes/origin/main", "HEAD")

        val result = init("--yes")

        assertEquals(0, result.statusCode, result.output)
        assertContains(result.stdout, ", auto merge on for low risk changes into main.\n")
        assertFalse("Auto merge is off" in result.stdout, result.output)
        assertFalse("has no record" in result.stdout, result.output)
        assertOn()
    }

    @Test
    fun `--yes keeps it off when git has no record of the default branch, and HEAD is detached`() {
        goProject()
        repo.git("update-ref", "refs/remotes/origin/main", "HEAD")
        repo.git("checkout", "--quiet", "--detach")

        val result = init("--yes")

        assertEquals(0, result.statusCode, result.output)
        assertContains(
            result.stdout,
            "Auto merge is off: git has no record of the default branch of origin, so Loop took main by its name. ",
        )
        assertNotAsked(result)
        assertOff()
    }

    @Test
    fun `--yes keeps it off when git has no record of the default branch, and names the branch that Loop took`() {
        goProject()
        repo.git("update-ref", "refs/remotes/origin/master", "HEAD")
        repo.git("update-ref", "refs/remotes/origin/develop", "HEAD")
        repo.git("checkout", "--quiet", "-b", "develop")

        val result = init("--yes")

        assertEquals(0, result.statusCode, result.output)
        assertContains(
            result.stdout,
            "Auto merge is off: git has no record of the default branch of origin, so Loop took master by its name. " +
                "To confirm the branch, run git remote set-head origin --auto, then loop init --force.\n",
        )
        assertNotAsked(result)
        assertOff()
        assertContains(deliveryBlock(), "      base: master\n")

        repo.git("symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/develop")
        val recorded = init("--force", "--yes")
        assertContains(recorded.stdout, ", auto merge on for low risk changes into develop.\n")
        assertOn()
    }

    @Test
    fun `--yes names each guess on its own line`() {
        goProject(*PYTHON, "CMakeLists.txt" to "project(widgets)\n")
        repo.git("update-ref", "refs/remotes/origin/main", "HEAD")
        repo.git("checkout", "--quiet", "-b", "develop")

        val result = init("--yes")

        assertEquals(0, result.statusCode, result.output)
        assertContains(result.stdout, "also has a Python project and a CMake project, and the check does not test them. ")
        assertContains(result.stdout, "type a check command that also tests them, and answer yes.\n")
        assertContains(result.stdout, "so Loop took main by its name. ")
        assertOff()
    }

    @Test
    fun `after a guess, no is the default answer, and a typed yes turns it on`() {
        goProject()
        repo.git("update-ref", "refs/remotes/origin/main", "HEAD")
        repo.git("checkout", "--quiet", "-b", "develop")
        val unsure = question.replace("[yes]", "[no]")

        for (result in listOf(answer("", terminal = true), answer(""))) {
            assertContains(
                result.stdout,
                "The default answer is no: git has no record of the default branch of origin, so Loop took main by its name. ",
            )
            assertContains(result.stdout, "It does that only when all of this holds:")
            assertContains(result.stdout, unsure)
            assertContains(result.stdout, "No clear yes, so auto merge stays off.\n")
            assertOff()
        }

        for (result in listOf(answer("yes", terminal = true), answer("y"))) {
            assertContains(result.stdout, unsure)
            assertContains(result.stdout, ", auto merge on for low risk changes into main.\n")
            assertOn()
        }
    }

    @Test
    fun `beside a second type of project, a check command that the user typed keeps the usual question`() {
        goProject(*PYTHON)
        val proposed = "go build -o /dev/null ./... && go test ./..."
        val check = { command: String -> init("--force", stdin = "\n\n$command\nyes\n") }

        for (same in listOf(check(""), check(proposed))) {
            assertContains(same.stdout, "The default answer is no: this folder also has a Python project, and the check does not test it. ")
            assertContains(same.stdout, question.replace("[yes]", "[no]"))
            assertEquals(proposed, checkCommand())
        }

        val both = "go test ./... && python3 -m unittest"
        // At a terminal, two questions on the sandbox follow a command of another tool.
        val asked = init("--force", stdin = "\n\nmake test\n\n\nyes\n", terminal = true).joined()
        for (other in listOf(check(both), check("make test"), asked)) {
            assertFalse("also has a Python project" in other.stdout, other.output)
            assertContains(other.stdout, question)
            assertOn()
        }
    }

    @Test
    fun `the help of --yes says that a guess keeps auto merge off`() {
        val help = init("--help").stdout.replace(Regex("\\s+"), " ")

        assertContains(help, "On macOS, this turns on auto merge, unless loop init had to guess")
    }

    @Test
    fun `each type has a name, and one build or an Xcode project that the check protects is no second type`() {
        assertEquals(PROJECT_TYPES.toSet(), PROJECT_TYPE_NAMES.keys)
        val gradle = arrayOf("settings.gradle.kts" to "include(\":app\")\n", "build.gradle.kts" to "")

        assertEquals(emptyList(), untested("go.mod" to "module example.com/widgets\n"))
        assertEquals(listOf("Python"), untested("go.mod" to "module example.com/widgets\n", *PYTHON))
        assertEquals(listOf("Maven"), untested(*gradle, "pom.xml" to "<project/>\n"))
        assertEquals(emptyList(), untested(*gradle, "app/build.gradle.kts" to "plugins { id(\"com.android.application\") }\n"))
        assertEquals(emptyList(), untested(*gradle, "App.xcodeproj/project.pbxproj" to ""))
        // A package.json with no test gives way, so its check is not the one that init writes.
        assertEquals(emptyList(), untested("package.json" to "{}\n", *PYTHON))
    }

    @Test
    fun `a second type with nothing to test is no second type`() {
        val gradle = "build.gradle.kts" to ""
        val tools = "package.json" to """{"scripts": {"lint": "eslint ."}, "devDependencies": {"husky": "9.0.0"}}"""

        assertEquals(emptyList(), untested(gradle, tools))
        assertEquals(emptyList(), untested("pom.xml" to "<project/>\n", tools))
        assertEquals(listOf("Node"), untested(gradle, "package.json" to NODE_TEST))
        // With no lock file, the check of a tested project is a placeholder.
        val pnpm = "package.json" to """{"packageManager": "pnpm@10.0.0", "scripts": {"test": "vitest run"}}"""
        assertEquals(listOf("Node"), untested(gradle, pnpm))
        assertEquals(listOf("Node"), untested(gradle, "package.json" to """{"packageManager": "bun@1.2.0"}""", "add.test.ts" to ""))

        val go = "go.mod" to "module example.com/widgets\n"
        val scripts = arrayOf("requirements.txt" to "requests\n", "release.py" to "print(1)\n")
        assertEquals(emptyList(), untested(go, *scripts))
        assertEquals(listOf("Python"), untested(go, *scripts, "test_release.py" to "def test_release():\n    pass\n"))

        val app = "App.csproj" to "<Project Sdk=\"Microsoft.NET.Sdk\"></Project>\n"
        val appTests = "tests/Tests.csproj" to "<Project><PackageReference Include=\"Microsoft.NET.Test.Sdk\" /></Project>\n"
        assertEquals(emptyList(), untested(go, app))
        assertEquals(listOf(".NET"), untested(go, app, appTests))
    }

    @Test
    fun `a type with tests that gives way to a later one is named`() {
        val swift = "Package.swift" to "// swift-tools-version:6.0\n"
        val python = "pyproject.toml" to "[project]\nname = \"widgets\"\n"

        assertEquals(listOf("Python"), untested(swift, python, "test_add.py" to "def test_add():\n    pass\n"))
        assertEquals(emptyList(), untested(swift, python))
        // Bun has tests, but no lock file to install from.
        val bun = "package.json" to """{"packageManager": "bun@1.2.0"}"""
        assertEquals(listOf("Node"), untested(swift, bun, "add.test.ts" to ""))
        assertEquals(emptyList(), untested(swift, bun))
    }

    @Test
    fun `Node and Deno with one test script are one project`() {
        val node = "package.json" to NODE_TEST
        val lock = "package-lock.json" to "{}"

        assertEquals(emptyList(), untested(node, lock, "deno.json" to "{}", "add.test.ts" to ""))
        // With no lock file of npm, Deno runs the script.
        assertEquals(emptyList(), untested(node, "deno.json" to "{}"))
        assertEquals(listOf("Deno"), untested("build.gradle.kts" to "", node, "deno.json" to "{}"))
        // A test task of its own is another one.
        assertEquals(listOf("Deno"), untested(node, lock, "deno.json" to """{"tasks": {"test": "deno test"}}"""))
    }

    @Test
    fun `--yes protects the iOS folder of a Rust project, and says that the check does not build it`() {
        files(
            "Cargo.toml" to "[package]\nname = \"widgets\"\n",
            "src/lib.rs" to "#[test]\nfn adds() {\n    assert_eq!(2, 1 + 1);\n}\n",
            "ios/App.xcodeproj/project.pbxproj" to "// !\n",
        )
        gitRepository(REMOTE)
        keychainFileExists()

        val result = init("--yes")

        assertEquals(0, result.statusCode, result.output)
        assertContains(result.stdout, "The check does not build ios/, so a change there waits for you.\n")
        assertOn()
        val paths = code().delivery.autoMerge.protectedPaths
        assertTrue(paths.containsAll(listOf("**/Cargo.toml", "**/*.xcodeproj/", "**/*.xcworkspace/", "ios/")), "$paths")
        assertContains(deliveryBlock(), "          - \"ios/\"\n")
    }

    @Test
    fun `--yes protects the iOS folder of a project with no type of its own`() {
        files("ios/App.xcodeproj/project.pbxproj" to "// !\n", "ios/AppTests/AppTests.swift" to "func testA() {}\n")
        gitRepository(REMOTE)
        keychainFileExists()

        val result = init("--yes")

        assertEquals(0, result.statusCode, result.output)
        assertNull(checkCommand())
        assertContains(result.stdout, "Your check may not build ios/, so a change there waits for you.\n")
        assertOn()
        assertContains(code().delivery.autoMerge.protectedPaths, "ios/")

        val typed = init("--force", stdin = "\n\n./check.sh\nyes\n")
        assertContains(typed.stdout, "Your check may not build ios/, so a change there waits for you.\n")
        assertContains(code().delivery.autoMerge.protectedPaths, "ios/")
    }

    /** The other types that init finds in a new project that holds [written] alone. */
    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    private fun untested(vararg written: Pair<String, String>): List<String> {
        if (project.exists()) project.deleteRecursively()
        project.createDirectories()
        files(*written)
        return StarterFound.read(project, host(MAC), { null }).untestedTypes
    }

    @Test
    fun `--no-auto-merge does not fail where auto merge is never on`() {
        goProject(remote = null)

        val mac = init("--yes", "--no-auto-merge")
        assertEquals(0, mac.statusCode, mac.output)
        assertContains(mac.stdout, "Auto merge is off, because of --no-auto-merge.\n")
        assertOff()

        val plain = init("--force", "--yes", osName = LINUX)
        val text = written()
        val linux = init("--force", "--yes", "--no-auto-merge", osName = LINUX)
        val line = "--no-auto-merge changes nothing here: loop init turns on auto merge only on macOS.\n"
        assertEquals(0, linux.statusCode, linux.output)
        assertEquals(plain.stdout, linux.stdout.replace(line, ""))
        assertContains(linux.stdout, line)
        assertEquals(text, written())
        assertLoads(LINUX)
    }

    // The texts.

    @Test
    fun `the sandbox text comes first, then the questions, then the auto merge text and its question`() {
        goProject(".github/workflows/ci.yml" to "on: pull_request\njobs: {}\n")

        val output = answer("yes").stdout

        assertEquals(
            """
            |Loop runs a coding agent on this Mac with nobody to approve its commands, so it runs the agent in a macOS sandbox.
            |In it, the agent and your checks change files only in a copy of the repository, in temporary folders and in folders set aside for their tools.
            |They cannot read your home folder, except the folders that they need. They reach only the agent's model service and the hosts that WORKFLOW.md lists. The agent can ask you to open another host.
            |The sandbox is not a virtual machine: they can read files outside your home folder and reach servers that run on this Mac.
            |Code that you merge and then run yourself runs outside the sandbox.
            |
            |Tracker, github
            """.trimMargin(),
            output.take(output.indexOf("Tracker, github") + "Tracker, github".length),
        )
        assertEquals(
            """
            |Auto merge: Loop can merge into main of acme/widgets with nobody looking at the change.
            |It does that only when all of this holds:
            |  - your check passes, and so does the command of each acceptance criterion
            |  - no test was deleted, skipped or weakened, as far as Loop can read your tests (1 go test)
            |  - the GitHub Actions runs of the change pass
            |  - no protected file changed, such as a build file, and at most 400 lines changed outside tests and docs
            |  - a second agent session (sonnet) rates the risk as low
            |If your check or the command of a criterion fails, or a test is lost, the work goes back to the agent. Any other result waits for you, with the reason on the issue.
            |The risk: a wrong change can pass all of this, above all when your tests are weak. A change with no new test can be rated low.
            |A merge also starts what your repository runs on a push to main, such as a deployment.
            |Anyone whose issues Loop accepts (owner, members, collaborators) can start such a merge once the issue has the label ready-for-agent.
            |To turn it off later, set policy: human in WORKFLOW.md.
            |$question
            """.trimMargin(),
            output.substring(output.indexOf("Auto merge: "), output.indexOf(question) + question.length),
        )
        assertTrue(output.indexOf("Check command") < output.indexOf("Auto merge: "), output)
    }

    @Test
    fun `the text names the base, the reviewer of the runner and the languages`() {
        goProject("web/add.test.ts" to "test('adds', () => {\n  expect(1).toBe(1)\n})\ntest('b', () => {\n  expect(1).toBe(1)\n})\n")
        repo.git("branch", "-m", "trunk")

        val codex = answer("yes", tools = setOf("codex"))
        assertContains(codex.stdout, "Loop can merge into trunk of acme/widgets")
        assertContains(codex.stdout, "runs on a push to trunk,")
        assertContains(codex.stdout, "Let Loop merge low risk changes into trunk by itself")
        assertContains(codex.stdout, "a second agent session (gpt-6.1-sol)")
        assertContains(codex.stdout, "(2 javascript tests and 1 go test)")
        assertEquals("gpt-6.1-sol", code().delivery.risk.reviewer)

        val agy = answer("yes", tools = setOf("agy"))
        assertContains(agy.stdout, "a second agent session (gemini-4-neon-high)")
        assertEquals("gemini-4-neon-high", code().delivery.risk.reviewer)
        assertOn()
    }

    @Test
    fun `the text with the files tracker names the issue files, and the merge moves the issue to done`() {
        goProject()

        val result = init(stdin = "files\n\n\nyes\n")

        assertContains(result.stdout, "Any issue file under .loop/issues can start such a merge once it has the label ready-for-agent.")
        assertFalse("Anyone whose issues" in result.stdout, result.output)
        assertOn()
        assertEquals("done", code().delivery.onDeliveredMoveTo)
        assertContains(deliveryBlock(), "with Contents and Pull requests read and write, and Actions read.\n")
        assertContains(result.stdout, "Write an issue file under .loop/issues with a section \"## Acceptance criteria\".")
    }

    @Test
    fun `with no workflow for a pull request the text and the file say that the check judges almost alone`() {
        goProject(".github/workflows/release.yml" to "on:\n  push:\n    tags: ['v*']\njobs: {}\n")

        val result = answer("yes")

        assertContains(
            result.stdout,
            "  - GitHub shows no failed check. Loop found no workflow file here that runs for a pull request, so mostly your check on this Mac judges the change\n",
        )
        assertFalse("the GitHub Actions runs of the change pass" in result.stdout, result.output)
        assertContains(deliveryBlock(), "          ci: actions\n          ci_no_run: pass\n")
        assertContains(deliveryBlock(), "# It waits for you when git ignores a file there that Loop does not know")
        assertOn()
        assertEquals(
            CiNoRun.Pass,
            code()
                .delivery.pullRequest
                ?.merge
                ?.ciNoRun,
        )
    }

    @Test
    fun `a workflow that runs, or one that Loop cannot read, gives the strict CI wait, and never ci none`() {
        for (workflow in listOf("on: pull_request\njobs: {}\n", "on: [\n", "on:\n  pull_request:\n    paths: [src]\njobs: {}\n")) {
            files(".github/workflows/ci.yml" to workflow)
            if (!project.resolve(".git").exists()) goProject()

            val result = answer("yes")

            assertContains(result.stdout, "  - the GitHub Actions runs of the change pass\n")
            assertContains(deliveryBlock(), "add ci_no_run: pass\n          ci: actions\n")
            assertFalse("ci: none" in written(), written())
            assertOn()
            assertEquals(
                CiMode.Actions,
                code()
                    .delivery.pullRequest
                    ?.merge
                    ?.ci,
            )
            assertEquals(
                CiNoRun.Fail,
                code()
                    .delivery.pullRequest
                    ?.merge
                    ?.ciNoRun,
            )
        }
    }

    @Test
    fun `on another branch than the base, the workflows of the base are not known, so a merge waits for a run`() {
        goProject()
        repo.git("update-ref", "refs/remotes/origin/main", "HEAD")
        assertContains(answer("yes").stdout, "Loop found no workflow file here")
        assertEquals(
            CiNoRun.Pass,
            code()
                .delivery.pullRequest
                ?.merge
                ?.ciNoRun,
        )

        for (elsewhere in listOf(arrayOf("-b", "feature"), arrayOf("--detach"))) {
            repo.git("checkout", "--quiet", *elsewhere)

            val result = answer("yes")

            assertContains(result.stdout, "Loop can merge into main of acme/widgets")
            assertContains(result.stdout, "  - the GitHub Actions runs of the change pass\n")
            assertOn()
            assertEquals(
                CiNoRun.Fail,
                code()
                    .delivery.pullRequest
                    ?.merge
                    ?.ciNoRun,
            )
        }
    }

    // The files.

    @Test
    fun `a yes writes the whole delivery`() {
        goProject(".github/workflows/ci.yml" to "on: pull_request\njobs: {}\n")

        answer("yes")

        val paths =
            starterPaths().joinToString("") { "          - \"$it\"\n" }
        assertEquals(
            """
            |      # auto: Loop merges by itself when every condition of auto merge holds and the risk is low. Else the result waits
            |      # for loop approve <issue>. You agreed to this in loop init. To turn it off, write policy: human. Loop then merges
            |      # only after loop approve <issue>.
            |      policy: auto
            |      auto_merge:
            |        enabled: true
            |        # A result waits for you when a criterion of its issue has no command. allow leaves it to the reviewer.
            |        judgment_calls: wait
            |        # A change to one of these waits for you, beside Loop's own list, which has .github/ and CLAUDE.md. Add each file
            |        # that decides what your build or your tests do.
            |        extra_protected_paths:
            |$paths      risk:
            |        # The model that rates the risk of a merge, in a session of its own that only reads.
            |        reviewer: sonnet
            |      pull_request:
            |        repo: acme/widgets
            |        token: keychain:github-token
            |        # The branch the pull request targets, and Loop merges into.
            |        base: main
            |        merge:
            |          # squash when the repository allows only squash merges.
            |          method: merge
            |          # The merge waits for the GitHub Actions runs of the change. A change that starts no run, as a paths filter can
            |          # cause, waits for you after 5 minutes. If that is normal here, add ci_no_run: pass
            |          ci: actions
            |      on_delivered: { move_to: closed }
            |
            """.trimMargin(),
            deliveryBlock(),
        )
        assertOn()
        val delivery = code().delivery
        assertEquals(JudgmentCallsMode.Wait, delivery.autoMerge.judgmentCalls)
        assertEquals(MergeMethod.Merge, delivery.pullRequest?.merge?.method)
        assertTrue("**/go.mod" in delivery.autoMerge.protectedPaths)
        assertTrue("WORKFLOW.md" in delivery.autoMerge.protectedPaths)
        assertContains(
            written(),
            "# A fine grained token limited to this repository, with Issues, Contents and Pull requests read and write, and Actions read.\n",
        )
    }

    /** The protected paths of the Go type, without the scripts of a typed command. */
    private fun starterPaths(): List<String> = StarterFound.read(project, host(MAC), { null }).check.protectedPaths

    @Test
    fun `policy human in the file of a yes loads, as its comment says`() {
        goProject()
        answer("yes")

        workflow.writeText(written().replace("      policy: auto\n", "      policy: human\n"))

        assertEquals(DeliveryPolicy.Human, code().delivery.policy)
    }

    @Test
    fun `a no writes a pull request that you merge`() {
        goProject()

        answer("no")

        assertEquals(
            """
            |      # human: a verified result waits for loop approve <issue>. Loop then opens the pull request, and you merge it.
            |      # For auto merge, run loop init --force and answer yes.
            |      policy: human
            |      pull_request:
            |        repo: acme/widgets
            |        token: keychain:github-token
            |        # The branch the pull request targets.
            |        base: main
            |
            """.trimMargin(),
            deliveryBlock(),
        )
        assertOff()
    }

    @Test
    fun `the sandbox comment never offers kind none beside auto merge`() {
        goProject()

        for (answer in listOf("yes", "no")) {
            answer(answer)
            assertContains(
                written(),
                "# The agents, the checks and the hooks run in the macOS Seatbelt sandbox. If it blocks a run, see Loop's\n" +
                    "# docs/sandbox-and-auth.md. Never write kind: none while Loop merges by itself: without a sandbox, an agent has\n" +
                    "# all of your access.\n",
            )
        }
    }

    @Test
    fun `each type of project gets a yes that loads, with its paths`() {
        val types =
            listOf(
                arrayOf("settings.gradle.kts" to "rootProject.name = \"widgets\"\n"),
                arrayOf("settings.gradle.kts" to "", "app/build.gradle.kts" to "plugins { id(\"com.android.application\") }\n"),
                arrayOf("pom.xml" to "<project/>\n"),
                arrayOf("package.json" to """{"name": "widgets", "scripts": {"test": "node --test"}}"""),
                arrayOf("deno.json" to """{"tasks": {"test": "deno test"}}"""),
                arrayOf("go.mod" to "module example.com/widgets\n"),
                arrayOf("Cargo.toml" to "[package]\nname = \"widgets\"\n", "Cargo.lock" to "\n"),
                arrayOf("requirements.txt" to "pytest\n", "tests/test_a.py" to "def test_a():\n    assert True\n"),
                arrayOf("composer.json" to """{"scripts": {"test": "phpunit"}}""", "composer.lock" to "{}"),
                arrayOf("widgets.csproj" to "<Project/>\n"),
                arrayOf("Package.swift" to "// swift-tools-version: 6.0\n"),
                arrayOf("Gemfile" to "source 'https://rubygems.org'\n", "spec/a_spec.rb" to "it 'a' do\nend\n"),
                arrayOf("pubspec.yaml" to "name: widgets\n", "test/a_test.dart" to "void main() { test('a', () {}); }\n"),
                arrayOf("CMakeLists.txt" to "project(widgets)\n"),
                arrayOf("README" to "nothing known\n"),
            )
        for (type in types) {
            newProject(*type)

            val result = init("--force", "--yes")

            val name = type.first().first
            assertEquals(0, result.statusCode, "$name ${result.output}")
            val delivery = code().delivery
            assertEquals(DeliveryPolicy.Auto, delivery.policy, name)
            val extra = StarterFound.read(project, host(MAC), { null }).check.protectedPaths
            assertTrue(extra.isNotEmpty() && delivery.autoMerge.protectedPaths.containsAll(extra), "$name $extra")
        }
    }

    private fun newProject(vararg files: Pair<String, String>) {
        if (project.exists()) project.toFile().deleteRecursively()
        project.createDirectories()
        files(*files)
        gitRepository(REMOTE)
        keychainFileExists()
    }

    // No question.

    @Test
    fun `no GitHub remote gives no question and no pull request`() {
        goProject(remote = null)

        for (result in listOf(init("--force", "--yes"), init("--force", stdin = "\n\nyes\n", terminal = true).joined())) {
            assertContains(
                result.stdout,
                "Auto merge is off: Loop found no GitHub remote for this folder. Add one, then run loop init --force.\n",
            )
            assertContains(result.stdout, ", delivered on your approval, auto merge off.\n")
            assertNotAsked(result)
            assertFalse("pull_request:" in written(), written())
            assertContains(deliveryBlock(), "      # human: a verified result waits for loop approve <issue>.\n      policy: human\n")
            assertOff()
        }
    }

    @Test
    fun `a remote elsewhere is named, not called a missing one`() {
        goProject(remote = "https://gitlab.com/acme/widgets.git")
        repo.git("remote", "add", "github", REMOTE)

        val result = init("--yes")

        assertContains(
            result.stdout,
            "Auto merge is off: Loop looks only at the remote origin here, and it is not on github.com. " +
                "To use auto merge, name your GitHub remote origin, then run loop init --force.\n",
        )
        assertFalse("no GitHub remote" in result.stdout, result.output)
        assertOff()
    }

    private val xcodeLine =
        "Auto merge is off: your check uses xcodebuild, and a check that uses a simulator does not run fully in the sandbox.\n"

    @Test
    fun `a typed command that uses xcodebuild gets no question, in a project of any type`() {
        goProject(
            "package.json" to """{"name": "widgets", "scripts": {"test": "node --test"}}""",
            "App.xcodeproj/project.pbxproj" to "// !\n",
            "ios/project.yml" to "name: A\n",
            "ci/ios.sh" to "set -e\nxcrun xcodebuild test -scheme A\n",
        )
        val commands =
            listOf(
                "xcodebuild test -scheme A",
                "/usr/bin/xcodebuild test -scheme A",
                "cd ios && xcodebuild test -scheme A",
                "env NSUnbufferedIO=YES xcodebuild test -scheme A 2>&1 | xcbeautify",
                "set -o pipefail; NSUnbufferedIO=YES xcodebuild test|xcbeautify",
                "bash -c 'xcodebuild test'",
                "sh ci/ios.sh",
                "cd ci && sh ./ios.sh",
            )

        for (command in commands) {
            val result = init("--force", stdin = "\n\n$command\nyes\n")
            assertContains(result.stdout, xcodeLine, message = command)
            assertNotAsked(result)
            assertOff()
            assertFalse("answer yes" in result.stdout + written(), result.output)
        }
    }

    @Test
    fun `a typed command with no xcodebuild keeps the question`() {
        goProject("App.xcodeproj/project.pbxproj" to "// !\n", "ci/check.sh" to "go test ./...\n")

        // The type of the folder is Go, before Xcode.
        for (command in listOf("sh ci/check.sh", "go test ./...", "./xcodebuild-lint.sh")) {
            val result = init("--force", stdin = "\n\n$command\nyes\n")
            assertFalse("Auto merge is off" in result.stdout, result.output)
            assertOn()
        }
    }

    @Test
    fun `an Xcode project gets no question, also with a typed command`() {
        project
            .resolve("Widgets.xcodeproj")
            .createDirectories()
            .resolve("project.pbxproj")
            .writeText("// !\$*UTF8*\$!\n")
        files("Tests/ATests.swift" to "func testA() {}\n", "check.sh" to "\n")
        gitRepository(REMOTE)
        keychainFileExists()
        val line = "Auto merge is off for an Xcode project: a check that uses a simulator does not run fully in the sandbox.\n"

        val runs =
            listOf(
                { init("--force", "--yes") },
                { init("--force", stdin = "\n\n./check.sh\nyes\n") },
                // At a terminal, init asks two questions about the typed tool first.
                {
                    init(
                        "--force",
                        stdin = "\n\nxcodebuild test -scheme Widgets\nexample.com\nTOOL_CACHE_DIR\nyes\n",
                        terminal = true,
                    ).joined()
                },
            )

        for (run in runs) {
            val result = run()
            assertContains(result.stdout, line)
            assertNotAsked(result)
            assertOff()
            assertFalse("answer yes" in result.stdout + written(), result.output)
            assertNotNull(code().delivery.pullRequest)
        }
    }

    @Test
    fun `no base branch known gives no question, and the file says which branch Loop takes`() {
        goProject()
        repo.git("checkout", "--quiet", "--detach")

        val result = init("--yes")

        assertContains(
            result.stdout,
            "Auto merge is off: Loop cannot tell your main branch. Check out a branch, then run loop init --force.\n",
        )
        assertNotAsked(result)
        assertOff()
        assertContains(
            deliveryBlock(),
            "        # Loop could not tell which branch to target, and takes main. For another one, name it here.\n        #base: main\n",
        )
    }

    // No test.

    private fun facts(diff: List<DiffEntry> = listOf(DiffEntry("add.go", 10, 2), DiffEntry("add_test.go", 8, 0))): AutoMergeFacts {
        val head = "a".repeat(40)
        val code = code()
        return AutoMergeFacts(
            verifiedVerdict = true,
            hiddenChecksPassed = 0,
            holdouts = code.holdout.size,
            fingerprint = MergeCheck.cleanFingerprint(head),
            mergedHead = head,
            shownHead = head,
            pullRequestNumber = 7,
            // As AutoMergeGate reads them.
            denyGuards = (code.checks + code.holdout).filterIsInstance<CheckConfig.DiffPolicy>().flatMap { it.deny }.distinct(),
            diff = diff,
            autoMerge = code.delivery.autoMerge,
            unpinned = false,
            criteria =
                CriteriaFacts(
                    verifiedCount = 1,
                    verifiedCalls = 0,
                    verifiedCallTexts = Result.success(emptyList()),
                    firstDispatchCount = Result.success(1),
                    currentCount = 1,
                    currentCalls = emptyList(),
                ),
        )
    }

    @Test
    fun `the file of a yes lets a good result merge, and holds a change to a file of the build`() {
        goProject()
        answer("yes")

        assertEquals(emptyList(), AutoMerge.failures(facts()))
        val build = AutoMerge.failures(facts(listOf(DiffEntry("go.mod", 1, 1)))).single()
        assertEquals(AutoMergeCondition.PROTECTED_PATHS, build.condition)
        val large = AutoMerge.failures(facts(listOf(DiffEntry("add.go", 401, 0)))).single()
        assertEquals(AutoMergeCondition.DIFF_SIZE, large.condition)
    }

    @Test
    fun `a yes with no test that Loop can read is held, until the user turns the guards on`() {
        goProject("main.go" to "package main\n\nfunc main() {}\n", test = false)

        val result = answer("yes")

        assertContains(
            result.stdout,
            "as far as Loop can read your tests (none found, so each result waits for you until Loop can read some)\n",
        )
        assertContains(
            result.stdout,
            "Loop found no test that it can read in this project, so it cannot tell when a change deletes one.\n" +
                "Auto merge is held: each result waits for you until guards.deny is on in WORKFLOW.md. The file says how.\n",
        )
        assertContains(result.stdout, ", auto merge held until Loop can read your tests.\n")
        assertContains(
            written(),
            """
            |        # Auto merge is held: Loop found no test that it can read. When the project has tests, remove the # of the
            |        # next two lines, name the language, and run loop doctor. Names and patterns: docs/custom-language.md
            |        #deny: [deleted_tests, added_skips, weaker_assertions]
            |        #languages: [go]
            |
            """.trimMargin(),
        )
        assertOn()
        assertEquals(AutoMergeCondition.NO_LOST_TESTS, AutoMerge.failures(facts()).single().condition)

        workflow.writeText(written().replace("        #deny:", "        deny:").replace("        #languages:", "        languages:"))
        assertEquals(emptyList(), AutoMerge.failures(facts()))
    }

    @Test
    fun `a no with no test says that the test guards are off, not that auto merge is held`() {
        goProject(test = false)

        val result = answer("no")

        assertFalse("is held" in result.stdout + written(), result.output)
        assertContains(written(), "        # The test guards are off: Loop found no test that it can read.")
        assertOff()
    }

    // An unknown tool.

    @Test
    fun `an unknown tool with a typed script protects the script and names the build file to add`() {
        files("check me.sh" to "zig build test\n", "src/main.zig" to "test \"a\" {}\n")
        gitRepository(REMOTE)
        keychainFileExists()

        val result = init(stdin = "\n\n'./check me.sh'\nziglang.org\nZIG_GLOBAL_CACHE_DIR\nyes\n", terminal = true).joined()

        assertEquals(0, result.statusCode, result.output)
        assertContains(
            deliveryBlock(),
            "        # Loop does not know the build tool of this project. Add each file that steers its build, such as build.zig.\n",
        )
        assertContains(deliveryBlock(), "          - \"check me.sh\"\n")
        assertContains(
            written(),
            "        # Auto merge is held until the test guards are on: each result waits for you.\n        # The test guards are off",
        )
        assertOn()
        assertTrue("check me.sh" in code().delivery.autoMerge.protectedPaths)
        assertEquals(AutoMergeCondition.NO_LOST_TESTS, AutoMerge.failures(facts()).single().condition)
    }

    private val otherFiles =
        "  - no protected file changed, such as a Makefile, and at most 400 lines changed outside tests and docs. Loop does not know " +
            "the other build files of this project: a change to one can merge until you add it to extra_protected_paths\n"

    private val otherFilesStep =
        "Loop does not know the other build files of this project, so auto merge does not protect them. " +
            "Add them, such as build.zig, to extra_protected_paths in WORKFLOW.md.\n"

    @Test
    fun `with an unknown tool, the text and the last lines say that its build files are not protected`() {
        files("BUILD.bazel" to "\n", "lib/a_test.py" to "def test_a():\n    assert True\n")
        gitRepository(REMOTE)
        keychainFileExists()

        // make check too: the Makefile is protected, and what it starts is not known.
        for (command in listOf("bazel test //...", "make check", "")) {
            val result = init("--force", stdin = "\n\n$command\nyes\n")
            assertContains(result.stdout, otherFiles)
            assertContains(result.stdout, otherFilesStep)
            assertOn()
            assertEquals(emptyList(), AutoMerge.failures(facts(listOf(DiffEntry("BUILD.bazel", 1, 1)))))
        }
        assertContains(init("--force", "--yes").stdout, otherFiles)
        assertFalse(otherFilesStep in answer("no").stdout)
    }

    @Test
    fun `with another command on a known type, the text says that only the files that Loop knows are protected`() {
        goProject()

        for (command in listOf("make check", "bazel test //...")) {
            val result = init("--force", stdin = "\n\n$command\nyes\n")
            assertContains(
                result.stdout,
                "  - no protected file changed, such as a build file that Loop knows, and at most 400 lines changed outside tests and " +
                    "docs. If your check reads other build files, a change to one can merge until you add it to extra_protected_paths\n",
            )
            assertContains(
                result.stdout,
                "If your check reads build files that Loop does not know, add them to extra_protected_paths in WORKFLOW.md. " +
                    "Until then, auto merge does not protect them.\n",
            )
            assertOn()
            assertEquals(1, AutoMerge.failures(facts(listOf(DiffEntry("go.mod", 1, 1)))).size)
        }
        val known = answer("yes")
        assertContains(
            known.stdout,
            "  - no protected file changed, such as a build file, and at most 400 lines changed outside tests and docs\n",
        )
        assertFalse("extra_protected_paths" in known.stdout, known.output)
    }

    @Test
    fun `the setup of an unknown tool keeps the protected paths and the reason against auto merge`() {
        val check = StarterCheck("./check.sh", protectedPaths = listOf("check.sh"), noAutoMerge = "Not here.")

        val custom = check.withTool(guards = listOf("# example"))

        assertEquals(listOf("check.sh"), custom.protectedPaths)
        assertEquals("Not here.", custom.noAutoMerge)
        assertEquals("./check.sh", custom.command)
        assertTrue(custom.custom)
    }

    @Test
    fun `a placeholder check says that it fails, and the user can still agree`() {
        files("README" to "nothing known\n")
        gitRepository(REMOTE)
        keychainFileExists()

        val result = answer("yes")

        assertContains(
            result.stdout,
            "  - your check passes, a placeholder that fails until you set it, and so does the command of each acceptance criterion\n",
        )
        assertOn()
    }

    // Values from outside.

    @Test
    fun `names that YAML would misread are quoted`() {
        folder = "my app: #1"
        files("- run: #1 \"it\".sh" to "\n")
        gitRepository()
        repo.git("remote", "add", "up,stream", "https://github.com/3b1b/0x1.git")
        repo.git("branch", "-m", "#1/{it's},&\"b\"")
        keychainFileExists()

        val result = init(stdin = "\n\n'./- run: #1 \"it\".sh'\nyes\n")

        assertEquals(0, result.statusCode, result.output)
        assertContains(result.stdout, "Loop can merge into #1/{it's},&\"b\" of 3b1b/0x1 ")
        assertOn()
        val delivery = code().delivery
        assertEquals("#1/{it's},&\"b\"", delivery.pullRequest?.base)
        assertEquals("up,stream", delivery.pullRequest?.remote)
        assertEquals("3b1b/0x1", delivery.pullRequest?.repo)
        assertContains(delivery.autoMerge.protectedPaths, "- run: #1 \"it\".sh")
        assertContains(written(), "  root: \"../my app: #1-workspaces\"\n")
    }

    @Test
    fun `a typed command with the marks of a template loads, and the agent reads it as it is`() {
        goProject()
        val commands =
            listOf(
                "go list -f '{{.Dir}}' ./...",
                "printf '{% if x %}' && go test ./...",
                "echo '{% raw %}{{ a }}{% endraw %} {%- endraw -%} b' && go test ./...",
            )

        for (osName in listOf(MAC, LINUX)) {
            for (command in commands) {
                val result = init("--force", osName = osName, stdin = "\n\n$command\nno\n")
                assertEquals(0, result.statusCode, result.output)
                assertLoads(osName, mapOf("GITHUB_TOKEN" to token))
                val line = written().lines().single { it.startsWith("Run `") }
                val rendered =
                    loop.core.template
                        .TemplateEngine()
                        .parse(line)
                        .getOrThrow()
                        .render(emptyMap())
                        .getOrThrow()
                assertContains(rendered, "Run `$command` before you hand off")
            }
        }

        answer("yes")
        assertFalse("raw %}" in written(), written())
    }

    // The last lines.

    @Test
    fun `the last lines of a yes give one token with its permissions, and the first steps in their order`() {
        goProject()

        val result = init(stdin = "\n\n\nyes\n", security = security(itemExists = false))

        assertEquals(
            """
            |The GitHub token is not stored yet. Store it with loop keychain set github-token.
            |Make a fine grained GitHub token at https://github.com/settings/personal-access-tokens/new, limited to acme/widgets.
            |Give it Issues, Contents and Pull requests read and write, and Actions read.
            |Sign the agent in for the sandbox with loop sign-in claude-code.
            |Create the label ready-for-agent on the repository when it is missing.
            |Write an issue with a section "## Acceptance criteria". Give each criterion a command, such as: - [ ] `test -f hello.txt` passes
            |A criterion with no command is fine, but its result then waits for loop approve <issue>.
            |Put the label on the issue, run loop doctor, then loop run.
            |
            """.trimMargin(),
            result.stdout.substringAfter("doctor checked $workflow\n"),
        )
    }

    @Test
    fun `the last lines of a no say who merges, and how to turn auto merge on`() {
        goProject()

        val result = answer("no")

        assertEquals(
            """
            |Put the label on the issue, run loop doctor, then loop run.
            |Each verified result waits for loop approve <issue>. Loop then opens the pull request, and you merge it on GitHub.
            |To turn auto merge on, run loop init --force and answer yes. It replaces WORKFLOW.md.
            """.trimMargin(),
            result.stdout
                .trimEnd()
                .lines()
                .takeLast(3)
                .joinToString("\n"),
        )
        assertFalse("A criterion with no command" in result.stdout, result.output)
    }

    private companion object {
        const val REMOTE = "https://github.com/acme/widgets.git"
        val PYTHON =
            arrayOf(
                "pyproject.toml" to "[project]\nname = \"widgets\"\ndependencies = []\n",
                "tests/test_add.py" to
                    "import unittest\n\n\nclass AddTest(unittest.TestCase):\n    def test_add(self):\n        self.assertTrue(True)\n",
            )
        const val NODE_TEST = """{"scripts": {"test": "vitest run"}}"""
        const val GO_TEST = "package widgets\n\nimport \"testing\"\n\nfunc TestAdd(t *testing.T) {\n\tt.Error(\"no\")\n}\n"
    }
}
