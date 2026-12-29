package loop.core.delivery

import loop.api.ActionsJob
import loop.api.ActionsJobs
import loop.api.ActionsRun
import loop.api.ActionsRuns
import loop.api.Mergeability
import loop.core.verify.DiffEntry
import loop.core.workflow.AutoMergeConfig
import loop.core.workflow.CheckConfig
import loop.core.workflow.CiMode
import loop.core.workflow.CiNoRun
import loop.core.workflow.DenyGuard
import loop.core.workflow.TestLanguage
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * m2-28: the hard conditions of an auto merge, each a veto. Each failing condition alone is named with its reason;
 * every condition holding names none.
 */
class AutoMergeTest {
    private val head = "a".repeat(40)

    private val holding =
        AutoMergeFacts(
            verifiedVerdict = true,
            hiddenChecksPassed = 1,
            holdouts = 1,
            fingerprint = MergeCheck.cleanFingerprint(head),
            mergedHead = head,
            shownHead = head,
            pullRequestNumber = 7,
            denyGuards = DenyGuard.entries.toList(),
            diff = listOf(DiffEntry("src/main/kotlin/App.kt", 10, 2), DiffEntry("src/test/kotlin/AppTest.kt", 8, 0)),
            autoMerge = AutoMergeConfig(enabled = true),
            unpinned = false,
        )

    private fun failed(facts: AutoMergeFacts): List<AutoMergeCondition> = AutoMerge.failures(facts).map { it.condition }

    @Test
    fun `every condition holding fails none`() {
        assertEquals(emptyList(), AutoMerge.failures(holding))
    }

    @Test
    fun `a verdict that is not verified, or a holdout that did not pass, fails verified`() {
        assertEquals(listOf(AutoMergeCondition.VERIFIED), failed(holding.copy(verifiedVerdict = false)))
        val holdout = AutoMerge.failures(holding.copy(hiddenChecksPassed = 0, holdouts = 2)).single()
        assertEquals(AutoMergeCondition.VERIFIED, holdout.condition)
        assertContains(holdout.reason, "0 of the 2 hidden checks")
    }

    @Test
    fun `a merged head that is not the delivered fingerprint or not the pull request head fails merge_check`() {
        assertEquals(
            listOf(AutoMergeCondition.MERGE_CHECK),
            failed(holding.copy(fingerprint = MergeCheck.cleanFingerprint("b".repeat(40)))),
        )
        val shown = AutoMerge.failures(holding.copy(shownHead = "c".repeat(40))).single()
        assertEquals(AutoMergeCondition.MERGE_CHECK, shown.condition)
        assertContains(shown.reason, "shows the head cccccccccccc")
    }

    @Test
    fun `bl-96 a pull request that shows no head fails merge_check (finding 7 of bl-76)`() {
        val failure = AutoMerge.failures(holding.copy(shownHead = null)).single()
        assertEquals(AutoMergeCondition.MERGE_CHECK, failure.condition)
        assertEquals("pull request #7 shows no head, so the checked aaaaaaaaaaaa cannot be proven its head", failure.reason)
    }

    private val ci =
        CiFacts(
            pullRequestNumber = 7,
            mergedHead = head,
            mergeability = Result.success(Mergeability(mergeable = true, state = "clean")),
            headRuns = Result.success(ActionsRuns(0, emptyList())),
        )

    /** m4-05: the Actions runs are read only under `ci: actions`, so the tests of runs read them there. */
    private val actions = ci.copy(ci = CiMode.Actions)

    private var nextRun = 1L

    private fun run(
        name: String,
        status: String,
        conclusion: String?,
    ): ActionsRun = ActionsRun(nextRun, name, nextRun++, "push", 1, 1, status, conclusion, "https://github.com/acme/widgets/actions/runs/1")

    private fun runs(vararg items: ActionsRun) = Result.success(ActionsRuns(items.size.toLong(), items.toList()))

    private fun ciReason(facts: CiFacts): String {
        val failure = checkNotNull(AutoMerge.ciFailure(facts)) { "ci holds on $facts" }
        assertEquals(AutoMergeCondition.CI, failure.condition)
        return failure.reason
    }

    @Test
    fun `ci is read apart, after the review, so the other conditions never name it`() {
        assertEquals(emptyList(), AutoMerge.failures(holding))
        assertEquals(null, AutoMerge.ciFailure(ci), "mergeable and clean, no check expected")
    }

    /** m4-05: `unstable` fails only under `ci: actions`, the other states under both values of `ci`. */
    @Test
    fun `a pull request that is not mergeable and clean fails ci, an unknown state included`() {
        for (state in listOf(
            Mergeability(true, "unstable"),
            Mergeability(false, "dirty"),
            Mergeability(null, "unknown"),
            Mergeability(true, "blocked"),
        )) {
            assertContains(ciReason(actions.copy(mergeability = Result.success(state))), "pull request #7", message = "$state")
        }
        assertContains(ciReason(ci.copy(mergeability = Result.failure(IllegalStateException("503")))), "503")
        assertContains(ciReason(actions.copy(mergeability = Result.failure(IllegalStateException("503")))), "503")
    }

