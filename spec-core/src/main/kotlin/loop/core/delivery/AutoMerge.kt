package loop.core.delivery

import loop.api.ActionsJobs
import loop.api.ActionsRuns
import loop.api.Mergeability
import loop.api.PullRequestReviews
import loop.core.channel.RequestComments
import loop.core.events.IssueCommented
import loop.core.events.PrintableText
import loop.core.reactions.ChangesRequestedReaction
import loop.core.verify.DiffEntry
import loop.core.verify.ProtectedPaths
import loop.core.workflow.AutoMergeConfig
import loop.core.workflow.CheckConfig
import loop.core.workflow.CiMode
import loop.core.workflow.CiNoRun
import loop.core.workflow.DenyGuard
import loop.core.workflow.IosSandboxMode

/**
 * One hard condition of an auto merge (m2-28, story 100), by its [wire] name: each one is a veto, and any one failing
 * falls back to the `human` policy.
 */
enum class AutoMergeCondition(
    val wire: String,
) {
    /** The verdict is `verified`, every holdout passed. */
    VERIFIED("verified"),

    /** The merge check passed on the current base, and the merged head is the delivered fingerprint and the pull request's head. */
    MERGE_CHECK("merge_check"),

    /**
     * CI is green and the provider reports the pull request mergeable, green following the kind's `ci` (m4-05): under
     * `ci: actions` GitHub's `mergeable` with the state `clean` and every Actions run of the merged head completed and
     * passed; under `ci: none` the merge check passed and GitHub's `mergeable` with a state that is not blocked by
     * anything but CI. Read after the merge risk review, see [AutoMerge.ciFailure].
     */
    CI("ci"),

    /** No test was lost: the merge check's `diff_policy` ran every deny guard and they found nothing. */
    NO_LOST_TESTS("no_lost_tests"),

    /** The diff touches none of `auto_merge.protected_paths`. */
    PROTECTED_PATHS("protected_paths"),

    /** The diff changes at most `auto_merge.max_diff_lines` lines outside tests and docs (bl-96), and git counted every file. */
    DIFF_SIZE("diff_size"),

    /** No verification of the delivered attempt judged `diff_policy` against `guards.base` (`diff_base_unpinned`, bl-32). */
    DIFF_BASE_PINNED("diff_base_pinned"),

    /**
     * Under `auto_merge.judgment_calls: wait`, every acceptance criterion has a command, and none was deleted since the
     * first dispatch. Holds under `allow`, the default.
     */
    JUDGMENT_CALLS("judgment_calls"),

    /** No visible or holdout check holds an unconfined `ios-simulator` resource, which runs code outside the sandbox. */
    UNCONFINED_SIMULATOR("unconfined_simulator"),

    /**
     * The workspace holds no file outside the commit that a check could have read: every entry that git ignores or does
     * not track is a known one, see [AutoMerge.unknownUntracked]. The checks run in the workspace, so they can pass on such a file,
     * and the merged commit does not hold it. Applies only when no CI run backs the merge, so it is decided with CI, after
     * the merge risk review, see [AutoMerge.workspaceFilesFailure].
     */
    WORKSPACE_ONLY_FILES("workspace_only_files"),

    /**
     * No change request of a trusted reviewer stands, on any head (bl-265): GitHub keeps one in force until its reviewer
     * reviews again, whatever the agent pushed since. Read with CI, after the merge risk review, see
     * [AutoMerge.changeRequestFailure].
     */
    NO_CHANGE_REQUEST("no_change_request"),
}

/**
 * A [condition] that failed, with its [reason] in a line. [judgmentCalls] are the acceptance criteria with no command that
 * [AutoMergeCondition.JUDGMENT_CALLS] waits for, redacted, listed in the comment.
 */
data class FailedCondition(
    val condition: AutoMergeCondition,
    val reason: String,
    val judgmentCalls: List<String> = emptyList(),
)

