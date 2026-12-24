package loop.cli.starter

import loop.cli.InitCommandFixture
import loop.core.verify.WorkspaceGit
import loop.core.workflow.TestLanguage
import org.junit.jupiter.api.BeforeEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration

/** The languages whose tests [TestLanguageFinder] finds in the files that git tracks, and how many. */
internal class TestLanguageFinderTest : InitCommandFixture() {
    @BeforeEach
    fun repository() = gitRepository()

    private fun find(
        vararg files: Pair<String, String>,
        perLanguage: Duration = TestLanguageFinder.PER_LANGUAGE,
        total: Duration = TestLanguageFinder.TOTAL,
    ): ProjectTests {
        files(*files)
        repo.git("add", ".")
        return TestLanguageFinder(WorkspaceGit(repo.env), total, perLanguage).find(project)
    }

    private fun ProjectTests.shown() = languages.map { it.name to it.tests }

    @Test
    fun `each language with a test is found with its number of tests`() {
        val found =
            find(
                "a_test.go" to "func TestA(t *testing.T) {}\nfunc TestB(t *testing.T) {}\n",
                "web/a.test.js" to "test('a', () => {})\n",
                "tool/main.py" to "def test_not_in_a_test_file(): pass\n",
                "README.md" to "test\n",
            )

        assertEquals(listOf("javascript" to 1, "go" to 2), found.shown())
        assertTrue(found.languages.none { it.stopped })
    }

    @Test
    fun `Kotest specs give kotest, and JUnit tests keep kotlin`() {
        val junit = "import org.junit.jupiter.api.Test\n\nclass AddTest {\n    @Test\n    fun adds() {}\n}\n"
        assertEquals(listOf("kotlin" to 1), find("src/test/kotlin/AddTest.kt" to junit).shown())

        val spec = "class AddSpec : FunSpec({\n    test(\"adds\") {\n    }\n    test(\"removes\") {\n    }\n})\n"
        assertEquals(listOf("kotest" to 3), find("src/test/kotlin/AddSpec.kt" to spec).shown())
    }

    @Test
    fun `Quick specs give quick, and XCTest keeps swift`() {
        assertEquals(listOf("swift" to 1), find("Tests/ATests/ATests.swift" to "func testAdds() {}\n").shown())

        val spec = "class ASpec: QuickSpec {\n    override class func spec() {\n        it(\"adds\") {\n        }\n    }\n}\n"
        assertEquals(listOf("quick" to 2), find("Tests/ATests/ASpec.swift" to spec).shown())
    }

    @Test
    fun `an untracked test file is not counted`() {
        files("a_test.go" to "func TestA(t *testing.T) {}\n")

        assertEquals(emptyList(), TestLanguageFinder(WorkspaceGit(repo.env)).find(project).shown())
    }

    @Test
    fun `a count that stops at its limit still gives the language with test files, and says so`() {
        val found =
            find(
                "a_test.go" to "func TestA(t *testing.T) {}\n",
                "src/test/kotlin/ASpec.kt" to "test(\"a\") {\n}\n",
                "lib.php" to "<?php\n",
                perLanguage = Duration.ZERO,
            )

        assertEquals(listOf("kotest", "go"), found.languages.map { it.name })
        assertTrue(found.languages.all { it.stopped })
    }

    @Test
    fun `when both counts stop before the first test, quick is taken, which also reads what swift reads`() {
        val found = find("Tests/ATests/ATests.swift" to "func testAdds() {}\n", perLanguage = Duration.ZERO)

        assertEquals(listOf("quick" to 0), found.shown())
    }

    @Test
    fun `the tests of vendored libraries are not counted, nor their files for the likely language`() {
        val go = "func TestA(t *testing.T) {}\n"
        val found =
            find(
                "vendor/example.com/lib/a_test.go" to go,
                "web/node_modules/lib/a.test.js" to "test('a', () => {})\n",
                "third_party/googletest/a_test.go" to go,
                "ios/Pods/Lib/Tests/ATests.swift" to "func testAdds() {}\n",
                "Carthage/Checkouts/Lib/Tests/ATests.swift" to "func testAdds() {}\n",
                ".build/checkouts/lib/Tests/ATests/ATests.swift" to "func testAdds() {}\n",
                "main.py" to "pass\n",
            )

        assertEquals(emptyList(), found.shown())
        assertEquals("python", found.likely)
    }

    @Test
    fun `the tests in a folder that a project uses for its own code are counted`() {
        val folders = listOf("packages/a", "build/a", "external/a", "env/a", "pods/a", "my_vendor/a")

        val found = find(*folders.map { "$it/a_test.go" to "func TestA(t *testing.T) {}\n" }.toTypedArray())

        assertEquals(listOf("go" to folders.size), found.shown())
    }

    @Test
    fun `with no test the likely language is the one with the most files`() {
        val found = find("a.go" to "package a\n", "b.go" to "package a\n", "x.py" to "pass\n")

        assertEquals(emptyList(), found.shown())
        assertEquals("go", found.likely)
        repo.git("rm", "--quiet", "--cached", "a.go", "b.go", "x.py")
        assertNull(TestLanguageFinder(WorkspaceGit(repo.env)).find(project).likely)
    }

    @Test
    fun `an unread language needs a test that the count found, so a count that stops before it gives none`() {
        files("a_test.go" to "func TestA(t *testing.T) {}\n")
        repo.git("add", ".")
        val unread = { perLanguage: Duration ->
            TestLanguageFinder(WorkspaceGit(repo.env), perLanguage = perLanguage)
                .unread(project, setOf(TestLanguage.BUILT_IN))
                .values
                .single()
                .map { it.name }
        }

        assertEquals(listOf("go"), unread(TestLanguageFinder.PER_LANGUAGE))
        assertEquals(emptyList(), unread(Duration.ZERO))
    }

    @Test
    fun `a folder that git cannot read has no test`() {
        assertEquals(emptyList(), TestLanguageFinder(WorkspaceGit(repo.env)).find(home).shown())
    }
}