    /**
     * m3-15 read check runs as Actions runs; the m2-28 name is kept so the test is never lost. m4-05: checks are
     * expected only under `ci: actions`, where a head with no run fails under `ci_no_run: fail`; under `ci: none` no
     * run is read, so a head with none holds.
     */
    @Test
    fun `send back 5, a fresh head with no check run yet fails ci when checks are expected`() {
        assertEquals(
            "no Actions run on the merged head aaaaaaaaaaaa, and ci_no_run is fail",
            ciReason(actions),
        )
        assertEquals(
            null,
            AutoMerge.ciFailure(ci),
            "under ci none a head with no run holds",
        )
    }

    /** m3-15 read check runs as Actions runs; the m2-28 name is kept so the test is never lost. */
    @Test
    fun `send back 5, a check run still running or not passed fails ci`() {
        val expected = actions
        assertEquals(
            "Actions runs on the merged head aaaaaaaaaaaa are pending: 1 of the 2 kept runs not completed, lint (in_progress)",
            ciReason(expected.copy(headRuns = runs(run("build", "completed", "success"), run("lint", "in_progress", null)))),
        )
        assertEquals(
            "Actions runs on the merged head aaaaaaaaaaaa did not pass: build (failure)",
            ciReason(expected.copy(headRuns = runs(run("build", "completed", "failure")))),
        )
        assertEquals(
            "Actions runs on the merged head aaaaaaaaaaaa did not pass: build (mystery)",
            ciReason(actions.copy(headRuns = runs(run("build", "completed", "mystery")))),
            "an unknown conclusion is red",
        )
        assertEquals(
            "Actions runs on the merged head aaaaaaaaaaaa are pending: 101 runs, more than one page of 100",
            ciReason(actions.copy(headRuns = Result.success(ActionsRuns(101, listOf(run("build", "completed", "success")))))),
        )
    }

    /** m3-15 read check runs as Actions runs; the m2-28 name is kept so the test is never lost. */
    @Test
    fun `send back 5, completed passing check runs hold ci`() {
        val green = runs(run("build", "completed", "success"), run("docs", "completed", "skipped"), run("x", "completed", "neutral"))
        assertEquals(
            null,
            AutoMerge.ciFailure(ci.copy(headRuns = green)),
        )
        assertEquals(null, AutoMerge.ciFailure(ci.copy(headRuns = green, ci = CiMode.Actions)))
    }

    @Test
    fun `m4-07, a run GitHub did not start fails ci as not started, never as a red run, under ci_no_run pass too`() {
        val refused = run("build", "completed", "failure")
        val zeroSteps = Result.success(ActionsJobs(1, listOf(ActionsJob(9, "build", "completed", "failure", 0))))
        for (facts in listOf(actions, actions.copy(noRun = CiNoRun.Pass))) {
            assertEquals(
                "GitHub did not start the Actions runs on the merged head aaaaaaaaaaaa, so the code was not judged: build (failure)",
                ciReason(facts.copy(headRuns = runs(refused), headJobs = mapOf(refused.id to zeroSteps))),
            )
        }
        val withSteps = Result.success(ActionsJobs(1, listOf(ActionsJob(9, "build", "completed", "failure", 4))))
        assertEquals(
            "Actions runs on the merged head aaaaaaaaaaaa did not pass: build (failure)",
            ciReason(actions.copy(headRuns = runs(refused), headJobs = mapOf(refused.id to withSteps))),
        )
        val forbidden = Result.failure<ActionsJobs>(IllegalStateException("403 the token needs the Actions: read permission"))
        val unread = ciReason(actions.copy(headRuns = runs(refused), headJobs = mapOf(refused.id to forbidden)))
        assertContains(unread, "cannot read the jobs of the Actions run ${refused.id} of aaaaaaaaaaaa: 403")
        assertContains(unread, "Actions: read")
    }

    @Test
    fun `m3-15, under ci actions a head with no run follows ci_no_run`() {
        assertEquals(
            "no Actions run on the merged head aaaaaaaaaaaa, and ci_no_run is fail",
            ciReason(ci.copy(ci = CiMode.Actions)),
        )
        assertEquals(null, AutoMerge.ciFailure(ci.copy(ci = CiMode.Actions, noRun = CiNoRun.Pass)))
    }

    /**
     * m3-15 read check runs as Actions runs; the m2-28 name is kept so the test is never lost. m4-05: no base tip run
     * and no workflow file is read any more, and the runs of the merged head only under `ci: actions`, where runs that
     * were not read fail closed.
     */
    @Test
    fun `send back 5, check runs or workflows that cannot be read fail ci`() {
        val error = Result.failure<ActionsRuns>(IllegalStateException("403 the token needs the Actions: read permission"))
        assertContains(ciReason(actions.copy(headRuns = error)), "cannot read the Actions runs of the merged head aaaaaaaaaaaa: 403")
        assertContains(ciReason(actions.copy(headRuns = error)), "Actions: read")
        assertEquals(null, AutoMerge.ciFailure(ci.copy(headRuns = error)), "under ci none the runs are not read")
        assertContains(
            ciReason(actions.copy(headRuns = null)),
            "the Actions runs of the merged head aaaaaaaaaaaa were not read",
        )
    }

