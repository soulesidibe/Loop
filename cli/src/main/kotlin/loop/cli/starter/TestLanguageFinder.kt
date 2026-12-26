package loop.cli.starter

import loop.core.verify.TestCount
import loop.core.verify.TestCounts
import loop.core.verify.WorkspaceGit
import loop.core.workflow.NamedTestLanguages
import loop.core.workflow.TestLanguage
import java.io.IOException
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The tests of the language [name] that the deny guards can read: [tests], or more when the count [stopped] at its time limit. */
internal class LanguageTests(
    val name: String,
    val tests: Int,
    val stopped: Boolean,
)

/** What the deny guards can read of a project. */
internal class ProjectTests(
    /** The languages with a test, in the order that `guards.languages` gets them. Empty when Loop finds no test. */
    val languages: List<LanguageTests>,
    /** The language Loop knows with the most files, tests or not, or null. A guess for an example, never for a setting. */
    val likely: String?,
) {
    companion object {
        val NONE = ProjectTests(emptyList(), likely = null)
    }
}

/** The language [name], whose tests the deny guards of a kind do not read, or miss with the patterns of [insteadOf], the one it replaces. */
internal data class UnreadLanguage(
    val name: String,
    val insteadOf: String?,
)

/**
 * Finds the languages for `guards.languages` by their tests, not by the type of the project: a Go service can have
 * JavaScript tests. The count is the one of `loop doctor` ([TestCounts]), so the doctor confirms what init writes. Only
 * the tests of [VENDORED] libraries are left out here: they are no reason to turn the guards on.
 */
