package loop.core.verify

import loop.core.workflow.TestLanguage
import java.io.IOException
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What the deny guards find of one [language] in the files git tracks: [tests] in the first [filesRead] of its [files].
 * It has none of the [taken] files, which its globs match but the languages [takenBy], listed before it, read. [unread]
 * are the files that cannot be read, such as one over [CoreChecks.FILE_MAX]. [stoppedAfter] is the limit that ended the
 * count, with [slowFile] when one file took most of it, and [failure] what the `test` pattern threw.
 */
data class TestCount(
    val language: TestLanguage,
    val tests: Int,
    val files: Int,
    val filesRead: Int,
    val taken: Int = 0,
    val takenBy: List<String> = emptyList(),
    val unread: List<String> = emptyList(),
    val stoppedAfter: Duration? = null,
    val slowFile: String? = null,
    val failure: Failure? = null,
) {
    /** The `test` pattern threw on the file at [path]; a check that reads that file could not run. */
    data class Failure(
        val path: String,
        val reason: String,
    )
}

/**
 * Counts the tests of a project as the deny guards see them, for `loop doctor`: the same globs, the same language for a
 * path, the same text and the same matching as [DenyGuards], so the count never disagrees with a check. It decides
 * nothing: no verdict reads it.
 */
object TestCounts {
    /** How long one count may take, the budget of a guard pass. */
    val TOTAL: Duration = DenyGuards.BUDGET

    /** How long one language may take, so a slow pattern leaves time to the others. */
    val PER_LANGUAGE: Duration = 3.seconds

    /** The files git tracks: [paths] from [root], the top of the repository, where the globs are anchored. */
    class Tracked(
        val root: Path,
        val paths: List<String>,
    )

    /** The files git tracks in the repository that holds [folder]; an [IOException] with git's words when it cannot tell. */
    fun tracked(
        folder: Path,
        git: WorkspaceGit,
    ): Tracked {
        val top = git.run(folder, "rev-parse", "--show-toplevel")
        if (top.code != 0) throw IOException(top.firstLine())
        val root = Path.of(top.stdout.removeSuffix("\n"))
        val listed = git.run(root, "ls-files", "-s", "-z")
        if (listed.code != 0) throw IOException(listed.firstLine())
        return Tracked(root, CoreChecks.indexPaths(listed.stdout))
    }

    /** One count per language of [languages], in order; it ends [total] after [startNanos], so two counts can share it. */
    fun count(
        languages: List<TestLanguage>,
        tracked: Tracked,
        total: Duration = TOTAL,
        perLanguage: Duration = PER_LANGUAGE,
        startNanos: Long = System.nanoTime(),
    ): List<TestCount> {
        val limits = Limits(total, perLanguage, startNanos)
        val clock = DenyGuards.Deadline(total, startNanos)
        val readers = languages.map { DenyGuards.Reader(it, clock) }
        val owned = readers.associateWith { mutableListOf<String>() }
        val taken = readers.associateWith { mutableListOf<String>() }
        val listed =
            withinLimit {
                for (path in tracked.paths) {
                    clock.check()
                    val covering = readers.filter { it.covers(path) }
                    val owner = covering.firstOrNull() ?: continue
                    owned.getValue(owner) += path
                    covering.drop(1).forEach { taken.getValue(it) += owner.language.name }
                }
            }
        return readers.map { reader ->
            val takers = taken.getValue(reader)
            val count = countOne(reader.language, tracked.root, owned.getValue(reader), limits)
            count.copy(
                taken = takers.size,
                takenBy = takers.distinct(),
                stoppedAfter = count.stoppedAfter ?: total.takeIf { !listed },
            )
        }
    }

    /** The time limits of one count, which began at [startNanos]. */
    private class Limits(
        val total: Duration,
        val perLanguage: Duration,
        val startNanos: Long,
    )

    private fun countOne(
        language: TestLanguage,
        root: Path,
        paths: List<String>,
        limits: Limits,
    ): TestCount {
        val start = System.nanoTime()
        val left = limits.total - (start - limits.startNanos).nanoseconds
        val clock = DenyGuards.Deadline(minOf(limits.perLanguage, left), start)
        val reader = DenyGuards.Reader(language, clock)
        var tests = 0
        var read = 0
        var missing = 0
        val unread = mutableListOf<String>()
        var slowFile: String? = null
        var failure: TestCount.Failure? = null
        val finished =
            withinLimit {
                for (path in paths) {
                    clock.check()
                    if (language.test == null) {
                        if (CoreChecks.isWorkingFile(root, path)) read++ else missing++
                        continue
                    }
                    val fileStart = System.nanoTime()
                    try {
                        val text = CoreChecks.workingText(root, path)
                        if (text == null) {
                            missing++
                        } else {
                            tests += reader.testNames(reader.code(text)).size
                            read++
                        }
                    } catch (e: IOException) {
                        unread += path
                    } catch (e: DenyGuardsLimit) {
                        if ((System.nanoTime() - fileStart).nanoseconds >= limits.perLanguage / 2) slowFile = path
                        throw e
                    } catch (e: StackOverflowError) {
                        failure = TestCount.Failure(path, "StackOverflowError")
                        break
                    } catch (e: RuntimeException) {
                        failure = TestCount.Failure(path, e.message ?: e::class.simpleName.orEmpty())
                        break
                    }
                }
            }
        return TestCount(
            language = language,
            tests = tests,
            files = paths.size - missing,
            filesRead = read,
            unread = unread,
            stoppedAfter =
                when {
                    finished -> null
                    left >= limits.perLanguage -> limits.perLanguage
                    else -> limits.total
                },
            slowFile = slowFile,
            failure = failure,
        )
    }

    /** Runs [block]; false when a [DenyGuards.Deadline] ended it. */
    private inline fun withinLimit(block: () -> Unit): Boolean =
        try {
            block()
            true
        } catch (e: DenyGuardsLimit) {
            false
        }
}