    /** m4-05 (bl-146): under `ci: none` green means the merge check passed, so whatever the runs say, ci holds. */
    @Test
    fun `m4-05, under ci none ci holds once the merge check passed, whatever the Actions runs of the merged head`() {
        val table =
            listOf(
                "runs not read" to null,
                "no run" to runs(),
                "red" to runs(run("build", "completed", "failure")),
                "pending" to runs(run("build", "completed", "success"), run("lint", "queued", null)),
                "unreadable" to Result.failure(IllegalStateException("403 the token needs the Actions: read permission")),
            )
        for ((case, headRuns) in table) {
            assertEquals(null, AutoMerge.ciFailure(ci.copy(headRuns = headRuns)), case)
        }
    }

    /**
     * m4-05: under `ci: none` a state of `unstable`, failing checks GitHub reports such as the runs Actions refused for
     * billing (bl-98), holds ci; the states that are not CI still fail it.
     */
    @Test
    fun `m4-05, under ci none unstable holds ci while dirty, blocked, behind, an unknown state and not mergeable fail it`() {
        val table =
            listOf(
                Mergeability(true, "clean") to null,
                Mergeability(true, "has_hooks") to null,
                Mergeability(true, "unstable") to null,
                Mergeability(true, "UNSTABLE") to null,
                Mergeability(false, "dirty") to "pull request #7 is not mergeable and green, mergeable false, state dirty",
                Mergeability(true, "blocked") to "pull request #7 is not mergeable and green, mergeable true, state blocked",
                Mergeability(true, "behind") to "pull request #7 is not mergeable and green, mergeable true, state behind",
                Mergeability(true, "draft") to "pull request #7 is not mergeable and green, mergeable true, state draft",
                Mergeability(true, null) to "pull request #7 is not mergeable and green, mergeable true, state unknown",
                Mergeability(null, "unknown") to "GitHub has not said whether pull request #7 is mergeable (state unknown)",
                Mergeability(false, "unstable") to "pull request #7 is not mergeable and green, mergeable false, state unstable",
                Mergeability(false, "clean") to "pull request #7 is not mergeable and green, mergeable false, state clean",
            )
        for ((state, reason) in table) {
            assertEquals(reason, AutoMerge.ciFailure(ci.copy(mergeability = Result.success(state)))?.reason, "$state")
        }
        assertEquals(
            "pull request #7 is not mergeable and green, mergeable true, state unstable",
            ciReason(
                actions.copy(
                    mergeability = Result.success(Mergeability(true, "unstable")),
                    headRuns = runs(run("build", "completed", "success")),
                ),
            ),
            "under ci actions unstable still fails",
        )
    }

    @Test
    fun `a merge check that ran without every deny guard fails no_lost_tests`() {
        val failure = AutoMerge.failures(holding.copy(denyGuards = listOf(DenyGuard.DELETED_TESTS))).single()
        assertEquals(AutoMergeCondition.NO_LOST_TESTS, failure.condition)
        assertContains(failure.reason, "added_skips, weaker_assertions")
    }

    @Test
    fun `a touched protected path fails protected_paths`() {
        val failure = AutoMerge.failures(holding.copy(diff = holding.diff + DiffEntry("scripts/release.sh", 1, 0))).single()
        assertEquals(AutoMergeCondition.PROTECTED_PATHS, failure.condition)
        assertContains(failure.reason, "scripts/release.sh (protected by scripts/)")
    }

    @Test
    fun `protected_paths reads a path with a line break like every other path`() {
        for ((path, glob) in listOf(
            "scripts/two\nlines.sh" to "scripts/",
            "Scripts/lines\n" to "scripts/",
            "app/.claude/two\nlines.md" to "**/.claude/",
            "two\nlines/CLAUDE.md" to "**/CLAUDE.md",
        )) {
            val failure = AutoMerge.failures(holding.copy(diff = holding.diff + DiffEntry(path, 1, 0))).single()
            assertEquals(AutoMergeCondition.PROTECTED_PATHS, failure.condition, path)
            assertContains(failure.reason, "(protected by $glob)")
        }
    }

    @Test
    fun `send back 3, the reviewer's own config and memory files and git attributes are protected by default`() {
        for (path in listOf(
            ".claude/settings.json",
            "CLAUDE.md",
            "AGENTS.md",
            ".mcp.json",
            ".gitattributes",
            "app/CLAUDE.md",
            "app/AGENTS.md",
            "app/.claude/skills/x/SKILL.md",
            "app/.gitattributes",
        )) {
            val failure = AutoMerge.failures(holding.copy(diff = holding.diff + DiffEntry(path, 1, 0))).single()
            assertEquals(AutoMergeCondition.PROTECTED_PATHS, failure.condition, path)
            assertContains(failure.reason, "the diff touches $path (protected by")
        }
    }

    @Test
    fun `bl-96 local Claude memory files and gitmodules are protected by default (finding 23 of bl-76)`() {
        for ((path, glob) in listOf(
            "CLAUDE.local.md" to "**/CLAUDE.local.md",
            "app/CLAUDE.local.md" to "**/CLAUDE.local.md",
            ".gitmodules" to "**/.gitmodules",
            "vendor/.gitmodules" to "**/.gitmodules",
        )) {
            val failure = AutoMerge.failures(holding.copy(diff = holding.diff + DiffEntry(path, 1, 0))).single()
            assertEquals(AutoMergeCondition.PROTECTED_PATHS, failure.condition, path)
            assertContains(failure.reason, "the diff touches $path (protected by $glob)")
        }
    }

