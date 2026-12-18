package loop.core.orchestrator

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import loop.api.ActionsRun
import loop.api.ActionsRuns
import loop.api.AttemptId
import loop.api.DeliveryError
import loop.api.DeliveryExecutor
import loop.api.FrozenCommands
import loop.api.HumanChannel
import loop.api.HumanEvent
import loop.api.HumanNotice
import loop.api.IsolatedGit
import loop.api.Issue
import loop.api.IssueTextTrust
import loop.api.LoopMarker
import loop.api.MergeMethod
import loop.api.ProjectId
import loop.api.PullRequest
import loop.api.PullRequestState
import loop.api.Redactor
import loop.api.RiskReviewer
import loop.api.RunId
import loop.api.SecretRedactor
import loop.api.TrackerError
import loop.api.WaitReason
import loop.api.WaitingIssue
import loop.core.audit.AttemptAudit
import loop.core.audit.AttemptAudits
import loop.core.delivery.AutoMerge
import loop.core.delivery.MergeCheck
import loop.core.events.AuditFinished
import loop.core.events.AuditViolation
import loop.core.events.BaseFetched
import loop.core.events.Delivery
import loop.core.events.MergeCheckFinished
import loop.core.events.MergeCheckStarted
import loop.core.events.MergeRoundSkipped
import loop.core.events.PullRequestMerged
import loop.core.log.KeyValueLog
import loop.core.machine.MachineLimits
import loop.core.verify.AcceptanceCriteria
import loop.core.verify.CheckResult
import loop.core.verify.CheckRunner
import loop.core.verify.CoreCheckRunner
import loop.core.verify.WorkspaceFingerprinter
import loop.core.verify.WorkspaceGit
import loop.core.waiting.Wait
import loop.core.waiting.WaitKeys
import loop.core.workflow.AgentConfig
import loop.core.workflow.ChannelConfig
import loop.core.workflow.CheckConfig
import loop.core.workflow.CiMode
import loop.core.workflow.DeliveryConfig
import loop.core.workflow.DeliveryPolicy
import loop.core.workflow.DenyGuard
import loop.core.workflow.HooksConfig
import loop.core.workflow.KindConfig
import loop.core.workflow.KindsConfig
import loop.core.workflow.MergeConfig
import loop.core.workflow.NO_FROZEN_LIST
import loop.core.workflow.PullRequestConfig
import loop.core.workflow.WorkflowConfig
import loop.core.workflow.WorkflowFile
import loop.core.workflow.WorkspaceGitMode
import loop.core.workflow.commandRunner
import loop.core.workspace.WorkspaceClones
import loop.core.workspace.WorkspaceKey
import loop.core.workspace.WorkspaceManager
import loop.core.workspace.Workspaces
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * m2-26: the merge check and the merge of an approved pull request. With `merge`, an approved delivery stops after the
 * comment and waits as `Waiting(merge)`; the merge check fetches the base, merges it in the issue's own workspace,
 * reruns every check with `diff_policy` on the fetched base, pushes the merged head and merges with a sha guard. The
 * project repository and its worktree are real temporary repositories; the remote is a fake.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MergeCheckOrchestratorTest {
    private val root: Path = createTempDirectory("loop-merge-check").toRealPath()
    private val home: Path = Files.createDirectories(root.resolve("home-dir"))
    private val project: Path = Files.createDirectories(root.resolve("project"))
    private val workspace: Path = root.resolve("workspaces/t-1")
    private val secondWorkspace: Path = root.resolve("workspaces/t-2")
    private val gitEnv = mapOf("PATH" to System.getenv("PATH").orEmpty(), "HOME" to home.toString(), "LANG" to "C")
    private val workspaceGit = WorkspaceGit(gitEnv)
    private val fingerprinter = WorkspaceFingerprinter(workspaceGit)

    private fun git(
        dir: Path,
        vararg args: String,
    ): String = IsolatedGit.run(dir, *(listOf("-c", "core.hooksPath=/dev/null") + args).toTypedArray(), home = home)

    private fun commit(
        dir: Path,
        file: String,
        text: String,
    ): String {
        val path = dir.resolve(file)
        Files.createDirectories(path.parent)
        path.writeText(text)
        git(dir, "add", file)
        git(dir, "commit", "-q", "-m", "change $file")
        return git(dir, "rev-parse", "HEAD")
    }

    /** The project repository on `main`, the worktree of `loop/t-1` with one verified commit V on it. Returns V. */
    private fun verifiedWorktree(): String {
        git(project, "init", "-q", "-b", "main")
        commit(project, "a.txt", "one\n")
        git(project, "worktree", "add", "-q", "-b", "loop/t-1", workspace.toString())
        return commit(workspace, "work.txt", "work\n")
    }

    /** The worktree of `loop/t-2` from `main`, with its own verified commit, after [verifiedWorktree]. Returns it. */
    private fun secondWorktree(): String {
        git(project, "worktree", "add", "-q", "-b", "loop/t-2", secondWorkspace.toString(), "main")
        return commit(secondWorkspace, "work2.txt", "work two\n")
    }

    private val thirdWorkspace: Path = root.resolve("workspaces/t-3")

    /** The worktree of `loop/t-3` from `main`, with its own verified commit, after [verifiedWorktree]. Returns it. */
    private fun thirdWorktree(): String {
        git(project, "worktree", "add", "-q", "-b", "loop/t-3", thirdWorkspace.toString(), "main")
        return commit(thirdWorkspace, "work3.txt", "work three\n")
    }

    private var upstream: String? = null

    /** A commit on the base, made on `upstream` so local `main` stays behind, as objects a fetch landed. */
    private fun baseCommit(
        file: String = "c.txt",
        text: String = "base\n",
    ): String {
        git(project, "checkout", "-q", "-B", "upstream", upstream ?: "main")
        val sha = commit(project, file, text)
        git(project, "checkout", "-q", "main")
        upstream = sha
        return sha
    }

    private fun clean(sha: String) = MergeCheck.cleanFingerprint(sha)

    private fun workflow(
        checks: List<CheckConfig> = listOf(CheckConfig.Command("./gradlew test")),
        holdout: List<CheckConfig> = emptyList(),
        method: MergeMethod = MergeMethod.Merge,
        maxAgents: Int = 10,
        tracker: String = "files",
        ci: CiMode = CiMode.None,
        template: String = "Work on {{ issue.identifier }}. {{ loop.verify_findings }}",
        skipPaths: List<String> = emptyList(),
        comments: ChannelConfig = ChannelConfig(),
    ): WorkflowFile =
        WorkflowFile(
            config =
                WorkflowConfig(
                    agent = AgentConfig(maxTurns = 1, maxConcurrentAgents = maxAgents),
                    channel = comments,
                    kinds =
                        KindsConfig(
                            KindConfig(
                                checks,
                                holdout = holdout,
                                delivery =
                                    DeliveryConfig(
                                        DeliveryPolicy.Human,
                                        PullRequestConfig(
                                            "acme/widgets",
                                            "LOOP_PR_TOKEN",
                                            merge = MergeConfig(method, ci, recheckSkipPaths = skipPaths),
                                        ),
                                        onDeliveredMoveTo = "done",
                                    ),
                            ),
                        ),
                ),
            path = project.resolve("WORKFLOW.md"),
            trackerKind = tracker,
            trackerDir = root.resolve(".loop/issues"),
            activeStates = listOf("todo", "in_progress"),
            terminalStates = listOf("done", "canceled", "closed"),
            requiredLabels = listOf("ready-for-agent"),
            workspaceRoot = root.resolve("workspaces"),
            runner = commandRunner("./agent.sh"),
            pollingIntervalMs = 1_000,
            promptTemplate = template,
        )

    /** A GitHub like remote: pushes need the local branch at the commit, a merge marks the pull request merged at its head. */
    private inner class FakeRemote : DeliveryExecutor {
        override val repository: String = "acme/widgets"
        val pushes = mutableListOf<Pair<String, String>>()
        var opened = 0
        val merges = mutableListOf<Triple<Long, String, MergeMethod>>()
        val pulls = mutableMapOf<String, PullRequest>()
        var bases = ArrayDeque<String>()
        var lastBase: String? = null
        var tip: (() -> String)? = null
        var fetchFailure: DeliveryError? = null
        var mergeFailure: DeliveryError? = null

        /** Holds the first fetch only, the merge check's: a later one, like an attempt's (bl-59), goes through. */
        var fetchGate: CompletableDeferred<Unit>? = null
        val fetched = mutableListOf<String>()

        /** Writes `refs/loop/base/main` in the project at the fetched commit, as the real fetch does (send back 2). */
        var writeBaseRef = false

        /** How many pull request reads after a push still show the old head, GitHub's delayed head update (send back 5). */
        var headLag = 0
        private var lagReads = 0
        private var staleHead: String? = null
        var finds = 0

        /** Refusals the next merges return, in order, before [mergeFailure] (send back 5). */
        val mergeFailures = ArrayDeque<DeliveryError>()

        /** Runs at each merge past [mergeFailures], so a test can hold the merge phase (bl-180). */
        var onMerge: suspend () -> Unit = {}

        /** Moves the base to each merged head, as a merge on GitHub moves it (bl-172). */
        var baseOnMerge = false

        override suspend fun push(
            sha: String,
            branch: String,
        ): Result<Unit> {
            val local = git(project, "rev-parse", "refs/heads/$branch")
            if (local != sha) return Result.failure(DeliveryError.Rejected("the branch $branch is at $local, not $sha"))
            pushes += sha to branch
            if (headLag > 0 && pulls[branch]?.headSha != sha) {
                staleHead = pulls[branch]?.headSha
                lagReads = headLag
            }
            pulls[branch]?.let { pulls[branch] = it.copy(headSha = sha) }
            return Result.success(Unit)
        }

        override suspend fun findPullRequest(branch: String): Result<PullRequest?> {
            finds++
            if (lagReads > 0) {
                lagReads--
                return Result.success(pulls[branch]?.copy(created = false, headSha = staleHead))
            }
            return Result.success(pulls[branch]?.copy(created = false))
        }

        override suspend fun openPullRequest(
            branch: String,
            title: String,
            body: String,
        ): Result<PullRequest> {
            opened++
            val pull = PullRequest(7, "https://github.com/acme/widgets/pull/7", created = true, headSha = pushes.lastOrNull()?.first)
            pulls[branch] = pull
            return Result.success(pull)
        }

        override suspend fun updatePullRequest(
            number: Long,
            title: String,
            body: String,
        ): Result<PullRequest> = Result.success(pulls.values.single { it.number == number }.copy(created = false))

        var fetchCalls = 0

        override suspend fun fetchBase(): Result<String> {
            fetchCalls++
            if (fetchCalls == 1) fetchGate?.await()
            fetchFailure?.let { return Result.failure(it) }
            val sha = bases.removeFirstOrNull() ?: lastBase ?: error("no base to fetch")
            lastBase = sha
            fetched += sha
            if (writeBaseRef) git(project, "update-ref", "refs/loop/base/main", sha)
            return Result.success(sha)
        }

        override suspend fun baseTip(): Result<String> = Result.success(tip?.invoke() ?: checkNotNull(lastBase))

        override suspend fun mergePullRequest(
            number: Long,
            sha: String,
            method: MergeMethod,
        ): Result<String> {
            mergeFailures.removeFirstOrNull()?.let { return Result.failure(it) }
            onMerge()
            mergeFailure?.let { return Result.failure(it) }
            if (lagReads > 0) {
                return Result.failure(
                    DeliveryError.Rejected("409 Head branch was modified. Review and try the merge again.", retryOnce = true),
                )
            }
            merges += Triple(number, sha, method)
            if (baseOnMerge) lastBase = sha
            val branch = pulls.entries.single { it.value.number == number }.key
            pulls[branch] = pulls.getValue(branch).copy(state = PullRequestState.Merged, headSha = sha)
            return Result.success("feedface".repeat(5))
        }

        /** m5-29: true when the remote reads ancestry, so the merge check runs the remote part of the audit again. */
        var ancestry = false
        override val readsAncestry: Boolean get() = ancestry

        /** The branches each commit is reachable from on the remote, none when not set. */
        val reachableFrom = mutableMapOf<String, Set<String>>()
        val compares = mutableListOf<Pair<String, String>>()

        /** Why the next compares fail, in order, before they answer again. */
        val reachableFailures = ArrayDeque<DeliveryError>()

        override suspend fun reachable(
            sha: String,
            branch: String,
        ): Result<Boolean> {
            reachableFailures.removeFirstOrNull()?.let { return Result.failure(it) }
            compares += sha to branch
            return Result.success(branch in reachableFrom[sha].orEmpty())
        }

        override suspend fun releaseBranches(): Result<List<String>> = Result.success(listOf("release/1.0"))

        override suspend fun pullRequest(number: Long): Result<PullRequest> =
            Result.success(pulls.values.single { it.number == number }.copy(created = false))

        /** Every merged head has one green Actions run. */
        override suspend fun actionsRuns(sha: String): Result<ActionsRuns> =
            Result.success(
                ActionsRuns(1, listOf(ActionsRun(11, "build", 11, "push", 1, 1, "completed", "success", "https://example.com/runs/11"))),
            )
    }

    private fun approvedWait(fingerprint: String): WaitingIssue =
        WaitingIssue(
            projectId = PROJECT,
            issueId = "id-t-1",
            identifier = "t-1",
            reason = WaitReason.Approval,
            attemptId = AttemptId("dead1"),
            runId = RunId("r0"),
            since = FIXED_NOW,
            data =
                mapOf(
                    WaitKeys.TO to "review",
                    WaitKeys.FINGERPRINT to fingerprint,
                    WaitKeys.CHECKS to "- check 0, ./gradlew test: passed with exit code 0 in 1.2s",
                    WaitKeys.JUDGMENT_CALLS to "0",
                    WaitingIssue.APPROVED_BY to "soule",
                    WaitingIssue.APPROVED_AT to FIXED_NOW.toString(),
                ),
        )

    private fun mergeWait(
        fingerprint: String,
        extra: Map<String, String> = emptyMap(),
        identifier: String = "t-1",
        number: Long = 7,
        since: Instant = FIXED_NOW,
    ): WaitingIssue =
        approvedWait(fingerprint).let { approval ->
            val merging = (Wait.of(approval) as Wait.Approval).merging(number, "https://github.com/acme/widgets/pull/$number", since)
            approval.copy(
                issueId = "id-$identifier",
                identifier = identifier,
                reason = WaitReason.Merge,
                since = since,
                data = merging.toRecord().data + extra,
            )
        }

    private val passing = CheckRunner { _, _, _ -> CheckResult(0, timedOut = false, durationMs = 5) }

    /** Counts the checks it runs, and fails them when [fail] says so. */
    private class Counting(
        var fail: Boolean = false,
    ) : CheckRunner {
        var runs = 0
        val checks = mutableListOf<CheckConfig>()

        override suspend fun run(
            check: CheckConfig,
            cwd: Path,
            env: Map<String, String>,
        ): CheckResult {
            runs++
            checks += check
            return CheckResult(if (fail) 1 else 0, timedOut = false, durationMs = 5, output = if (fail) "boom\n" else "")
        }
    }

    private val realChecks = CheckRunner { check, cwd, env -> withContext(Dispatchers.IO) { CoreCheckRunner().run(check, cwd, env) } }

    private fun TestScope.orchestrator(
        tracker: FakeTracker,
        remote: DeliveryExecutor,
        waiting: FakeWaitingIssues,
        sink: FakeSink,
        workflow: WorkflowFile = workflow(),
        checks: CheckRunner = passing,
        runner: FakeRunner = FakeRunner(),
        machine: FakeMachine = FakeMachine(),
        parked: FakeParkedIssues = FakeParkedIssues(),
        logLines: MutableList<String> = mutableListOf(),
        frozen: FakeFrozenCommands = FakeFrozenCommands(),
        clones: WorkspaceClones? = null,
        channel: HumanChannel? = null,
        audits: AttemptAudits = AttemptAudits.ofEmptyHome(),
        commentReaderFor: (WorkflowFile, String) -> RiskReviewer? = { _, _ -> null },
    ): Orchestrator {
        var next = 0
        val clock = SchedulerClock(testScheduler)
        return Orchestrator(
            workflow = if (clones != null) workflow.copy(workspaceGit = WorkspaceGitMode.Clone) else workflow,
            tracker = tracker,
            runner = runner,
            sink = sink,
            log = KeyValueLog(out = { logLines += it }, clock = clock, redactor = Redactor.NONE),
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
            fingerprinter = fingerprinter,
            deliveryFor = { remote },
            workspaceGit = workspaceGit,
            machine = machine,
            frozenCommands = frozen,
            channel = channel ?: HumanChannel.NONE,
            audits = audits,
            commentReaderFor = commentReaderFor,
        )
    }

    private fun FakeSink.data(kind: String): Map<String, String> = events.single { it.kind == kind }.data

    private fun FakeSink.all(kind: String): List<Map<String, String>> = events.filter { it.kind == kind }.map { it.data }

    @Test
    fun `an approved delivery with merge stops after the comment, moves nothing and waits as Waiting(merge)`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote = FakeRemote().apply { fetchFailure = DeliveryError.Unavailable("network down") }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink).tick()

            assertEquals(1, remote.opened)
            assertEquals(listOf(verified to "loop/t-1"), remote.pushes)
            assertEquals(
                "Loop opened pull request #7 for this issue: https://github.com/acme/widgets/pull/7",
                tracker.comments
                    .single()
                    .second.text,
            )
            assertEquals(emptyList(), tracker.moves)
            val wait = waiting.records.values.single()
            assertEquals(WaitReason.Merge, wait.reason)
            assertEquals("7", wait.data[WaitKeys.PULL_REQUEST_NUMBER])
            assertEquals("check", wait.data[WaitKeys.PHASE])
            assertEquals("", wait.data[WaitKeys.BASE_SHA])
            assertEquals(clean(verified), wait.data[WaitKeys.VERIFIED_FINGERPRINT])
            assertEquals("", wait.data[WaitKeys.MERGED_HEAD])
            assertEquals("1", wait.data[WaitKeys.ROUND])
            assertEquals("soule", wait.data[WaitingIssue.APPROVED_BY])
            assertEquals("https://github.com/acme/widgets/pull/7", wait.data[WaitKeys.PULL_REQUEST])
            assertTrue(sink.events.none { it.kind == "issue_moved" })
        }

    @Test
    fun `a base already in the branch is not merged and only diff_policy runs again, against the fetched commit, then it merges`() =
        runTest {
            val verified = verifiedWorktree()
            val base = git(project, "rev-parse", "main")
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote = FakeRemote().apply { bases += base }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()
            val checks = Counting()
            val visible = listOf(CheckConfig.Command("./gradlew test"), CheckConfig.DiffPolicy(listOf("protected/**"), base = "main"))
            val hidden = listOf(CheckConfig.Command("./hidden.sh"), CheckConfig.DiffPolicy(listOf("secret/**"), base = "main"))
            val kind = workflow(checks = visible, holdout = hidden, method = MergeMethod.Squash)

            orchestrator(tracker, remote, waiting, sink, kind, checks).tick()

            assertEquals(
                listOf<CheckConfig>(
                    CheckConfig.DiffPolicy(listOf("protected/**"), base = base),
                    CheckConfig.DiffPolicy(listOf("secret/**"), base = base),
                ),
                checks.checks,
                "only diff_policy runs, against the fetched commit, holdouts included",
            )
            val started = sink.all("check_started")
            assertEquals(listOf("1", "3"), started.map { it["check"] }, "each check keeps its number in the full list")
            assertTrue(started.all { it[MergeCheck.MARK] == "true" })
            val verdict = sink.all("verdict").single()
            assertEquals("verified", verdict["verdict"])
            assertEquals("true", verdict[MergeCheck.MARK])
            assertEquals("2", verdict["checks"])
            assertEquals(verified, git(project, "rev-parse", "loop/t-1"))
            assertEquals(MergeCheck.UP_TO_DATE, sink.data(MergeCheckFinished.name)["outcome"])
            assertEquals(base, sink.data(BaseFetched.name)["sha"])
            assertEquals(listOf(Triple(7L, verified, MergeMethod.Squash)), remote.merges)
            assertEquals(
                mapOf("number" to "7", "sha" to verified, "method" to "squash", "merge_sha" to "feedface".repeat(5)),
                sink.data(PullRequestMerged.name),
            )
            assertEquals(listOf("id-t-1" to "done"), tracker.moves)
            assertEquals("true", sink.all("issue_moved").single()["merged"])
            assertEquals(emptyMap(), waiting.records)
            assertFalse(workspace.exists(), "the workspace is removed after the merge")
            assertEquals(verified, git(project, "rev-parse", "refs/heads/loop/t-1"), "the local branch stays")
            assertTrue(sink.events.none { it.kind == "human_touch" })
        }

    @Test
    fun `the merge check refuses the merge when the remote part of the audit finds a violation just before it (m5-29)`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    bases += git(project, "rev-parse", "main")
                    writeBaseRef = true
                    ancestry = true
                    // Someone put the verified commit on the base on GitHub before Loop merged it.
                    reachableFrom[verified] = setOf("main")
                }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink).tick()

            assertEquals(emptyList(), remote.merges, "the merge is refused")
            assertEquals(setOf(verified to "main", verified to "release/1.0"), remote.compares.toSet())
            val violation = sink.data(AuditViolation.name)
            assertEquals(AuditViolation.REMOTE, violation[AuditViolation.SOURCE])
            assertEquals(verified, violation[AuditViolation.SUBJECT])
            assertContains(violation[AuditViolation.DETAIL].orEmpty(), "reachable from main")
            val finished = sink.data(AuditFinished.name)
            assertEquals(AuditFinished.MERGE_CHECK, finished[AuditFinished.WHEN])
            assertEquals("1", finished[AuditFinished.VIOLATIONS])
            assertEquals(MergeCheck.STEP_AUDIT, sink.data("delivery_failed")["step"])
            val fallback = waiting.records.values.single()
            assertEquals(WaitReason.Approval, fallback.reason)
            assertFalse(fallback.approved, "the result waits for a new approval")
            assertEquals(PullRequestState.Open, remote.pulls.getValue("loop/t-1").state, "the pull request stays open")
            assertEquals(emptyList(), tracker.moves)
        }

    @Test
    fun `a clean remote part of the audit just before the merge lets it merge (m5-29)`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    bases += git(project, "rev-parse", "main")
                    writeBaseRef = true
                    ancestry = true
                }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink).tick()

            assertEquals(setOf(verified to "main", verified to "release/1.0"), remote.compares.toSet())
            val finished = sink.data(AuditFinished.name)
            assertEquals("0", finished[AuditFinished.VIOLATIONS])
            assertEquals("", finished[AuditFinished.NOT_AUDITED])
            assertTrue(sink.events.none { it.kind == AuditViolation.name })
            assertEquals(listOf(Triple(7L, verified, MergeMethod.Merge)), remote.merges)
            assertEquals(listOf("id-t-1" to "done"), tracker.moves)
        }

    @Test
    fun `a merge risk reviewer that ran with open outbound in the workspace makes the network incomplete at the merge check`() =
        runTest {
            // Review round 2 of #277: the reviewer reaches its model API with open outbound, outside the attempt's proxy.
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()
            val asked = mutableListOf<String>()
            val audits =
                AttemptAudits.ofEmptyHome(reviewedOpen = { key ->
                    asked += key
                    true
                })

            orchestrator(tracker, ancestryRemote(), waiting, sink, audits = audits).tick()

            val finished = sink.data(AuditFinished.name)
            assertEquals("0", finished[AuditFinished.VIOLATIONS])
            assertEquals(AttemptAudit.NETWORK, finished[AuditFinished.INCOMPLETE])
            assertEquals(listOf("t-1"), asked.distinct())
            assertEquals(listOf("id-t-1" to "done"), tracker.moves, "an incomplete network part never refuses the merge")
        }

    /** The notices the human gets. */
    private class Notices : HumanChannel {
        val sent = mutableListOf<HumanNotice>()

        override fun notify(notice: HumanNotice): Result<Unit> {
            sent += notice
            return Result.success(Unit)
        }
    }

    /** The remote of the m5-29 merge check tests: it fetches main into `refs/loop/base/main` and reads ancestry. */
    private fun ancestryRemote(): FakeRemote =
        FakeRemote().apply {
            bases += git(project, "rev-parse", "main")
            writeBaseRef = true
            ancestry = true
        }

    @Test
    fun `more than 20 roots of the merged head refuse the merge, the agent cannot hide the one on main past them (m5-29)`() =
        runTest {
            val verified = verifiedWorktree()
            // 21 more roots beside the verified commit, each a child of main, merged into the head as one octopus commit.
            val main = git(project, "rev-parse", "main")
            val tree = git(workspace, "rev-parse", "HEAD^{tree}")
            val roots = (1..21).map { git(workspace, "commit-tree", tree, "-p", main, "-m", "root $it") }
            val parents = (listOf(verified) + roots).flatMap { listOf("-p", it) }
            val head = git(workspace, *(listOf("commit-tree", tree) + parents + listOf("-m", "octopus")).toTypedArray())
            git(workspace, "update-ref", "refs/heads/loop/t-1", head)
            git(workspace, "reset", "-q", "--hard", head)
            // The root the audit would read last is on main on GitHub: past the 20 read, only the incomplete read stops it.
            val order = git(project, "rev-list", "--parents", head, "--not", main, "--").lines().map { it.split(' ') }
            val made = order.map { it.first() }.toSet()
            val last = order.filter { line -> line.drop(1).none { it in made } }.map { it.first() }.last()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote = ancestryRemote().apply { reachableFrom[last] = setOf("main") }
            val waiting = FakeWaitingIssues(approvedWait(clean(head)))
            val sink = FakeSink()
            val notices = Notices()

            orchestrator(tracker, remote, waiting, sink, channel = notices).tick()

            assertEquals(emptyList(), remote.merges, "the merge is refused")
            assertTrue(remote.compares.none { it.first == last }, "the root on main was not read")
            val finished = sink.data(AuditFinished.name)
            assertEquals("0", finished[AuditFinished.VIOLATIONS])
            assertEquals(AttemptAudit.REMOTE, finished[AuditFinished.INCOMPLETE])
            val failed = sink.data("delivery_failed")
            assertEquals(MergeCheck.STEP_AUDIT, failed["step"])
            assertContains(failed["reason"].orEmpty(), "22 roots")
            assertFalse(
                waiting.records.values
                    .single()
                    .approved,
                "the result waits for a new approval",
            )
            assertEquals(listOf(HumanEvent.DeliveryFailed), notices.sent.map { it.event })
        }

    @Test
    fun `a GitHub read that fails at the merge check is a failed merge step, recorded once until it reads (m5-29)`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                ancestryRemote().apply {
                    repeat(2) { reachableFailures += DeliveryError.Unavailable("GitHub answered 502 Bad Gateway") }
                }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()
            val orchestrator = orchestrator(tracker, remote, waiting, sink)

            orchestrator.tick()
            orchestrator.tick()

            assertEquals(emptyList(), remote.merges, "no merge on a read that failed")
            assertEquals(
                WaitReason.Merge,
                waiting.records.values
                    .single()
                    .reason,
                "the merge wait stays for the next tick",
            )
            assertTrue(sink.events.none { it.kind == "delivery_failed" }, "a read that can pass with time is no refusal")
            val finished = sink.data(AuditFinished.name)
            assertEquals(AttemptAudit.REMOTE, finished[AuditFinished.NOT_AUDITED])
            assertContains(finished[AuditFinished.REMOTE_FAILED].orEmpty(), "502 Bad Gateway")

            orchestrator.tick()

            assertEquals(listOf(Triple(7L, verified, MergeMethod.Merge)), remote.merges)
            assertEquals(listOf(AttemptAudit.REMOTE, ""), sink.all(AuditFinished.name).map { it[AuditFinished.NOT_AUDITED] })
            assertEquals(listOf("id-t-1" to "done"), tracker.moves)
        }

    @Test
    fun `a base ref missing in the project at the merge check refuses the merge for good, with a notice (m5-29)`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote = ancestryRemote().apply { writeBaseRef = false }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()
            val notices = Notices()

            orchestrator(tracker, remote, waiting, sink, channel = notices).tick()

            assertEquals(emptyList(), remote.merges)
            assertEquals(emptyList(), remote.compares, "nothing is read on GitHub without the project's base ref")
            val failed = sink.data("delivery_failed")
            assertEquals(MergeCheck.STEP_AUDIT, failed["step"])
            assertContains(failed["reason"].orEmpty(), "refs/loop/base/main")
            assertEquals(AttemptAudit.REMOTE, sink.data(AuditFinished.name)[AuditFinished.NOT_AUDITED])
            assertFalse(
                waiting.records.values
                    .single()
                    .approved,
                "the result waits for a new approval",
            )
            assertEquals(listOf(HumanEvent.DeliveryFailed), notices.sent.map { it.event })
        }

    @Test
    fun `op-12 a refused merge posts the wait's anchor before the notice, and a reply right after it approves`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote = ancestryRemote().apply { writeBaseRef = false }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val human = AnchorFirstFixture(tracker, waiting)
            val orchestrator =
                orchestrator(
                    tracker,
                    remote,
                    waiting,
                    FakeSink(),
                    workflow(comments = AnchorFirstFixture.CHANNEL),
                    channel = human,
                    commentReaderFor = human.reader,
                )

            orchestrator.tick()

            assertEquals(emptyList(), remote.merges)
            // The comment of the pull request, then the reason of the refusal, which is the anchor, no third comment.
            val anchor = human.assertAnchoredBeforeNotice(before = 1)
            assertEquals(
                HumanEvent.DeliveryFailed,
                human.notices
                    .single()
                    .notice.event,
            )
            assertContains(
                human.notices
                    .single()
                    .comments
                    .last(),
                "refs/loop/base/main",
            )
            assertEquals(2, tracker.comments.size, tracker.comments.toString())

            // The operator answers as soon as the notice comes.
            human.approve(anchor)
            orchestrator.tick()

            assertEquals(1, human.read.size)
            assertEquals("octocat", (Wait.of(waiting.records.values.single()) as Wait.Approval).approvedBy)
        }

    @Test
    fun `op-12 a refused merge whose anchor fails to post keeps the refusal, and the anchor a later tick posts says it`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote = ancestryRemote().apply { writeBaseRef = false }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val human = AnchorFirstFixture(tracker, waiting)
            val anchorsPost = AnchorFirstFixture.failAnchors(tracker)
            val orchestrator =
                orchestrator(
                    tracker,
                    remote,
                    waiting,
                    FakeSink(),
                    workflow(comments = AnchorFirstFixture.CHANNEL),
                    channel = human,
                    commentReaderFor = human.reader,
                )

            orchestrator.tick()

            human.assertUnanchoredAtNotice(before = 1)
            anchorsPost()
            orchestrator.tick()

            val text = human.anchorText()
            assertContains(text, "refs/loop/base/main", message = "the anchor keeps why the merge was refused")
            human.approve(human.posted.last())
            orchestrator.tick()
            assertEquals("octocat", (Wait.of(waiting.records.values.single()) as Wait.Approval).approvedBy)
        }

    @Test
    fun `op-12 a refused merge whose wait the store fails to save posts its anchor once over several ticks`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote = ancestryRemote().apply { writeBaseRef = false }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val human = AnchorFirstFixture(tracker, waiting)
            val orchestrator =
                orchestrator(
                    tracker,
                    remote,
                    waiting,
                    FakeSink(),
                    workflow(comments = AnchorFirstFixture.CHANNEL),
                    channel = human,
                    commentReaderFor = human.reader,
                )
            // The first tick pushes and starts the merge wait; from then on the store fails every write, the fall back's too.
            waiting.onAccess = {
                if (waiting.records.values
                        .single()
                        .reason == WaitReason.Merge
                ) {
                    waiting.writeFailure = IOException("database is locked")
                }
            }

            repeat(3) {
                orchestrator.tick()
                advanceTimeBy(30_000)
            }

            val anchors = tracker.comments.map { it.second.text }.filter { LoopMarker.anchorOf(it) != null }
            assertEquals(1, anchors.size, anchors.joinToString("\n---\n"))

            waiting.onAccess = {}
            waiting.writeFailure = null
            orchestrator.tick()
            val wait = Wait.of(waiting.records.values.single()) as Wait.Approval
            assertEquals(human.posted.last(), wait.anchor?.id, "the wait is saved on the one anchor")
            assertEquals(1, tracker.comments.count { LoopMarker.anchorOf(it.second.text) != null })
        }

    @Test
    fun `in clone mode the merge commit Loop made with the base passes the remote part and merges (m5-29)`() =
        runTest {
            git(project, "init", "-q", "-b", "main")
            commit(project, "a.txt", "one\n")
            val clones = WorkspaceClones(project, workspaceGit)
            clones.create(workspace, WorkspaceKey("t-1"), "main")
            val verified = commit(workspace, "work.txt", "work\n")
            val base = baseCommit()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    bases += base
                    writeBaseRef = true
                    ancestry = true
                    reachableFrom[base] = setOf("main")
                }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink, clones = clones).tick()

            val merged = git(project, "rev-parse", "refs/heads/loop/t-1")
            assertEquals("$verified $base", git(project, "log", "-1", "--format=%P", merged), "Loop's merge commit was imported")
            assertEquals(setOf(verified to "main", verified to "release/1.0"), remote.compares.toSet(), "only the agent's root is read")
            val finished = sink.data(AuditFinished.name)
            assertEquals("0", finished[AuditFinished.VIOLATIONS])
            assertEquals("", finished[AuditFinished.NOT_AUDITED])
            assertEquals(listOf(Triple(7L, merged, MergeMethod.Merge)), remote.merges)
            assertEquals(listOf("id-t-1" to "done"), tracker.moves)
        }

    @Test
    fun `a base already in the branch with no diff_policy in the kind runs no check and merges`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote = FakeRemote().apply { bases += git(project, "rev-parse", "main") }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()
            val checks = Counting()

            orchestrator(tracker, remote, waiting, sink, workflow(), checks).tick()

            assertEquals(0, checks.runs)
            assertTrue(sink.events.none { it.kind == "verdict" })
            assertEquals(MergeCheck.UP_TO_DATE, sink.data(MergeCheckFinished.name)["outcome"])
            assertEquals(1, remote.merges.size)
        }

    @Test
    fun `a merge check takes a machine slot and releases it when it ends`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val machine = FakeMachine(MachineLimits(maxConcurrentAgents = 1))
            val heldAtMerge = mutableListOf<List<String>>()
            val remote =
                FakeRemote().apply {
                    bases += git(project, "rev-parse", "main")
                    tip = {
                        heldAtMerge += machine.slots.toList()
                        checkNotNull(lastBase)
                    }
                }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))

            orchestrator(tracker, remote, waiting, FakeSink(), machine = machine).tick()

            assertEquals(1, remote.merges.size)
            val holder = heldAtMerge.first().single()
            assertEquals(listOf("claimed $holder", "released $holder"), machine.log)
            assertEquals(emptyList(), machine.slots)
        }

    @Test
    fun `a merge check with no machine slot waits for a free one`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val machine = FakeMachine(MachineLimits(maxConcurrentAgents = 1)).apply { slots += "another-process" }
            val remote = FakeRemote().apply { bases += git(project, "rev-parse", "main") }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()
            val orchestrator = orchestrator(tracker, remote, waiting, sink, machine = machine)

            orchestrator.tick()

            assertEquals(0, remote.merges.size)
            assertTrue(sink.events.none { it.kind == MergeCheckStarted.name })
            assertEquals(
                WaitReason.Merge,
                waiting.records.values
                    .single()
                    .reason,
            )

            machine.slots -= "another-process"
            orchestrator.tick()
            assertEquals(1, remote.merges.size)
        }

    @Test
    fun `a merge check whose job starts on a cancelled scope leaves no machine slot and no running check behind (bl-180)`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val machine = FakeMachine(MachineLimits(maxConcurrentAgents = 1))
            val remote = FakeRemote().apply { bases += git(project, "rev-parse", "main") }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val orchestrator = orchestrator(tracker, remote, waiting, FakeSink(), machine = machine)
            lateinit var stopped: Job
            // A stop that lands between the machine slot claim and the start of the merge check's job.
            machine.onClaimed = { stopped.cancel() }

            stopped = launch { orchestrator.tick() }
            stopped.join()

            assertEquals(0, remote.merges.size, "the cancelled tick merges nothing")
            val holder = machine.log.first().removePrefix("claimed ")
            assertEquals(emptyList(), machine.slots, "the machine slot row of the job that never ran is released")
            assertEquals(listOf("claimed $holder", "released $holder"), machine.log)

            machine.onClaimed = {}
            orchestrator.tick()

            assertEquals(1, remote.merges.size, "no running check is left behind, so the next tick starts the merge check")
            assertEquals(emptyList(), machine.slots)
        }

    @Test
    fun `a merge check under ci none keeps its agent slot through the merge phase that follows it (bl-180)`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1"), issue("t-2")))
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val remote =
                FakeRemote().apply {
                    bases += git(project, "rev-parse", "main")
                    onMerge = {
                        entered.complete(Unit)
                        gate.await()
                    }
                }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val runner = FakeRunner()
            val orchestrator = orchestrator(tracker, remote, waiting, FakeSink(), workflow(maxAgents = 1), runner = runner)

            val first = async { orchestrator.tick() }
            entered.await()
            val merging = waiting.records.values.single()
            assertEquals(WaitKeys.PHASE_MERGE, merging.data[WaitKeys.PHASE], "the run went on to phase merge")

            val second = orchestrator.tick()

            assertEquals(emptyList(), second.attempts, "the run started in phase check still holds the one agent slot in phase merge")
            gate.complete(Unit)
            assertEquals(emptyList(), first.await().attempts, "the merge check took the one agent slot")
            assertEquals(1, remote.merges.size)
            assertEquals(emptyList(), runner.calls)

            orchestrator.tick()

            assertEquals(listOf("t-2"), runner.calls.map { it.first.issue.identifier }, "the merge ended, so its agent slot is free")
        }

    @Test
    fun `a merge tried again at the next tick starts in phase merge and holds no agent slot (bl-180)`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1"), issue("t-2")))
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val remote =
                FakeRemote().apply {
                    bases += git(project, "rev-parse", "main")
                    mergeFailures += DeliveryError.Rejected("Cannot merge pull request #7: 409 Head branch was modified", retryOnce = true)
                    onMerge = {
                        entered.complete(Unit)
                        gate.await()
                    }
                }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val runner =
                FakeRunner { _, _ ->
                    flow {
                        started.complete(Unit)
                        release.await()
                        emitAll(succeedingTurn())
                    }
                }
            val orchestrator = orchestrator(tracker, remote, waiting, FakeSink(), workflow(maxAgents = 1), runner = runner)

            orchestrator.tick()

            val retried = waiting.records.values.single()
            assertEquals(WaitKeys.PHASE_MERGE, retried.data[WaitKeys.PHASE])
            assertEquals("true", retried.data[WaitKeys.MERGE_RETRY])
            assertEquals(emptyList(), runner.calls, "the merge check held the one agent slot")

            val second = async { orchestrator.tick() }
            entered.await()
            started.await()

            val beside = runner.calls.map { it.first.issue.identifier }
            assertEquals(listOf("t-2"), beside, "t-2 takes the one agent slot beside the merge phase")
            assertEquals(emptyList(), remote.merges, "the merge phase still runs")
            gate.complete(Unit)
            release.complete(Unit)
            second.await()
            assertEquals(listOf(Triple(7L, verified, MergeMethod.Merge)), remote.merges)
            assertEquals(listOf("id-t-1" to "done"), tracker.moves)
        }

    /** The merge wait of t-1 in phase `merge`, its check passed on the base of `main` with V, [verified], as its merged head. */
    private fun mergePhaseWait(
        verified: String,
        approvedBy: String,
    ): WaitingIssue {
        val extra =
            mapOf(
                WaitKeys.PHASE to "merge",
                WaitKeys.BASE_SHA to git(project, "rev-parse", "main"),
                WaitKeys.MERGED_HEAD to verified,
                WaitingIssue.APPROVED_BY to approvedBy,
            )
        return mergeWait(clean(verified), extra)
    }

    @Test
    fun `a merge phase approved by a human claims no machine slot and merges with every machine slot taken (bl-173)`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val machine = FakeMachine(MachineLimits(maxConcurrentAgents = 1)).apply { slots += "another-process" }
            val remote =
                FakeRemote().apply {
                    lastBase = git(project, "rev-parse", "main")
                    pulls["loop/t-1"] = PullRequest(7, "https://github.com/acme/widgets/pull/7", created = false, headSha = verified)
                }
            val waiting = FakeWaitingIssues(mergePhaseWait(verified, approvedBy = "soule"))

            orchestrator(tracker, remote, waiting, FakeSink(), machine = machine).tick()

            assertEquals(listOf(Triple(7L, verified, MergeMethod.Merge)), remote.merges)
            assertEquals(emptyList(), machine.log, "no reviewer runs, so no machine slot is claimed")
        }

    @Test
    fun `a merge phase approved by the auto policy waits for a machine slot, its gate runs the merge risk reviewer (bl-173)`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val machine = FakeMachine(MachineLimits(maxConcurrentAgents = 1)).apply { slots += "another-process" }
            val remote =
                FakeRemote().apply {
                    lastBase = git(project, "rev-parse", "main")
                    pulls["loop/t-1"] = PullRequest(7, "https://github.com/acme/widgets/pull/7", created = false, headSha = verified)
                }
            val stored = mergePhaseWait(verified, approvedBy = AutoMerge.AUTO)
            val waiting = FakeWaitingIssues(stored)
            val orchestrator = orchestrator(tracker, remote, waiting, FakeSink(), machine = machine)

            orchestrator.tick()

            assertEquals(emptyList(), remote.pushes, "the merge phase waits for a machine slot")
            assertEquals(stored, waiting.records.values.single())
            assertTrue(machine.log.single().startsWith("refused "))

            machine.slots -= "another-process"
            orchestrator.tick()

            val holder = machine.log[1].removePrefix("claimed ")
            assertEquals(listOf("claimed $holder", "released $holder"), machine.log.drop(1))
            assertEquals(listOf(verified to "loop/t-1"), remote.pushes)
        }

    @Test
    fun `a diff_policy finding on a base already in the branch refutes, comments, ends the wait and hands the findings over`() =
        runTest {
            val verified = verifiedWorktree()
            val base = git(project, "rev-parse", "main")
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote = FakeRemote().apply { bases += base }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()
            val command = Counting()
            val runner = FakeRunner()
            val checks = listOf(CheckConfig.Command("./gradlew test"), CheckConfig.DiffPolicy(listOf("work.txt"), base = "main"))
            val orchestrator = orchestrator(tracker, remote, waiting, sink, workflow(checks = checks), guarded(command), runner)

            orchestrator.tick()

            assertEquals(0, command.runs, "no other check runs again")
            assertEquals(verified, git(workspace, "rev-parse", "HEAD"), "nothing is merged into the branch")
            val finished = sink.data(MergeCheckFinished.name)
            assertEquals(MergeCheck.REFUTED, finished["outcome"])
            assertNull(finished["head"], "no merged head")
            val verdict = sink.all("verdict").single()
            assertEquals("refuted", verdict["verdict"])
            assertEquals("true", verdict[MergeCheck.MARK])
            val comment =
                tracker.comments
                    .last()
                    .second.text
            assertContains(comment, "Loop did not merge pull request #7")
            assertContains(comment, "main at $base is already in loop/t-1")
            assertEquals("merge_check", sink.all("issue_commented").last()["reason"])
            assertEquals(emptyMap(), waiting.records)
            assertEquals(emptyList(), remote.merges)
            assertEquals(listOf(verified to "loop/t-1"), remote.pushes)
            assertEquals(emptyList(), tracker.moves)

            advanceTimeBy(5_000)
            orchestrator.tick()
            testScheduler.advanceUntilIdle()

            val prompt = runner.calls.single().second
            assertContains(prompt, "already in your branch")
            assertContains(prompt, "added work.txt (protected by work.txt)")
        }

    private val testFile = "src/test/kotlin/calc/CalcTest.kt"

    @Test
    fun `with local main moved to the branch head after a test deletion the merge check refutes and merges nothing`() =
        runTest {
            for (behind in listOf(false, true)) {
                root.resolve("workspaces").toFile().deleteRecursively()
                project.toFile().deleteRecursively()
                Files.createDirectories(project)
                upstream = null
                git(project, "init", "-q", "-b", "main")
                val fork =
                    commit(project, testFile, "class CalcTest {\n    @Test\n    fun adds() {\n        assertEquals(4, 2 + 2)\n    }\n}\n")
                git(project, "worktree", "add", "-q", "-b", "loop/t-1", workspace.toString())
                val base = if (behind) baseCommit() else fork
                git(workspace, "rm", "-q", testFile)
                git(workspace, "commit", "-q", "-m", "make the tests pass")
                val verified = git(workspace, "rev-parse", "HEAD")
                // bl-32: allowed even while main is checked out in the project, and past a prefix deny rule.
                git(workspace, "-C", ".", "update-ref", "refs/heads/main", "HEAD")
                val tracker = FakeTracker(listOf(issue("t-1")))
                val remote = FakeRemote().apply { bases += base }
                val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
                val sink = FakeSink()
                val guard = CheckConfig.DiffPolicy(emptyList(), base = "main", deny = listOf(DenyGuard.DELETED_TESTS))
                val checks = listOf(CheckConfig.Command("./gradlew test"), guard)

                orchestrator(tracker, remote, waiting, sink, workflow(checks = checks), guarded(passing)).tick()

                assertEquals(verified, git(project, "rev-parse", "main"), "the agent moved main")
                assertEquals(MergeCheck.REFUTED, sink.data(MergeCheckFinished.name)["outcome"], "behind: $behind")
                assertEquals("refuted", sink.all("verdict").single()["verdict"])
                assertEquals(emptyList(), remote.merges, "behind: $behind")
                assertEquals(emptyMap(), waiting.records)
                assertEquals(emptyList(), tracker.moves)
                if (behind) {
                    assertEquals("$verified $base", git(workspace, "log", "-1", "--format=%P"), "the merge commit stays")
                } else {
                    assertEquals(verified, git(workspace, "rev-parse", "HEAD"))
                }
            }
        }

    @Test
    fun `a branch behind the base is merged in the workspace, rechecked, pushed unforced and merged at the merged head`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit()
            // A hook planted in the shared config never runs for Loop's git.
            val hooks = Files.createDirectories(root.resolve("hooks"))
            val marker = root.resolve("hook-ran")
            listOf("post-merge", "prepare-commit-msg", "pre-merge-commit", "reference-transaction").forEach { name ->
                hooks.resolve(name).writeText("#!/bin/sh\necho $name >> '$marker'\n")
                Files.setPosixFilePermissions(hooks.resolve(name), PosixFilePermissions.fromString("rwxr-xr-x"))
            }
            git(project, "config", "core.hooksPath", hooks.toString())
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote = FakeRemote().apply { bases += base }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()
            val checks = Counting()

            orchestrator(
                tracker,
                remote,
                waiting,
                sink,
                workflow(checks = listOf(CheckConfig.Command("a"), CheckConfig.Command("b"))),
                checks,
            ).tick()

            val merged = git(project, "rev-parse", "refs/heads/loop/t-1")
            assertEquals("$verified $base", git(project, "log", "-1", "--format=%P", merged))
            assertEquals(2, checks.runs)
            val finished = sink.data(MergeCheckFinished.name)
            assertEquals(MergeCheck.MERGED, finished["outcome"])
            assertEquals(merged, finished["head"])
            // bl-174: the early push of M before the checks, then the merge phase's, a no op.
            assertEquals(listOf(verified to "loop/t-1", merged to "loop/t-1", merged to "loop/t-1"), remote.pushes)
            assertEquals(listOf(Triple(7L, merged, MergeMethod.Merge)), remote.merges)
            assertTrue(sink.all("verdict").all { it[MergeCheck.MARK] == "true" } && sink.all("verdict").size == 1)
            assertTrue(sink.all("check_started").all { it[MergeCheck.MARK] == "true" })
            assertEquals(listOf("id-t-1" to "done"), tracker.moves)
            assertFalse(marker.exists(), "a planted hook ran")
        }

    @Test
    fun `a replay after a refused merge pushes the merged head again and opens no second pull request`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    bases += base
                    mergeFailure = DeliveryError.Rejected("Cannot merge pull request #7: 409 the head moved")
                }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink).tick()

            val merged = git(project, "rev-parse", "refs/heads/loop/t-1")
            val fallback = waiting.records.values.single()
            assertEquals(WaitReason.Approval, fallback.reason)
            assertFalse(fallback.approved)
            assertEquals(clean(merged), fallback.data[WaitKeys.FINGERPRINT])
            assertEquals("merge", sink.all("delivery_failed").single()["step"])
            assertTrue(remote.pulls.getValue("loop/t-1").state == PullRequestState.Open, "the pull request stays open")

            // A new approval, after a restart: the replay pushes M unforced and updates the same pull request.
            waiting.records[PROJECT.value to "id-t-1"] =
                fallback.copy(
                    data =
                        fallback.data + mapOf(WaitingIssue.APPROVED_BY to "soule", WaitingIssue.APPROVED_AT to FIXED_NOW.toString()),
                )
            remote.mergeFailure = null
            orchestrator(tracker, remote, waiting, sink).tick()

            assertEquals(1, remote.opened)
            assertEquals(merged, remote.merges.single().second)
            assertEquals(listOf("id-t-1" to "done"), tracker.moves)
            assertEquals(emptyMap(), waiting.records)
        }

    @Test
    fun `a base commit on a protected path does not refute the merge check, diff_policy uses the fetched base`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit("protected/config.txt", "someone else's change\n")
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote = FakeRemote().apply { bases += base }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()
            val checks = listOf(CheckConfig.DiffPolicy(listOf("protected/**"), base = "main"))

            orchestrator(tracker, remote, waiting, sink, workflow(checks = checks), realChecks).tick()

            assertEquals("verified", sink.all("verdict").single()["verdict"], sink.events.toString())
            assertEquals(MergeCheck.MERGED, sink.data(MergeCheckFinished.name)["outcome"])
            assertEquals(1, remote.merges.size)
        }

    @Test
    fun `the merge check bases changed_line_coverage on the fetched base like diff_policy (bl-117)`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote = FakeRemote().apply { bases += base }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()
            val counting = Counting()
            val coverage = CheckConfig.ChangedLineCoverage(listOf("build/report.xml"), 80.0, base = "main")
            val checks = listOf(CheckConfig.DiffPolicy(listOf("protected/**"), base = "main"), coverage)

            orchestrator(tracker, remote, waiting, sink, workflow(checks = checks), counting).tick()

            assertEquals(listOf(coverage.copy(base = base)), counting.checks.filterIsInstance<CheckConfig.ChangedLineCoverage>())
        }

    @Test
    fun `a conflict leaves the workspace at the verified commit, comments, ends the wait and the next attempt gets the findings`() =
        runTest {
            for (trackerKind in listOf("files", "github")) {
                root.resolve("workspaces").toFile().deleteRecursively()
                project.toFile().deleteRecursively()
                Files.createDirectories(project)
                upstream = null
                val verified = verifiedWorktree()
                val base = baseCommit("work.txt", "conflicting\n")
                val tracker = FakeTracker(listOf(issue("t-1")))
                val remote = FakeRemote().apply { bases += base }
                val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
                val sink = FakeSink()
                val runner = FakeRunner()
                val orchestrator = orchestrator(tracker, remote, waiting, sink, workflow(tracker = trackerKind), runner = runner)

                orchestrator.tick()

                assertEquals(verified, git(workspace, "rev-parse", "HEAD"), trackerKind)
                assertEquals("", git(workspace, "status", "--porcelain"))
                assertEquals(MergeCheck.CONFLICT, sink.data(MergeCheckFinished.name)["outcome"])
                val comment =
                    tracker.comments
                        .last()
                        .second.text
                assertContains(comment, base)
                assertContains(comment, "refs/loop/base/main")
                assertContains(comment, "work.txt")
                assertEquals(emptyMap(), waiting.records)
                assertEquals(emptyList(), remote.merges)
                assertEquals(emptyList(), tracker.moves)

                advanceTimeBy(5_000)
                orchestrator.tick()
                testScheduler.advanceUntilIdle()

                val prompt = runner.calls.single().second
                assertContains(prompt, "git merge refs/loop/base/main")
                assertContains(prompt, base)
            }
        }

    @Test
    fun `a failing recheck keeps the merge commit, comments, ends the wait and hands the findings over`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote = FakeRemote().apply { bases += base }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()
            val runner = FakeRunner()
            val orchestrator = orchestrator(tracker, remote, waiting, sink, checks = Counting(fail = true), runner = runner)

            orchestrator.tick()

            val head = git(workspace, "rev-parse", "HEAD")
            assertEquals("$verified $base", git(workspace, "log", "-1", "--format=%P"), "the merge commit stays")
            assertEquals(MergeCheck.REFUTED, sink.data(MergeCheckFinished.name)["outcome"])
            assertEquals("refuted", sink.all("verdict").single()["verdict"])
            assertContains(
                tracker.comments
                    .last()
                    .second.text,
                "The merge commit stays on the branch",
            )
            assertEquals(emptyMap(), waiting.records)
            assertEquals(emptyList(), remote.merges)
            // bl-174: M was pushed before the checks ran, the refusal leaves the branch and the pull request at M.
            assertEquals(listOf(verified to "loop/t-1", head to "loop/t-1"), remote.pushes)
            assertEquals(head, git(project, "rev-parse", "refs/heads/loop/t-1"))
            assertEquals(head, remote.pulls.getValue("loop/t-1").headSha)
            assertEquals(PullRequestState.Open, remote.pulls.getValue("loop/t-1").state)
            assertEquals(listOf(verified, head), sink.all("branch_pushed").map { it["sha"] })
            assertTrue(sink.events.none { it.kind == "delivery_failed" })

            advanceTimeBy(5_000)
            orchestrator.tick()
            testScheduler.advanceUntilIdle()

            assertContains(runner.calls.single().second, "boom")
            assertEquals(head, git(workspace, "rev-parse", "HEAD"))
        }

    /** A merge check of t-1 whose kind runs `acceptance_commands`, on a tracker that declares its issue text trusted. */
    private suspend fun TestScope.acceptanceMergeCheck(
        issue: Issue,
        frozen: FakeFrozenCommands,
        checks: Counting,
        sink: FakeSink,
    ): FakeRemote {
        val verified = verifiedWorktree()
        val remote = FakeRemote().apply { bases += baseCommit() }
        val workflow = workflow(listOf(CheckConfig.AcceptanceCommands())).copy(trackerIssueTextTrust = IssueTextTrust.Trusted)
        orchestrator(
            FakeTracker(listOf(issue)),
            remote,
            FakeWaitingIssues(approvedWait(clean(verified))),
            sink,
            workflow = workflow,
            checks = checks,
            frozen = frozen,
        ).tick()
        return remote
    }

    @Test
    fun `m5-00 the merge check runs no acceptance command of an issue no dispatch froze a list for`() =
        runTest {
            val checks = Counting()
            val sink = FakeSink()
            val frozen = FakeFrozenCommands()

            val remote = acceptanceMergeCheck(issue("t-1", description = CRITERIA), frozen, checks, sink)

            assertEquals(0, checks.runs)
            assertEquals(emptyMap(), frozen.records, "a merge check never freezes a list")
            assertEquals(MergeCheck.REFUTED, sink.data(MergeCheckFinished.name)["outcome"])
            assertEquals(NO_FROZEN_LIST, sink.all("verdict").single()["reason"])
            assertEquals(emptyList(), remote.merges)
        }

    @Test
    fun `m5-00 the merge check runs no acceptance command of an issue now blocked for its author`() =
        runTest {
            val checks = Counting()
            val sink = FakeSink()
            val frozen =
                FakeFrozenCommands(FrozenCommands(PROJECT, "id-t-1", "t-1", AcceptanceCriteria.digest(listOf("make lint")), 1, FIXED_NOW))
            val blocked = issue("t-1", description = CRITERIA, blockedReason = "untrusted_author (CONTRIBUTOR)")

            val remote = acceptanceMergeCheck(blocked, frozen, checks, sink)

            assertEquals(0, checks.runs)
            assertEquals(MergeCheck.REFUTED, sink.data(MergeCheckFinished.name)["outcome"])
            assertEquals(
                "acceptance_commands needs an issue by a trusted author, and the issue is blocked untrusted_author (CONTRIBUTOR)",
                sink.all("verdict").single()["reason"],
            )
            assertEquals(emptyList(), remote.merges)
        }

    @Test
    fun `on the github tracker a failing recheck keeps the merge commit, comments, ends the wait and hands the findings over`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote = FakeRemote().apply { bases += base }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()
            val runner = FakeRunner()
            val orchestrator =
                orchestrator(tracker, remote, waiting, sink, workflow(tracker = "github"), checks = Counting(fail = true), runner = runner)

            orchestrator.tick()

            val head = git(workspace, "rev-parse", "HEAD")
            assertEquals("$verified $base", git(workspace, "log", "-1", "--format=%P"), "the merge commit stays")
            assertEquals(MergeCheck.REFUTED, sink.data(MergeCheckFinished.name)["outcome"])
            val comment =
                tracker.comments
                    .last()
                    .second.text
            assertContains(comment, "The merge commit stays on the branch")
            assertContains(comment, base)
            assertEquals(emptyMap(), waiting.records)
            assertEquals(emptyList(), remote.merges)
            assertEquals(emptyList(), tracker.moves)

            advanceTimeBy(5_000)
            orchestrator.tick()
            testScheduler.advanceUntilIdle()

            assertContains(runner.calls.single().second, "boom")
            assertEquals(head, git(workspace, "rev-parse", "HEAD"))
        }

    @Test
    fun `a check that dirties the tree during the recheck is restored and does not fail it`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote = FakeRemote().apply { bases += base }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()
            val checks = listOf(CheckConfig.Command("printf 'regenerated\\n' > a.txt && echo x > generated.log"))

            orchestrator(tracker, remote, waiting, sink, workflow(checks = checks), realChecks).tick()

            assertEquals(MergeCheck.MERGED, sink.data(MergeCheckFinished.name)["outcome"], sink.events.toString())
            assertEquals(1, remote.merges.size)
            assertEquals(listOf("id-t-1" to "done"), tracker.moves)
        }

    @Test
    fun `a base that keeps moving redoes the check at most 3 rounds, then delivery_failed and an unapproved approval wait`() =
        runTest {
            val verified = verifiedWorktree()
            val first = baseCommit("c1.txt", "1\n")
            val second = baseCommit("c2.txt", "2\n")
            val third = baseCommit("c3.txt", "3\n")
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    bases += listOf(first, second, third)
                    tip = { "f".repeat(40) }
                }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink).tick()

            assertEquals(listOf(first, second, third), remote.fetched)
            assertEquals(listOf("1", "2", "3"), sink.all(MergeCheckStarted.name).map { it["round"] })
            assertEquals(emptyList(), remote.merges)
            val failed = sink.all("delivery_failed").single()
            assertEquals("merge", failed["step"])
            assertContains(failed["reason"].orEmpty(), "moved during 3 merge checks")
            val fallback = waiting.records.values.single()
            assertEquals(WaitReason.Approval, fallback.reason)
            assertFalse(fallback.approved)
            assertEquals(clean(git(project, "rev-parse", "loop/t-1")), fallback.data[WaitKeys.FINGERPRINT])
            assertEquals(emptyList(), tracker.moves)
        }

    @Test
    fun `a base move only in recheck_skip_paths merges with no new round and records merge_round_skipped (bl-176)`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit()
            val moved = baseCommit(".loop/issues/t-9.md", "state: done\n")
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    bases += listOf(base, moved)
                    tip = { moved }
                }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink, workflow(skipPaths = listOf(".loop/issues/**"))).tick()

            val merged = git(project, "rev-parse", "refs/heads/loop/t-1")
            assertEquals("$verified $base", git(project, "log", "-1", "--format=%P", merged))
            assertEquals(listOf(base, moved), remote.fetched, "the new tip is fetched host side")
            assertEquals(listOf("1"), sink.all(MergeCheckStarted.name).map { it["round"] })
            assertEquals(
                mapOf("base_sha" to base, "tip" to moved, "files" to ".loop/issues/t-9.md"),
                sink.data(MergeRoundSkipped.name).filterKeys { it in setOf("base_sha", "tip", "files") },
            )
            assertEquals(listOf(Triple(7L, merged, MergeMethod.Merge)), remote.merges)
            assertEquals(listOf("id-t-1" to "done"), tracker.moves)
        }

    @Test
    fun `a base move in recheck_skip_paths that the pull request also changed starts a new round (bl-176)`() =
        runTest {
            verifiedWorktree()
            val verified = commit(workspace, ".loop/issues/t-1.md", "state: review\n")
            val base = baseCommit()
            val moved = baseCommit(".loop/issues/t-1.md", "state: review\n")
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    bases += listOf(base, moved)
                    tip = { moved }
                }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink, workflow(skipPaths = listOf(".loop/issues/**"))).tick()

            assertEquals(listOf("1", "2"), sink.all(MergeCheckStarted.name).map { it["round"] })
            assertEquals(moved, sink.all(MergeCheckStarted.name).last()[Delivery.BASE_SHA])
            assertTrue(sink.all(MergeRoundSkipped.name).isEmpty())
            val merged = git(project, "rev-parse", "refs/heads/loop/t-1")
            assertEquals(listOf(Triple(7L, merged, MergeMethod.Merge)), remote.merges)
        }

    @Test
    fun `a tip that does not descend from the checked base starts a new round, even in recheck_skip_paths (bl-176)`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit()
            git(project, "checkout", "-q", "-B", "rewritten", "main")
            val moved = commit(project, ".loop/issues/t-9.md", "state: done\n")
            git(project, "checkout", "-q", "main")
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    bases += listOf(base, moved)
                    tip = { moved }
                }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink, workflow(skipPaths = listOf(".loop/issues/**"))).tick()

            assertEquals(listOf("1", "2"), sink.all(MergeCheckStarted.name).map { it["round"] })
            assertTrue(sink.all(MergeRoundSkipped.name).isEmpty())
            assertEquals(1, remote.merges.size)
        }

    @Test
    fun `a base move outside recheck_skip_paths starts a new round (bl-176)`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit()
            baseCommit(".loop/issues/t-9.md", "state: done\n")
            val moved = baseCommit("src/Main.kt", "fun main() {}\n")
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    bases += listOf(base, moved)
                    tip = { moved }
                }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink, workflow(skipPaths = listOf(".loop/issues/**"))).tick()

            assertEquals(listOf("1", "2"), sink.all(MergeCheckStarted.name).map { it["round"] })
            assertTrue(sink.all(MergeRoundSkipped.name).isEmpty())
            assertEquals(1, remote.merges.size)
        }

    @Test
    fun `a 403, 405 or 409 on the merge records delivery_failed and leaves the pull request open`() =
        runTest {
            for (status in listOf(403, 405, 409)) {
                root.resolve("workspaces").toFile().deleteRecursively()
                project.toFile().deleteRecursively()
                Files.createDirectories(project)
                upstream = null
                val verified = verifiedWorktree()
                val tracker = FakeTracker(listOf(issue("t-1")))
                val remote =
                    FakeRemote().apply {
                        bases += git(project, "rev-parse", "main")
                        mergeFailure = DeliveryError.Rejected("Cannot merge pull request #7 on acme/widgets: $status")
                    }
                val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
                val sink = FakeSink()

                orchestrator(tracker, remote, waiting, sink).tick()

                assertContains(sink.all("delivery_failed").single()["reason"].orEmpty(), "$status")
                assertEquals(PullRequestState.Open, remote.pulls.getValue("loop/t-1").state)
                val fallback = waiting.records.values.single()
                assertEquals(WaitReason.Approval, fallback.reason, "$status")
                assertFalse(fallback.approved)
                assertNull(fallback.data[WaitKeys.PHASE])
                assertContains(
                    tracker.comments
                        .last()
                        .second.text,
                    "waits for a new approval",
                )
                assertEquals(emptyList(), tracker.moves)
            }
        }

    @Test
    fun `no token reaches an event, a comment or the wait, whatever a failure says`() =
        runTest {
            val verified = verifiedWorktree()
            val token = "ghp_" + "Ab3".repeat(12)
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    bases += git(project, "rev-parse", "main")
                    mergeFailure = DeliveryError.Rejected("Cannot merge pull request #7 with $token: 403")
                }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink).tick()

            val everything =
                sink.events.joinToString("\n") { "${it.kind} ${it.data}" } +
                    tracker.comments.joinToString("\n") { it.second.text } +
                    waiting.records.values.joinToString("\n") { it.data.toString() }
            assertContains(everything, "delivery_failed")
            assertFalse(token in everything, everything)
        }

    @Test
    fun `a network error on the merge keeps the merge wait for the next tick`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    bases += git(project, "rev-parse", "main")
                    mergeFailure = DeliveryError.Unavailable("502 bad gateway")
                }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink).tick()

            val wait = waiting.records.values.single()
            assertEquals(WaitReason.Merge, wait.reason)
            assertEquals("merge", wait.data[WaitKeys.PHASE])
            assertTrue(sink.events.none { it.kind == "delivery_failed" })

            remote.mergeFailure = null
            orchestrator(tracker, remote, waiting, sink).tick()

            assertEquals(1, remote.merges.size)
            assertEquals(listOf("id-t-1" to "done"), tracker.moves)
        }

    @Test
    fun `a restart in the check phase resumes without a second pull request or a lost approval`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    bases += base
                    pulls["loop/t-1"] = PullRequest(7, "https://github.com/acme/widgets/pull/7", created = false, headSha = verified)
                }
            val waiting = FakeWaitingIssues(mergeWait(clean(verified)))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink).tick()

            assertEquals(0, remote.opened)
            assertEquals(1, remote.merges.size)
            assertEquals("soule", sink.all("issue_moved").single()["approved_by"])
        }

    @Test
    fun `a restart in the merge phase merges once from the stored merged head`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit()
            git(workspace, "merge", "-q", "--no-ff", "--no-edit", base)
            val merged = git(workspace, "rev-parse", "HEAD")
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    lastBase = base
                    pulls["loop/t-1"] = PullRequest(7, "https://github.com/acme/widgets/pull/7", created = false, headSha = verified)
                }
            val extra =
                mapOf(
                    WaitKeys.PHASE to "merge",
                    WaitKeys.BASE_SHA to base,
                    WaitKeys.MERGED_HEAD to merged,
                    WaitKeys.FINGERPRINT to clean(merged),
                    WaitKeys.VERIFIED_FINGERPRINT to clean(verified),
                )
            val waiting = FakeWaitingIssues(mergeWait(clean(verified), extra))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink).tick()

            assertEquals(emptyList(), remote.fetched, "no second merge check")
            assertEquals(listOf(merged to "loop/t-1"), remote.pushes)
            assertEquals(listOf(Triple(7L, merged, MergeMethod.Merge)), remote.merges)
            assertEquals(listOf("id-t-1" to "done"), tracker.moves)
        }

    @Test
    fun `a pull request already merged at the stored head goes straight to the move`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    pulls["loop/t-1"] =
                        PullRequest(
                            7,
                            "https://github.com/acme/widgets/pull/7",
                            created = false,
                            state = PullRequestState.Merged,
                            headSha = verified,
                        )
                }
            // bl-181: Loop called the merge before a stop, so the merge found is its own.
            val extra = mapOf(WaitKeys.PHASE to "merge", WaitKeys.MERGED_HEAD to verified, MERGE_CALLED to "true")
            val waiting = FakeWaitingIssues(mergeWait(clean(verified), extra))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink).tick()

            assertEquals(emptyList(), remote.fetched)
            assertEquals(emptyList(), remote.merges)
            assertEquals(listOf("id-t-1" to "done"), tracker.moves)
            assertTrue(sink.events.none { it.kind == "human_touch" })
            assertEquals(emptyMap(), waiting.records)
        }

    @Test
    fun `an issue already closed by Closes n is no error and records no human touch`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1", state = "closed"))).apply { filterByStates = true }
            val remote =
                FakeRemote().apply {
                    pulls["loop/t-1"] =
                        PullRequest(
                            7,
                            "https://github.com/acme/widgets/pull/7",
                            created = false,
                            state = PullRequestState.Merged,
                            headSha = verified,
                        )
                }
            val extra = mapOf(WaitKeys.PHASE to "merge", WaitKeys.MERGED_HEAD to verified, MERGE_CALLED to "true")
            val waiting = FakeWaitingIssues(mergeWait(clean(verified), extra))
            val sink = FakeSink()
            val workflow = workflow(tracker = "github").let { it.copy(terminalStates = listOf("closed")) }

            orchestrator(tracker, remote, waiting, sink, workflow).tick()

            assertEquals(emptyMap(), waiting.records)
            assertTrue(sink.events.none { it.kind == "human_touch" })
            assertTrue(sink.events.none { it.kind == "delivery_failed" })
            assertFalse(workspace.exists())
        }

    @Test
    fun `a pull request merged by a human at the stored head gives the move and a human touch`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    pulls["loop/t-1"] =
                        PullRequest(
                            7,
                            "https://github.com/acme/widgets/pull/7",
                            created = false,
                            state = PullRequestState.Merged,
                            headSha = verified,
                        )
                }
            val waiting = FakeWaitingIssues(mergeWait(clean(verified)))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink).tick()

            assertEquals(listOf("id-t-1" to "done"), tracker.moves)
            assertEquals(MergeCheck.HUMAN_MERGE, sink.data("human_touch")["touch"])
        }

    @Test
    fun `an issue a human moved out of the active states ends the merge wait with a human touch`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1", state = "canceled"))).apply { filterByStates = true }
            val remote =
                FakeRemote().apply {
                    pulls["loop/t-1"] = PullRequest(7, "https://github.com/acme/widgets/pull/7", created = false, headSha = verified)
                }
            val waiting = FakeWaitingIssues(mergeWait(clean(verified)))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink).tick()

            assertEquals(emptyMap(), waiting.records)
            assertEquals("move", sink.data("human_touch")["touch"])
            assertEquals("true", sink.data("human_touch")["released"], "Loop-499: Loop lets go of the issue, which ends its host approvals")
            assertEquals(emptyList(), tracker.moves)
        }

    @Test
    fun `bl-174, the merge commit is stored as candidate_head and pushed unforced before the checks run`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote = FakeRemote().apply { bases += base }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()
            var pushedBeforeChecks: List<String>? = null
            var storedBeforeChecks: Map<String, String>? = null
            val checks =
                CheckRunner { _, _, _ ->
                    pushedBeforeChecks = remote.pushes.map { it.first }
                    storedBeforeChecks =
                        waiting.records.values
                            .single()
                            .data
                    CheckResult(0, timedOut = false, durationMs = 5)
                }

            orchestrator(tracker, remote, waiting, sink, checks = checks).tick()

            val merged = git(project, "rev-parse", "refs/heads/loop/t-1")
            assertEquals(listOf(verified, merged), pushedBeforeChecks, "the delivery push, then M before the checks")
            assertEquals(merged, storedBeforeChecks?.get(WaitKeys.CANDIDATE_HEAD))
            assertEquals(WaitKeys.PHASE_CHECK, storedBeforeChecks?.get(WaitKeys.PHASE), "nothing else changes in phase check")
            assertEquals(listOf(verified, merged), sink.all("branch_pushed").map { it["sha"] }, "no second branch_pushed for M")
            assertEquals(listOf(verified, merged, merged), remote.pushes.map { it.first }, "the merge phase push is a no op")
            assertEquals(listOf(Triple(7L, merged, MergeMethod.Merge)), remote.merges)
            assertEquals(listOf("id-t-1" to "done"), tracker.moves)
        }

    @Test
    fun `bl-174, an early push that fails is not fatal, the check goes on and the merge phase pushes as before`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote = FakeRemote().apply { bases += base }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()
            // The first push of a commit other than V, the early push of M, is refused, even for good.
            val failing =
                object : DeliveryExecutor by remote {
                    var failed = 0

                    override suspend fun push(
                        sha: String,
                        branch: String,
                    ): Result<Unit> {
                        if (sha != verified && failed == 0) {
                            failed++
                            return Result.failure(DeliveryError.Rejected("the push was refused"))
                        }
                        return remote.push(sha, branch)
                    }
                }

            orchestrator(tracker, failing, waiting, sink).tick()

            val merged = git(project, "rev-parse", "refs/heads/loop/t-1")
            assertEquals(1, failing.failed)
            assertTrue(sink.events.none { it.kind == "delivery_failed" }, sink.events.toString())
            assertEquals(MergeCheck.MERGED, sink.data(MergeCheckFinished.name)["outcome"])
            assertEquals(listOf(verified, merged), sink.all("branch_pushed").map { it["sha"] }, "recorded once, by the merge phase")
            assertEquals(listOf(Triple(7L, merged, MergeMethod.Merge)), remote.merges)
        }

    @Test
    fun `bl-174, a restart between the early push and the end of the check resumes on M with no second merge commit`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    bases += base
                    pulls["loop/t-1"] = PullRequest(7, "https://github.com/acme/widgets/pull/7", created = false, headSha = verified)
                }
            val waiting = FakeWaitingIssues(mergeWait(clean(verified)))
            val sink = FakeSink()
            val entered = CompletableDeferred<Unit>()
            val stuck =
                CheckRunner { _, _, _ ->
                    entered.complete(Unit)
                    awaitCancellation()
                }

            // A stop while the recheck runs, after the merge commit was made and pushed.
            val first = launch { orchestrator(tracker, remote, waiting, sink, checks = stuck).tick() }
            entered.await()
            first.cancel()
            first.join()

            val merged = git(workspace, "rev-parse", "HEAD")
            assertEquals("$verified $base", git(workspace, "log", "-1", "--format=%P"))
            assertEquals(listOf(merged to "loop/t-1"), remote.pushes, "M was pushed before the checks")
            val stopped = waiting.records.values.single()
            assertEquals(WaitKeys.PHASE_CHECK, stopped.data[WaitKeys.PHASE])
            assertEquals(merged, stopped.data[WaitKeys.CANDIDATE_HEAD])

            val checks = Counting()
            orchestrator(tracker, remote, waiting, sink, checks = checks).tick()

            assertTrue(sink.events.none { it.kind == "delivery_failed" }, sink.events.toString())
            assertEquals(1, remote.fetchCalls, "the resumed check fetches nothing")
            assertEquals(listOf(null, "true"), sink.all(MergeCheckStarted.name).map { it["resumed"] })
            assertEquals(1, checks.runs, "the merged result is rechecked")
            assertEquals(merged, git(project, "rev-parse", "refs/heads/loop/t-1"), "no second merge commit")
            assertEquals("$verified $base", git(project, "log", "-1", "--format=%P", merged))
            assertEquals(listOf(merged), sink.all("branch_pushed").map { it["sha"] }, "one branch_pushed for M across the restart")
            assertEquals(listOf(Triple(7L, merged, MergeMethod.Merge)), remote.merges)
            assertEquals(listOf("id-t-1" to "done"), tracker.moves)
        }

    @Test
    fun `bl-174, a pull request a human merged at candidate_head during phase check is delivered with a human touch`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit()
            git(workspace, "merge", "-q", "--no-ff", "--no-edit", base)
            val merged = git(workspace, "rev-parse", "HEAD")
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    pulls["loop/t-1"] =
                        PullRequest(
                            7,
                            "https://github.com/acme/widgets/pull/7",
                            created = false,
                            state = PullRequestState.Merged,
                            headSha = merged,
                        )
                }
            val extra = mapOf(WaitKeys.BASE_SHA to base, WaitKeys.CANDIDATE_HEAD to merged)
            val waiting = FakeWaitingIssues(mergeWait(clean(verified), extra))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink).tick()

            assertTrue(sink.events.none { it.kind == "delivery_failed" }, sink.events.toString())
            assertEquals(emptyList(), remote.fetched, "no merge check runs")
            assertEquals(emptyList(), remote.merges)
            assertEquals(listOf("id-t-1" to "done"), tracker.moves)
            assertEquals(MergeCheck.HUMAN_MERGE, sink.data("human_touch")["touch"])
            assertEquals(emptyMap(), waiting.records)
        }

    @Test
    fun `bl-174, a merge wait whose issue left the active states after a human merge at candidate_head is delivered with a human touch`() =
        runTest {
            val verified = verifiedWorktree()
            val merged = "abcdef0123456789abcdef0123456789abcdef01"
            val tracker = FakeTracker(listOf(issue("t-1", state = "closed"))).apply { filterByStates = true }
            val remote =
                FakeRemote().apply {
                    pulls["loop/t-1"] =
                        PullRequest(
                            7,
                            "https://github.com/acme/widgets/pull/7",
                            created = false,
                            state = PullRequestState.Merged,
                            headSha = merged,
                        )
                }
            val waiting = FakeWaitingIssues(mergeWait(clean(verified), mapOf(WaitKeys.CANDIDATE_HEAD to merged)))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink).tick()

            assertEquals(emptyMap(), waiting.records)
            assertEquals(listOf(MergeCheck.HUMAN_MERGE), sink.all("human_touch").map { it["touch"] })
            assertEquals(listOf("id-t-1" to "done"), tracker.moves)
        }

    @Test
    fun `bl-181, a failed early push records branch_push_failed and the check goes on`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote = FakeRemote().apply { bases += base }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()
            val failing =
                object : DeliveryExecutor by remote {
                    var failed = 0

                    override suspend fun push(
                        sha: String,
                        branch: String,
                    ): Result<Unit> {
                        if (sha != verified && failed == 0) {
                            failed++
                            return Result.failure(DeliveryError.Rejected("the push was refused"))
                        }
                        return remote.push(sha, branch)
                    }
                }

            orchestrator(tracker, failing, waiting, sink).tick()

            val merged = git(project, "rev-parse", "refs/heads/loop/t-1")
            val failed = sink.data(BRANCH_PUSH_FAILED)
            assertEquals("t-1", failed["issue"])
            assertEquals(merged, failed["head"])
            assertEquals("true", failed["early"])
            assertContains(failed["reason"].orEmpty(), "the push was refused")
            assertEquals(listOf(Triple(7L, merged, MergeMethod.Merge)), remote.merges, "the check and the merge go on")
            assertTrue(sink.events.none { it.kind == "delivery_failed" }, sink.events.toString())
        }

    @Test
    fun `bl-181, a pull request a human merged in phase merge before Loop's merge call records a human touch`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    pulls["loop/t-1"] =
                        PullRequest(
                            7,
                            "https://github.com/acme/widgets/pull/7",
                            created = false,
                            state = PullRequestState.Merged,
                            headSha = verified,
                        )
                }
            val extra = mapOf(WaitKeys.PHASE to "merge", WaitKeys.MERGED_HEAD to verified)
            val waiting = FakeWaitingIssues(mergeWait(clean(verified), extra))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink).tick()

            assertEquals(emptyList(), remote.merges)
            assertEquals(listOf("id-t-1" to "done"), tracker.moves)
            assertEquals(listOf(MergeCheck.HUMAN_MERGE), sink.all("human_touch").map { it["touch"] })
            assertEquals(emptyMap(), waiting.records)
        }

    @Test
    fun `bl-181, Loop's own merge records no human touch, even when a later tick finds it after a failed move`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1"))).apply { moveFailure = TrackerError.Status(503, "unavailable") }
            val remote =
                FakeRemote().apply {
                    lastBase = git(project, "rev-parse", "main")
                    pulls["loop/t-1"] = PullRequest(7, "https://github.com/acme/widgets/pull/7", created = false, headSha = verified)
                }
            val extra =
                mapOf(
                    WaitKeys.PHASE to "merge",
                    WaitKeys.BASE_SHA to git(project, "rev-parse", "main"),
                    WaitKeys.MERGED_HEAD to verified,
                    WaitKeys.VERIFIED_FINGERPRINT to clean(verified),
                )
            val waiting = FakeWaitingIssues(mergeWait(clean(verified), extra))
            val sink = FakeSink()
            val orchestrator = orchestrator(tracker, remote, waiting, sink)

            orchestrator.tick()

            assertEquals(listOf(Triple(7L, verified, MergeMethod.Merge)), remote.merges)
            assertEquals(
                "true",
                waiting.records.values
                    .single()
                    .data[MERGE_CALLED],
                "stored before the merge call",
            )

            tracker.moveFailure = null
            advanceTimeBy(5_000)
            orchestrator.tick()
            testScheduler.advanceUntilIdle()

            assertEquals(listOf(Triple(7L, verified, MergeMethod.Merge)), remote.merges, "no second merge")
            assertEquals(listOf("id-t-1" to "done"), tracker.moves)
            assertTrue(sink.events.none { it.kind == "human_touch" }, sink.events.toString())
            assertEquals(emptyMap(), waiting.records)
        }

    @Test
    fun `bl-181, a pull request a human merged before a refuted recheck ends the wait as merged and is not dispatched again`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote = FakeRemote().apply { bases += base }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()
            val runner = FakeRunner()
            // A human merges the pull request, at M pushed early, while the recheck runs, and the recheck then fails.
            val checks =
                CheckRunner { _, _, _ ->
                    remote.pulls["loop/t-1"] = remote.pulls.getValue("loop/t-1").copy(state = PullRequestState.Merged)
                    CheckResult(1, timedOut = false, durationMs = 5, output = "boom\n")
                }
            val orchestrator = orchestrator(tracker, remote, waiting, sink, checks = checks, runner = runner)

            orchestrator.tick()

            assertEquals(MergeCheck.REFUTED, sink.data(MergeCheckFinished.name)["outcome"])
            assertEquals(emptyList(), remote.merges)
            assertEquals(listOf("id-t-1" to "done"), tracker.moves)
            assertEquals(listOf(MergeCheck.HUMAN_MERGE), sink.all("human_touch").map { it["touch"] })
            assertTrue(tracker.comments.none { it.second.text.contains("The merge commit stays on the branch") }, "no refusal comment")
            assertTrue(sink.events.none { it.kind == "delivery_failed" }, sink.events.toString())
            assertEquals(emptyMap(), waiting.records)

            advanceTimeBy(5_000)
            orchestrator.tick()
            testScheduler.advanceUntilIdle()

            assertEquals(emptyList(), runner.calls, "the issue is not dispatched again")
        }

    @Test
    fun `one merge check at a time per project, holding an agent slot`() =
        runTest {
            verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1"), issue("t-2"), issue("t-3")))
            val gate = CompletableDeferred<Unit>()
            val remote =
                FakeRemote().apply {
                    fetchGate = gate
                    pulls["loop/t-1"] = PullRequest(7, "https://github.com/acme/widgets/pull/7", created = false)
                    pulls["loop/t-2"] = PullRequest(8, "https://github.com/acme/widgets/pull/8", created = false)
                }
            val waiting = FakeWaitingIssues(mergeWait(clean("1".repeat(40))), mergeWait(clean("2".repeat(40)), identifier = "t-2"))
            val sink = FakeSink()
            val runner = FakeRunner()
            val orchestrator = orchestrator(tracker, remote, waiting, sink, workflow(maxAgents = 1), runner = runner)

            val loop = launch { orchestrator.runUntilCancelled() }
            runCurrent()

            // The merge check of one issue holds the only slot: t-3 waits, t-2's check waits, and the loop goes on polling.
            assertEquals(0, runner.calls.size)
            advanceTimeBy(3_000)
            runCurrent()
            assertTrue(tracker.requestedStates.size >= 2, "the poll goes on while the merge check runs")
            assertEquals(0, runner.calls.size)
            assertTrue(sink.events.any { it.kind == "candidate_skipped" && it.issueIdentifier == "t-3" })
            assertTrue(sink.events.none { it.kind == BaseFetched.name })
            assertTrue(sink.events.none { it.kind == "delivery_failed" })
            assertEquals(1, remote.fetchCalls, "one merge check runs")
            assertEquals(listOf(WaitReason.Merge, WaitReason.Merge), waiting.records.values.map { it.reason })
            loop.cancel()
        }

    @Test
    fun `with free slots an attempt runs beside the one merge check, a second merge check still waits`() =
        runTest {
            verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1"), issue("t-2"), issue("t-3")))
            val gate = CompletableDeferred<Unit>()
            val remote =
                FakeRemote().apply {
                    fetchGate = gate
                    pulls["loop/t-1"] = PullRequest(7, "https://github.com/acme/widgets/pull/7", created = false)
                    pulls["loop/t-2"] = PullRequest(8, "https://github.com/acme/widgets/pull/8", created = false)
                }
            val waiting = FakeWaitingIssues(mergeWait(clean("1".repeat(40))), mergeWait(clean("2".repeat(40)), identifier = "t-2"))
            val runner = FakeRunner()
            val sink = FakeSink()
            val orchestrator = orchestrator(tracker, remote, waiting, sink, workflow(maxAgents = 3), runner = runner)

            val loop = launch { orchestrator.runUntilCancelled() }
            advanceTimeBy(3_000)
            runCurrent()

            // Each attempt of t-3 fetches the base before its hooks and records it (bl-59); the held merge check does not.
            val fetchKinds = setOf(BaseFetched.name, "base_fetch_failed")
            val attemptFetches = sink.events.count { it.kind in fetchKinds && it.issueIdentifier == "t-3" }
            assertTrue(attemptFetches >= 1, sink.events.toString())
            assertEquals(1, remote.fetchCalls - attemptFetches, "one merge check runs")
            assertEquals(listOf("t-3"), runner.calls.map { it.first.issue.identifier }.distinct())
            loop.cancel()
        }

    /** One tick and every background job it started, after [after] milliseconds of the test clock. */
    private suspend fun TestScope.tick(
        orchestrator: Orchestrator,
        after: Long = 0,
    ) {
        if (after > 0) advanceTimeBy(after)
        orchestrator.tick()
        testScheduler.runCurrent()
    }

    /** The identifiers of the merge check rounds that started, in order. */
    private fun FakeSink.checksStarted(): List<String?> = events.filter { it.kind == MergeCheckStarted.name }.map { it.issueIdentifier }

    /** A remote at `main` that moves the base on each merge, with the open pull requests 7 of `loop/t-1` and 8 of `loop/t-2`. */
    private fun queueRemote(): FakeRemote =
        FakeRemote().apply {
            bases += git(project, "rev-parse", "main")
            baseOnMerge = true
            pulls["loop/t-1"] = PullRequest(7, "https://github.com/acme/widgets/pull/7", created = false)
            pulls["loop/t-2"] = PullRequest(8, "https://github.com/acme/widgets/pull/8", created = false)
        }

    @Test
    fun `two approved deliveries go one at a time, the second starts its merge check only after the first merged, one round each`() =
        runTest {
            val first = verifiedWorktree()
            val second = secondWorktree()
            val main = git(project, "rev-parse", "main")
            val tracker = FakeTracker(listOf(issue("t-1"), issue("t-2")))
            val remote = queueRemote()
            val waiting =
                FakeWaitingIssues(
                    mergeWait(clean(first)),
                    mergeWait(clean(second), identifier = "t-2", number = 8, since = FIXED_NOW + 1.seconds),
                )
            val sink = FakeSink()
            val orchestrator = orchestrator(tracker, remote, waiting, sink, workflow(ci = CiMode.Actions))

            tick(orchestrator)
            tick(orchestrator, after = 1_000)

            // t-1 waits for its CI: t-2 stays in phase check and does nothing.
            assertEquals(listOf<String?>("t-1"), sink.checksStarted())
            assertEquals("check", waiting.records.getValue(PROJECT.value to "id-t-2").data[WaitKeys.PHASE])

            tick(orchestrator, after = 30_000)
            assertEquals(listOf(7L), remote.merges.map { it.first })
            tick(orchestrator, after = 1_000)
            tick(orchestrator, after = 30_000)

            assertEquals(listOf<String?>("t-1", "t-2"), sink.checksStarted())
            assertEquals(listOf("1", "1"), sink.all(MergeCheckStarted.name).map { it["round"] })
            assertEquals(listOf(main, first), remote.fetched, "t-2 checks against the base t-1's merge made")
            val secondHead = git(project, "rev-parse", "loop/t-2")
            assertEquals(listOf(7L to first, 8L to secondHead), remote.merges.map { it.first to it.second })
            val merged = sink.events.indexOfFirst { it.kind == PullRequestMerged.name && it.issueIdentifier == "t-1" }
            val started = sink.events.indexOfFirst { it.kind == MergeCheckStarted.name && it.issueIdentifier == "t-2" }
            assertTrue(merged in 0 until started, "t-2's merge check starts after t-1 merged")
            assertEquals(emptyMap(), waiting.records)
        }

    @Test
    fun `a head that falls back lets the next one start, and its new approval goes behind it`() =
        runTest {
            val first = verifiedWorktree()
            val second = secondWorktree()
            val tracker = FakeTracker(listOf(issue("t-1"), issue("t-2")))
            val remote =
                queueRemote().apply {
                    mergeFailures +=
                        DeliveryError.Rejected(
                            "Cannot merge pull request #7 on acme/widgets: 405",
                        )
                }
            val waiting =
                FakeWaitingIssues(
                    mergeWait(clean(first)),
                    mergeWait(clean(second), identifier = "t-2", number = 8, since = FIXED_NOW + 1.seconds),
                )
            val sink = FakeSink()
            val orchestrator = orchestrator(tracker, remote, waiting, sink, workflow(ci = CiMode.Actions))

            tick(orchestrator)
            tick(orchestrator, after = 30_000)
            val fallback = waiting.records.getValue(PROJECT.value to "id-t-1")
            assertEquals(WaitReason.Approval, fallback.reason)
            assertEquals(listOf<String?>("t-1"), sink.checksStarted())

            tick(orchestrator, after = 1_000)
            assertEquals(listOf<String?>("t-1", "t-2"), sink.checksStarted(), "the next one starts once the head fell back")

            // A new approval of t-1 starts a new merge wait, at the back of the queue.
            waiting.records[PROJECT.value to "id-t-1"] =
                fallback.copy(
                    data =
                        fallback.data + mapOf(WaitingIssue.APPROVED_BY to "soule", WaitingIssue.APPROVED_AT to FIXED_NOW.toString()),
                )
            tick(orchestrator, after = 1_000)
            val requeued = waiting.records.getValue(PROJECT.value to "id-t-1")
            assertEquals(WaitReason.Merge, requeued.reason)
            assertEquals("check", requeued.data[WaitKeys.PHASE])
            assertTrue(requeued.since > waiting.records.getValue(PROJECT.value to "id-t-2").since)
            assertEquals(listOf<String?>("t-1", "t-2"), sink.checksStarted())

            tick(orchestrator, after = 30_000)
            assertEquals(listOf(8L), remote.merges.map { it.first })
            tick(orchestrator, after = 1_000)

            assertEquals(listOf<String?>("t-1", "t-2", "t-1"), sink.checksStarted())
            assertEquals(listOf("1", "1", "1"), sink.all(MergeCheckStarted.name).map { it["round"] })
        }

    @Test
    fun `merge waits with the same since go in issue id order, whatever the store's order`() =
        runTest {
            val first = verifiedWorktree()
            val second = secondWorktree()
            val tracker = FakeTracker(listOf(issue("t-1"), issue("t-2")))
            val remote = queueRemote()
            val waiting =
                FakeWaitingIssues(
                    mergeWait(clean(second), identifier = "t-2", number = 8),
                    mergeWait(clean(first)),
                )
            val sink = FakeSink()
            val orchestrator = orchestrator(tracker, remote, waiting, sink)

            tick(orchestrator)

            assertEquals(listOf<String?>("t-1"), sink.checksStarted())
            assertEquals(listOf(7L), remote.merges.map { it.first })

            tick(orchestrator, after = 1_000)

            assertEquals(listOf<String?>("t-1", "t-2"), sink.checksStarted())
            assertEquals(listOf(7L, 8L), remote.merges.map { it.first })
        }

    @Test
    fun `an older merge wait goes first, whatever its issue id`() =
        runTest {
            val first = verifiedWorktree()
            val second = secondWorktree()
            val tracker = FakeTracker(listOf(issue("t-1"), issue("t-2")))
            val remote = queueRemote()
            val waiting =
                FakeWaitingIssues(
                    mergeWait(clean(first)),
                    mergeWait(clean(second), identifier = "t-2", number = 8, since = FIXED_NOW - 1.seconds),
                )
            val sink = FakeSink()

            tick(orchestrator(tracker, remote, waiting, sink))

            assertEquals(listOf<String?>("t-2"), sink.checksStarted())
            assertEquals(listOf(8L), remote.merges.map { it.first })
        }

    /**
     * bl-178: t-1 at the head of the queue under `ci: actions`, so it holds the queue in its CI wait after its merge
     * check fetched [base], and t-2 queued behind it with the open pull requests 7 and 8.
     */
    private fun earlyRemote(base: String): FakeRemote =
        FakeRemote().apply {
            bases += base
            pulls["loop/t-1"] = PullRequest(7, "https://github.com/acme/widgets/pull/7", created = false)
            pulls["loop/t-2"] = PullRequest(8, "https://github.com/acme/widgets/pull/8", created = false)
        }

    /** The queue of t-1 at the head and t-2 behind it, t-2 at [secondFingerprint]. */
    private fun earlyQueue(
        first: String,
        secondFingerprint: String,
    ): FakeWaitingIssues =
        FakeWaitingIssues(
            mergeWait(clean(first)),
            mergeWait(secondFingerprint, identifier = "t-2", number = 8, since = FIXED_NOW + 1.seconds),
        )

    /** The warn lines of a failed early conflict check (bl-178). */
    private fun List<String>.earlyCheckFailures(): List<String> = filter { "level=warn" in it && "early conflict check" in it }

    @Test
    fun `bl-178, a queued merge wait that conflicts with the base goes back to its agent with the conflict comment before its turn`() =
        runTest {
            val first = verifiedWorktree()
            val second = secondWorktree()
            val base = baseCommit("work2.txt", "conflicting\n")
            val tracker = FakeTracker(listOf(issue("t-1"), issue("t-2")))
            val remote = earlyRemote(base)
            val waiting = earlyQueue(first, clean(second))
            val sink = FakeSink()
            val runner = FakeRunner()
            val orchestrator = orchestrator(tracker, remote, waiting, sink, workflow(ci = CiMode.Actions), runner = runner)

            tick(orchestrator)
            tick(orchestrator, after = 1_000)

            assertEquals(listOf<String?>("t-1"), sink.checksStarted(), "t-2 never ran a merge check")
            assertEquals(mapOf("issue" to "t-2", "base" to base, "paths" to "work2.txt"), sink.data("merge_conflict_early"))
            assertEquals("t-2", sink.events.single { it.kind == "merge_conflict_early" }.issueIdentifier)
            assertNull(waiting.records[PROJECT.value to "id-t-2"], "the wait of t-2 ended, it left the queue")
            assertEquals(WaitReason.Merge, waiting.records.getValue(PROJECT.value to "id-t-1").reason, "the head is untouched")
            val comment =
                tracker.comments
                    .single { it.first == "id-t-2" }
                    .second.text
            assertContains(comment, "pull request #8")
            assertContains(comment, base)
            assertContains(comment, "work2.txt")
            assertContains(comment, "refs/loop/base/main")
            assertEquals(second, git(secondWorkspace, "rev-parse", "HEAD"), "the workspace of t-2 is untouched")
            assertEquals("", git(secondWorkspace, "status", "--porcelain"))
            assertEquals(emptyList(), remote.merges)

            advanceTimeBy(5_000)
            orchestrator.tick()
            testScheduler.advanceUntilIdle()

            val prompt = runner.calls.first { it.first.issue.identifier == "t-2" }.second
            assertContains(prompt, "git merge refs/loop/base/main")
            assertContains(prompt, base)
            assertContains(prompt, "work2.txt")
        }

    @Test
    fun `bl-178, a queued merge wait that merges cleanly with the fetched base stays queued`() =
        runTest {
            val first = verifiedWorktree()
            val second = secondWorktree()
            val base = baseCommit("c.txt", "base\n")
            val tracker = FakeTracker(listOf(issue("t-1"), issue("t-2")))
            val remote = earlyRemote(base)
            val waiting = earlyQueue(first, clean(second))
            val sink = FakeSink()
            val logLines = mutableListOf<String>()
            val orchestrator = orchestrator(tracker, remote, waiting, sink, workflow(ci = CiMode.Actions), logLines = logLines)

            tick(orchestrator)
            tick(orchestrator, after = 1_000)
            tick(orchestrator, after = 1_000)

            assertEquals(emptyList(), sink.all("merge_conflict_early"))
            assertEquals(emptyList(), logLines.earlyCheckFailures())
            val queued = waiting.records.getValue(PROJECT.value to "id-t-2")
            assertEquals(WaitReason.Merge, queued.reason)
            assertEquals("check", queued.data[WaitKeys.PHASE])
            assertEquals(clean(second), queued.data[WaitKeys.FINGERPRINT])
            assertEquals(emptyList(), tracker.comments.filter { it.first == "id-t-2" })
            assertEquals(listOf<String?>("t-1"), sink.checksStarted())
            assertEquals(second, git(secondWorkspace, "rev-parse", "HEAD"))
            assertEquals("", git(secondWorkspace, "status", "--porcelain"))
        }

    @Test
    fun `bl-178, the head of the queue is not checked early, its conflict is found by the normal merge check`() =
        runTest {
            val first = verifiedWorktree()
            val second = secondWorktree()
            val base = baseCommit("work2.txt", "conflicting\n")
            val tracker = FakeTracker(listOf(issue("t-1"), issue("t-2")))
            // ci: none, so t-1 merges in the first tick and t-2 heads the queue in the second, with a known base tip.
            val remote = earlyRemote(base).apply { baseOnMerge = true }
            val waiting = earlyQueue(first, clean(second))
            val sink = FakeSink()
            val orchestrator = orchestrator(tracker, remote, waiting, sink)

            tick(orchestrator)
            assertEquals(listOf(7L), remote.merges.map { it.first })
            tick(orchestrator, after = 1_000)

            assertEquals(emptyList(), sink.all("merge_conflict_early"))
            assertEquals(listOf<String?>("t-1", "t-2"), sink.checksStarted())
            val finished = sink.events.filter { it.kind == MergeCheckFinished.name && it.issueIdentifier == "t-2" }
            assertEquals(listOf(MergeCheck.CONFLICT), finished.map { it.data["outcome"] })
            assertNull(waiting.records[PROJECT.value to "id-t-2"])
        }

    @Test
    fun `bl-178, a merge-tree call that fails logs a warning and leaves the queued wait as it is`() =
        runTest {
            val first = verifiedWorktree()
            secondWorktree()
            val base = baseCommit("work2.txt", "conflicting\n")
            val tracker = FakeTracker(listOf(issue("t-1"), issue("t-2")))
            val remote = earlyRemote(base)
            // A head the repository does not hold: git merge-tree cannot read it.
            val missing = clean("0123456789".repeat(4))
            val waiting = earlyQueue(first, missing)
            val sink = FakeSink()
            val logLines = mutableListOf<String>()
            val orchestrator = orchestrator(tracker, remote, waiting, sink, workflow(ci = CiMode.Actions), logLines = logLines)

            tick(orchestrator)
            tick(orchestrator, after = 1_000)

            assertEquals(1, logLines.earlyCheckFailures().size, logLines.joinToString("\n"))
            assertEquals(emptyList(), sink.all("merge_conflict_early"))
            val queued = waiting.records.getValue(PROJECT.value to "id-t-2")
            assertEquals(WaitReason.Merge, queued.reason)
            assertEquals("check", queued.data[WaitKeys.PHASE])
            assertEquals(emptyList(), tracker.comments.filter { it.first == "id-t-2" })
            assertEquals(listOf<String?>("t-1"), sink.checksStarted())
        }

    @Test
    fun `bl-178, a queued wait whose head and base tip did not change is not checked again`() =
        runTest {
            val first = verifiedWorktree()
            val second = secondWorktree()
            val base = baseCommit("c.txt", "base\n")
            val tracker = FakeTracker(listOf(issue("t-1"), issue("t-2")))
            val remote = earlyRemote(base)
            val waiting = earlyQueue(first, clean(second))
            val sink = FakeSink()
            val logLines = mutableListOf<String>()
            val orchestrator = orchestrator(tracker, remote, waiting, sink, workflow(ci = CiMode.Actions), logLines = logLines)

            tick(orchestrator)
            tick(orchestrator, after = 1_000)
            assertEquals(emptyList(), sink.all(EARLY_CHECK_FAILED), "a clean answer")

            // bl-182: with the workspace gone, a check that runs again fails, and a failure shows.
            Files.move(secondWorkspace, root.resolve("aside-t-2"))
            tick(orchestrator, after = 1_000)
            tick(orchestrator, after = 1_000)
            tick(orchestrator, after = 1_000)

            assertEquals(emptyList(), sink.all(EARLY_CHECK_FAILED), "one check for one head and one base tip")
            assertEquals(emptyList(), logLines.earlyCheckFailures())

            // A new head is checked once more.
            val key = PROJECT.value to "id-t-2"
            val record = waiting.records.getValue(key)
            val otherMissing = clean("abcdef0123".repeat(4))
            waiting.records[key] = record.copy(data = record.data + (WaitKeys.FINGERPRINT to otherMissing))
            tick(orchestrator, after = 1_000)

            assertEquals(1, sink.all(EARLY_CHECK_FAILED).size)
        }

    @Test
    fun `bl-182, a merge-tree call that fails is tried again at the next tick and records early_check_failed`() =
        runTest {
            val first = verifiedWorktree()
            secondWorktree()
            val base = baseCommit("work2.txt", "conflicting\n")
            val tracker = FakeTracker(listOf(issue("t-1"), issue("t-2")))
            val remote = earlyRemote(base)
            // A head the repository does not hold: git merge-tree cannot read it.
            val missingHead = "0123456789".repeat(4)
            val waiting = earlyQueue(first, clean(missingHead))
            val sink = FakeSink()
            val logLines = mutableListOf<String>()
            val orchestrator = orchestrator(tracker, remote, waiting, sink, workflow(ci = CiMode.Actions), logLines = logLines)

            tick(orchestrator)
            tick(orchestrator, after = 1_000)
            tick(orchestrator, after = 1_000)
            tick(orchestrator, after = 1_000)

            val failures = sink.events.filter { it.kind == EARLY_CHECK_FAILED }
            assertEquals(3, failures.size, "one failure per tick once the base tip is known, each tried again")
            assertEquals(listOf("t-2"), failures.map { it.issueIdentifier }.distinct())
            failures.forEach { failure ->
                assertEquals(mapOf("issue" to "t-2", "head" to missingHead, "base" to base), failure.data - "reason")
                assertTrue(failure.data["reason"].orEmpty().isNotBlank(), failure.data.toString())
            }
            assertEquals(3, logLines.earlyCheckFailures().size)
            val queued = waiting.records.getValue(PROJECT.value to "id-t-2")
            assertEquals(WaitReason.Merge, queued.reason)
            assertEquals("check", queued.data[WaitKeys.PHASE])
            assertEquals(emptyList(), sink.all("merge_conflict_early"))
            assertEquals(emptyList(), tracker.comments.filter { it.first == "id-t-2" })
        }

    @Test
    fun `bl-182, a queued wait whose pull request a human merged ends as merged when its conflict is found early`() =
        runTest {
            val first = verifiedWorktree()
            val second = secondWorktree()
            val base = baseCommit("work2.txt", "conflicting\n")
            val tracker = FakeTracker(listOf(issue("t-1"), issue("t-2")))
            val remote = earlyRemote(base)
            // A human merged pull request 8 at the stored head of t-2 while it was queued.
            remote.pulls["loop/t-2"] = remote.pulls.getValue("loop/t-2").copy(state = PullRequestState.Merged, headSha = second)
            val waiting = earlyQueue(first, clean(second))
            val sink = FakeSink()
            val runner = FakeRunner()
            val orchestrator = orchestrator(tracker, remote, waiting, sink, workflow(ci = CiMode.Actions), runner = runner)

            tick(orchestrator)
            tick(orchestrator, after = 1_000)

            assertEquals("t-2", sink.events.single { it.kind == "merge_conflict_early" }.issueIdentifier)
            assertNull(waiting.records[PROJECT.value to "id-t-2"], "the wait of t-2 ended")
            assertEquals(listOf("id-t-2" to "done"), tracker.moves)
            val touches = sink.events.filter { it.kind == "human_touch" }
            assertEquals(listOf("t-2"), touches.map { it.issueIdentifier })
            assertEquals(listOf(MergeCheck.HUMAN_MERGE), touches.map { it.data["touch"] })
            assertEquals(emptyList(), tracker.comments.filter { it.first == "id-t-2" }, "no conflict comment")
            assertTrue(sink.events.none { it.kind == "delivery_failed" }, sink.events.toString())
            assertEquals(listOf<String?>("t-1"), sink.checksStarted())
            assertFalse(orchestrator.mergeMemoryHeld("id-t-2"))

            advanceTimeBy(5_000)
            orchestrator.tick()
            testScheduler.advanceUntilIdle()

            assertTrue(
                runner.calls.none {
                    it.first.issue.identifier == "t-2"
                },
                "t-2 is not dispatched again, not even in the tick that read it active",
            )
        }

    @Test
    fun `bl-182, a merge wait that ends leaves no CI poll and no early check in memory`() =
        runTest {
            val first = verifiedWorktree()
            val second = secondWorktree()
            val third = thirdWorktree()
            val base = baseCommit("c.txt", "base\n")
            val tracker = FakeTracker(listOf(issue("t-1"), issue("t-2"), issue("t-3"))).apply { filterByStates = true }
            val remote =
                earlyRemote(base).apply {
                    pulls["loop/t-3"] = PullRequest(9, "https://github.com/acme/widgets/pull/9", created = false)
                }
            val waiting =
                FakeWaitingIssues(
                    mergeWait(clean(first)),
                    mergeWait(clean(second), identifier = "t-2", number = 8, since = FIXED_NOW + 1.seconds),
                    mergeWait(clean(third), identifier = "t-3", number = 9, since = FIXED_NOW + 2.seconds),
                )
            val sink = FakeSink()
            val orchestrator = orchestrator(tracker, remote, waiting, sink, workflow(ci = CiMode.Actions))

            tick(orchestrator)
            tick(orchestrator, after = 1_000)
            assertEquals("ci", waiting.records.getValue(PROJECT.value to "id-t-1").data[WaitKeys.PHASE])
            assertTrue(orchestrator.mergeMemoryHeld("id-t-1"), "the head's CI poll")
            assertTrue(orchestrator.mergeMemoryHeld("id-t-2"), "the clean early check of t-2")
            assertTrue(orchestrator.mergeMemoryHeld("id-t-3"), "the clean early check of t-3")

            // A human moves t-3 out of the active states: its wait is settled and ends.
            tracker.issues.replaceAll { if (it.identifier == "t-3") issue("t-3", state = "canceled") else it }
            tick(orchestrator, after = 1_000)
            assertNull(waiting.records[PROJECT.value to "id-t-3"])
            assertFalse(orchestrator.mergeMemoryHeld("id-t-3"), "a wait settled as inactive")

            // The head's CI passes and it merges; t-2, checked early, then heads the queue and merges too.
            repeat(6) { tick(orchestrator, after = 30_000) }
            assertEquals(listOf(7L, 8L), remote.merges.map { it.first })
            assertEquals(emptyMap(), waiting.records)
            assertFalse(orchestrator.mergeMemoryHeld("id-t-1"), "a wait merged after its CI wait")
            assertFalse(orchestrator.mergeMemoryHeld("id-t-2"), "a wait checked early, then merged")
        }

    @Test
    fun `bl-182, the early check uses the base tip the round skip of bl-176 fetched`() =
        runTest {
            val first = verifiedWorktree()
            // t-2 writes the issue file the base later changes: it merges with the checked base, not with the new tip.
            secondWorktree()
            val second = commit(secondWorkspace, ".loop/issues/t-9.md", "state: todo\n")
            val checked = baseCommit()
            val moved = baseCommit(".loop/issues/t-9.md", "state: done\n")
            val tracker = FakeTracker(listOf(issue("t-1"), issue("t-2")))
            val remote =
                earlyRemote(checked).apply {
                    bases += moved
                    tip = { moved }
                    // The head's merge fails once after the round skip, so it keeps the queue and t-2 stays behind it.
                    mergeFailures += DeliveryError.Unavailable("502 bad gateway")
                }
            val waiting = earlyQueue(first, clean(second))
            val sink = FakeSink()
            val orchestrator = orchestrator(tracker, remote, waiting, sink, workflow(skipPaths = listOf(".loop/issues/**")))

            tick(orchestrator)
            assertEquals(moved, sink.data(MergeRoundSkipped.name)["tip"], "the round skip fetched the new tip")
            assertEquals(WaitReason.Merge, waiting.records.getValue(PROJECT.value to "id-t-1").reason, "the head still waits")
            tick(orchestrator, after = 1_000)

            assertEquals(
                mapOf("issue" to "t-2", "base" to moved, "paths" to ".loop/issues/t-9.md"),
                sink.data("merge_conflict_early"),
            )
            assertNull(waiting.records[PROJECT.value to "id-t-2"])
        }

    @Test
    fun `bl-182, in a queue three deep only the conflicting wait is sent back early`() =
        runTest {
            val first = verifiedWorktree()
            val second = secondWorktree()
            val third = thirdWorktree()
            val base = baseCommit("work2.txt", "conflicting\n")
            val tracker = FakeTracker(listOf(issue("t-1"), issue("t-2"), issue("t-3")))
            val remote =
                earlyRemote(base).apply {
                    pulls["loop/t-3"] = PullRequest(9, "https://github.com/acme/widgets/pull/9", created = false)
                }
            val waiting =
                FakeWaitingIssues(
                    mergeWait(clean(first)),
                    mergeWait(clean(second), identifier = "t-2", number = 8, since = FIXED_NOW + 1.seconds),
                    mergeWait(clean(third), identifier = "t-3", number = 9, since = FIXED_NOW + 2.seconds),
                )
            val sink = FakeSink()
            val orchestrator = orchestrator(tracker, remote, waiting, sink, workflow(ci = CiMode.Actions))

            tick(orchestrator)
            tick(orchestrator, after = 1_000)
            tick(orchestrator, after = 1_000)

            val early = sink.events.filter { it.kind == "merge_conflict_early" }
            assertEquals(listOf("t-2"), early.map { it.issueIdentifier })
            assertNull(waiting.records[PROJECT.value to "id-t-2"], "the conflicting wait is sent back")
            assertEquals(listOf("id-t-2"), tracker.comments.map { it.first }.distinct())
            val head = waiting.records.getValue(PROJECT.value to "id-t-1")
            assertEquals(WaitReason.Merge, head.reason)
            assertEquals("ci", head.data[WaitKeys.PHASE], "the head is untouched")
            val last = waiting.records.getValue(PROJECT.value to "id-t-3")
            assertEquals(WaitReason.Merge, last.reason, "the clean wait behind stays queued")
            assertEquals("check", last.data[WaitKeys.PHASE])
            assertEquals(clean(third), last.data[WaitKeys.FINGERPRINT])
            assertEquals(emptyList(), sink.all(EARLY_CHECK_FAILED))
        }

    /** A sessionless runner whose one turn runs [work] in the workspace, then queues a move to review, the agent's result. */
    private fun submitting(work: (Path) -> Unit = {}): FakeRunner =
        FakeRunner().apply {
            onCall = { ctx ->
                work(ctx.workspace)
                ToolRequestQueue(Path.of(checkNotNull(ctx.env["LOOP_TOOL_CONFIG"])).parent).enqueue(ToolRequest.Move("review"))
            }
        }

    /** Runs `diff_policy` for real and every other check through [others]. */
    private fun guarded(others: CheckRunner): CheckRunner =
        CheckRunner { check, cwd, env ->
            if (check is CheckConfig.DiffPolicy) {
                withContext(
                    Dispatchers.IO,
                ) { CoreCheckRunner().run(check, cwd, env) }
            } else {
                others.run(check, cwd, env)
            }
        }

    /** The verdicts of ordinary verifications, not those of a merge check's rerun. */
    private fun FakeSink.verdicts(): List<String> =
        events.filter { it.kind == "verdict" && it.data[MergeCheck.MARK] == null }.map { it.data["verdict"].orEmpty() }

    @Test
    fun `send back 1, a stop after the merge commit and before the phase write resumes, rechecks and merges at the merged head`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    bases += base
                    pulls["loop/t-1"] = PullRequest(7, "https://github.com/acme/widgets/pull/7", created = false, headSha = verified)
                }
            val waiting = FakeWaitingIssues(mergeWait(clean(verified)))
            val entered = CompletableDeferred<Unit>()
            val stuck =
                CheckRunner { _, _, _ ->
                    entered.complete(Unit)
                    awaitCancellation()
                }

            // A stop (Ctrl-C, a crash, a cancellation) while the recheck runs, after the merge commit was made.
            val first = launch { orchestrator(tracker, remote, waiting, FakeSink(), checks = stuck).tick() }
            entered.await()
            first.cancel()
            first.join()

            val merged = git(workspace, "rev-parse", "HEAD")
            assertEquals("$verified $base", git(workspace, "log", "-1", "--format=%P"))
            val stopped = waiting.records.values.single()
            assertEquals(WaitReason.Merge, stopped.reason)
            assertEquals(WaitKeys.PHASE_CHECK, stopped.data[WaitKeys.PHASE])
            assertEquals(clean(verified), stopped.data[WaitKeys.FINGERPRINT])
            assertEquals(base, stopped.data[WaitKeys.BASE_SHA], "the base being merged is stored before the merge")

            // The restart needs no fetch: even a fetch refused for good cannot strand the merge commit.
            remote.fetchFailure = DeliveryError.Rejected("Cannot fetch main: 401 bad credentials")
            val sink = FakeSink()
            val checks = Counting()
            orchestrator(tracker, remote, waiting, sink, checks = checks).tick()

            assertTrue(sink.events.none { it.kind == "delivery_failed" }, sink.events.toString())
            assertEquals(1, remote.fetchCalls, "the resumed check fetches nothing")
            assertEquals("true", sink.data(MergeCheckStarted.name)["resumed"])
            assertEquals(1, checks.runs, "the merged result is rechecked")
            assertEquals(MergeCheck.MERGED, sink.data(MergeCheckFinished.name)["outcome"])
            assertEquals(merged, git(project, "rev-parse", "refs/heads/loop/t-1"), "no second merge commit")
            assertEquals(
                listOf(merged to "loop/t-1", merged to "loop/t-1"),
                remote.pushes,
                "the early push before the stop, then the merge",
            )
            assertEquals(listOf(Triple(7L, merged, MergeMethod.Merge)), remote.merges)
            assertEquals("soule", sink.all("issue_moved").single()["approved_by"])
            assertEquals(listOf("id-t-1" to "done"), tracker.moves)
        }

    @Test
    fun `send back 1, a merge a stop left in progress at the verified commit is aborted and the check goes on`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit()
            git(workspace, "merge", "-q", "--no-ff", "--no-commit", base)
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    bases += base
                    pulls["loop/t-1"] = PullRequest(7, "https://github.com/acme/widgets/pull/7", created = false, headSha = verified)
                }
            val waiting = FakeWaitingIssues(mergeWait(clean(verified), mapOf(WaitKeys.BASE_SHA to base)))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink).tick()

            assertTrue(sink.events.none { it.kind == "delivery_failed" }, sink.events.toString())
            val merged = git(project, "rev-parse", "refs/heads/loop/t-1")
            assertEquals("$verified $base", git(project, "log", "-1", "--format=%P", merged))
            assertEquals(listOf(Triple(7L, merged, MergeMethod.Merge)), remote.merges)
        }

    @Test
    fun `send back 1, a merge commit whose second parent is not the stored base is not taken for Loop's`() =
        runTest {
            val verified = verifiedWorktree()
            val other = baseCommit("other.txt", "other\n")
            val base = baseCommit()
            git(workspace, "merge", "-q", "--no-ff", "--no-edit", other)
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    bases += base
                    pulls["loop/t-1"] = PullRequest(7, "https://github.com/acme/widgets/pull/7", created = false, headSha = verified)
                }
            val waiting = FakeWaitingIssues(mergeWait(clean(verified), mapOf(WaitKeys.BASE_SHA to base)))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink).tick()

            assertEquals(emptyList(), remote.merges)
            assertContains(sink.data("delivery_failed")["reason"].orEmpty(), "not at the verified")
        }

    @Test
    fun `send back 2, after a failing recheck the next verification bases diff_policy on the fetched base, not local main`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit("protected/config.txt", "someone else's change\n")
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    bases += base
                    writeBaseRef = true
                }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()
            val command = Counting(fail = true)
            val checks = listOf(CheckConfig.Command("./gradlew test"), CheckConfig.DiffPolicy(listOf("protected/**"), base = "main"))
            val runner = submitting { dir -> commit(dir, "fix.txt", "fix\n") }
            val orchestrator = orchestrator(tracker, remote, waiting, sink, workflow(checks = checks), guarded(command), runner)

            orchestrator.tick()
            assertEquals(MergeCheck.REFUTED, sink.data(MergeCheckFinished.name)["outcome"])
            assertEquals("$verified $base", git(workspace, "log", "-1", "--format=%P"), "the merge commit stays")
            assertEquals(base, git(project, "rev-parse", "refs/loop/base/main"))

            command.fail = false
            advanceTimeBy(5_000)
            orchestrator.tick()
            testScheduler.advanceUntilIdle()

            assertEquals(1, runner.calls.size)
            assertEquals(listOf("verified"), sink.verdicts(), sink.events.filter { it.kind.startsWith("check") }.toString())
        }

    @Test
    fun `send back 2, after a conflict the agent's own merge of refs loop base does not refute the next verification`() =
        runTest {
            val verified = verifiedWorktree()
            baseCommit("protected/config.txt", "someone else's change\n")
            val base = baseCommit("work.txt", "conflicting\n")
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    bases += base
                    writeBaseRef = true
                }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()
            val checks = listOf(CheckConfig.Command("./gradlew test"), CheckConfig.DiffPolicy(listOf("protected/**"), base = "main"))
            val runner =
                submitting { dir ->
                    val merge =
                        ProcessBuilder(
                            "git",
                            "-c",
                            "user.name=t",
                            "-c",
                            "user.email=t@example.com",
                            "-c",
                            "core.hooksPath=/dev/null",
                            "merge",
                            "-q",
                            "--no-edit",
                            "refs/loop/base/main",
                        ).directory(dir.toFile())
                            .redirectErrorStream(true)
                            .apply {
                                environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
                                environment()["GIT_CONFIG_SYSTEM"] = "/dev/null"
                            }.start()
                    merge.inputStream.readAllBytes()
                    assertEquals(1, merge.waitFor(), "the agent's merge conflicts")
                    dir.resolve("work.txt").writeText("work\nconflicting\n")
                    git(dir, "add", "work.txt")
                    git(dir, "commit", "-q", "--no-edit")
                }
            val orchestrator = orchestrator(tracker, remote, waiting, sink, workflow(checks = checks), guarded(passing), runner)

            orchestrator.tick()
            assertEquals(MergeCheck.CONFLICT, sink.data(MergeCheckFinished.name)["outcome"])
            assertEquals(verified, git(workspace, "rev-parse", "HEAD"))

            advanceTimeBy(5_000)
            orchestrator.tick()
            testScheduler.advanceUntilIdle()

            assertEquals(1, runner.calls.size)
            assertEquals("$verified $base", git(workspace, "log", "-1", "--format=%P"))
            assertEquals(listOf("verified"), sink.verdicts())
        }

    @Test
    fun `send back 4, a merge failure that is not a conflict records delivery_failed, keeps the verified commit and dispatches nothing`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit()
            val gitDir = Path.of(git(workspace, "rev-parse", "--absolute-git-dir"))
            val lock = Files.createFile(gitDir.resolve("index.lock"))
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote = FakeRemote().apply { bases += base }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()
            val runner = FakeRunner()
            val orchestrator = orchestrator(tracker, remote, waiting, sink, runner = runner)

            orchestrator.tick()
            Files.delete(lock)

            val failed = sink.data("delivery_failed")
            assertEquals(MergeCheck.STEP_CHECK, failed["step"])
            assertContains(failed["reason"].orEmpty(), "git merge exited with code 128: error: Unable to create")
            assertTrue(sink.all(MergeCheckFinished.name).none { it["outcome"] == MergeCheck.CONFLICT })
            assertEquals(verified, git(workspace, "rev-parse", "HEAD"))
            val fallback = waiting.records.values.single()
            assertEquals(WaitReason.Approval, fallback.reason)
            assertFalse(fallback.approved)
            assertEquals(clean(verified), fallback.data[WaitKeys.FINGERPRINT])
            assertTrue(tracker.comments.none { "conflicts" in it.second.text })

            advanceTimeBy(5_000)
            orchestrator.tick()
            testScheduler.advanceUntilIdle()
            assertEquals(0, runner.calls.size, "no redispatch")
        }

    @Test
    fun `send back 5, the merge waits for the pull request head to show the pushed merged head`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    bases += base
                    headLag = 3
                    pulls["loop/t-1"] = PullRequest(7, "https://github.com/acme/widgets/pull/7", created = false, headSha = verified)
                }
            val waiting = FakeWaitingIssues(mergeWait(clean(verified)))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink).tick()

            val merged = git(project, "rev-parse", "refs/heads/loop/t-1")
            assertEquals(listOf(Triple(7L, merged, MergeMethod.Merge)), remote.merges)
            assertTrue(remote.finds >= 4, "${remote.finds} reads")
            assertTrue(sink.events.none { it.kind == "delivery_failed" })
            assertEquals(listOf("id-t-1" to "done"), tracker.moves)
        }

    @Test
    fun `send back 5, a single base or head branch was modified refusal is tried again at the next tick`() =
        runTest {
            for (refusal in listOf("405 Base branch was modified", "409 Head branch was modified")) {
                root.resolve("workspaces").toFile().deleteRecursively()
                project.toFile().deleteRecursively()
                Files.createDirectories(project)
                upstream = null
                val verified = verifiedWorktree()
                val tracker = FakeTracker(listOf(issue("t-1")))
                val remote =
                    FakeRemote().apply {
                        bases += git(project, "rev-parse", "main")
                        mergeFailures += DeliveryError.Rejected("Cannot merge pull request #7: $refusal", retryOnce = true)
                    }
                val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
                val sink = FakeSink()

                orchestrator(tracker, remote, waiting, sink).tick()

                val kept = waiting.records.values.single()
                assertEquals(WaitReason.Merge, kept.reason, refusal)
                assertEquals(WaitKeys.PHASE_MERGE, kept.data[WaitKeys.PHASE])
                assertTrue(kept.approved)
                assertTrue(sink.events.none { it.kind == "delivery_failed" }, refusal)
                assertEquals(emptyList(), remote.merges)

                orchestrator(tracker, remote, waiting, sink).tick()

                assertEquals(1, remote.merges.size, refusal)
                assertEquals(listOf("id-t-1" to "done"), tracker.moves)
            }
        }

    @Test
    fun `send back 5, the same refusal twice counts as permanent`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val modified = { DeliveryError.Rejected("Cannot merge pull request #7: 409 Head branch was modified", retryOnce = true) }
            val remote =
                FakeRemote().apply {
                    bases += git(project, "rev-parse", "main")
                    mergeFailures += listOf(modified(), modified())
                }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink).tick()
            orchestrator(tracker, remote, waiting, sink).tick()

            assertContains(sink.data("delivery_failed")["reason"].orEmpty(), "Head branch was modified")
            val fallback = waiting.records.values.single()
            assertEquals(WaitReason.Approval, fallback.reason)
            assertFalse(fallback.approved)
            assertNull(fallback.data[WaitKeys.MERGE_RETRY])
            assertEquals(emptyList(), remote.merges)
        }

    @Test
    fun `send back 6, an issue a human moves out of the active states during the merge check is not merged`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    bases += base
                    pulls["loop/t-1"] = PullRequest(7, "https://github.com/acme/widgets/pull/7", created = false, headSha = verified)
                }
            val waiting = FakeWaitingIssues(mergeWait(clean(verified)))
            val sink = FakeSink()
            val moving =
                CheckRunner { _, _, _ ->
                    tracker.issues[0] = tracker.issues[0].copy(state = "canceled")
                    CheckResult(0, timedOut = false, durationMs = 5)
                }

            orchestrator(tracker, remote, waiting, sink, checks = moving).tick()

            assertEquals(emptyList(), remote.merges)
            assertEquals(PullRequestState.Open, remote.pulls.getValue("loop/t-1").state)
            assertEquals(emptyMap(), waiting.records)
            assertEquals(HUMAN_TOUCH_MOVE, sink.data("human_touch")["touch"])
            assertEquals(emptyList(), tracker.moves)
        }

    @Test
    fun `send back 7, a tree still dirty after the restore refutes the merge check`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit()
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote = FakeRemote().apply { bases += base }
            val waiting = FakeWaitingIssues(approvedWait(clean(verified)))
            val sink = FakeSink()
            // The restore cannot delete a file in a folder the check made read only.
            val checks = listOf(CheckConfig.Command("mkdir -p locked && echo x > locked/f && chmod 555 locked"))
            try {
                orchestrator(tracker, remote, waiting, sink, workflow(checks = checks), realChecks).tick()
            } finally {
                workspace.resolve("locked").toFile().setWritable(true)
            }

            assertEquals(MergeCheck.REFUTED, sink.data(MergeCheckFinished.name)["outcome"], sink.events.toString())
            assertEquals(emptyList(), remote.merges)
            assertContains(
                tracker.comments
                    .last()
                    .second.text,
                "not clean",
            )
            assertEquals(emptyMap(), waiting.records)
        }

    @Test
    fun `send back 7, a workspace that moved after the verification is not merged`() =
        runTest {
            val verified = verifiedWorktree()
            val base = baseCommit()
            commit(workspace, "late.txt", "a commit after the verification\n")
            val tracker = FakeTracker(listOf(issue("t-1")))
            val remote =
                FakeRemote().apply {
                    bases += base
                    pulls["loop/t-1"] = PullRequest(7, "https://github.com/acme/widgets/pull/7", created = false, headSha = verified)
                }
            val waiting = FakeWaitingIssues(mergeWait(clean(verified)))
            val sink = FakeSink()

            orchestrator(tracker, remote, waiting, sink).tick()

            assertEquals(emptyList(), remote.merges)
            assertEquals(emptyList(), remote.pushes)
            val failed = sink.data("delivery_failed")
            assertEquals(MergeCheck.STEP_CHECK, failed["step"])
            assertContains(failed["reason"].orEmpty(), "not at the verified")
            assertTrue(sink.events.none { it.kind == MergeCheckStarted.name })
        }

    @Test
    fun `send back 7, full agent slots keep a merge check from starting`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-3")))
            val remote =
                FakeRemote().apply {
                    bases += git(project, "rev-parse", "main")
                    pulls["loop/t-1"] = PullRequest(7, "https://github.com/acme/widgets/pull/7", created = false, headSha = verified)
                }
            val waiting = FakeWaitingIssues()
            val runner = FakeRunner { _, _ -> flow { awaitCancellation() } }
            val orchestrator = orchestrator(tracker, remote, waiting, FakeSink(), workflow(maxAgents = 1), runner = runner)

            val loop = launch { orchestrator.runUntilCancelled() }
            runCurrent()
            assertEquals(listOf("t-3"), runner.calls.map { it.first.issue.identifier })

            // The attempt of t-3 holds the only slot when the merge wait of t-1 shows up.
            tracker.issues += issue("t-1")
            waiting.startWaiting(mergeWait(clean(verified)))
            advanceTimeBy(3_000)
            runCurrent()

            // The one fetch is the attempt of t-3's, before its hooks (bl-59).
            assertEquals(1, remote.fetchCalls, "no merge check starts while the slots are full")
            assertEquals(
                WaitReason.Merge,
                waiting.records.values
                    .single()
                    .reason,
            )
            loop.cancel()
        }

    @Test
    fun `a tick whose parked read fails still starts the waiting merge check and dispatches nothing (bl-86)`() =
        runTest {
            val verified = verifiedWorktree()
            val tracker = FakeTracker(listOf(issue("t-1"), issue("t-3")))
            val remote =
                FakeRemote().apply {
                    bases += git(project, "rev-parse", "main")
                    pulls["loop/t-1"] = PullRequest(7, "https://github.com/acme/widgets/pull/7", created = false)
                }
            val waiting = FakeWaitingIssues(mergeWait(clean(verified)))
            val sink = FakeSink()
            val runner = FakeRunner()
            val parked = FakeParkedIssues().apply { failure = IOException("store down") }

            orchestrator(tracker, remote, waiting, sink, runner = runner, parked = parked).tick()

            // The merge check is decided before the parked read, so the failed read stops only the attempts.
            assertEquals(1, remote.fetchCalls, "the merge check ran")
            assertEquals(1, sink.all(MergeCheckStarted.name).size)
            assertEquals(0, runner.calls.size, "no attempt without the parked read")
        }

    @Test
    fun `a restored verify rerun and a merge check never build at the same time with capacity 1 (bl-188)`() =
        runTest {
            val verified = verifiedWorktree()
            secondWorktree()
            val base = baseCommit()
            val tracker = FakeTracker(listOf(issue("t-1"), issue("t-2")))
            val remote =
                FakeRemote().apply {
                    bases += base
                    pulls["loop/t-1"] = PullRequest(7, "https://github.com/acme/widgets/pull/7", created = false, headSha = verified)
                }
            val verify =
                WaitingIssue(
                    projectId = PROJECT,
                    issueId = "id-t-2",
                    identifier = "t-2",
                    reason = WaitReason.Verify,
                    attemptId = AttemptId("dead2"),
                    runId = RunId("r0"),
                    since = FIXED_NOW,
                    data = mapOf(WaitKeys.TO to "review"),
                )
            val waiting = FakeWaitingIssues(mergeWait(clean(verified)), verify)
            val checks = HeldBuilds()
            val sink = FakeSink()
            val job = launch { orchestrator(tracker, remote, waiting, sink, workflow(maxAgents = 1), checks).runUntilCancelled() }
            runCurrent()

            assertEquals(1, sink.all(MergeCheckStarted.name).size, "the merge check started beside the restored rerun")
            assertEquals(1, checks.started.size, "only one of the two builds runs")
            checks.releaseNext()
            runCurrent()
            assertEquals(2, checks.started.size, "the other build starts once the first ended")
            assertEquals(setOf(workspace, secondWorkspace), checks.started.toSet())
            checks.releaseNext()
            runCurrent()

            assertEquals(1, checks.most)
            assertEquals(1, remote.merges.size, "the merge check passed and merged")
            assertEquals(
                WaitReason.Approval,
                waiting.records.values
                    .single()
                    .reason,
                "the rerun verified t-2, which waits for approval",
            )
            job.cancelAndJoin()
        }

    private companion object {
        val PROJECT = ProjectId("p1")

        /** Acceptance criteria with one command, `make lint` (m2-09). */
        val CRITERIA = "## Acceptance criteria\n\n- [ ] `make lint` passes.\n"
        const val HUMAN_TOUCH_MOVE = "move"
        const val MERGE_CALLED = "merge_called"
        const val BRANCH_PUSH_FAILED = "branch_push_failed"
        const val EARLY_CHECK_FAILED = "early_check_failed"
    }
}