/**
 * What [AutoMergeCondition.JUDGMENT_CALLS] reads. The delivered verification read [verifiedCount] acceptance criteria,
 * [verifiedCalls] of them with no command, each null when its verdict does not say, and [verifiedCallTexts] is their text
 * from its evidence. The issue had [firstDispatchCount] criteria at its first dispatch. It has [currentCount] now, and
 * [currentCalls] is the text of those with no command, redacted.
 */
data class CriteriaFacts(
    val verifiedCount: Int?,
    val verifiedCalls: Int?,
    val verifiedCallTexts: Result<List<String>>,
    val firstDispatchCount: Result<Int>,
    val currentCount: Int,
    val currentCalls: List<String>,
) {
    /**
     * The [currentCalls] that the verification did not read, a reworded one included. Without [verifiedCallTexts] they
     * cannot be told apart, so only those over [verifiedCalls] count.
     */
    val addedCalls: List<String> =
        verifiedCallTexts.fold({ currentCalls - it.toSet() }, { currentCalls.drop(verifiedCalls ?: 0) })

    /** The judgment calls a human has to decide: those the verification read, then the added ones. */
    val callsToJudge: List<String> = verifiedCallTexts.fold({ it + addedCalls }, { currentCalls })
}

/**
 * What the auto merge conditions read (m2-28), gathered by the auto merge gate right before the merge: the attempt's
 * [verifiedVerdict], the [hiddenChecksPassed] of the wait against the kind's [holdouts], the delivered [fingerprint],
 * the [mergedHead] and the head the provider shows, [shownHead], the [denyGuards] of the kind's `diff_policy`, the
 * [diff] against the checked base, the [autoMerge] config, whether the attempt recorded `diff_base_unpinned`,
 * [unpinned], and the [testGlobs] of the guards' languages, whose files `diff_size` does not count (bl-96). [criteria] is
 * read under `judgment_calls: wait` only, null otherwise. [unconfinedSimulator] is whether a check of the kind holds an iOS
 * simulator, see [AutoMerge.hasUnconfinedSimulator]. The CI condition reads [CiFacts] instead, later.
 */
data class AutoMergeFacts(
    val verifiedVerdict: Boolean,
    val hiddenChecksPassed: Int,
    val holdouts: Int,
    val fingerprint: String,
    val mergedHead: String,
    val shownHead: String?,
    val pullRequestNumber: Long,
    val denyGuards: List<DenyGuard>,
    val diff: List<DiffEntry>,
    val autoMerge: AutoMergeConfig,
    val unpinned: Boolean,
    val testGlobs: List<String> = emptyList(),
    val criteria: CriteriaFacts? = null,
    val unconfinedSimulator: Boolean = false,
)

/**
 * What the CI condition reads (m2-28, send back 5 of PR #75), right after the merge risk review so a head pushed a
 * moment before has had time to register its runs: the [mergeability] of pull request [pullRequestNumber], the [ci]
 * mode, and under [CiMode.Actions] only the Actions runs of the [mergedHead], [headRuns] (m3-15), with the [noRun]
 * rule, the CI wait having already applied the grace, and the jobs read for its failed runs, [headJobs] by run id
 * (m4-07), so a run GitHub did not start is told from a red one. Under [CiMode.None] no run is read and [headRuns] is
 * null (m4-05, bl-146).
 */
data class CiFacts(
    val pullRequestNumber: Long,
    val mergedHead: String,
    val mergeability: Result<Mergeability>,
    val headRuns: Result<ActionsRuns>? = null,
    val headJobs: Map<Long, Result<ActionsJobs>> = emptyMap(),
    val ci: CiMode = CiMode.None,
    val noRun: CiNoRun = CiNoRun.Fail,
)

/** The hard conditions of an auto merge and the comment of a fallback (m2-28). */
object AutoMerge {
    /** The `approved_by` of an approval the `auto` policy gave itself. */
    const val AUTO: String = "auto"

    /** The comment reason of a fallback. */
    const val COMMENT_REASON: String = IssueCommented.AUTO_MERGE_FALLBACK

    /** GitHub mergeable states an auto merge accepts: everything green, `has_hooks` on GitHub Enterprise. */
    private val GREEN_STATES = setOf("clean", "has_hooks")

