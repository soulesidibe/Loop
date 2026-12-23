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
        private val VENDORED = setOf("node_modules", "bower_components", "vendor", "third_party", "Pods", "Carthage")

        private fun vendored(path: String): Boolean = path.split('/').dropLast(1).any { it in VENDORED }

        private fun extension(path: String): String = path.substringAfterLast('/').substringAfterLast('.', "")

        /** The file extensions of the globs of this language, which all end with one. */
        private fun TestLanguage.extensions(): Set<String> = files.map(::extension).toSet()
    }
}