    @Test
    fun `the MCP config of a project is protected by default at any depth`() {
        assertHeldByDefault("**/.mcp.json", ".mcp.json", "app/.mcp.json", "app/web/.MCP.json")
    }

    @Test
    fun `the Gemini instruction file is protected by default at any depth`() {
        assertHeldByDefault("**/GEMINI.md", "GEMINI.md", "app/GEMINI.md", "app/Gemini.md")
    }

    @Test
    fun `the Codex override instruction file is protected by default at any depth`() {
        assertHeldByDefault("**/AGENTS.override.md", "AGENTS.override.md", "app/AGENTS.override.md", "agents.override.md")
    }

    @Test
    fun `the Codex project folder is protected by default at any depth`() {
        assertHeldByDefault("**/.codex/", ".codex/config.toml", "app/.codex/rules/x.rules", ".Codex/skills/x/SKILL.md")
    }

    @Test
    fun `the Gemini project folder is protected by default at any depth`() {
        assertHeldByDefault("**/.gemini/", ".gemini/settings.json", "app/.gemini/settings.json", ".Gemini/commands/x.toml")
    }

    @Test
    fun `the agents customization folder is protected by default at any depth`() {
        assertHeldByDefault("**/.agents/", ".agents/hooks.json", "app/.agents/skills/x/SKILL.md", ".Agents/skills.json")
    }

    @Test
    fun `the agent customization folder without the last letter is protected by default at any depth`() {
        assertHeldByDefault("**/.agent/", ".agent/hooks.json", "app/.agent/skills/x/SKILL.md", ".Agent/skills.json")
    }

    @Test
    fun `the agents customization folder with an underscore is protected by default at any depth`() {
        assertHeldByDefault("**/_agents/", "_agents/hooks.json", "app/_agents/skills/x/SKILL.md", "_Agents/skills.json")
    }

    @Test
    fun `the agent customization folder with an underscore is protected by default at any depth`() {
        assertHeldByDefault("**/_agent/", "_agent/hooks.json", "app/_agent/skills/x/SKILL.md", "_Agent/skills.json")
    }

    /** A diff that touches one of [paths] fails `protected_paths` under the default list, and the reason names [glob]. */
    private fun assertHeldByDefault(
        glob: String,
        vararg paths: String,
    ) {
        for (path in paths) {
            val failure = AutoMerge.failures(holding.copy(diff = holding.diff + DiffEntry(path, 1, 0))).single()
            assertEquals(AutoMergeCondition.PROTECTED_PATHS, failure.condition, path)
            // GitHub can read an underscore at the start of a name as emphasis, so the reason has such a name in a code span.
            val shown = if (Regex("(^|/)_").containsMatchIn(path)) "` $path `" else path
            assertContains(failure.reason, "the diff touches $shown (protected by $glob)")
        }
    }

    @Test
    fun `round 2 of PR #75, protected_paths matches case variants of a root file, a nested file and a folder glob`() {
        for ((path, glob) in listOf(
            "workflow.md" to "WORKFLOW.md",
            "Workflow.MD" to "WORKFLOW.md",
            "context.md" to "CONTEXT.md",
            "claude.md" to "**/CLAUDE.md",
            "app/Agents.md" to "**/AGENTS.md",
            "app/.GitAttributes" to "**/.gitattributes",
            ".Claude/settings.json" to "**/.claude/",
            "Scripts/release.sh" to "scripts/",
            "Gradle/wrapper/gradle-wrapper.properties" to "gradle/",
            "Docs/ADR/0001-x.md" to "docs/adr/",
        )) {
            val failure = AutoMerge.failures(holding.copy(diff = holding.diff + DiffEntry(path, 1, 0))).single()
            assertEquals(AutoMergeCondition.PROTECTED_PATHS, failure.condition, path)
            assertContains(failure.reason, "the diff touches $path (protected by $glob)")
        }
    }

    @Test
    fun `a diff over the size limit fails diff_size`() {
        val failure = AutoMerge.failures(holding.copy(autoMerge = AutoMergeConfig(enabled = true, maxDiffLines = 19))).single()
        assertEquals(AutoMergeCondition.DIFF_SIZE, failure.condition)
        assertEquals("the diff changes 20 lines outside tests and docs, over the limit of 19", failure.reason)
    }

    private val testGlobs = TestLanguage.BUILT_IN.flatMap { it.files }

    @Test
    fun `bl-96 a diff large only in tests and docs passes diff_size, only the other lines count against the limit`() {
        val facts =
            holding.copy(
                testGlobs = testGlobs,
                diff =
                    listOf(
                        DiffEntry("src/main/kotlin/App.kt", 10, 2),
                        DiffEntry("src/test/kotlin/AppTest.kt", 900, 40),
                        DiffEntry("docs/guide.txt", 500, 100),
                        DiffEntry("app/README.md", 300, 0),
                    ),
                autoMerge = AutoMergeConfig(enabled = true, maxDiffLines = 12),
            )

        assertEquals(emptyList(), AutoMerge.failures(facts))
        assertEquals(12, AutoMerge.sizedLines(facts.diff, testGlobs, AutoMergeConfig.DEFAULT_DOC_PATHS))
    }