    /**
     * The states an auto merge accepts under `ci: none` (m4-05): `unstable` adds failing checks GitHub reports, such as
     * runs Actions refused for billing (bl-98), which `ci: none` does not wait for.
     */
    private val GREEN_STATES_CI_NONE = GREEN_STATES + "unstable"

    /** The conditions decided from what the provider says right before the merge, after the merge risk review. */
    private val READ_LAST =
        setOf(AutoMergeCondition.CI, AutoMergeCondition.WORKSPACE_ONLY_FILES, AutoMergeCondition.NO_CHANGE_REQUEST)

    /**
     * Every condition but the [READ_LAST] ones that fails on [facts], in the order of [AutoMergeCondition], each with its
     * reason; empty when all hold. Those are decided after the merge risk review, see [ciFailure],
     * [workspaceFilesFailure] and [changeRequestFailure].
     */
    fun failures(facts: AutoMergeFacts): List<FailedCondition> =
        AutoMergeCondition.entries.filter { it !in READ_LAST }.mapNotNull { condition ->
            if (condition == AutoMergeCondition.JUDGMENT_CALLS) {
                facts.criteria?.let(::judgmentCallsFailure)
            } else {
                reason(condition, facts)?.let { FailedCondition(condition, it) }
            }
        }

    /**
     * Whether any check in [checks] uses an unconfined iOS simulator: either a `command` check declaring
     * `resource: ios-simulator` or an `ios_ui_test` check with `sandbox_mode: unconfined`. Agent code then runs
     * outside the sandbox, so auto merge never merges.
     */
    fun hasUnconfinedSimulator(checks: List<CheckConfig>): Boolean =
        checks.any { check ->
            (check is CheckConfig.Command && check.resource?.trim()?.equals(IOS_SIMULATOR_RESOURCE, ignoreCase = true) == true) ||
                (check is CheckConfig.IosUiTest && check.sandboxMode == IosSandboxMode.Unconfined)
        }

    /**
     * The names of the folders and files outside the commit that an auto merge accepts in a workspace, at any depth: the
     * dependencies and the build output that the tools of a build fill again, what an editor or the system leaves, and
     * `.scratch`, where Loop keeps the Gradle daemon registry of a sandboxed check and an agent its notes. Each is a name
     * that a tool of a starter type of `loop init` gives, not one that people give a folder of their own code: those are in
     * [KNOWN_AT_TOP], [KNOWN_PATHS] and [isDotNetOutput]. `dist`, `out` and `.next` are left out, since a project loads
     * code from them.
     */
    val KNOWN_UNTRACKED: Set<String> =
        setOf(
            "node_modules",
            ".venv",
            "venv",
            "build",
            ".gradle",
            ".kotlin",
            "target",
            ".build",
            ".swiftpm",
            "DerivedData",
            "__pycache__",
            ".pytest_cache",
            ".idea",
            ".DS_Store",
            ".scratch",
            // The build folder that the CMake check of loop init makes when git does not ignore `build`.
            "build-loop",
            // Yarn 2 and later, and what the test script of a Node project runs.
            ".yarn",
            ".pnp.cjs",
            ".pnp.loader.mjs",
            ".nyc_output",
            ".turbo",
            // Python: PDM, and the test and lint tools.
            ".pdm-python",
            ".pdm-build",
            ".coverage",
            "htmlcov",
            ".hypothesis",
            ".mypy_cache",
            ".ruff_cache",
            // PHPUnit, dotnet test, and pub of Dart and Flutter.
            ".phpunit.cache",
            ".phpunit.result.cache",
            "TestResults",
            ".dart_tool",
            ".flutter-plugins",
            ".flutter-plugins-dependencies",
            // The state that Xcode keeps for one user in a project.
            "xcuserdata",
            // The lock files that an install writes, in a library that ignores its own.
            "Cargo.lock",
            "Gemfile.lock",
            "Package.resolved",
            "composer.lock",
            "deno.lock",
            "pubspec.lock",
        )

    /**
     * The folders that an auto merge accepts only at the top and with no tracked file in them, since people also keep their
     * own code under these names: the packages of Composer or Deno, and the report of a coverage tool.
     */
    private val KNOWN_AT_TOP = setOf("vendor/", "coverage/")