internal class TestLanguageFinder(
    private val git: WorkspaceGit,
    private val total: Duration = TOTAL,
    private val perLanguage: Duration = PER_LANGUAGE,
) {
    /** The tests in the files git tracks in the repository of [folder], none when git cannot tell. */
    fun find(folder: Path): ProjectTests {
        val tracked =
            try {
                TestCounts.tracked(folder, git)
            } catch (e: IOException) {
                return ProjectTests.NONE
            }
        val paths = tracked.paths.filterNot(::vendored)
        val files = paths.groupingBy(::extension).eachCount()
        val present = KNOWN.filter { language -> language.extensions().any(files::containsKey) }
        if (present.isEmpty()) return ProjectTests.NONE
        // Most files of a big repository are of no language here: without them, no glob is tried on them.
        val extensions = present.flatMap { it.extensions() }.toSet()
        val readable = TestCounts.Tracked(tracked.root, paths.filter { extension(it) in extensions })
        val (replacing, own) = present.partition { it.replaces != null }
        val start = System.nanoTime()
        val counts = TestCounts.count(own, readable, total, perLanguage, start)
        // A count of their own: a file has one reader, so beside kotlin, kotest would read only what kotlin leaves.
        val replacements = TestCounts.count(replacing, readable, total, perLanguage, start).associateBy { it.language.replaces }
        return ProjectTests(
            languages =
                counts
                    .map { count -> replacements[count.language.name]?.takeIf { it.beats(count) } ?: count }
                    .filter { it.hasTests() }
                    .map { LanguageTests(it.language.name, it.tests, stopped = it.stoppedAfter != null) },
            likely = own.maxBy { language -> language.extensions().sumOf { files[it] ?: 0 } }.name,
        )
    }

    /**
     * For each of the [guards], as the languages its guard reads, the others that have a test in the files git tracks in
     * the repository of [folder]. A file that a language of the guard matches is out before the count, whatever that
     * language finds in it. The guards always read Kotlin and Swift, so there the one that replaces them is given when it
     * finds more. A test must be found: a count that stops before the first one gives nothing, nor does a git that cannot
     * tell.
     */
    fun unread(
        folder: Path,
        guards: Set<List<TestLanguage>>,
    ): Map<List<TestLanguage>, List<UnreadLanguage>> {
        val start = System.nanoTime()
        val tracked =
            try {
                TestCounts.tracked(folder, git)
            } catch (e: IOException) {
                return emptyMap()
            }
        val paths = tracked.paths.filterNot(::vendored)
        val files = paths.map(::extension).toSet()
        val present =
            KNOWN
                .filter { language -> language.extensions().any(files::contains) }
                // C reads the headers before C++, but with no C file they are of C++.
                .filter { it.name != "c" || "c" in files }
        val extensions = present.flatMap { it.extensions() }.toSet()
        val readable = TestCounts.Tracked(tracked.root, paths.filter { extension(it) in extensions })
        return guards.associateWith { read ->
            unread(read, present) { TestCounts.count(it, readable, total, perLanguage, start) }
        }
    }

    /** The languages of [present] with a test that a guard of the languages [read] does not read, as [count] counts them. */
    private fun unread(
        read: List<TestLanguage>,
        present: List<TestLanguage>,
        count: (List<TestLanguage>) -> List<TestCount>,
    ): List<UnreadLanguage> {
        val missing = present.filter { language -> read.none { it.name.equals(language.name, ignoreCase = true) } }
        // A map of the user named kotlin is no built in language: kotest is then one more language, not a replacement.
        val (replacing, others) = missing.partition { language -> read.any { it in TestLanguage.BUILT_IN && it.name == language.replaces } }
        val unread =
            if (others.isEmpty()) {
                emptyList()
            } else {
                count(read.map { it.taking() } + others)
                    .drop(read.size)
                    .filter { it.tests > 0 && imported(it.language, read, count) }
                    .map { UnreadLanguage(it.language.name, insteadOf = null) }
            }
        val better =
            replacing.filter { language ->
                val replaced = read.first { it.name == language.replaces }
                // The built in language reads its files before a map of its name in another case, such as Kotlin, does.
                val (same, others) = (read - replaced).partition { it.name.equals(replaced.name, ignoreCase = true) }
                val taking = others.map { it.taking() }
                val other = if (same.isEmpty()) language else language.copy(files = replaced.files)
                // First, since few projects have the framework, and each count reads all the files again.
                if (!imported(other, taking, count)) return@filter false
                val tests = count(taking + replaced).last()
                // A count that did not end is too low to say that the other one finds more.
                tests.stoppedAfter == null &&
                    tests.failure == null &&
                    count(taking + other).last().tests > tests.tests
            }
        return unread + better.map { UnreadLanguage(it.name, insteadOf = it.replaces) }
    }

    /**
     * Whether a test file uses the framework of [language], for one that replaces another. Its patterns are loose, so
     * they also match the JUnit tests of a file that only its globs cover, and a sample in a string of a JUnit test.
     */
    private fun imported(
        language: TestLanguage,
        read: List<TestLanguage>,
        count: (List<TestLanguage>) -> List<TestCount>,
    ): Boolean {
        val import = IMPORTS[language.name] ?: return true
        return count(read.map { it.taking() } + language.copy(test = import)).last().tests > 0
    }

    /** This language with no test pattern: it only takes its files from the languages after it, and no time to read them. */
    private fun TestLanguage.taking(): TestLanguage = copy(test = null)

    /** On no test in both, the replacement: it also reads all that the [other] reads, so a stopped count loses nothing. */
    private fun TestCount.beats(other: TestCount): Boolean = tests > other.tests || (other.tests == 0 && hasTests())

    /** Whether it found a test, or had no time to look in all the test files. */
    private fun TestCount.hasTests(): Boolean = tests > 0 || (stoppedAfter != null && files > 0)

    companion object {
        /** How long the whole count may take, so that a big repository does not hold `loop init`. */
        val TOTAL: Duration = 5.seconds

        /** How long one language may take. */
        val PER_LANGUAGE: Duration = 2.seconds

        /** Every language that `guards.languages` takes by name. */
        private val KNOWN = TestLanguage.BUILT_IN + NamedTestLanguages.ALL

        /**
         * The folders that only package managers and copies of other projects use. Unlike the lists of [ProjectFolder] and
         * [filesNamed], it has no name that a project also uses for its own code, such as `packages`, `build` or `external`,
         * and the case counts, since `pods` can be such a name.
         */
        private val VENDORED = setOf("node_modules", "bower_components", "vendor", "third_party", "Pods", "Carthage", ".build")

        private fun vendored(path: String): Boolean = path.split('/').dropLast(1).any { it in VENDORED }

        private fun extension(path: String): String = path.substringAfterLast('/').substringAfterLast('.', "")

        /**
         * What a spec file has, by the language that replaces a built in one: the import of the framework, with any
         * modifier that Swift takes, or the form of a spec whose base class is one of the project.
         */
        private val IMPORTS =
            mapOf(
                "kotest" to
                    """^[ \t]*+import[ \t]++io\.kotest\.core\b|""" +
                    """^[ \t]*+(?:(?:public|internal|private|abstract|open|final)[ \t]++)*+(?:class|object)[ \t]++\w++[ \t]*+:""" +
                    """[ \t]*+[\w.]*?Spec(?:<[^>\n]*+>)?\(\{""",
                "quick" to
                    """^[ \t]*+(?:(?:@\w++(?:\([^)\n]*+\))?|public|package|internal|fileprivate|private)[ \t]++)*+import[ \t]++""" +
                    """(?:(?:class|struct|enum|protocol|typealias|func|let|var)[ \t]++)?Quick\b|""" +
                    """^(?=[^\n]*\boverride\b)[ \t]*+(?:(?:override|public|open|final|class)[ \t]++)++func[ \t]++spec\(\)""",
            )

        /** The file extensions of the globs of this language, which all end with one. */
        private fun TestLanguage.extensions(): Set<String> = files.map(::extension).toSet()
    }
}