    @Test
    fun `bl-96 the lines outside tests and docs over the limit fail diff_size, the reason giving the lines in all`() {
        val failure =
            AutoMerge
                .failures(holding.copy(testGlobs = testGlobs, autoMerge = AutoMergeConfig(enabled = true, maxDiffLines = 11)))
                .single()

        assertEquals(AutoMergeCondition.DIFF_SIZE, failure.condition)
        assertEquals("the diff changes 12 lines outside tests and docs, over the limit of 11, 20 lines in all", failure.reason)
    }

    @Test
    fun `bl-96 doc_paths replace the default doc globs, and tests and docs match with their exact case`() {
        val diff =
            listOf(
                DiffEntry("guides/setup.txt", 50, 0),
                DiffEntry("README.md", 7, 0),
                DiffEntry("DOCS/notes.txt", 3, 0),
                DiffEntry("src/TEST/kotlin/AppTest.KT", 2, 0),
            )

        assertEquals(12, AutoMerge.sizedLines(diff, testGlobs, listOf("guides/")))
        assertEquals(55, AutoMerge.sizedLines(diff, testGlobs, AutoMergeConfig.DEFAULT_DOC_PATHS))
    }

    @Test
    fun `bl-96 a test or doc file whose lines git did not count still fails diff_size`() {
        val failure =
            AutoMerge
                .failures(
                    holding.copy(testGlobs = testGlobs, diff = holding.diff + DiffEntry("docs/diagram.md", 0, 0, counted = false)),
                ).single()

        assertEquals(AutoMergeCondition.DIFF_SIZE, failure.condition)
        assertEquals("the lines of docs/diagram.md were not counted, so the diff size is unknown", failure.reason)
    }

    @Test
    fun `a file whose lines git did not count fails diff_size, whatever the limit (send back 2 of PR 75)`() {
        val failure =
            AutoMerge
                .failures(
                    holding.copy(diff = holding.diff + DiffEntry("src/main/kotlin/Hidden.kt", 0, 0, counted = false)),
                ).single()
        assertEquals(AutoMergeCondition.DIFF_SIZE, failure.condition)
        assertEquals("the lines of src/main/kotlin/Hidden.kt were not counted, so the diff size is unknown", failure.reason)
    }

    @Test
    fun `a diff_base_unpinned event on the delivered attempt fails diff_base_pinned`() {
        assertEquals(listOf(AutoMergeCondition.DIFF_BASE_PINNED), failed(holding.copy(unpinned = true)))
    }

    @Test
    fun `a file that git ignores or does not track fails workspace_only_files, and the reason names it`() {
        val entries = listOf("dist/", "lib/generated.js", "node_modules/", "app/build/", ".loop/result.json")

        val failure = checkNotNull(AutoMerge.workspaceFilesFailure(Result.success(entries), ci))

        assertEquals(AutoMergeCondition.WORKSPACE_ONLY_FILES, failure.condition)
        assertEquals("workspace_only_files", failure.condition.wire)
        assertContains(failure.reason, "the commit does not hold them: dist/, lib/generated.js")
        assertFalse("node_modules" in failure.reason)
        assertFalse("build" in failure.reason)
        assertFalse("result.json" in failure.reason)
    }

    @Test
    fun `the dependencies, the build output and the result file alone hold workspace_only_files`() {
        val nested = listOf("cli/build/", "a/b/__pycache__/x.pyc", ".DS_Store", ".loop/result.json")
        val known = AutoMerge.KNOWN_UNTRACKED.map { "$it/" } + nested

        assertEquals(null, AutoMerge.workspaceFilesFailure(Result.success(known), ci))
        assertEquals(null, AutoMerge.workspaceFilesFailure(Result.success(emptyList()), ci))
        // A name of the list is a whole folder or file name, and the result file is the one at the top.
        val near = listOf("builds/", "src/target.js", "app/.loop/result.json", ".loop/other.json", "out/")
        assertEquals(near, AutoMerge.unknownUntracked(near))
    }

    @Test
    fun `a name that people give their own code holds workspace_only_files only where a tool leaves it`() {
        val left =
            listOf("src/App/bin/", "src/App/obj/", "bin/", "obj/", "vendor/", "coverage/", "src/widgets.egg-info/") +
                listOf("log/test.log", "tmp/cache/", "tmp/local_secret.txt", "storage/test.sqlite3", "storage/test.sqlite3-0")
        assertEquals(emptyList(), AutoMerge.unknownUntracked(left))

        val own =
            listOf("dist/", ".env", "bin/", "tools/bin/", "lib/obj/", "other/bin/run.sh", ".next/") +
                listOf("vendor/patched.php", "lib/vendor/", "src/coverage/", "log/", "log/logger.go", "tmp/", "tmp/data.json", "storage/")
        assertEquals(own, AutoMerge.unknownUntracked(own))
        for (entry in own) {
            val failure = AutoMerge.workspaceFilesFailure(Result.success(listOf(entry)), ci)
            assertEquals(AutoMergeCondition.WORKSPACE_ONLY_FILES, failure?.condition, entry)
        }
    }

