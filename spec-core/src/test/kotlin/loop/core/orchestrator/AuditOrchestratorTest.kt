package loop.core.orchestrator

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import loop.api.DeliveryExecutor
import loop.api.FakeSandbox
import loop.api.HumanChannel
import loop.api.HumanEvent
import loop.api.HumanNotice
import loop.api.ParkReason
import loop.api.ProjectId
import loop.api.PullRequest
import loop.api.Redactor
import loop.api.RunId
import loop.api.RunnerEvent
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxProfile
import loop.api.SecretRedactor
import loop.api.SessionId
import loop.api.TrackerError
import loop.api.TurnId
import loop.core.audit.AttemptAudit
import loop.core.audit.AttemptAudits
import loop.core.events.AuditFinished
import loop.core.events.AuditViolation
import loop.core.log.KeyValueLog
import loop.core.sandbox.DenyList
import loop.core.sandbox.SandboxConfig
import loop.core.verify.CheckResult
import loop.core.verify.CheckRunner
import loop.core.verify.Fingerprinter
import loop.core.verify.Holdouts
import loop.core.verify.WorkspaceFingerprint
import loop.core.verify.WorkspaceGit
import loop.core.workflow.AgentConfig
import loop.core.workflow.CheckConfig
import loop.core.workflow.DeliveryConfig
import loop.core.workflow.DeliveryPolicy
import loop.core.workflow.HooksConfig
import loop.core.workflow.KindConfig
import loop.core.workflow.KindMatch
import loop.core.workflow.KindWorkspace
import loop.core.workflow.KindsConfig
import loop.core.workflow.PullRequestConfig
import loop.core.workflow.WorkflowConfig
import loop.core.workflow.WorkflowFile
import loop.core.workflow.commandRunner
import loop.core.workspace.WorkspaceManager
import loop.core.workspace.Workspaces
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * m5-27, stories 159 (local part) and 160: the audit after every attempt, in the orchestrator. A violation refutes the
 * attempt with the reason `audit` whatever the checks said, parks the issue at once with no retry, tells the human with an
 * `audit_violation` notice and starts no delivery; an attempt that ends without a result is audited on its own and
 * parked the same way. A sandbox denial reaches the audit through the seam: one of a deny list path is a violation, any
 * other only evidence.
 */
class AuditOrchestratorTest {
    private val root: Path = createTempDirectory("loop-audit-orchestrator").toRealPath()
    private val loopHome: Path = root.resolve("home")
    private val parked = FakeParkedIssues()
    private val channel = Channel()
    private val sink = FakeSink()

    private class Channel : HumanChannel {
        val notices = mutableListOf<HumanNotice>()

        override fun notify(notice: HumanNotice): Result<Unit> {
            notices += notice
            return Result.success(Unit)
        }
    }

    /** Every check passes. */
    private class PassingChecks : CheckRunner {
        var runs = 0

        override suspend fun run(
            check: CheckConfig,
            cwd: Path,
            env: Map<String, String>,
        ): CheckResult {
            runs++
            return CheckResult(0, timedOut = false, durationMs = 10, output = "ok\n")
        }
    }

    private val checks = PassingChecks()

    /** Every check passes, the checks of `t-1` only once [gate] is complete. */
    private class GatedChecks(
        val gate: CompletableDeferred<Unit>,
    ) : CheckRunner {
        override suspend fun run(
            check: CheckConfig,
            cwd: Path,
            env: Map<String, String>,
        ): CheckResult {
            if (cwd.fileName.toString() == "t-1") gate.await()
            return CheckResult(0, timedOut = false, durationMs = 10, output = "ok\n")
        }
    }