    /** The globs of what setuptools and the tests of Rails leave, whose folders `log`, `tmp`, `db` and `storage` are not known. */
    private val KNOWN_PATHS =
        ProtectedPaths(
            listOf(
                "**/*.egg-info/",
                "log/test.log",
                "tmp/cache/",
                "tmp/storage/",
                "tmp/local_secret.txt",
                "db/test.sqlite3*",
                "storage/test.sqlite3*",
            ),
        )

    /** The result file of the attempt, which is what the agent tells Loop, not a file a check reads. */
    private const val RESULT_FILE = ".loop/result.json"

    /** The entries of [untracked] that no tool is known to leave, by [KNOWN_UNTRACKED] and the narrower rules, but for the result file. */
    fun unknownUntracked(untracked: List<String>): List<String> {
        val entries = untracked.toSet()
        return untracked.filterNot { entry ->
            entry == RESULT_FILE ||
                entry in KNOWN_AT_TOP ||
                entry.split('/').any { it in KNOWN_UNTRACKED } ||
                KNOWN_PATHS.match(entry) != null ||
                isDotNetOutput(entry, entries)
        }
    }

    /** Whether [entry] is the `bin` or the `obj` of a .NET project: a build makes both, so one with no other beside it is not. */
    private fun isDotNetOutput(
        entry: String,
        entries: Set<String>,
    ): Boolean {
        val parent = entry.removeSuffix("/").substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
        return entry.removePrefix(parent) in DOTNET_OUTPUT && DOTNET_OUTPUT.all { "$parent$it" in entries }
    }

    /** The [AutoMergeCondition.UNCONFINED_SIMULATOR] failure when [checks] holds an unconfined simulator, else null. */
    fun unconfinedSimulatorFailure(checks: List<CheckConfig>): FailedCondition? =
        if (hasUnconfinedSimulator(checks)) FailedCondition(AutoMergeCondition.UNCONFINED_SIMULATOR, UNCONFINED_SIMULATOR_REASON) else null

    /**
     * The [AutoMergeCondition.JUDGMENT_CALLS] condition on [criteria], null when it holds. Read with the other hard
     * conditions, and once more right before the merge, since the issue can change while the reviewer runs.
     */
    fun judgmentCallsFailure(criteria: CriteriaFacts): FailedCondition? =
        criteriaReason(criteria)?.let { FailedCondition(AutoMergeCondition.JUDGMENT_CALLS, it, criteria.callsToJudge) }

    /**
     * Why [criteria] do not let the merge go without a human, null when they do. The first dispatch froze the commands, so
     * with every criterion holding one, a lower count than then can only be a criterion someone deleted.
     */
    private fun criteriaReason(criteria: CriteriaFacts): String? {
        val verified = criteria.verifiedCount ?: return "the verified verdict does not say how many acceptance criteria the issue had"
        val calls = criteria.verifiedCalls ?: return "the verified verdict does not say how many acceptance criteria have no command"
        val reasons = mutableListOf<String>()
        if (calls > 0) {
            val proves = if (calls == 1) "no check proves it" else "no check proves them"
            reasons += "${withNoCommand(calls)}, so $proves"
            criteria.verifiedCallTexts.exceptionOrNull()?.let { reasons += "the list cannot be read: ${firstLine(it)}" }
        }
        val added = criteria.addedCalls.size
        if (added > 0) {
            val were = if (added == 1) "acceptance criterion with no command was" else "acceptance criteria with no command were"
            reasons += "$added $were added after the verification"
        }
        val count = minOf(verified, criteria.currentCount)
        val first = criteria.firstDispatchCount.getOrNull()
        when {
            count == 0 -> reasons += "the issue has no acceptance criterion, so nothing says what the checks must prove"
            first == null ->
                reasons += "cannot read how many acceptance criteria the issue had at its first dispatch: " +
                    firstLine(checkNotNull(criteria.firstDispatchCount.exceptionOrNull()))
            count < first -> {
                val has = if (count == 1) "1 acceptance criterion" else "$count acceptance criteria"
                reasons += "the issue has $has, and it had $first at its first dispatch"
            }
        }
        return reasons.joinToString(", and ").ifEmpty { null }
    }