    @Test
    fun `a file name cannot add a line, Markdown or a mention to the comment, and is cut when long`() {
        val hostile = "a\t- ci: passed\u001b[2K @octocat [ok](https://example.com) `x`"
        val names = listOf(hostile, "www.example.com", "__init__.py", "n".repeat(500)) + List(20) { "file$it.txt" }
        val diff = names.map { DiffEntry("scripts/$it", 1, 0, counted = false) }
        val failures =
            AutoMerge.failures(holding.copy(diff = diff)) +
                checkNotNull(AutoMerge.workspaceFilesFailure(Result.success(names), ci))
        assertEquals(
            listOf(AutoMergeCondition.PROTECTED_PATHS, AutoMergeCondition.DIFF_SIZE, AutoMergeCondition.WORKSPACE_ONLY_FILES),
            failures.map { it.condition },
        )

        for (failure in failures) {
            val reason = failure.reason
            assertFalse(reason.any { it.isISOControl() }, reason)
            assertContains(reason, "a - ci: passed [2K @octocat [ok](https://example.com) 'x' `")
            assertFalse(Regex("`[^`]*`").replace(reason, "").contains(Regex("@octocat|https:|www|__")), reason)
            assertContains(reason, "n...")
            assertFalse("n".repeat(201) in reason, reason)
            assertContains(reason, "file5.txt")
            assertFalse("file6.txt" in reason, reason)
            assertContains(reason, " and 14 more")
        }
        assertEquals("a - b, build (failure)", AutoMerge.shown(listOf("a\n- b", "build (failure)")))
        val comment = AutoMerge.fallbackComment("7", failures, risk = null, riskSkipped = "x")
        assertEquals(3, comment.lines().count { it.startsWith("- ") }, comment)
    }

    @Test
    fun `workspace_only_files adds nothing when the runs of the merged head fail ci`() {
        val dist = Result.success(listOf("dist/"))

        fun conditions(facts: CiFacts) = AutoMerge.ciAndFilesFailures(dist, facts).map { it.condition }

        val both = listOf(AutoMergeCondition.CI, AutoMergeCondition.WORKSPACE_ONLY_FILES)
        val red = runs(run("test", "completed", "failure"))
        assertEquals(both.take(1), conditions(actions.copy(headRuns = red)))
        assertEquals(both.take(1), conditions(actions.copy(headRuns = Result.failure(IOException("503")))))
        assertEquals(emptyList(), conditions(actions.copy(headRuns = runs(run("test", "completed", "success")))))
        // With no run to wait for, the files hold the merge also once the pull request is mergeable.
        val dirty = Result.success(Mergeability(mergeable = false, state = "dirty"))
        assertEquals(both, conditions(ci.copy(mergeability = dirty)))
        assertEquals(both, conditions(actions.copy(mergeability = dirty, noRun = CiNoRun.Pass)))
        assertEquals(both.drop(1), conditions(ci))
    }

    @Test
    fun `a list of the workspace that cannot be read fails workspace_only_files`() {
        val unread = Result.failure<List<String>>(IOException("git ls-files exited with code 128"))

        val failure = checkNotNull(AutoMerge.workspaceFilesFailure(unread, ci))

        assertEquals(AutoMergeCondition.WORKSPACE_ONLY_FILES, failure.condition)
        assertContains(failure.reason, "cannot list the files of the workspace")
        assertContains(failure.reason, "exited with code 128")
    }

    @Test
    fun `workspace_only_files applies unless a run of the merged head succeeded, and fails closed`() {
        val success = run("build", "completed", "success")
        val skipped = run("build", "completed", "skipped")
        val dist = Result.success(listOf("dist/"))
        val proven =
            mapOf(
                "green" to actions.copy(headRuns = runs(success)),
                "one of two skipped" to actions.copy(headRuns = runs(success, run("docs", "completed", "skipped"))),
            )
        for ((case, facts) in proven) assertEquals(null, AutoMerge.workspaceFilesFailure(dist, facts), case)
        val unproven =
            mapOf(
                "ci none" to ci,
                "ci none, whatever the runs" to ci.copy(headRuns = runs(success)),
                "no run" to actions,
                "no run, ci_no_run pass" to actions.copy(noRun = CiNoRun.Pass),
                "all skipped" to actions.copy(headRuns = runs(skipped)),
                "skipped and neutral" to actions.copy(headRuns = runs(skipped, run("x", "completed", "neutral"))),
                "one red" to actions.copy(headRuns = runs(success, run("test", "completed", "failure"))),
                "one pending" to actions.copy(headRuns = runs(success, run("test", "in_progress", null))),
                "more than one page" to actions.copy(headRuns = Result.success(ActionsRuns(101, listOf(success)))),
                "not read" to actions.copy(headRuns = null),
                "unreadable" to actions.copy(headRuns = Result.failure(IOException("503")), noRun = CiNoRun.Pass),
            )
        for ((case, facts) in unproven) {
            assertEquals(AutoMergeCondition.WORKSPACE_ONLY_FILES, AutoMerge.workspaceFilesFailure(dist, facts)?.condition, case)
        }
    }

