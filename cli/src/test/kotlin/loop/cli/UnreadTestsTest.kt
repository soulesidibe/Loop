package loop.cli

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.github.ajalt.clikt.testing.test
import loop.cli.starter.TestLanguageFinder
import loop.core.verify.WorkspaceGit
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue

/** The tests in a language that the test guards of a kind do not read: a warning of `loop doctor` and of `loop run`, never more. */
class UnreadTestsTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    private val path: String = System.getenv("PATH") ?: "/usr/bin:/bin"

    private val python = "tests/test_calc.py" to "def test_adds():\n    assert 1 + 1 == 2\n"
    private val go = "calc_test.go" to "func TestAdds(t *testing.T) {}\n"
    private val junit = "src/test/kotlin/CalcTest.kt" to "class CalcTest {\n    @Test\n    fun adds() {}\n}\n"
    private val kotest =
        "src/test/kotlin/CalcSpec.kt" to
            "import io.kotest.core.spec.style.FunSpec\n\nclass CalcSpec : FunSpec({\n    test(\"adds\") {\n    }\n})\n"
    private val quick =
        "Tests/CalcTests/CalcSpec.swift" to
            "import Quick\n\nclass CalcSpec: QuickSpec {\n    override class func spec() {\n        it(\"adds\") {\n        }\n    }\n}\n"

    /** One kind with `guards`, [languages] the lines of `guards.languages`, none when null. */
    private fun kind(
        name: String = "code",
        languages: String? = null,
        deny: String? = "[deleted_tests, added_skips, weaker_assertions]",
    ): String =
        buildString {
            appendLine("  $name:")
            if (name != "code") appendLine("    match: { label: $name }")
            appendLine("    verify:")
            appendLine("      checks:")
            appendLine("        - { type: command, run: \"true\" }")
            appendLine("      guards:")
            appendLine("        protect: [WORKFLOW.md]")
            deny?.let { appendLine("        deny: $it") }
            languages?.let {
                appendLine("        languages:")
                appendLine(it.trimIndent().prependIndent("          "))
            }
        }.trimEnd()

    private fun workflow(vararg kinds: String = arrayOf(kind())) =
        fixture.writeWorkflow(extra = "kinds:\n" + kinds.joinToString("\n"), git = null)

    private fun files(vararg files: Pair<String, String>) {
        for ((name, text) in files) {
            fixture.projectDir
                .resolve(name)
                .also { it.parent.createDirectories() }
                .writeText(text)
        }
    }

    /** The project as a git repository that tracks [files]. */
    private fun tracked(vararg files: Pair<String, String>) {
        files(*files)
        TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)
    }

    private val host by lazy {
        val env = mapOf("LOOP_HOME" to fixture.loopHome.toString(), "HOME" to fixture.homeDir.toString(), "PATH" to path)
        Host(env, launcherProperty = null, userHome = fixture.homeDir.toString())
    }

    private fun load() = host.workflowLoader().load(fixture.workflow).getOrThrow()

    private fun warnings(
        limit: Duration = UNREAD_TESTS_LIMIT,
        git: String = "git",
    ): List<String> = unreadTests(load(), host.rawEnv, limit, git).map { it.warning }

    private fun unread(
        language: String,
        name: String,
        list: String = "kinds.code.verify.guards.languages",
    ) = "this project has $language tests, but the guards do not read them. Add $name to $list"

    @Test
    fun `tests in a language that the guards do not name give one warning per language, with the name to add`() {
        workflow()
        tracked(python, go, junit)

        assertEquals(listOf(unread("Python", "python"), unread("Go", "go")), warnings())
    }

    @Test
    fun `a named language gives no warning, in any case`() {
        workflow(kind(languages = "- Python\n- go"))
        tracked(python, go)

        assertEquals(emptyList(), warnings())
    }

    @Test
    fun `Kotlin and Swift, which the guards always read, give no warning`() {
        workflow()
        tracked(junit, "Tests/CalcTests/CalcTests.swift" to "func testAdds() {}\n")

        assertEquals(emptyList(), warnings())
    }

    @Test
    fun `guards with no deny list, or no kinds at all, give no warning`() {
        workflow(kind(deny = null))
        tracked(python)
        assertEquals(emptyList(), warnings())

        fixture.writeWorkflow(git = null)
        assertEquals(emptyList(), warnings())
    }

    @Test
    fun `Rust warns for a test, never for a source file alone`() {
        workflow()
        tracked("src/lib.rs" to "pub fn add() {}\n// #[test]\n// fn off() {}\n")
        assertEquals(emptyList(), warnings())

        tracked("src/calc.rs" to "#[test]\nfn adds() {\n    assert_eq!(2, 1 + 1);\n}\n")
        assertEquals(listOf(unread("Rust", "rust")), warnings())
    }

    @Test
    fun `a test file with no test in it gives no warning`() {
        workflow()
        tracked("tests/__init__.py" to "", "tests/conftest.py" to "import pytest\n")

        assertEquals(emptyList(), warnings())
    }

    @Test
    fun `a test file that git does not track gives no warning`() {
        workflow()
        tracked()
        files(python)

        assertEquals(emptyList(), warnings())
    }

    @Test
    fun `the tests of vendored libraries and of the build folder of Swift packages give no warning`() {
        workflow()
        val folders =
            listOf("vendor", "web/node_modules", "third_party", "ios/Pods", "Carthage/Checkouts", ".build/checkouts")
        tracked(*folders.map { "$it/lib/${python.first}" to python.second }.toTypedArray())

        assertEquals(emptyList(), warnings())
    }

    @Test
    fun `the files that a map of the user reads are left out, whatever its name`() {
        val map = """- { name: checks, files: ["tests/**/*.py"], test: "def (test\\w+)" }"""
        workflow(kind(languages = map))
        tracked(python)
        assertEquals(emptyList(), warnings())

        tracked("tools/test_tool.py" to python.second)
        assertEquals(listOf(unread("Python", "python")), warnings())
    }

    @Test
    fun `a map with the name of a language covers it, whatever its files and its case`() {
        workflow(kind(languages = """- { name: Python, files: ["checks/*.py"], test: "def (test\\w+)" }"""))
        tracked(python)

        assertEquals(emptyList(), warnings())
    }

    @Test
    fun `Kotest specs that the Kotlin patterns miss say to use kotest instead`() {
        workflow()
        tracked(junit, kotest)

        assertEquals(
            listOf(
                "this project has Kotest tests, which the kotlin patterns of the guards miss. " +
                    "Add kotest to kinds.code.verify.guards.languages, where it replaces kotlin",
            ),
            warnings(),
        )

        workflow(kind(languages = "- kotlin"))
        assertEquals(
            listOf(
                "this project has Kotest tests, which the kotlin patterns of the guards miss. " +
                    "Name kotest instead of kotlin in kinds.code.verify.guards.languages",
            ),
            warnings(),
        )

        workflow(kind(languages = "- kotest"))
        assertEquals(emptyList(), warnings())
    }

    @Test
    fun `Quick specs that the Swift patterns miss say to use quick instead`() {
        workflow()
        tracked(quick)

        assertEquals(
            listOf(
                "this project has Quick tests, which the swift patterns of the guards miss. " +
                    "Add quick to kinds.code.verify.guards.languages, where it replaces swift",
            ),
            warnings(),
        )
    }

    @Test
    fun `Quick and Kotest are found by each form of their import, and by a spec of a base class of the project`() {
        val swift = quick.second.removePrefix("import Quick\n")
        val specs =
            listOf(
                "@testable import Quick\n$swift",
                "internal import Quick\n$swift",
                "@preconcurrency public import class Quick.QuickSpec\n$swift",
                "import Nimble\n${swift.replace("QuickSpec", "BaseSpec")}",
                "import protocol Quick.Behavior\n$swift",
                "import Nimble\n${swift.replace("override class func", "public final override class func")}",
            )
        workflow()
        for (spec in specs) {
            tracked(quick.first to spec)
            assertContains(warnings().singleOrNull().orEmpty(), "has Quick tests", message = spec)
        }
        tracked(quick.first to "import XCTest\n")

        val body = "\n    test(\"adds\") {\n    }\n})\n"
        val heads = listOf("class CalcSpec : BaseSpec({", "internal object CalcSpec : com.acme.BaseSpec<Int>({")
        for (spec in heads.map { it + body } + "import io.kotest.core.*\n\nclass CalcTests : Base({$body") {
            tracked(kotest.first to spec)
            assertContains(warnings().singleOrNull().orEmpty(), "has Kotest tests", message = spec)
        }
    }

    @Test
    fun `a map named Kotlin does not hide the Kotest specs that the built in kotlin reads before it`() {
        workflow(kind(languages = """- { name: Kotlin, files: ["**/*.kt"], test: "test\\(" }"""))
        tracked(junit, kotest)
        assertContains(warnings().singleOrNull().orEmpty(), "has Kotest tests, which the kotlin patterns of the guards miss")

        // The built in globs leave this one to the map.
        fixture.projectDir.resolve(kotest.first).writeText("")
        tracked("app/test/unit/OtherSpec.kt" to kotest.second)
        assertEquals(emptyList(), warnings())
    }

    @Test
    fun `a long file of Swift attributes does not stop the search`() {
        workflow()
        tracked(quick, "Tests/AttributeTests/LongTests.swift" to "@a\n".repeat(200_000))

        assertContains(warnings().singleOrNull().orEmpty(), "has Quick tests")
    }

    @Test
    fun `Kotest specs in files that the globs of a map of the user match give no warning`() {
        workflow(kind(languages = """- { name: specs, files: ["**/*Spec.kt"], test: "test\\(" }"""))
        tracked(junit, kotest)

        assertEquals(emptyList(), warnings())
    }

    @Test
    fun `a map named kotlin takes its files, and kotest is only for the others`() {
        workflow(kind(languages = """- { name: kotlin, files: ["src/test/**/*.kt"], test: "test\\(" }"""))
        tracked(junit, kotest)
        assertEquals(emptyList(), warnings())

        tracked("app/test/unit/OtherSpec.kt" to kotest.second)
        assertEquals(listOf(unread("Kotest", "kotest")), warnings())
    }

    @Test
    fun `a Kotest sample in a string of a JUnit test is no Kotest test`() {
        workflow()
        val quotes = "\"\"\""
        val sample =
            "    val spec = $quotes\n        |import io.kotest.core.spec.style.FunSpec\n" +
                "        |test(\"a\") {\n        |}\n    $quotes\n"
        tracked("src/test/kotlin/CalcTest.kt" to "class CalcTest {\n    @Test\n    fun adds() {}\n\n$sample}\n")

        assertEquals(emptyList(), warnings())
    }

    @Test
    fun `JUnit tests in a file that only the globs of kotest match are not called Kotest tests`() {
        workflow()
        tracked(junit, "app/test/unit/OtherSpec.kt" to junit.second)
        assertEquals(emptyList(), warnings())

        workflow(kind(languages = """- { name: kotlin, files: ["src/test/**/*.kt"], test: "@Test" }"""))
        assertEquals(emptyList(), warnings())
    }

    @Test
    fun `the headers of a project with no C file are C++ alone`() {
        workflow()
        val test = "TEST(Map, Adds) {\n  EXPECT_EQ(1, 1);\n}\n"
        tracked("tests/map_test.h" to test, "tests/map_test.cc" to test)

        assertEquals(listOf(unread("C++", "cpp")), warnings())
    }

    @Test
    fun `two kinds that differ only in their other guards settings share one warning`() {
        workflow(kind(), kind("docs").replace("[WORKFLOW.md]", "[docs/]"))
        tracked(python)

        assertEquals(
            listOf(unread("Python", "python", "kinds.code.verify.guards.languages and kinds.docs.verify.guards.languages")),
            warnings(),
        )
    }

    @Test
    fun `two kinds with the same gap get one warning that names both lists, and a kind that reads the tests is not named`() {
        workflow(kind(), kind("docs"), kind("tools", languages = "- python"))
        tracked(python)

        assertEquals(
            listOf(unread("Python", "python", "kinds.code.verify.guards.languages and kinds.docs.verify.guards.languages")),
            warnings(),
        )
    }

    @Test
    fun `a folder that is no git repository, or a machine with no git, gives no warning`() {
        workflow()
        files(python)
        assertEquals(emptyList(), warnings())

        tracked()
        assertEquals(emptyList(), warnings(git = root.resolve("nowhere/git").toString()))
    }

    @Test
    fun `a search with no time left gives no warning, since it saw no test`() {
        workflow()
        tracked(python, kotest)

        assertEquals(emptyList(), warnings(limit = Duration.ZERO))
    }

    @Test
    fun `a count that ends with no time left gives no language`() {
        workflow()
        tracked(python, kotest)
        val languages =
            load()
                .config.kinds!!
                .code.guards!!
                .languages

        val finder = TestLanguageFinder(WorkspaceGit(mapOf("PATH" to path)), total = 1.nanoseconds)
        assertEquals(mapOf(languages to emptyList()), finder.unread(fixture.projectDir, setOf(languages)))
    }

    @Test
    fun `two slow git commands share the limit`() {
        workflow()
        tracked(python)
        val git = root.resolve("slow-git")
        git.writeText(
            """
            |#!/bin/sh
            |case "${'$'}*" in
            |*rev-parse*) /bin/sleep 1; exec git "${'$'}@" ;;
            |esac
            |exec /bin/sleep 60
            |
            """.trimMargin(),
        )
        Files.setPosixFilePermissions(git, PosixFilePermissions.fromString("rwxr-xr-x"))

        val (found, took) = measureTimedValue { warnings(limit = 4.seconds, git = git.toString()) }

        assertEquals(emptyList(), found)
        assert(took < 5.seconds) { "took $took" }
    }

    private fun doctor(): CliktCommandTestResult = DoctorCommand(host).test(listOf(fixture.workflow.toString()))

    private fun CliktCommandTestResult.guardLines(): List<String> = stdout.lines().filter { it.drop(6).startsWith("guards:") }

    @Test
    fun `loop doctor shows the warning in its guards lines, and still exits 0`() {
        workflow()
        tracked(junit, python)

        val result = doctor()

        assertEquals(0, result.statusCode, result.output)
        assertEquals(
            listOf(
                "ok    guards: kotlin, 1 test in 1 file",
                "warn  guards: this project has Python tests, but the guards do not read them. " +
                    "Fix: add python to kinds.code.verify.guards.languages.",
            ),
            result.guardLines(),
        )
    }

    @Test
    fun `loop run warns at startup, runs the issue as before, and leaves the workflow file alone`() {
        // The policy that moves the issue once its check passed, so the state shows that the verdict stands.
        val delivery = "    delivery: { policy: auto, auto_merge: { enabled: true } }"
        workflow(kind().replaceFirst("\n", "\n$delivery\n"))
        fixture.issue("demo-1")
        tracked(python)
        val before = fixture.workflow.readText()

        UnixSockets.assumeConnect()
        val result = fixture.loop("run", "--once")

        assertEquals(0, result.exitCode, result.toString())
        assertContains(result.stderr, "loop run: warning: ${unread("Python", "python")}.\n")
        assertEquals(1, result.stderr.split("do not read them").size - 1, result.stderr)
        assertEquals(before, fixture.workflow.readText())
        assertEquals("review", fixture.stateOf("demo-1"))
    }

    @Test
    fun `loop run outside a git repository starts with no warning on the tests`() {
        fixture.writeWorkflow(extra = "kinds:\n" + kind())
        files(python)

        val result = fixture.loop("run", "--once")

        assertEquals(0, result.exitCode, result.toString())
        assertFalse("guards" in result.stderr, result.stderr)
    }
}