    internal fun withNoCommand(count: Int): String =
        if (count == 1) "1 acceptance criterion has no command" else "$count acceptance criteria have no command"

    /**
     * The CI condition on [facts], null when it holds (send back 5 of PR #75, m3-15, m4-05). Under [CiMode.Actions] the
     * pull request is mergeable and `clean`, and the Actions runs of the merged head pass [CiWait.verdict]: a red, not
     * started (m4-07) or pending verdict fails it, each with its own reason, and a head with no run unless `ci_no_run`
     * is `pass`. Under [CiMode.None] green means the
     * merge check passed, which the gate proved before reading CI, so no run is read and only the pull request must be
     * mergeable, `unstable` included. Anything that cannot be read fails, closed.
     */
    fun ciFailure(facts: CiFacts): FailedCondition? = ciReason(facts)?.let { FailedCondition(AutoMergeCondition.CI, it) }

    /**
     * The failures of [ciFailure] and [workspaceFilesFailure]. When the runs of the merged head fail the first, it stands
     * alone: the files matter only with no green run, which a merge under `ci: actions` then needs anyway.
     */
    fun ciAndFilesFailures(
        untracked: Result<List<String>>,
        ci: CiFacts,
    ): List<FailedCondition> {
        val failed = ciFailure(ci)
        val runs = ci.headRuns?.getOrNull()?.runs
        // No run at all leaves the files to decide: with `ci_no_run: pass`, no green run is to come.
        val runsDecide = ci.ci == CiMode.Actions && (runs == null || runs.isNotEmpty())
        return listOfNotNull(failed, if (failed != null && runsDecide) null else workspaceFilesFailure(untracked, ci))
    }

    /**
     * The [AutoMergeCondition.WORKSPACE_ONLY_FILES] condition, null when it holds or when a CI run backs the merge on [ci],
     * see [ciRunPassed]. [untracked] is every entry of the workspace that git ignores or does not track, a folder with no
     * tracked file as one entry that ends with `/`, or why it could not be listed, which fails the condition.
     */
    fun workspaceFilesFailure(
        untracked: Result<List<String>>,
        ci: CiFacts,
    ): FailedCondition? {
        if (ciRunPassed(ci)) return null
        val reason =
            untracked.fold(
                { entries ->
                    unknownUntracked(entries).takeIf { it.isNotEmpty() }?.let {
                        "the workspace holds files that git ignores or does not track, so the checks could read them, " +
                            "no successful CI run tested the commit, and the commit does not hold them: ${shown(it)}"
                    }
                },
                {
                    "no successful CI run tested the commit, and Loop cannot list the files of the workspace that git " +
                        "ignores or does not track: ${firstLine(it)}"
                },
            )
        return reason?.let { FailedCondition(AutoMergeCondition.WORKSPACE_ONLY_FILES, it) }
    }

    /**
     * Whether a CI run tested the merged head of [facts] on a checkout of its own: its runs were read, their verdict is
     * green, and at least one ended with `success`. No run at all is no proof, also when `ci_no_run` is `pass`, nor are
     * runs that were all skipped or neutral, nor runs that were not read.
     */
    private fun ciRunPassed(facts: CiFacts): Boolean {
        if (facts.ci != CiMode.Actions) return false
        val verdict = facts.headRuns?.getOrNull()?.let { CiWait.verdict(it) }
        return verdict is CiVerdict.Green && verdict.kept.any { it.conclusion.equals(SUCCESS, ignoreCase = true) }
    }