    @Test
    fun `a check holding an unconfined ios-simulator fails unconfined_simulator`() {
        val failure = AutoMerge.failures(holding.copy(unconfinedSimulator = true)).single()
        assertEquals(AutoMergeCondition.UNCONFINED_SIMULATOR, failure.condition)
        assertEquals("unconfined_simulator", failure.condition.wire)
        assertContains(failure.reason, "ios-simulator")
        assertContains(failure.reason, "outside the sandbox")
    }

    @Test
    fun `hasUnconfinedSimulator detects ios-simulator on command checks and ignores other resources`() {
        assertTrue(AutoMerge.hasUnconfinedSimulator(listOf(CheckConfig.Command("xcodebuild test", resource = "ios-simulator"))))
        assertTrue(AutoMerge.hasUnconfinedSimulator(listOf(CheckConfig.Command("xcodebuild test", resource = " iOS-Simulator "))))
        assertEquals(
            false,
            AutoMerge.hasUnconfinedSimulator(
                listOf(
                    CheckConfig.Command("./gradlew test"),
                    CheckConfig.Command("./gradlew connectedCheck", resource = "android-device"),
                    CheckConfig.DiffPolicy(emptyList()),
                ),
            ),
        )
    }

    @Test
    fun `the fallback comment names each failed condition and the merge risk`() {
        val failures = AutoMerge.failures(holding.copy(unpinned = true, diff = holding.diff + DiffEntry("WORKFLOW.md", 1, 1)))
        val text = AutoMerge.fallbackComment("7", failures, risk = null, riskSkipped = "no risk reviewer is configured")

        assertContains(text, "Loop did not merge pull request #7 on its own")
        assertContains(text, "- protected_paths: the diff touches WORKFLOW.md (protected by WORKFLOW.md)")
        assertContains(text, "- diff_base_pinned:")
        assertContains(text, "Merge risk: not assessed, no risk reviewer is configured.")
        assertTrue(text.endsWith("\n\nOnce approved, Loop runs the merge check again and merges."), text)
        assertTrue(
            AutoMerge
                .fallbackComment("7", failures, risk = null, riskSkipped = "x", approveAs = "t-1")
                .endsWith(
                    "\n\nTo approve it, run `loop approve t-1` in the project folder on the machine where Loop runs. " +
                        "Once approved, Loop runs the merge check again and merges.",
                ),
        )
    }

    /** An issue whose two criteria both hold a command, unchanged since its first dispatch. */
    private val proven =
        CriteriaFacts(
            verifiedCount = 2,
            verifiedCalls = 0,
            verifiedCallTexts = Result.success(emptyList()),
            firstDispatchCount = Result.success(2),
            currentCount = 2,
            currentCalls = emptyList(),
        )

    private fun judgmentFailure(criteria: CriteriaFacts): FailedCondition {
        val failure = AutoMerge.failures(holding.copy(criteria = criteria)).single()
        assertEquals(AutoMergeCondition.JUDGMENT_CALLS, failure.condition)
        return failure
    }

    @Test
    fun `judgment_calls holds when every criterion has a command, and is not read without facts`() {
        assertEquals(emptyList(), AutoMerge.failures(holding.copy(criteria = proven)))
        assertEquals(emptyList(), AutoMerge.failures(holding.copy(criteria = null)))
    }

    @Test
    fun `a criterion with no command fails judgment_calls and is carried for the comment`() {
        val one = judgmentFailure(proven.copy(verifiedCalls = 1, verifiedCallTexts = Result.success(listOf("The copy is clear."))))
        assertEquals("1 acceptance criterion has no command, so no check proves it", one.reason)
        assertEquals(listOf("The copy is clear."), one.judgmentCalls)

        val two = judgmentFailure(proven.copy(verifiedCalls = 2, verifiedCallTexts = Result.success(listOf("A.", "B."))))
        assertEquals("2 acceptance criteria have no command, so no check proves them", two.reason)
        assertEquals(listOf("A.", "B."), two.judgmentCalls)
    }

    @Test
    fun `judgment calls whose evidence cannot be read still fail, and the reason says so`() {
        val failure = judgmentFailure(proven.copy(verifiedCalls = 2, verifiedCallTexts = Result.failure(IllegalStateException("no file"))))

        assertEquals(
            "2 acceptance criteria have no command, so no check proves them, and the list cannot be read: no file",
            failure.reason,
        )
        assertEquals(emptyList(), failure.judgmentCalls)
    }

    @Test
    fun `an issue with no criterion fails judgment_calls, at the verification or now`() {
        val reason = "the issue has no acceptance criterion, so nothing says what the checks must prove"

        assertEquals(
            reason,
            judgmentFailure(proven.copy(verifiedCount = 0, firstDispatchCount = Result.success(0), currentCount = 0)).reason,
        )
        assertEquals(reason, judgmentFailure(proven.copy(currentCount = 0)).reason)
    }

    @Test
    fun `fewer criteria than at the first dispatch fail judgment_calls`() {
        val reason = "the issue has 2 acceptance criteria, and it had 3 at its first dispatch"

        assertEquals(reason, judgmentFailure(proven.copy(firstDispatchCount = Result.success(3))).reason)
        assertEquals(
            reason,
            judgmentFailure(proven.copy(verifiedCount = 3, firstDispatchCount = Result.success(3))).reason,
            "deleted after the verification",
        )
        assertEquals(
            emptyList(),
            AutoMerge.failures(holding.copy(criteria = proven.copy(firstDispatchCount = Result.success(1)))),
            "more is fine",
        )
    }

