package loop.core.orchestrator

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import loop.api.AttemptId
import loop.api.DeliveryError
import loop.api.DeliveryExecutor
import loop.api.Issue
import loop.api.MergeMethod
import loop.api.Mergeability
import loop.api.ProjectId
import loop.api.PullRequest
import loop.api.PullRequestState
import loop.api.Redactor
import loop.api.RunId
import loop.api.SecretRedactor
import loop.api.WaitReason
import loop.api.WaitingIssue
import loop.core.audit.AttemptAudits
import loop.core.delivery.MergeCheck
import loop.core.log.KeyValueLog
import loop.core.reactions.Reaction
import loop.core.reactions.ReactionAction
import loop.core.reactions.ReactionsConfig
import loop.core.verify.CheckResult
import loop.core.verify.CheckRunner
import loop.core.verify.WorkspaceFingerprinter
import loop.core.verify.WorkspaceGit
import loop.core.waiting.WaitKeys
import loop.core.workflow.AgentConfig
import loop.core.workflow.CheckConfig
import loop.core.workflow.CiMode
import loop.core.workflow.DeliveryConfig
import loop.core.workflow.DeliveryPolicy
import loop.core.workflow.GuardsConfig
import loop.core.workflow.HooksConfig
import loop.core.workflow.KindConfig
import loop.core.workflow.KindsConfig
import loop.core.workflow.MergeConfig
import loop.core.workflow.PullRequestConfig
import loop.core.workflow.WorkflowConfig
import loop.core.workflow.WorkflowFile
import loop.core.workflow.WorkspaceGitMode
import loop.core.workflow.commandRunner
import loop.core.workspace.WorkspaceClones
import loop.core.workspace.WorkspaceKey
import loop.core.workspace.WorkspaceManager
import loop.core.workspace.Workspaces
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * Loop-221, ADR 0004: an issue whose milestone `delivery.pull_request.milestone_bases` maps is worked from that release
 * branch, its pull request targets it and its merge check merges and lands on it; any other issue keeps the default
 * base. A mapped branch missing on the remote holds the issue back, and an issue whose pull request targets a base it
 * no longer resolves to parks. The delivery is one fake per base, as the host builds one executor per base.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MilestoneBaseOrchestratorTest {
    private val root: Path = createTempDirectory("loop-milestone-base").toRealPath()
    private val home: Path = Files.createDirectories(root.resolve("home-dir"))
    private val project: Path = Files.createDirectories(root.resolve("project"))
    private val workspace: Path = root.resolve("workspaces/t-1")
    private val gitEnv = mapOf("PATH" to System.getenv("PATH").orEmpty(), "HOME" to home.toString(), "LANG" to "C")
    private val workspaceGit = WorkspaceGit(gitEnv)
    private val sink = FakeSink()
    private val parked = FakeParkedIssues()
    private val bases = mapOf("M5" to "release/m5", "M6" to "release/m6")

    private fun git(
        dir: Path,
        vararg args: String,
    ): String {
        val process =
            ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "core.hooksPath=/dev/null") + args)
                .directory(dir.toFile())
                .redirectErrorStream(true)
                .apply {
                    environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
                    environment()["GIT_CONFIG_SYSTEM"] = "/dev/null"
                }.start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { "git ${args.toList()}: $output" }
        return output.trim()
    }

    private fun commit(
        dir: Path,
        file: String,
        text: String,
    ): String {
        dir.resolve(file).writeText(text)
        git(dir, "add", file)
        git(dir, "commit", "-q", "-m", "change $file")
        return git(dir, "rev-parse", "HEAD")
    }

    private fun workflow(
        template: String = "Work on {{ issue.identifier }} from {{ issue.base }}",
        checks: List<CheckConfig> = listOf(CheckConfig.Command("./gradlew test")),
        guards: GuardsConfig? = null,
        reactions: ReactionsConfig = ReactionsConfig(),
        milestoneBases: Map<String, String> = bases,
    ): WorkflowFile =
        WorkflowFile(
            config =
                WorkflowConfig(
                    agent = AgentConfig(maxTurns = 1, maxConcurrentAgents = 10),
                    reactions = reactions,
                    kinds =
                        KindsConfig(
                            KindConfig(
                                checks,
                                guards = guards,
                                delivery =
                                    DeliveryConfig(
                                        DeliveryPolicy.Human,
                                        PullRequestConfig(
                                            "acme/widgets",
                                            "LOOP_PR_TOKEN",
                                            merge = MergeConfig(MergeMethod.Merge, CiMode.None),
                                            milestoneBases = milestoneBases,
                                        ),
                                        onDeliveredMoveTo = "closed",
                                    ),
                            ),
                        ),
                ),
            path = project.resolve("WORKFLOW.md"),
            trackerKind = "github",
            trackerDir = root.resolve(".loop/issues"),
            activeStates = listOf("open"),
            terminalStates = listOf("closed"),
            requiredLabels = listOf("ready-for-agent"),
            workspaceRoot = root.resolve("workspaces"),
            runner = commandRunner("./agent.sh"),
            pollingIntervalMs = 1_000,
            promptTemplate = template,
        )

    /** One base branch on the remote: its tip, whether it exists, its pull requests by head branch, what was asked of it. */
    private inner class Branch(
        val base: String,
        var tip: String = "0123456789abcdef0123456789abcdef01234567",
        var exists: Boolean = true,
    ) : DeliveryExecutor {
        override val repository: String = "acme/widgets"
        val pulls = mutableMapOf<String, PullRequest>()
        val calls = mutableListOf<String>()
        val pushes = mutableListOf<Pair<String, String>>()
        val merges = mutableListOf<Pair<Long, String>>()

        override suspend fun push(
            sha: String,
            branch: String,
        ): Result<Unit> {
            calls += "push"
            pushes += sha to branch
            pulls[branch]?.let { pulls[branch] = it.copy(headSha = sha) }
            return Result.success(Unit)
        }

        override suspend fun findPullRequest(branch: String): Result<PullRequest?> {
            calls += "find"
            return Result.success(pulls[branch]?.copy(created = false))
        }

        override suspend fun openPullRequest(
            branch: String,
            title: String,
            body: String,
        ): Result<PullRequest> {
            calls += "open"
            val pull = PullRequest(7, "https://github.com/acme/widgets/pull/7", created = true, headSha = pushes.lastOrNull()?.first)
            pulls[branch] = pull
            return Result.success(pull)
        }

        override suspend fun updatePullRequest(
            number: Long,
            title: String,
            body: String,
        ): Result<PullRequest> = Result.success(pulls.values.single { it.number == number }.copy(created = false))

        /** Why the fetch fails, null while it succeeds. */
        var fetchFailure: DeliveryError? = null

        /** Why the read of the branch fails, null while it answers [exists]. */
        var existsFailure: DeliveryError? = null

        /** Writes `refs/loop/base/<base>` in the project at the tip, as the real fetch does. */
        override suspend fun fetchBase(): Result<String> {
            calls += "fetch"
            fetchFailure?.let { return Result.failure(it) }
            if (Files.isDirectory(project.resolve(".git"))) git(project, "update-ref", MergeCheck.baseRef(base), tip)
            return Result.success(tip)
        }

        override suspend fun baseExists(): Result<Boolean> {
            calls += "exists"
            return existsFailure?.let { Result.failure(it) } ?: Result.success(exists)
        }

        override suspend fun baseTip(): Result<String> {
            calls += "tip"
            return Result.success(tip)
        }

        /** Every pull request of this base conflicts with it. */
        override suspend fun mergeability(number: Long): Result<Mergeability> {
            calls += "mergeability"
            return Result.success(Mergeability(mergeable = false, state = "dirty"))
        }

        override suspend fun mergePullRequest(
            number: Long,
            sha: String,
            method: MergeMethod,
        ): Result<String> {
            calls += "merge"
            merges += number to sha
            val branch = pulls.entries.single { it.value.number == number }.key
            pulls[branch] = pulls.getValue(branch).copy(state = PullRequestState.Merged, headSha = sha)
            return Result.success("feedface".repeat(5))
        }
    }

    private val remotes = mutableMapOf<String, Branch>()

    private fun remote(base: String): Branch = remotes.getOrPut(base) { Branch(base) }

    private fun TestScope.orchestrator(
        tracker: FakeTracker,
        waiting: FakeWaitingIssues = FakeWaitingIssues(),
        runner: FakeRunner = FakeRunner(),
        workflow: WorkflowFile = workflow(),
        checks: CheckRunner = PASSING,
        clone: Boolean = false,
    ): Orchestrator {
        var next = 0
        val clock = SchedulerClock(testScheduler)
        val effective = if (clone) workflow.copy(workspaceGit = WorkspaceGitMode.Clone) else workflow
        val clones = if (clone) WorkspaceClones(project, workspaceGit) else null
        return Orchestrator(
            workflow = effective,
            tracker = tracker,
            runner = runner,
            sink = sink,
            log = KeyValueLog(out = {}, clock = clock, redactor = Redactor.NONE),
            clock = clock,
            workspaces = WorkspaceManager(Workspaces(workflow.workspaceRoot), HooksConfig(), FakeHookRunner(), clones),
            newId = { "a${++next}" },
            runId = RunId("r1"),
            projectId = PROJECT,
            launcher = root.resolve("install/bin/loop"),
            loopHome = root.resolve("home"),
            hostPath = "/usr/bin",
            parked = parked,
            redactor = SecretRedactor(),
            secretsOf = { emptyMap() },
            checkRunnerFor = { checks },
            waiting = waiting,
            fingerprinter = WorkspaceFingerprinter(workspaceGit),
            // The host builds one executor per base, from the workflow's `delivery.pull_request.base`.
            deliveryFor = {
                remote(
                    checkNotNull(
                        it.config.kinds
                            ?.code
                            ?.delivery
                            ?.pullRequest
                            ?.base,
                    ),
                )
            },
            workspaceGit = workspaceGit,
            audits = AttemptAudits.ofEmptyHome(),
        )
    }

    private fun issue(
        identifier: String,
        milestone: String?,
    ): Issue = issue(identifier, state = "open").copy(milestone = milestone)

    private fun fetchedBases(): List<String?> = sink.events.filter { it.kind == "base_fetched" }.map { it.data["base"] }

    @Test
    fun `Loop-221 an issue in milestone M5 is worked from release m5 and its prompt renders issue base`() =
        runTest {
            val runner = FakeRunner()
            remote("release/m5").tip = "5555555555555555555555555555555555555555"

            orchestrator(FakeTracker(listOf(issue("t-1", "M5"))), runner = runner).tick()

            assertEquals(listOf("exists", "fetch"), remote("release/m5").calls, "the release branch is read, then fetched for the attempt")
            assertTrue("main" !in remotes, "nothing is asked of main: ${remotes.keys}")
            assertEquals(listOf<String?>("release/m5"), fetchedBases())
            assertEquals(
                "5555555555555555555555555555555555555555",
                runner.calls
                    .single()
                    .first.baseRef,
            )
            assertEquals("Work on t-1 from release/m5", runner.calls.single().second)
        }

    @Test
    fun `Loop-221 an issue with no milestone and one whose milestone is not in the map use the pull request base`() =
        runTest {
            val runner = FakeRunner()

            orchestrator(FakeTracker(listOf(issue("t-1", null), issue("t-2", "M9"))), runner = runner).tick()

            assertEquals(listOf("fetch", "fetch"), remote("main").calls, "the default base is never checked for existence")
            assertEquals(listOf<String?>("main", "main"), fetchedBases())
            assertEquals(setOf("Work on t-1 from main", "Work on t-2 from main"), runner.calls.map { it.second }.toSet())
            assertEquals(setOf("main"), remotes.keys)
        }

    @Test
    fun `Loop-221 a mapped milestone whose branch is missing is skipped with base_missing and never dispatched against main`() =
        runTest {
            val runner = FakeRunner()
            remote("release/m5").exists = false
            val orchestrator = orchestrator(FakeTracker(listOf(issue("t-1", "M5"))), runner = runner)

            orchestrator.tick()
            advanceTimeBy(1_000)
            orchestrator.tick()

            assertEquals(emptyList(), runner.calls, "an attempt started")
            assertEquals(listOf("exists", "exists"), remote("release/m5").calls, "the branch is read again at each tick, never fetched")
            assertTrue("main" !in remotes, "main was used in its place: ${remote("main").calls}")
            assertEquals(emptyList(), fetchedBases())
            val skipped = sink.events.filter { it.kind == "candidate_skipped" }
            assertEquals(listOf("base_missing release/m5"), skipped.map { it.data["reason"] }, "an unchanged skip is recorded once")

            // The branch is created: the next tick dispatches the issue from it.
            remote("release/m5").exists = true
            advanceTimeBy(1_000)
            orchestrator.tick()
            assertEquals(listOf<String?>("release/m5"), fetchedBases())
            assertEquals("Work on t-1 from release/m5", runner.calls.single().second)
        }

    @Test
    fun `Loop-221 an issue holding a pull request whose milestone moves to another mapped branch parks with base_changed`() =
        runTest {
            val runner = FakeRunner()
            val tracker = FakeTracker(listOf(issue("t-1", "M5")))
            val orchestrator = orchestrator(tracker, runner = runner)
            orchestrator.tick()
            assertEquals(listOf<String?>("release/m5"), fetchedBases())
            // Its pull request is open against release/m5, then a human moves the issue to milestone M6.
            remote("release/m5").pulls["loop/t-1"] = PullRequest(7, "https://github.com/acme/widgets/pull/7", created = false)
            tracker.issues[0] = issue("t-1", "M6")

            advanceTimeBy(1_000)
            orchestrator.tick()

            assertEquals(1, runner.calls.size, "the continuation retry ran")
            val park = sink.events.single { it.kind == "issue_parked" }
            assertEquals("base_changed", park.data["reason"])
            assertEquals("base_changed release/m5 release/m6", park.data["error"])
            assertEquals(
                "base_changed",
                parked.records.values
                    .single()
                    .reason.wire,
            )
            assertEquals(listOf("exists", "fetch", "find"), remote("release/m5").calls, "the pull request is only looked up")
            assertTrue("release/m6" !in remotes, "the new base was used: ${remote("release/m6").calls}")
            assertEquals(listOf<String?>("release/m5"), fetchedBases())
        }

    @Test
    fun `Loop-221 an issue whose milestone moves before it holds a pull request or a workspace moves to the new base`() =
        runTest {
            val runner = FakeRunner()
            val tracker = FakeTracker(listOf(issue("t-1", "M5")))
            // The project is a repository with no loop/t-1, as the workspace hooks never made one here.
            git(project, "init", "-q", "-b", "main")
            val tip = commit(project, "a.txt", "one\n")
            remote("release/m5").tip = tip
            remote("release/m6").tip = tip
            val orchestrator = orchestrator(tracker, runner = runner)
            orchestrator.tick()
            tracker.issues[0] = issue("t-1", "M6")
            // A human removed the workspace started from release/m5, so nothing of that base is left to carry.
            workspace.toFile().deleteRecursively()

            advanceTimeBy(1_000)
            orchestrator.tick()

            assertEquals(emptyList(), sink.events.filter { it.kind == "issue_parked" })
            assertEquals(listOf<String?>("release/m5", "release/m6"), fetchedBases())
            assertEquals(listOf("Work on t-1 from release/m5", "Work on t-1 from release/m6"), runner.calls.map { it.second })
        }

    @Test
    fun `Loop-221 the pull request of a release branch issue targets release m5 and its merge check merges refs loop base release m5`() =
        runTest {
            git(project, "init", "-q", "-b", "main")
            commit(project, "a.txt", "one\n")
            git(project, "checkout", "-q", "-b", "release/m5")
            val release = commit(project, "r.txt", "release\n")
            git(project, "checkout", "-q", "main")
            git(project, "worktree", "add", "-q", "-b", "loop/t-1", workspace.toString(), "main")
            val verified = commit(workspace, "work.txt", "work\n")
            remote("release/m5").tip = release
            val tracker = FakeTracker(listOf(issue("t-1", "M5")))
            val waiting = FakeWaitingIssues(approvedWait(MergeCheck.cleanFingerprint(verified), "release/m5"))

            orchestrator(tracker, waiting).tick()

            val m5 = remote("release/m5")
            assertEquals(listOf("find", "push", "open"), m5.calls.take(3), "the pull request is opened against release/m5")
            assertTrue("fetch" in m5.calls && "merge" in m5.calls, m5.calls.toString())
            assertTrue("main" !in remotes, "main was asked: ${remote("main").calls}")
            assertEquals(release, git(project, "rev-parse", "refs/loop/base/release/m5"))
            assertFalse(git(project, "for-each-ref", "refs/loop/base/main").isNotEmpty(), "refs/loop/base/main was written")
            val merged = git(project, "rev-parse", "refs/heads/loop/t-1")
            assertEquals("$verified $release", git(project, "log", "-1", "--format=%P", merged))
            assertEquals(
                "t-1: merge release/m5 at ${release.take(12)} for the merge check",
                git(project, "log", "-1", "--format=%s", merged),
            )
            assertEquals(listOf(7L to merged), m5.merges)
            assertEquals(listOf<String?>("release/m5"), fetchedBases())
            assertEquals(listOf("id-t-1" to "closed"), tracker.moves)
        }

    @Test
    fun `Loop-221 the merge wait keeps the base its approval wait holds`() =
        runTest {
            git(project, "init", "-q", "-b", "main")
            commit(project, "a.txt", "one\n")
            git(project, "worktree", "add", "-q", "-b", "loop/t-1", workspace.toString(), "main")
            val verified = commit(workspace, "work.txt", "work\n")
            remote("release/m5").tip = git(project, "rev-parse", "main")
            val waiting = FakeWaitingIssues(approvedWait(MergeCheck.cleanFingerprint(verified), "release/m5"))

            orchestrator(FakeTracker(listOf(issue("t-1", "M5"))), waiting).tick()

            val merge = waiting.history.first { it.reason == WaitReason.Merge }
            assertEquals("release/m5", merge.data[WaitKeys.BASE])
        }

    @Test
    fun `Loop-221 an issue skipped for its missing release branch records the end of the skip once it leaves the candidates`() =
        runTest {
            remote("release/m5").exists = false
            val tracker = FakeTracker(listOf(issue("t-1", "M5"), issue("t-2", "M5")))
            val orchestrator = orchestrator(tracker)
            orchestrator.tick()
            // A human closes t-1: it is no candidate any more, while t-2 is still skipped.
            tracker.issues.removeAt(0)

            advanceTimeBy(1_000)
            orchestrator.tick()
            advanceTimeBy(1_000)
            orchestrator.tick()

            val ended = sink.events.filter { it.kind == "candidate_skip_ended" }
            assertEquals(listOf("t-1"), ended.map { it.issueIdentifier }, "recorded once, for the issue that left")
            assertEquals("base_missing release/m5", ended.single().data["reason"])
        }

    @Test
    fun `Loop-221 a mapped milestone whose branch cannot be read is skipped with base_unreadable and never dispatched against main`() =
        runTest {
            val runner = FakeRunner()
            remote("release/m5").existsFailure = DeliveryError.Unavailable("GitHub answered 502")

            orchestrator(FakeTracker(listOf(issue("t-1", "M5"))), runner = runner).tick()

            assertEquals(emptyList(), runner.calls, "an attempt started")
            assertEquals(listOf("exists"), remote("release/m5").calls, "the branch is read, never fetched")
            assertTrue("main" !in remotes, "main was used in its place: ${remote("main").calls}")
            val reason =
                sink.events
                    .single { it.kind == "candidate_skipped" }
                    .data["reason"]
                    .orEmpty()
            assertTrue(reason.startsWith("base_unreadable release/m5: "), reason)
            assertContains(reason, "GitHub answered 502")
        }

    @Test
    fun `Loop-221 in clone mode a release branch issue starts its clone from release m5, ahead of the guards base`() =
        runTest {
            git(project, "init", "-q", "-b", "main")
            commit(project, "a.txt", "one\n")
            git(project, "checkout", "-q", "-b", "release/m5")
            val release = commit(project, "r.txt", "release\n")
            git(project, "checkout", "-q", "main")
            remote("release/m5").tip = release
            val runner = FakeRunner()
            // A guards block with no base of its own: its base is main, which a release branch issue never starts from.
            val workflow = workflow(guards = GuardsConfig(listOf("WORKFLOW.md")))

            orchestrator(FakeTracker(listOf(issue("t-1", "M5"))), runner = runner, workflow = workflow, clone = true).tick()

            val ctx = runner.calls.single().first
            assertEquals(release, ctx.baseRef)
            assertEquals(release, git(ctx.workspace, "rev-parse", "HEAD"), "the clone starts at release/m5")
            assertTrue("main" !in remotes, "main was asked: ${remote("main").calls}")
        }

    @Test
    fun `Loop-221 in clone mode a release branch issue whose base fetch fails and has no earlier ref fails, never starting from main`() =
        runTest {
            git(project, "init", "-q", "-b", "main")
            commit(project, "a.txt", "one\n")
            remote("release/m5").fetchFailure = DeliveryError.Unavailable("could not reach github.com")
            val runner = FakeRunner()
            val workflow = workflow(guards = GuardsConfig(listOf("WORKFLOW.md")))

            orchestrator(FakeTracker(listOf(issue("t-1", "M5"))), runner = runner, workflow = workflow, clone = true).tick()

            assertEquals(emptyList(), runner.calls, "the agent ran in a clone of another branch")
            assertFalse(Files.exists(workspace.resolve(".git")), "a clone was made")
            val finished = sink.events.single { it.kind == "attempt_finished" }
            assertEquals("failed", finished.data["outcome"])
            val reason = finished.data["reason"].orEmpty()
            assertContains(reason, "release/m5")
            assertContains(reason, "could not reach github.com")
            assertTrue("main" !in remotes, "main was asked: ${remote("main").calls}")
            assertEquals(listOf("release/m5"), sink.events.filter { it.kind == "base_fetch_failed" }.map { it.data["base"] })
        }

    @Test
    fun `Loop-221 an agent's question keeps the issue's base in its ask wait`() =
        runTest {
            val runner =
                FakeRunner().apply {
                    onCall = { ctx ->
                        ToolRequestQueue(Path.of(checkNotNull(ctx.env["LOOP_TOOL_CONFIG"])).parent)
                            .enqueue(ToolRequest.Ask("product", "Which release holds this?"))
                    }
                }
            val waiting = FakeWaitingIssues()

            orchestrator(FakeTracker(listOf(issue("t-1", "M5"))), waiting, runner).tick()

            val ask = waiting.records.values.single { it.reason == WaitReason.Ask }
            assertEquals("release/m5", ask.data[WaitKeys.BASE])
        }

    @Test
    fun `Loop-221 a restored wait's base is kept, so a milestone moved while it waited parks the issue with base_changed`() =
        runTest {
            val runner = FakeRunner()
            // A wait an earlier Loop left: the agent asked while the issue was in needs_info, its base release/m5.
            val ask =
                WaitingIssue(
                    projectId = PROJECT,
                    issueId = "id-t-1",
                    identifier = "t-1",
                    reason = WaitReason.Ask,
                    attemptId = AttemptId("dead1"),
                    runId = RunId("r0"),
                    since = Instant.parse("2026-01-01T00:00:00Z"),
                    data = mapOf(WaitKeys.STATE to "needs_info", WaitKeys.QUESTION_KIND to "product", WaitKeys.BASE to "release/m5"),
                )
            remote("release/m5").pulls["loop/t-1"] = PullRequest(7, "https://github.com/acme/widgets/pull/7", created = false)
            // Meanwhile a human answered by moving the issue back to open, and moved it to milestone M6.
            val tracker = FakeTracker(listOf(issue("t-1", "M6")))

            orchestrator(tracker, FakeWaitingIssues(ask), runner).tick()

            assertEquals(emptyList(), runner.calls, "the issue was dispatched on release/m6")
            val park = sink.events.single { it.kind == "issue_parked" }
            assertEquals("base_changed release/m5 release/m6", park.data["error"])
            assertTrue("release/m6" !in remotes, "the new base was used: ${remote("release/m6").calls}")
        }

    @Test
    fun `Loop-221 a reaction reads each waiting pull request against the base its wait holds`() =
        runTest {
            val wait =
                WaitingIssue(
                    projectId = PROJECT,
                    issueId = "id-t-1",
                    identifier = "t-1",
                    reason = WaitReason.Approval,
                    attemptId = AttemptId("dead1"),
                    runId = RunId("r0"),
                    since = Instant.parse("2026-01-01T00:00:00Z"),
                    data =
                        mapOf(
                            WaitKeys.TO to "review",
                            WaitKeys.FINGERPRINT to "git:0123456789abcdef0123456789abcdef01234567",
                            WaitKeys.PULL_REQUEST to "https://github.com/acme/widgets/pull/7",
                            WaitKeys.BASE to "release/m5",
                        ),
                )
            val workflow = workflow(reactions = ReactionsConfig(mergeConflict = Reaction(ReactionAction.SendToAgent)))

            orchestrator(FakeTracker(listOf(issue("t-1", "M5"))), FakeWaitingIssues(wait), workflow = workflow).tick()

            assertEquals(listOf("mergeability", "tip"), remote("release/m5").calls.take(2))
            assertTrue("main" !in remotes, "main was asked: ${remote("main").calls}")
            val triggered = sink.events.single { it.kind == "reaction_triggered" }
            assertContains(triggered.data["findings"].orEmpty(), "release/m5")
        }

    @Test
    fun `Loop-221 changed_line_coverage with no diff_policy is pinned to the fetched release branch, never main`() =
        runTest {
            git(project, "init", "-q", "-b", "main")
            commit(project, "a.txt", "one\n")
            git(project, "checkout", "-q", "-b", "release/m5")
            val release = commit(project, "r.txt", "release\n")
            git(project, "checkout", "-q", "main")
            git(project, "worktree", "add", "-q", "-b", "loop/t-1", workspace.toString(), "main")
            val ran = mutableListOf<CheckConfig>()
            val checks = CheckRunner { check, _, _ -> CheckResult(0, timedOut = false, durationMs = 5).also { ran += check } }
            val coverage = CheckConfig.ChangedLineCoverage(listOf("build/report.xml"), 80.0, base = "main")
            val runner =
                FakeRunner().apply {
                    onCall = { ctx ->
                        ToolRequestQueue(Path.of(checkNotNull(ctx.env["LOOP_TOOL_CONFIG"])).parent).enqueue(ToolRequest.Move("review"))
                    }
                }
            remote("release/m5").tip = release

            val workflow = workflow(checks = listOf(coverage))

            orchestrator(FakeTracker(listOf(issue("t-1", "M5"))), runner = runner, workflow = workflow, checks = checks).tick()

            assertEquals(listOf<CheckConfig>(coverage.copy(base = release)), ran)
            assertEquals(listOf<String?>("release/m5", "release/m5"), fetchedBases(), "the attempt's fetch, then verification's")
            assertTrue("main" !in remotes, "main was asked: ${remote("main").calls}")
        }

    /** A project with `main` and a `release/m5` holding one commit `main` lacks, and the two remote tips. */
    private fun releaseProject(): Pair<String, String> {
        git(project, "init", "-q", "-b", "main")
        val main = commit(project, "a.txt", "one\n")
        git(project, "checkout", "-q", "-b", "release/m5")
        val release = commit(project, "r.txt", "release only\n")
        git(project, "checkout", "-q", "main")
        remote("main").tip = main
        remote("release/m5").tip = release
        return main to release
    }

    @Test
    fun `Loop-221 a clone started from release m5 whose milestone is removed before any pull request parks with base_changed`() =
        runTest {
            val (_, release) = releaseProject()
            val runner = FakeRunner()
            val tracker = FakeTracker(listOf(issue("t-1", "M5")))
            val orchestrator = orchestrator(tracker, runner = runner, clone = true)
            orchestrator.tick()
            val first = runner.calls.single().first
            assertEquals(release, git(first.workspace, "rev-parse", "HEAD"))
            // No pull request yet, and a human takes the issue out of M5: its clone still holds the release only commit.
            tracker.issues[0] = issue("t-1", null)

            advanceTimeBy(1_000)
            orchestrator.tick()

            assertEquals(listOf("Work on t-1 from release/m5"), runner.calls.map { it.second }, "the clone was worked from main")
            val park = sink.events.single { it.kind == "issue_parked" }
            assertEquals("base_changed", park.data["reason"])
            val error = park.data["error"].orEmpty()
            assertTrue(error.startsWith("base_changed release/m5 main: "), error)
            assertContains(error, "started from release/m5")
            assertEquals(emptyList(), remote("main").calls, "main was asked")
            assertEquals(listOf<String?>("release/m5"), fetchedBases())
        }

    @Test
    fun `Loop-221 after a restart a reused clone whose start is not in the new base parks with base_changed, never worked from it`() =
        runTest {
            val (_, release) = releaseProject()
            val tracker = FakeTracker(listOf(issue("t-1", "M5")))
            orchestrator(tracker, clone = true).tick()
            assertEquals(release, git(project, "rev-parse", WorkspaceClones.keepRef(WorkspaceKey("t-1"))))
            // Loop stops with no wait of the issue, a human takes it out of M5, and a new Loop starts.
            tracker.issues[0] = issue("t-1", null)
            val runner = FakeRunner()

            orchestrator(tracker, runner = runner, clone = true).tick()

            assertEquals(emptyList(), runner.calls, "the clone of release/m5 was worked from main")
            val park = sink.events.single { it.kind == "issue_parked" }
            assertEquals("base_changed", park.data["reason"])
            val error = park.data["error"].orEmpty()
            assertTrue(error.startsWith("base_changed "), error)
            assertContains(error, release.take(12))
            assertContains(error, "main")
        }

    @Test
    fun `Loop-221 after a restart a reused clone parked for its base stays parked after loop resume, its base keep ref unchanged`() =
        runTest {
            val (_, release) = releaseProject()
            val tracker = FakeTracker(listOf(issue("t-1", "M5")))
            orchestrator(tracker, clone = true).tick()
            tracker.issues[0] = issue("t-1", null)
            val runner = FakeRunner()
            val orchestrator = orchestrator(tracker, runner = runner, clone = true)
            orchestrator.tick()
            assertEquals(1, sink.events.count { it.kind == "issue_parked" })
            // loop resume, with nothing removed and the milestone not put back.
            parked.unpark(PROJECT, "id-t-1").getOrThrow()

            advanceTimeBy(1_000)
            orchestrator.tick()

            assertEquals(emptyList(), runner.calls, "the clone of release/m5 was worked from main")
            val parks = sink.events.filter { it.kind == "issue_parked" }
            assertEquals(listOf("base_changed", "base_changed"), parks.map { it.data["reason"] })
            assertContains(parks.last().data["error"].orEmpty(), release.take(12))
            assertEquals(release, git(project, "rev-parse", WorkspaceClones.baseKeepRef(WorkspaceKey("t-1"))))
        }

    @Test
    fun `Loop-221 after a restart a clone removed by hand is not made again from the project's loop branch of another base`() =
        runTest {
            val (_, release) = releaseProject()
            val tracker = FakeTracker(listOf(issue("t-1", "M5")))
            orchestrator(tracker, clone = true).tick()
            // A passed verification imported the release based work into the project's loop/t-1, then Loop stopped, the
            // workspace was removed by hand and a human took the issue out of M5.
            git(project, "update-ref", "refs/heads/loop/t-1", release)
            workspace.toFile().deleteRecursively()
            tracker.issues[0] = issue("t-1", null)
            val runner = FakeRunner()

            orchestrator(tracker, runner = runner, clone = true).tick()

            assertEquals(emptyList(), runner.calls, "a new clone of the release work was worked from main")
            val park = sink.events.single { it.kind == "issue_parked" }
            assertEquals("base_changed", park.data["reason"])
            assertContains(park.data["error"].orEmpty(), release.take(12))
            assertFalse(Files.exists(workspace.resolve(".git")), "a clone was made")
        }

    @Test
    fun `Loop-221 a clone made again while the fetch fails never parks on the base a removed clone left`() =
        runTest {
            releaseProject()
            val tracker = FakeTracker(listOf(issue("t-1", "M5")))
            orchestrator(tracker, clone = true).tick()
            // Loop stopped, the workspace was removed by hand, its base keep ref left, and the issue left M5 with no work kept.
            workspace.toFile().deleteRecursively()
            tracker.issues[0] = issue("t-1", null)
            remote("main").fetchFailure = DeliveryError.Unavailable("could not reach github.com")
            val runner = FakeRunner()
            val orchestrator = orchestrator(tracker, runner = runner, clone = true)
            orchestrator.tick()
            assertEquals(listOf("Work on t-1 from main"), runner.calls.map { it.second })
            remote("main").fetchFailure = null

            advanceTimeBy(1_000)
            orchestrator.tick()

            assertEquals(emptyList(), sink.events.filter { it.kind == "issue_parked" }, "a false park on the removed clone's base")
            assertEquals(listOf("Work on t-1 from main", "Work on t-1 from main"), runner.calls.map { it.second })
        }

    @Test
    fun `Loop-221 in hooks mode a release branch issue whose base fetch fails and has no earlier ref fails, never running from main`() =
        runTest {
            remote("release/m5").fetchFailure = DeliveryError.Unavailable("could not reach github.com")
            val runner = FakeRunner()

            orchestrator(FakeTracker(listOf(issue("t-1", "M5"))), runner = runner).tick()

            assertEquals(emptyList(), runner.calls, "the agent ran with no base of its release branch")
            val finished = sink.events.single { it.kind == "attempt_finished" }
            assertEquals("failed", finished.data["outcome"])
            val reason = finished.data["reason"].orEmpty()
            assertContains(reason, "release/m5")
            assertContains(reason, "could not reach github.com")
            assertTrue("main" !in remotes, "main was asked: ${remote("main").calls}")
        }

    @Test
    fun `Loop-221 in clone mode a failed fetch never starts a release branch clone from the project's own release branch`() =
        runTest {
            releaseProject()
            remote("release/m5").fetchFailure = DeliveryError.Unavailable("could not reach github.com")
            val runner = FakeRunner()

            orchestrator(FakeTracker(listOf(issue("t-1", "M5"))), runner = runner, clone = true).tick()

            assertEquals(emptyList(), runner.calls, "the clone started from the local release/m5, maybe stale")
            assertFalse(Files.exists(workspace.resolve(".git")), "a clone was made")
            val reason =
                sink.events
                    .single { it.kind == "attempt_finished" }
                    .data["reason"]
                    .orEmpty()
            assertContains(reason, "release/m5")
            assertContains(reason, "could not reach github.com")
        }

    /** The project's `loop/t-1` one commit ahead of [from], as an earlier import of a verified commit leaves it. */
    private fun projectLoopBranch(from: String): String {
        git(project, "checkout", "-q", "-b", "loop/t-1", from)
        val tip = commit(project, "work.txt", "earlier work\n")
        git(project, "checkout", "-q", "main")
        return tip
    }

    @Test
    fun `Loop-221 a clone of a release branch issue starts at the project's loop branch and is worked again, never parked`() =
        runTest {
            val (_, release) = releaseProject()
            val tip = projectLoopBranch(release)
            val runner = FakeRunner()
            val orchestrator = orchestrator(FakeTracker(listOf(issue("t-1", "M5"))), runner = runner, clone = true)
            orchestrator.tick()
            val first = runner.calls.single().first
            assertEquals(tip, git(first.workspace, "rev-parse", "HEAD"), "the clone starts at the project's loop/t-1")
            assertEquals(release, first.baseRef)

            advanceTimeBy(1_000)
            orchestrator.tick()

            assertEquals(emptyList(), sink.events.filter { it.kind == "issue_parked" }, "its own branch is not another base")
            assertEquals(listOf("Work on t-1 from release/m5", "Work on t-1 from release/m5"), runner.calls.map { it.second })
        }

    @Test
    fun `Loop-221 an issue with no milestone whose clone starts at the project's loop branch ahead of main runs again, never parked`() =
        runTest {
            val (main, _) = releaseProject()
            projectLoopBranch(main)
            val runner = FakeRunner()
            val orchestrator = orchestrator(FakeTracker(listOf(issue("t-1", null))), runner = runner, clone = true)
            orchestrator.tick()

            advanceTimeBy(1_000)
            orchestrator.tick()

            assertEquals(emptyList(), sink.events.filter { it.kind == "issue_parked" }, "no base changed")
            assertEquals(listOf("Work on t-1 from main", "Work on t-1 from main"), runner.calls.map { it.second })
        }

    @Test
    fun `Loop-221 a release issue whose workspace was removed while the project holds its loop branch stays parked after loop resume`() =
        runTest {
            val (_, release) = releaseProject()
            val runner = FakeRunner()
            val tracker = FakeTracker(listOf(issue("t-1", "M5")))
            val orchestrator = orchestrator(tracker, runner = runner, clone = true)
            orchestrator.tick()
            // A passed verification imported the release based work into the project's loop/t-1.
            git(project, "update-ref", "refs/heads/loop/t-1", release)
            tracker.issues[0] = issue("t-1", null)
            advanceTimeBy(1_000)
            orchestrator.tick()
            assertEquals(1, sink.events.count { it.kind == "issue_parked" })
            // The remedy of the first park's text, half followed: the workspace is removed, the branch is not.
            workspace.toFile().deleteRecursively()
            WorkspaceClones(project, workspaceGit).dropKeep(WorkspaceKey("t-1"))
            parked.unpark(PROJECT, "id-t-1").getOrThrow()

            advanceTimeBy(1_000)
            orchestrator.tick()

            assertEquals(listOf("Work on t-1 from release/m5"), runner.calls.map { it.second }, "the release work was carried to main")
            val parks = sink.events.filter { it.kind == "issue_parked" }
            assertEquals(2, parks.size)
            val error = parks.last().data["error"].orEmpty()
            assertTrue(error.startsWith("base_changed release/m5 main: "), error)
            assertContains(
                error,
                "remove the workspace and the branch loop/t-1 of the project, or put the milestone back, then loop resume",
            )
            assertEquals(emptyList(), remote("main").calls, "main was asked")
        }

    @Test
    fun `Loop-221 in hooks mode a release branch issue whose project keeps its loop branch parks once its milestone is removed`() =
        runTest {
            val (_, release) = releaseProject()
            val runner = FakeRunner()
            val tracker = FakeTracker(listOf(issue("t-1", "M5")))
            val orchestrator = orchestrator(tracker, runner = runner)
            orchestrator.tick()
            // The worktree hooks made loop/t-1 from release/m5; the worktree is gone, the branch is not.
            git(project, "update-ref", "refs/heads/loop/t-1", release)
            workspace.toFile().deleteRecursively()
            tracker.issues[0] = issue("t-1", null)

            advanceTimeBy(1_000)
            orchestrator.tick()

            assertEquals(listOf("Work on t-1 from release/m5"), runner.calls.map { it.second })
            val error =
                sink.events
                    .single { it.kind == "issue_parked" }
                    .data["error"]
                    .orEmpty()
            assertTrue(error.startsWith("base_changed release/m5 main: "), error)
            assertContains(error, "loop/t-1")
        }

    @Test
    fun `Loop-221 with no milestone_bases changed_line_coverage alone keeps its own base and fetches nothing more`() =
        runTest {
            git(project, "init", "-q", "-b", "main")
            remote("main").tip = commit(project, "a.txt", "one\n")
            git(project, "worktree", "add", "-q", "-b", "loop/t-1", workspace.toString(), "main")
            val ran = mutableListOf<CheckConfig>()
            val checks = CheckRunner { check, _, _ -> CheckResult(0, timedOut = false, durationMs = 5).also { ran += check } }
            val coverage = CheckConfig.ChangedLineCoverage(listOf("build/report.xml"), 80.0, base = "develop")
            val runner =
                FakeRunner().apply {
                    onCall = { ctx ->
                        ToolRequestQueue(Path.of(checkNotNull(ctx.env["LOOP_TOOL_CONFIG"])).parent).enqueue(ToolRequest.Move("review"))
                    }
                }
            val workflow = workflow(checks = listOf(coverage), milestoneBases = emptyMap())

            orchestrator(FakeTracker(listOf(issue("t-1", null))), runner = runner, workflow = workflow, checks = checks).tick()

            assertEquals(listOf<CheckConfig>(coverage), ran, "the coverage check was pinned to main")
            assertEquals(listOf<String?>("main"), fetchedBases(), "the attempt's fetch only")
        }

    private fun approvedWait(
        fingerprint: String,
        base: String,
    ): WaitingIssue =
        WaitingIssue(
            projectId = PROJECT,
            issueId = "id-t-1",
            identifier = "t-1",
            reason = WaitReason.Approval,
            attemptId = AttemptId("dead1"),
            runId = RunId("r0"),
            since = Instant.parse("2026-01-01T00:00:00Z"),
            data =
                mapOf(
                    WaitKeys.TO to "review",
                    WaitKeys.FINGERPRINT to fingerprint,
                    WaitKeys.CHECKS to "- check 0, ./gradlew test: passed with exit code 0 in 1.2s",
                    WaitKeys.JUDGMENT_CALLS to "0",
                    WaitKeys.BASE to base,
                    WaitingIssue.APPROVED_BY to "soule",
                    WaitingIssue.APPROVED_AT to "2026-01-01T00:00:00Z",
                ),
        )

    private companion object {
        val PROJECT = ProjectId("p1")
        val PASSING = CheckRunner { _, _, _ -> CheckResult(0, timedOut = false, durationMs = 5) }
    }
}