    /**
     * The [AutoMergeCondition.NO_CHANGE_REQUEST] condition on the [reviews] of pull request [number] (bl-265), null when
     * it holds. Among the reviews of an author whose association is in [trusted] or whose login is in [logins], the latest decisive review of each
     * reviewer counts, as the `changes_requested` reaction reads it: one that requests changes, on any head, fails the
     * condition, naming the reviewer, the commit and the review. A later approval or a dismissal clears it, a comment
     * does not, as on GitHub. Reviews that cannot be read fail it, closed.
     */
    fun changeRequestFailure(
        number: Long,
        reviews: Result<PullRequestReviews>,
        trusted: Set<String>,
        logins: Set<String> = emptySet(),
    ): FailedCondition? {
        val read =
            reviews.getOrElse { error ->
                val reason =
                    "cannot read the reviews of pull request #$number, so a standing change request cannot be ruled out: " +
                        firstLine(error)
                return FailedCondition(AutoMergeCondition.NO_CHANGE_REQUEST, reason)
            }
        val standing =
            ChangesRequestedReaction
                .latestDecisive(read, trusted, logins)
                .filter { it.state.uppercase() == CHANGES_REQUESTED }
                .sortedBy { it.id }
        if (standing.isEmpty()) return null
        val each = standing.map { "${it.reviewer} on ${it.commitId?.let(::short) ?: "an unknown commit"} (review ${it.id})" }
        return FailedCondition(AutoMergeCondition.NO_CHANGE_REQUEST, "standing change request by ${shown(each)}")
    }

    private fun ciReason(facts: CiFacts): String? {
        val number = facts.pullRequestNumber
        val found =
            facts.mergeability.getOrElse { error ->
                return "cannot read whether pull request #$number is mergeable: ${firstLine(error)}"
            }
        val green = if (facts.ci == CiMode.Actions) GREEN_STATES else GREEN_STATES_CI_NONE
        when {
            found.mergeable == null ->
                return "GitHub has not said whether pull request #$number is mergeable (state ${found.state ?: "unknown"})"
            found.mergeable != true || found.state?.lowercase() !in green ->
                return "pull request #$number is not mergeable and green, mergeable ${found.mergeable}, state ${found.state ?: "unknown"}"
        }
        if (facts.ci == CiMode.None) return null
        val head = short(facts.mergedHead)
        val read = facts.headRuns ?: return "the Actions runs of the merged head $head were not read"
        val runs = read.getOrElse { return "cannot read the Actions runs of the merged head $head: ${firstLine(it)}" }
        val jobs =
            CiWait.jobsToRead(runs).mapNotNull { run ->
                val read = facts.headJobs[run.id] ?: return@mapNotNull null
                val jobs = read.getOrElse { return "cannot read the jobs of the Actions run ${run.id} of $head: ${firstLine(it)}" }
                run.id to jobs
            }
        return when (val verdict = CiWait.verdict(runs, jobs.toMap())) {
            is CiVerdict.Green -> null
            is CiVerdict.Red ->
                "Actions runs on the merged head $head did not pass: " +
                    shown(verdict.failed.map { "${it.name} (${it.conclusion ?: "no conclusion"})" })
            is CiVerdict.NotStarted ->
                "GitHub did not start the Actions runs on the merged head $head, so the code was not judged: " +
                    shown(verdict.notStarted.map { "${it.name} (${it.conclusion ?: "no conclusion"})" })
            is CiVerdict.Pending -> "Actions runs on the merged head $head are pending: ${CiWait.pendingText(verdict)}"
            CiVerdict.NoRun -> if (facts.noRun == CiNoRun.Pass) null else "no Actions run on the merged head $head, and ci_no_run is fail"
        }
    }

    /**
     * The lines of [diff], added plus deleted, that count against `max_diff_lines` (bl-96): those of every file that
     * matches neither [testGlobs] nor [docPaths]. Both match with their exact case, so a case variant counts.
     */
    fun sizedLines(
        diff: List<DiffEntry>,
        testGlobs: List<String>,
        docPaths: List<String>,
    ): Int {
        val tests = ProtectedPaths(testGlobs)
        val docs = ProtectedPaths(docPaths)
        return diff.filter { tests.match(it.path) == null && docs.match(it.path) == null }.sumOf { it.added + it.deleted }
    }

    private fun firstLine(error: Throwable): String = (error.message ?: error::class.simpleName).orEmpty().lines().first()

    /** The first [items], each [printable], then how many more. */
    internal fun shown(items: List<String>): String = counted(items) { printable(it) }

