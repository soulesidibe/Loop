package loop.core.verify

import loop.core.workflow.DenyGuard
import loop.core.workflow.TestLanguage
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The deny guards on one test file at [path], read with [language] and the built in languages it does not replace. No git. */
internal class GuardedTestFile(
    private val language: TestLanguage,
    private val path: String,
) {
    private val languages = TestLanguage.BUILT_IN.filter { it.name != language.replaces } + language

    fun find(
        old: String?,
        new: String?,
        vararg deny: DenyGuard,
    ): List<String> {
        val file = TestFile(path.takeIf { old != null }, old, path.takeIf { new != null }, new)
        return DenyGuards.find(deny.toList(), languages, listOf(file)).map { it.message }
    }

    /** The names of the tests [text] holds, read from the finding of the deleted file. */
    fun tests(text: String): List<String> {
        val finding = find(text, null, DenyGuard.DELETED_TESTS).singleOrNull() ?: return emptyList()
        return finding
            .substringAfter("tests: ", finding.substringAfter("test: "))
            .removeSuffix(")")
            .split(", ")
    }

    /** The findings of `deleted_tests` when git reads the file, with [text] on both sides, as renamed to [to]. */
    private fun renamed(
        to: String,
        text: String,
    ): List<String> = DenyGuards.find(listOf(DenyGuard.DELETED_TESTS), languages, listOf(TestFile(path, text, to, text))).map { it.message }

    /** A rename to [to], a name that no runner collects, loses the [tests] that [text] holds, such as `1 test: adds`. */
    fun assertRenameLoses(
        to: String,
        text: String,
        tests: String,
    ) = assertEquals(
        listOf("renamed test file $path to $to, a name that test runners do not collect by default ($tests)"),
        renamed(to, text),
        to,
    )

    /** A rename to each of [to], a name that a runner collects, loses no test. */
    fun assertRenameKeeps(
        text: String,
        vararg to: String,
    ) = to.forEach { assertEquals(emptyList(), renamed(it, text), it) }

    fun assertSkips(vararg lines: String) =
        lines.forEach { line ->
            assertEquals(listOf("added a skip to $path: $line"), find("\n", "$line\n", DenyGuard.ADDED_SKIPS).distinct(), line)
        }

    fun assertNoSkips(vararg lines: String) =
        lines.forEach { line -> assertEquals(emptyList(), find("\n", "$line\n", DenyGuard.ADDED_SKIPS), line) }

    fun assertAssertions(vararg lines: String) =
        lines.forEach { line ->
            assertTrue(find("$line\n", "\n", DenyGuard.WEAKER_ASSERTIONS).singleOrNull().orEmpty().endsWith(line), line)
        }

    fun assertNoAssertions(vararg lines: String) =
        lines.forEach { line -> assertEquals(emptyList(), find("$line\n", "\n", DenyGuard.WEAKER_ASSERTIONS), line) }

    fun assertFiles(
        tests: List<String>,
        others: List<String>,
    ) {
        val globs = ProtectedPaths(language.files)
        tests.forEach { assertNotNull(globs.match(it), "$it is a test file") }
        others.forEach { assertNull(globs.match(it), "$it is not a test file") }
    }
}