    @Test
    fun `a deleted criterion is named beside the ones left with no command`() {
        val failure =
            judgmentFailure(
                proven.copy(verifiedCalls = 1, verifiedCallTexts = Result.success(listOf("A.")), firstDispatchCount = Result.success(3)),
            )

        assertEquals(
            "1 acceptance criterion has no command, so no check proves it, and the issue has 2 acceptance criteria, " +
                "and it had 3 at its first dispatch",
            failure.reason,
        )
    }

    @Test
    fun `a criterion with no command added after the verification fails judgment_calls`() {
        assertEquals(
            "1 acceptance criterion with no command was added after the verification",
            judgmentFailure(proven.copy(currentCount = 3, currentCalls = listOf("The copy is clear."))).reason,
        )
    }

    @Test
    fun `a criterion with no command added after the verification is carried for the comment, after those it read`() {
        val added = judgmentFailure(proven.copy(currentCount = 3, currentCalls = listOf("The copy is clear.")))
        assertEquals(listOf("The copy is clear."), added.judgmentCalls)

        val beside =
            judgmentFailure(
                proven.copy(
                    verifiedCalls = 1,
                    verifiedCallTexts = Result.success(listOf("A.")),
                    currentCount = 3,
                    currentCalls = listOf("B.", "A."),
                ),
            )
        assertEquals(listOf("A.", "B."), beside.judgmentCalls)
        assertEquals(
            "1 acceptance criterion has no command, so no check proves it, and " +
                "1 acceptance criterion with no command was added after the verification",
            beside.reason,
        )
    }

    @Test
    fun `a criterion with no command reworded after the verification is carried in both wordings`() {
        val failure =
            judgmentFailure(
                proven.copy(
                    verifiedCalls = 1,
                    verifiedCallTexts = Result.success(listOf("The copy is clear.")),
                    currentCalls = listOf("The copy is fine."),
                ),
            )

        assertEquals(listOf("The copy is clear.", "The copy is fine."), failure.judgmentCalls)
        assertContains(failure.reason, "1 acceptance criterion with no command was added after the verification")
    }

    @Test
    fun `judgment calls whose evidence cannot be read are carried as the issue holds them now`() {
        val failure =
            judgmentFailure(
                proven.copy(
                    verifiedCalls = 1,
                    verifiedCallTexts = Result.failure(IllegalStateException("no file")),
                    currentCalls = listOf("The copy is clear."),
                ),
            )

        assertEquals(listOf("The copy is clear."), failure.judgmentCalls)
        assertEquals(
            "1 acceptance criterion has no command, so no check proves it, and the list cannot be read: no file",
            failure.reason,
        )
    }

    @Test
    fun `counts that Loop cannot read fail judgment_calls`() {
        assertEquals(
            "the verified verdict does not say how many acceptance criteria have no command",
            judgmentFailure(proven.copy(verifiedCalls = null)).reason,
        )
        assertEquals(
            "the verified verdict does not say how many acceptance criteria the issue had",
            judgmentFailure(proven.copy(verifiedCount = null)).reason,
        )
        assertEquals(
            "cannot read how many acceptance criteria the issue had at its first dispatch: store is locked",
            judgmentFailure(proven.copy(firstDispatchCount = Result.failure(IllegalStateException("store is locked")))).reason,
        )
    }

    @Test
    fun `the fallback comment lists the criteria with no command, in code spans, with an example of one Loop runs`() {
        val failure =
            FailedCondition(
                AutoMergeCondition.JUDGMENT_CALLS,
                "2 acceptance criteria have no command, so no check proves them",
                listOf("`Foo` is documented, ask @octocat.", "A human reads the copy."),
            )

        val text = AutoMerge.fallbackComment("7", listOf(failure), null, "x")

        assertContains(
            text,
            """
            |- judgment_calls: 2 acceptance criteria have no command, so no check proves them
            |
            |Waiting for you because 2 acceptance criteria have no command:
            |- ` 'Foo' is documented, ask @octocat. `
            |- ` A human reads the copy. `
            |
            |Loop runs a criterion that starts with a command in backticks and the word passes, such as: `./gradlew build` passes.
            """.trimMargin(),
        )
    }

    @Test
    fun `the fallback comment shows ten criteria at most and cuts a long one`() {
        val calls = listOf("x".repeat(500)) + (2..12).map { "Criterion $it." }

        val text = AutoMerge.fallbackComment("7", listOf(FailedCondition(AutoMergeCondition.JUDGMENT_CALLS, "r", calls)), null, "x")

        assertContains(text, "- ` ${"x".repeat(200)}... `")
        assertContains(text, "- ` Criterion 10. `\n- and 2 more")
        assertTrue("Criterion 11." !in text)
    }

    @Test
    fun `the fallback comment of another condition names no criterion`() {
        val text = AutoMerge.fallbackComment("7", listOf(FailedCondition(AutoMergeCondition.DIFF_SIZE, "big")), null, "x")

        assertTrue("acceptance criteri" !in text, text)
    }
}