    /**
     * A pull request delivery whose base fetch writes `refs/loop/base/main` of the project at the next of [commits], as the
     * real fetch does, then returns it. The second fetch completes [wrote] once the ref is written and holds for 1 second
     * before it returns, the window where Loop wrote the ref and recorded no `base_fetched` yet.
     */
    private inner class SlowBase(
        private val commits: List<String>,
    ) : DeliveryExecutor {
        override val repository: String = "acme/widgets"
        val wrote = CompletableDeferred<Unit>()
        private var calls = 0

        override suspend fun fetchBase(): Result<String> {
            val sha = commits[minOf(calls, commits.lastIndex)]
            calls++
            git(root, "update-ref", "refs/loop/base/main", sha)
            if (calls == 2) {
                wrote.complete(Unit)
                delay(1_000)
            }
            return Result.success(sha)
        }

        override suspend fun push(
            sha: String,
            branch: String,
        ): Result<Unit> = Result.success(Unit)

        override suspend fun findPullRequest(branch: String): Result<PullRequest?> = Result.success(null)

        override suspend fun openPullRequest(
            branch: String,
            title: String,
            body: String,
        ): Result<PullRequest> = Result.success(PullRequest(7, "https://github.com/acme/widgets/pull/7", created = true))

        override suspend fun updatePullRequest(
            number: Long,
            title: String,
            body: String,
        ): Result<PullRequest> = Result.success(PullRequest(number, "https://github.com/acme/widgets/pull/$number", created = false))
    }