    private fun <T> counted(
        items: List<T>,
        text: (T) -> String,
    ): String = items.take(SHOWN).joinToString(", ", transform = text) + if (items.size > SHOWN) " and ${items.size - SHOWN} more" else ""

    /**
     * [name], of a file, a run or a reviewer, for a line of a reason: one printable line, cut when long. One that GitHub
     * could render as more than text, such as Markdown, a link or a mention, goes in a code span.
     */
    private fun printable(name: String): String {
        val line = cutLine(name)
        return if (PLAIN.matches(line) && !RENDERED.containsMatchIn(line)) line else RequestComments.inert(line)
    }

    private fun reason(
        condition: AutoMergeCondition,
        facts: AutoMergeFacts,
    ): String? =
        when (condition) {
            AutoMergeCondition.VERIFIED ->
                when {
                    !facts.verifiedVerdict -> "the attempt has no verified verdict at the delivered fingerprint"
                    facts.hiddenChecksPassed < facts.holdouts ->
                        "${facts.hiddenChecksPassed} of the ${facts.holdouts} hidden checks of the kind passed in its verification"
                    else -> null
                }
            AutoMergeCondition.MERGE_CHECK ->
                when {
                    facts.fingerprint != MergeCheck.cleanFingerprint(facts.mergedHead) ->
                        "the delivered fingerprint ${facts.fingerprint} is not the merged head ${short(facts.mergedHead)}"
                    facts.shownHead == null ->
                        "pull request #${facts.pullRequestNumber} shows no head, so the checked ${short(facts.mergedHead)} " +
                            "cannot be proven its head"
                    !facts.shownHead.equals(facts.mergedHead, ignoreCase = true) ->
                        "pull request #${facts.pullRequestNumber} shows the head ${short(facts.shownHead)}, " +
                            "not the checked ${short(facts.mergedHead)}"
                    else -> null
                }
            AutoMergeCondition.CI,
            AutoMergeCondition.WORKSPACE_ONLY_FILES,
            AutoMergeCondition.NO_CHANGE_REQUEST,
            AutoMergeCondition.JUDGMENT_CALLS,
            -> null
            AutoMergeCondition.NO_LOST_TESTS -> {
                val missing = DenyGuard.entries.filter { it !in facts.denyGuards }
                if (missing.isEmpty()) {
                    null
                } else {
                    "the merge check's diff_policy does not run the deny guards ${missing.joinToString(", ") { it.key }}, " +
                        "so a lost test cannot be ruled out"
                }
            }
            AutoMergeCondition.PROTECTED_PATHS -> {
                val globs = ProtectedPaths(facts.autoMerge.protectedPaths, ignoreCase = true)
                val touched = facts.diff.mapNotNull { entry -> globs.match(entry.path)?.let { entry.path to it } }
                if (touched.isEmpty()) {
                    null
                } else {
                    "the diff touches " + counted(touched) { (path, glob) -> "${printable(path)} (protected by $glob)" }
                }
            }
            AutoMergeCondition.DIFF_SIZE -> {
                val total = facts.diff.sumOf { it.added + it.deleted }
                val lines = sizedLines(facts.diff, facts.testGlobs, facts.autoMerge.docPaths)
                val limit = facts.autoMerge.maxDiffLines
                val uncounted = facts.diff.filter { !it.counted }.map { it.path }
                when {
                    uncounted.isNotEmpty() -> "the lines of ${shown(uncounted)} were not counted, so the diff size is unknown"
                    lines > limit ->
                        "the diff changes $lines lines outside tests and docs, over the limit of $limit" +
                            if (total != lines) ", $total lines in all" else ""
                    else -> null
                }
            }
            AutoMergeCondition.DIFF_BASE_PINNED ->
                if (facts.unpinned) {
                    "a verification of the attempt could not fetch the base and judged diff_policy against guards.base (diff_base_unpinned)"
                } else {
                    null
                }
            AutoMergeCondition.UNCONFINED_SIMULATOR -> if (facts.unconfinedSimulator) UNCONFINED_SIMULATOR_REASON else null
        }

    /**
     * The comment of a fallback on pull request [number]: why when the workflow no longer allows an auto merge,
     * [stopped], the [failures] of the hard conditions, the acceptance criteria with no command, then the merge risk, its band and score and each dimension's
     * verdict and reasons when [risk] was assessed, else why it was not, [riskSkipped]. It addresses the operator and,
     * like the evidence summary, names the command that approves it only with [approveAs].
     */
    fun fallbackComment(
        number: String,
        failures: List<FailedCondition>,
        risk: RiskAssessment?,
        riskSkipped: String?,
        stopped: String? = null,
        approveAs: String? = null,
    ): String =
        buildString {
            if (stopped != null) {
                appendLine("Loop did not merge pull request #$number on its own: $stopped, so it waits for an operator's approval.")
            } else {
                appendLine(
                    "Loop did not merge pull request #$number on its own: the delivery policy is auto, but the auto merge needs every condition and a low merge risk band, so it waits for an operator's approval.",
                )
            }
            if (failures.isNotEmpty()) {
                appendLine()
                appendLine("Failed conditions:")
                failures.forEach { appendLine("- ${it.condition.wire}: ${it.reason}") }
            }
            val calls = failures.flatMap { it.judgmentCalls }
            if (calls.isNotEmpty()) {
                appendLine()
                appendLine("Waiting for you because ${withNoCommand(calls.size)}:")
                calls.take(SHOWN).forEach { appendLine("- ${criterion(it)}") }
                if (calls.size > SHOWN) appendLine("- and ${calls.size - SHOWN} more")
                appendLine()
                appendLine(RUNNABLE_EXAMPLE)
            }
            appendLine()
            if (risk == null) {
                appendLine("Merge risk: not assessed, ${riskSkipped ?: "unknown reason"}.")
            } else {
                val worst =
                    risk.worst
                        .takeIf { it.isNotEmpty() }
                        ?.let { list ->
                            ", at its worst verdict: ${list.joinToString(", ") { it.wire }}"
                        }.orEmpty()
                appendLine("Merge risk: band ${risk.band.wire}, score ${MergeRisk.format(risk.score)}$worst.")
                risk.commentLines().forEach { appendLine(it) }
            }
            appendLine()
            approveAs?.let { append("${EvidenceSummary.approveLine(it)} ") }
            append("Once approved, Loop runs the merge check again and merges.")
        }

    /** One criterion in a line of the comment, cut when long and in a code span, so no mention or link of it renders. */
    private fun criterion(text: String): String = RequestComments.inert(cutLine(text))

    /** [text] as one printable line, cut to [ITEM_MAX] characters. */
    internal fun cutLine(text: String): String {
        val line = PrintableText.oneLine(text)
        val cut = PrintableText.cut(line, ITEM_MAX)
        return if (cut.length < line.length) "$cut..." else line
    }

    private fun short(sha: String): String = sha.take(SHORT_SHA)

    internal const val SHOWN = 10
    private const val ITEM_MAX = 200

    /** What the build of a .NET project leaves beside its project file. */
    private val DOTNET_OUTPUT = setOf("bin/", "obj/")

    /** The characters of a name that Markdown leaves as they are, but for [RENDERED]. */
    private val PLAIN = Regex("""[\p{L}\p{N} ()/._+=-]+""")

    /** What GitHub still renders among them: a web address, a link to an issue, and an emphasis such as `__init__`. */
    private val RENDERED = Regex("""(?i)www\.|\bGH-\d|(?<![\p{L}\p{N}_])_|_(?![\p{L}\p{N}_])""")
    private const val RUNNABLE_EXAMPLE =
        "Loop runs a criterion that starts with a command in backticks and the word passes, such as: `./gradlew build` passes."
    private const val CHANGES_REQUESTED = "CHANGES_REQUESTED"
    private const val SUCCESS = "success"
    private const val SHORT_SHA = 12
    private const val IOS_SIMULATOR_RESOURCE = "ios-simulator"
    private const val UNCONFINED_SIMULATOR_REASON =
        "a check holds an unconfined ios-simulator resource, which runs code outside the sandbox"
}