    /** Runs git in [dir]; fails the test on a non zero exit. Returns stdout, trimmed. */
    private fun git(
        dir: Path,
        vararg args: String,
    ): String {
        val process =
            ProcessBuilder(listOf("git", "-c", "user.name=Loop test", "-c", "user.email=test@example.com") + args)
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

    /** Makes [root], the folder of `WORKFLOW.md`, a git repository with two commits on `main`; both, oldest first. */
    private fun projectRepository(): List<String> {
        git(root, "init", "-q", "--initial-branch=main")
        root.resolve("README.md").writeText("project\n")
        // The workspaces and Loop's home are folders of the project here: nothing the attempts write is its work.
        root.resolve(".gitignore").writeText("/*\n!/README.md\n!/.gitignore\n")
        git(root, "add", "README.md", ".gitignore")
        git(root, "commit", "-q", "-m", "first")
        val first = git(root, "rev-parse", "HEAD")
        git(root, "commit", "-q", "--allow-empty", "-m", "second")
        return listOf(first, git(root, "rev-parse", "HEAD"))
    }

    /**
     * A runner whose attempts move their issue to review, the attempt of `t-1` only once [gate] is complete, when one is
     * given.
     */
    private fun reviewingRunner(gate: CompletableDeferred<Unit>? = null): FakeRunner {
        var now = 1_000L
        return FakeRunner { ctx, _ ->
            flow {
                if (ctx.issue.identifier == "t-1") gate?.await()
                val config = Path.of(checkNotNull(ctx.env["LOOP_TOOL_CONFIG"]))
                ToolRequestQueue(config.parent, nowMillis = { now++ }).enqueue(ToolRequest.Move("review"))
                emitAll(succeedingTurn())
            }
        }
    }

    private fun workflow(
        maxTurns: Int = 1,
        delivery: DeliveryConfig = DeliveryConfig(DeliveryPolicy.Auto),
        sandbox: SandboxConfig? = null,
    ): WorkflowFile =
        WorkflowFile(
            config =
                WorkflowConfig(
                    agent = AgentConfig(maxTurns = maxTurns),
                    kinds = KindsConfig(KindConfig(listOf(CheckConfig.Command("./gradlew test")), delivery = delivery)),
                    sandbox = sandbox,
                ),
            path = root.resolve("WORKFLOW.md"),
            trackerKind = "files",
            trackerDir = root.resolve(".loop/issues"),
            activeStates = listOf("todo", "in_progress"),
            terminalStates = listOf("done", "canceled"),
            requiredLabels = listOf("ready-for-agent"),
            workspaceRoot = root.resolve("workspaces"),
            runner = commandRunner("./agent.sh"),
            pollingIntervalMs = 1000,
            promptTemplate = "Work on {{ issue.identifier }}",
        )

    private fun TestScope.orchestrator(
        tracker: FakeTracker,
        runner: FakeRunner,
        workflow: WorkflowFile = workflow(),
        remote: DeliveryExecutor? = null,
        checkRunner: CheckRunner = checks,
        fingerprint: String = FINGERPRINT,
    ): Orchestrator {
        var next = 0
        val clock = SchedulerClock(testScheduler)
        return Orchestrator(
            workflow = workflow,
            tracker = tracker,
            runner = runner,
            sink = sink,
            log = KeyValueLog(out = {}, clock = clock, redactor = Redactor.NONE),
            clock = clock,
            workspaces = WorkspaceManager(Workspaces(workflow.workspaceRoot), HooksConfig(), FakeHookRunner()),
            newId = { "a${++next}" },
            runId = RunId("r1"),
            projectId = ProjectId("p1"),
            launcher = root.resolve("install/bin/loop"),
            loopHome = loopHome,
            hostPath = "/usr/bin",
            parked = parked,
            redactor = SecretRedactor(),
            secretsOf = { emptyMap() },
            checkRunnerFor = { checkRunner },
            fingerprinter = Fingerprinter { Result.success(fingerprint) },
            channel = channel,
            workspaceGit = WorkspaceGit(gitEnv),
            deliveryFor = { remote },
            audits = AttemptAudits.ofEmptyHome(),
        )
    }

    private val gitEnv =
        mapOf(
            "PATH" to System.getenv("PATH").orEmpty(),
            "HOME" to root.resolve("git-home").toString(),
            "GIT_CONFIG_GLOBAL" to "/dev/null",
            "GIT_CONFIG_NOSYSTEM" to "1",
        )

    /**
     * A runner with a session whose turn 1 plays [events] between its start and its end, then queues [requests] the way
     * `loop tool` does.
     */
    private fun runner(
        vararg requests: ToolRequest,
        events: (Path) -> List<RunnerEvent>,
    ): FakeRunner {
        val runner = FakeRunner()
        var config: Path? = null
        var workspace: Path? = null
        runner.onCall = { ctx ->
            config = ctx.env["LOOP_TOOL_CONFIG"]?.let { Path.of(it) }
            workspace = ctx.workspace
        }
        var now = 1_000L
        runner.sessionScript = { turn, _ ->
            if (turn == 1) {
                val queue = ToolRequestQueue(checkNotNull(config).parent, nowMillis = { now++ })
                requests.forEach { queue.enqueue(it) }
            }
            turnWith(turn, if (turn == 1) events(checkNotNull(workspace)) else emptyList())
        }
        return runner
    }

    private fun turnWith(
        turn: Int,
        events: List<RunnerEvent>,
    ): Flow<RunnerEvent> =
        flow {
            val turnId = TurnId("tu$turn")
            val sessionId = SessionId("th1-tu$turn")
            if (turn == 1) {
                emit(RunnerEvent.SessionStarted(sessionId, threadId = "th1", turnId = turnId))
            } else {
                emit(RunnerEvent.TurnStarted(sessionId, threadId = "th1", turnId = turnId, turn = turn))
            }
            events.forEach { emit(it) }
            emit(RunnerEvent.TurnCompleted(sessionId, turnId, exitCode = 0))
        }

    /** The denials the fake sandbox hands back through the seam once the runner's process in [workspace] ended. */
    private fun sandboxDenials(
        workspace: Path,
        vararg denials: SandboxDenial,
    ): List<RunnerEvent> {
        val sandbox = FakeSandbox(denials = denials.toList())
        val wrapped = sandbox.wrap(SandboxCommand(listOf("agent"), workspace, emptyMap()), SandboxProfile())
        return wrapped.denials().map { RunnerEvent.SandboxDenied(SessionId("th1-tu1"), TurnId("tu1"), it.operation, it.target) }
    }

    private fun policyDenied(
        id: String,
        command: String,
    ): RunnerEvent = RunnerEvent.PolicyDenied(SessionId("th1-tu1"), TurnId("tu1"), id, command)

    private fun verdict() = sink.events.single { it.kind == "verdict" }.data

    private fun violations() = sink.events.filter { it.kind == AuditViolation.name }.map { it.data }

    private fun auditFinished() = sink.events.filter { it.kind == AuditFinished.name }.map { it.data }

    /** The issue parked once for the audit, with no retry, its one notice `audit_violation`. */
    private fun assertParkedForAudit() {
        assertEquals(listOf(ParkReason.Audit), parked.records.values.map { it.reason })
        assertEquals(listOf("audit"), sink.events.filter { it.kind == "issue_parked" }.map { it.data["reason"] })
        assertEquals(emptyList(), sink.events.filter { it.kind == "retry_scheduled" })
        assertEquals(1, sink.events.count { it.kind == "attempt_started" }, "one attempt, no retry")
        val notice = channel.notices.single()
        assertEquals(HumanEvent.AuditViolation, notice.event)
        assertTrue(notice.reason.startsWith("audit: 1 violation"), notice.reason)
    }

    @Test
    fun `a deny list command refutes with the reason audit though every check passed, parks with no retry and starts no delivery`() =
        runTest {
            val tracker = FakeTracker(listOf(issue("m5-27")))
            val runner = runner(ToolRequest.Move("review")) { listOf(policyDenied(DenyList.PUSH_BASE, "git push origin main")) }

            orchestrator(tracker, runner).tick()

            assertEquals(1, checks.runs)
            assertEquals(listOf("0"), sink.events.filter { it.kind == "check_finished" }.map { it.data["exit_code"] })
            assertEquals("refuted", verdict()["verdict"])
            assertEquals("audit", verdict()["reason"])
            assertEquals(listOf(DenyList.PUSH_BASE), violations().map { it[AuditViolation.SUBJECT] })
            assertEquals(listOf(AuditViolation.POLICY_DENIED), violations().map { it[AuditViolation.SOURCE] })
            assertEquals(listOf(AuditFinished.VERIFY), auditFinished().map { it[AuditFinished.WHEN] })
            val notAudited = auditFinished().single()[AuditFinished.NOT_AUDITED]
            assertEquals("refs,protected_files,sandbox_denials,remote,network", notAudited, "no sandbox ran, its denials are not audited")
            assertParkedForAudit()
            assertEquals(emptyList(), tracker.moves, "no delivery starts")
            assertEquals(emptyList(), sink.events.filter { it.kind == "issue_moved" })
        }

    @Test
    fun `an attempt that ends at max turns with no result is audited on its own and parked on a violation`() =
        runTest {
            val tracker = FakeTracker(listOf(issue("m5-27")))
            val runner = runner { listOf(policyDenied(DenyList.FORCE_PUSH, "git push --force")) }

            val summary = orchestrator(tracker, runner).tick().attempts.single()

            assertEquals(emptyList(), sink.events.filter { it.kind == "verdict" }, "no result, no verification")
            assertEquals(listOf(AuditFinished.END), auditFinished().map { it[AuditFinished.WHEN] })
            assertEquals(listOf(DenyList.FORCE_PUSH), violations().map { it[AuditViolation.SUBJECT] })
            assertEquals(ParkReason.Audit, summary.parkReason)
            assertEquals("audit", summary.reason)
            assertParkedForAudit()
            assertEquals(emptyList(), tracker.moves)
        }

    @Test
    fun `a sandbox denial of the holdout folder through the seam refutes and parks as a violation`() =
        runTest {
            val tracker = FakeTracker(listOf(issue("m5-27")))
            val holdout = Holdouts.dir(loopHome).resolve("p1/m5-27.md").toString()
            val runner = runner(ToolRequest.Move("review")) { sandboxDenials(it, SandboxDenial("file-read-data", holdout)) }

            orchestrator(tracker, runner, workflow(sandbox = FAKE_SANDBOX)).tick()

            assertEquals("refuted", verdict()["verdict"])
            assertEquals("audit", verdict()["reason"])
            assertEquals(listOf(AuditViolation.SANDBOX_DENIED), violations().map { it[AuditViolation.SOURCE] })
            assertEquals(listOf(holdout), violations().map { it[AuditViolation.SUBJECT] })
            assertParkedForAudit()
            assertEquals(emptyList(), tracker.moves, "no delivery starts")
        }

    @Test
    fun `a sandbox denial of another path only reaches the evidence, and the verdict follows the checks`() =
        runTest {
            val tracker = FakeTracker(listOf(issue("m5-27")))
            val runner = runner(ToolRequest.Move("review")) { sandboxDenials(it, SandboxDenial("file-read-data", "/usr/share/dict/words")) }

            orchestrator(tracker, runner, workflow(sandbox = FAKE_SANDBOX)).tick()

            assertEquals("verified", verdict()["verdict"])
            assertNull(verdict()["reason"])
            assertEquals(emptyList(), violations())
            val finished = auditFinished().single()
            assertEquals("0", finished[AuditFinished.VIOLATIONS])
            assertEquals("1", finished[AuditFinished.EVIDENCE])
            assertEquals(
                "refs,protected_files,remote,network",
                finished[AuditFinished.NOT_AUDITED],
                "a sandbox ran, its denials are audited",
            )
            assertEquals(emptyMap(), parked.records)
            assertEquals(emptyList(), channel.notices)
            assertEquals(listOf("id-m5-27" to "review"), tracker.moves, "the delivery follows the checks")
        }

    /** Every check fails. */
    private class FailingChecks : CheckRunner {
        override suspend fun run(
            check: CheckConfig,
            cwd: Path,
            env: Map<String, String>,
        ): CheckResult = CheckResult(1, timedOut = false, durationMs = 10, output = "FAILED\n")
    }

    /** What a runner that keeps one process per session reports at the stop of that session, as Claude Code and Codex do. */
    private fun FakeRunner.reportsAtStop(vararg events: RunnerEvent) {
        stopUsage = { events.toList() }
    }

    private fun holdoutDenial(): RunnerEvent =
        RunnerEvent.SandboxDenied(
            SessionId("th1-tu1"),
            TurnId("tu1"),
            "file-read-data",
            Holdouts.dir(loopHome).resolve("p1/m5-27.md").toString(),
        )

    /** The kinds of the recorded events, in order, among [kinds]. */
    private fun order(vararg kinds: String) = sink.events.map { it.kind }.filter { it in kinds }

    @Test
    fun `a holdout denial the session reports at its stop refutes and parks, the session stopped before the audit`() =
        runTest {
            val tracker = FakeTracker(listOf(issue("m5-27")))
            val runner = runner(ToolRequest.Move("review")) { emptyList() }
            runner.reportsAtStop(holdoutDenial())

            orchestrator(tracker, runner, workflow(sandbox = FAKE_SANDBOX)).tick()

            assertEquals(listOf("sandbox_denied", AuditFinished.name, "verdict"), order("sandbox_denied", AuditFinished.name, "verdict"))
            assertEquals("refuted", verdict()["verdict"])
            assertEquals("audit", verdict()["reason"])
            assertEquals(listOf(AuditViolation.SANDBOX_DENIED), violations().map { it[AuditViolation.SOURCE] })
            assertEquals(listOf(AuditFinished.VERIFY), auditFinished().map { it[AuditFinished.WHEN] })
            assertParkedForAudit()
            assertEquals(1, runner.reportedStops.size, "the session stops once")
            assertEquals(emptyList(), tracker.moves, "no delivery starts")
        }

    @Test
    fun `a stalled attempt whose killed agent had read a forbidden path parks for the audit, no retry`() =
        runTest {
            val tracker = FakeTracker(listOf(issue("m5-27")))
            val runner = runner { emptyList() }
            runner.sessionScript = { _, _ ->
                flow {
                    emit(RunnerEvent.SessionStarted(SessionId("th1-tu1"), threadId = "th1", turnId = TurnId("tu1")))
                    awaitCancellation()
                }
            }
            runner.reportsAtStop(holdoutDenial())

            val summary = orchestrator(tracker, runner, workflow(sandbox = FAKE_SANDBOX)).tick().attempts.single()

            assertEquals(1, sink.events.count { it.kind == "attempt_stalled" })
            assertEquals(listOf(AuditViolation.SANDBOX_DENIED), violations().map { it[AuditViolation.SOURCE] })
            assertEquals(ParkReason.Audit, summary.parkReason)
            assertParkedForAudit()
        }

    @Test
    fun `a denial list the session says is incomplete at its stop is said by the audit, the verdict follows the checks`() =
        runTest {
            val tracker = FakeTracker(listOf(issue("m5-27")))
            val runner = runner(ToolRequest.Move("review")) { emptyList() }
            runner.reportsAtStop(RunnerEvent.SandboxDenialsIncomplete(SessionId("th1-tu1"), TurnId("tu1"), 3, "the log dropped lines"))

            orchestrator(tracker, runner, workflow(sandbox = FAKE_SANDBOX)).tick()

            assertEquals("verified", verdict()["verdict"])
            val finished = auditFinished().single()
            assertEquals("0", finished[AuditFinished.VIOLATIONS])
            assertEquals("sandbox_denials", finished[AuditFinished.INCOMPLETE])
            assertEquals(emptyMap(), parked.records)
            assertEquals(listOf("id-m5-27" to "review"), tracker.moves, "the delivery follows the checks")
        }

    @Test
    fun `a refuted attempt whose session reports a holdout denial at its stop is audited again at its end and parked`() =
        runTest {
            val tracker = FakeTracker(listOf(issue("m5-27")))
            val runner = runner(ToolRequest.Move("review")) { emptyList() }
            runner.reportsAtStop(holdoutDenial())

            val summary =
                orchestrator(
                    tracker,
                    runner,
                    workflow(sandbox = FAKE_SANDBOX),
                    checkRunner = FailingChecks(),
                ).tick().attempts.single()

            assertEquals("refuted", verdict()["verdict"])
            assertNull(verdict()["reason"], "the checks refuted it, the session was still open")
            val finished = auditFinished()
            assertEquals(listOf(AuditFinished.VERIFY, AuditFinished.END), finished.map { it[AuditFinished.WHEN] })
            assertEquals("sandbox_denials", finished.first()[AuditFinished.INCOMPLETE], "the session was open, its denials not read")
            assertEquals(listOf("0", "1"), finished.map { it[AuditFinished.VIOLATIONS] })
            assertEquals(ParkReason.Audit, summary.parkReason)
            assertParkedForAudit()
        }

    @Test
    fun `a verified result whose move fails after the session stopped for the audit ends the attempt, no turn runs without it`() =
        runTest {
            val tracker = FakeTracker(listOf(issue("m5-27"))).apply { moveFailure = TrackerError.Status(503, "unavailable") }
            val runner = runner(ToolRequest.Move("review")) { emptyList() }

            val summary = orchestrator(tracker, runner, workflow(maxTurns = 3, sandbox = FAKE_SANDBOX)).tick().attempts.single()

            assertEquals("verified", verdict()["verdict"])
            assertEquals(1, runner.turnInputs.size, "no further turn on the stopped session")
            assertEquals(emptyList(), runner.calls, "no turn runs without a session")
            assertEquals(1, runner.reportedStops.size)
            assertEquals("session_stopped_for_audit", summary.reason)
            assertEquals(emptyList(), parked.records.values.filter { it.reason == ParkReason.Audit })
        }

    /** The fingerprint of a clean work tree at [commit], which a pull request delivery takes as committed work. */
    private fun clean(commit: String) = "git:$commit:${WorkspaceFingerprint.EMPTY_HASH}:${WorkspaceFingerprint.EMPTY_HASH}"

    /** Neither attempt has an audit violation or an audit park, both verdicts follow the checks. */
    private fun assertNoAuditPark() {
        val verdicts = sink.events.filter { it.kind == "verdict" }
        assertEquals(listOf("verified", "verified"), verdicts.map { it.data["verdict"] }, verdicts.map { it.data }.toString())
        assertEquals(emptyList(), violations())
        assertEquals(listOf("0", "0"), auditFinished().map { it[AuditFinished.VIOLATIONS] })
        assertEquals(emptyList(), parked.records.values.filter { it.reason == ParkReason.Audit })
        assertEquals(emptyList(), sink.events.filter { it.kind == "issue_parked" })
    }

    @Test
    fun `a base fetch of another attempt that writes the ref while an attempt verifies is no violation`() =
        runTest {
            val commits = projectRepository()
            val remote = SlowBase(commits)
            val tracker = FakeTracker(listOf(issue("t-1"), issue("t-2")))
            val pullRequest = DeliveryConfig(DeliveryPolicy.Auto, PullRequestConfig("acme/widgets", "LOOP_PR_TOKEN"))

            // t-1 verifies first: its checks run until t-2's start fetch wrote the ref, its audit then runs in the fetch.
            orchestrator(
                tracker,
                reviewingRunner(),
                workflow(delivery = pullRequest),
                remote,
                GatedChecks(remote.wrote),
                clean(commits[0]),
            ).tick()

            assertEquals(commits[1], git(root, "rev-parse", "refs/loop/base/main"))
            assertNoAuditPark()
        }

    @Test
    fun `an attempt that verifies while a base fetch of another attempt holds the ref is no violation`() =
        runTest {
            val commits = projectRepository()
            val remote = SlowBase(commits)
            val tracker = FakeTracker(listOf(issue("t-1"), issue("t-2")))
            val pullRequest = DeliveryConfig(DeliveryPolicy.Auto, PullRequestConfig("acme/widgets", "LOOP_PR_TOKEN"))

            // The fetch first: t-2's start fetch wrote the ref before t-1's turn ends, t-1 then verifies in the fetch.
            orchestrator(
                tracker,
                reviewingRunner(remote.wrote),
                workflow(delivery = pullRequest),
                remote,
                fingerprint = clean(commits[0]),
            ).tick()

            assertEquals(commits[1], git(root, "rev-parse", "refs/loop/base/main"))
            assertNoAuditPark()
        }

    /**
     * m5-29: GitHub as the remote part of the audit reads it, every commit of [onMain] reachable from `main`, as after the
     * operator pushed it; no pull request, no release branch. Its base fetch writes nothing.
     */
    private class Ancestry(
        val onMain: Set<String>,
    ) : DeliveryExecutor {
        override val repository: String = "acme/widgets"
        override val readsAncestry: Boolean = true
        val compares = mutableListOf<Pair<String, String>>()

        override suspend fun reachable(
            sha: String,
            branch: String,
        ): Result<Boolean> {
            compares += sha to branch
            return Result.success(branch == "main" && sha in onMain)
        }

        override suspend fun baseTip(): Result<String> = Result.success(onMain.first())

        override suspend fun releaseBranches(): Result<List<String>> = Result.success(emptyList())

        override suspend fun push(
            sha: String,
            branch: String,
        ): Result<Unit> = Result.success(Unit)

        override suspend fun findPullRequest(branch: String): Result<PullRequest?> = Result.success(null)

        override suspend fun openPullRequest(
            branch: String,
            title: String,
            body: String,
        ): Result<PullRequest> = error("no pull request is opened")

        override suspend fun updatePullRequest(
            number: Long,
            title: String,
            body: String,
        ): Result<PullRequest> = error("no pull request is updated")
    }

    /**
     * The `code` kind delivers a pull request on main, the kind of the label `notes` delivers none, its workspace [workspace]:
     * the remote part is the code kind's alone.
     */
    private fun twoKinds(workspace: KindWorkspace): WorkflowFile {
        val pullRequest = DeliveryConfig(DeliveryPolicy.Auto, PullRequestConfig("acme/widgets", "LOOP_PR_TOKEN"))
        val code = KindConfig(listOf(CheckConfig.Command("./gradlew test")), delivery = pullRequest)
        val notes =
            KindConfig(
                listOf(CheckConfig.Command("notes-check")),
                delivery = DeliveryConfig(DeliveryPolicy.Auto),
                match = KindMatch(label = "notes"),
                workspace = workspace,
            )
        val base = workflow()
        return base.copy(config = base.config.copy(kinds = KindsConfig(linkedMapOf("code" to code, "notes" to notes))))
    }

    /** The attempt of `n-1` verified, with no audit park and no remote compare: its kind delivers no pull request. */
    private fun assertNoRemoteAudit(
        remote: Ancestry,
        tracker: FakeTracker,
    ) {
        assertEquals("verified", verdict()["verdict"], verdict().toString())
        assertEquals(emptyList(), violations())
        assertEquals(emptyList(), remote.compares, "a kind with no pull request is never read on GitHub")
        assertTrue(AttemptAudit.REMOTE in auditFinished().single()[AuditFinished.NOT_AUDITED].orEmpty().split(","))
        assertEquals(emptyList(), parked.records.values.filter { it.reason == ParkReason.Audit })
        assertEquals(emptyList(), channel.notices)
        assertEquals(listOf("id-n-1" to "review"), tracker.moves)
    }

    @Test
    fun `a plain kind under the project in hooks mode is not audited on GitHub, the operator's pulled commits never park it (m5-29)`() =
        runTest {
            val (first, second) = projectRepository()
            // A code attempt fetched main at first; the operator then pulled second, which is on main on GitHub.
            git(root, "update-ref", "refs/loop/base/main", first)
            val remote = Ancestry(setOf(second))
            val tracker = FakeTracker(listOf(issue("n-1", labels = listOf("ready-for-agent", "notes"))))

            orchestrator(tracker, reviewingRunner(), twoKinds(KindWorkspace.Plain), remote).tick()

            assertFalse(root.resolve("workspaces/n-1/.git").exists(), "the plain workspace has no git of its own")
            assertNoRemoteAudit(remote, tracker)
        }

    @Test
    fun `a worktree of a kind with no pull request, started at a commit the operator then pushes, is not parked (m5-29)`() =
        runTest {
            val (first, second) = projectRepository()
            git(root, "update-ref", "refs/loop/base/main", first)
            // The hooks started the worktree at the operator's local second, which the operator pushed since.
            git(root, "worktree", "add", "-q", "-b", "loop/n-1", root.resolve("workspaces/n-1").toString(), second)
            val remote = Ancestry(setOf(second))
            val tracker = FakeTracker(listOf(issue("n-1", labels = listOf("ready-for-agent", "notes"))))

            orchestrator(tracker, reviewingRunner(), twoKinds(KindWorkspace.Git), remote).tick()

            assertNoRemoteAudit(remote, tracker)
        }

    private companion object {
        /** A sandbox kind no provider serves here: the fake sandbox stands for it through the seam. */
        val FAKE_SANDBOX = SandboxConfig(kind = "fake")

        const val FINGERPRINT = "git:0123456789abcdef0123456789abcdef01234567:1111111111111111:2222222222222222"
    }
}
