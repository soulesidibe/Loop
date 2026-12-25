package loop.core.verify

import kotlinx.coroutines.test.runTest
import loop.api.AttemptId
import loop.api.CommentThread
import loop.api.FrozenAcceptanceCommands
import loop.api.FrozenCommands
import loop.api.ProjectId
import loop.api.Redactor
import loop.api.RunId
import loop.api.SecretRedactor
import loop.api.ThreadComment
import loop.core.delivery.PullRequestDelivery
import loop.core.events.CheckEvent
import loop.core.events.CheckFinished
import loop.core.events.CheckStarted
import loop.core.events.EventDefinition
import loop.core.events.IssueMoved
import loop.core.events.Verdict
import loop.core.kinds.IssueKind
import loop.core.log.KeyValueLog
import loop.core.log.LogContext
import loop.core.orchestrator.FIXED_NOW
import loop.core.orchestrator.FakeTracker
import loop.core.orchestrator.FixedClock
import loop.core.orchestrator.issue
import loop.core.waiting.Wait
import loop.core.workflow.AgentConfig
import loop.core.workflow.ChannelConfig
import loop.core.workflow.CheckConfig
import loop.core.workflow.DeliveryConfig
import loop.core.workflow.DeliveryPolicy
import loop.core.workflow.KindConfig
import loop.core.workflow.KindsConfig
import loop.core.workflow.LiveTrackers
import loop.core.workflow.WorkflowConfig
import loop.core.workflow.WorkflowFile
import loop.core.workflow.commandRunner
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * m4-54: a [Verification] runs outside the orchestrator, on what its [VerificationHost] gives, so `loop replay` can call
 * it. The checks, the verdict and the delivery are covered by the orchestrator tests; these prove the seam.
 */
class VerificationTest {
    private val root: Path = createTempDirectory("loop-verification").toRealPath()
    private val todo = issue("v-1", description = "Some work")
    private val tracker = FakeTracker(listOf(todo)).apply { definedStatesOverride = listOf("todo", "review", "done") }
    private val recorded = mutableListOf<Pair<String, Map<String, String>>>()
    private val envs = mutableListOf<Map<String, String>>()
    private val passing =
        CheckRunner { _, _, env ->
            envs += env
            CheckResult(0, timedOut = false, durationMs = 1, output = "ok")
        }

    private class FakeHost(
        override val tracker: FakeTracker,
        override val loopHome: Path,
    ) : VerificationHost {
        val approvalWaits = mutableListOf<Pair<Wait.Approval, String>>()
        val logLines = mutableListOf<String>()
        var fingerprint = "git:abc123"
        var diffStatError: Exception? = null

        override val projectId = ProjectId("p")
        override val runId = RunId("r-1")
        override val log = KeyValueLog(out = { logLines += it }, clock = FixedClock(), redactor = Redactor.NONE)
        override val clock = FixedClock()
        override val redactor = SecretRedactor()
        override val io = kotlin.coroutines.EmptyCoroutineContext
        override val fingerprinter = Fingerprinter { Result.success(fingerprint) }
        override val evidence = EvidenceWriter.NONE
        override val frozenCommands = FrozenAcceptanceCommands.NONE
        override val model: String? = null
        override val postedDeliverables: MutableSet<String> = mutableSetOf()

        override suspend fun freezeAcceptanceCommands(
            issueId: String,
            identifier: String,
            criteria: List<AcceptanceCriterion>,
            digest: String,
            record: suspend (EventDefinition, Map<String, String>) -> Unit,
        ): Result<FrozenCommands> =
            Result.success(FrozenCommands(projectId, issueId, identifier, digest, criteria.commands.size, FIXED_NOW))

        override suspend fun fetchBase(workflow: WorkflowFile): Result<String> = Result.failure(IllegalStateException("no base"))

        override fun liveTrackers(workflow: WorkflowFile): LiveTrackers = LiveTrackers.of(workflow.trackers)

        override fun pullRequestDelivery(
            workflow: WorkflowFile,
            record: suspend (EventDefinition, Map<String, String>) -> Unit,
        ): PullRequestDelivery = error("no pull request delivery in this test")

        override suspend fun projectCommit(
            workflow: WorkflowFile,
            ref: String,
        ): String = "b".repeat(40)

        override suspend fun diffStat(
            workspace: Path,
            base: String,
            head: String,
        ): List<DiffEntry>? = diffStatError?.let { throw it }

        override fun awaitsApproval(issueId: String): Boolean = approvalWaits.any { it.first.issueId == issueId }

        override suspend fun startApprovalWait(
            wait: Wait.Approval,
            reason: String,
        ) {
            approvalWaits += wait to reason
        }
    }

    private val host = FakeHost(tracker, root.resolve("home"))

    private fun workflow(
        kind: KindConfig,
        channel: ChannelConfig = ChannelConfig(),
    ) = WorkflowFile(
        config =
            WorkflowConfig(
                agent = AgentConfig(maxTurns = 1),
                kinds = KindsConfig(linkedMapOf(KindsConfig.CODE to kind)),
                channel = channel,
            ),
        path = root.resolve("WORKFLOW.md"),
        trackerKind = "files",
        trackerDir = root.resolve(".loop/issues"),
        activeStates = listOf("todo"),
        terminalStates = listOf("done"),
        requiredLabels = listOf("ready-for-agent"),
        workspaceRoot = root.resolve("workspaces"),
        runner = commandRunner("./agent.sh"),
        pollingIntervalMs = 1_000,
        promptTemplate = "Work on {{ issue.identifier }}",
    )

    private fun verification(
        kind: KindConfig,
        channel: ChannelConfig = ChannelConfig(),
        runner: CheckRunner = passing,
    ) = Verification(
        todo.id,
        todo.identifier,
        todo.description,
        AttemptId("a-1"),
        workflow(kind, channel),
        IssueKind(KindsConfig.CODE, kind),
        root,
        runner,
        { definition, data -> recorded += definition.name to data },
        { LogContext() },
        blockedReason = null,
        host = host,
    )

    private fun names() = recorded.map { it.first }

    @Test
    fun `a passing check is verified and an auto delivery moves the issue through the host's tracker`() =
        runTest {
            val kind = KindConfig(listOf(CheckConfig.Command("true")), delivery = DeliveryConfig(DeliveryPolicy.Auto))
            val verification = verification(kind)

            assertTrue(verification.verify())
            assertNull(verification.deliver("review"))

            assertEquals(listOf(CheckStarted.name, CheckFinished.name, Verdict.name, IssueMoved.name), names())
            assertEquals(Verification.VERIFIED, recorded.single { it.first == Verdict.name }.second[Verdict.VERDICT])
            assertEquals("git:abc123", recorded.single { it.first == Verdict.name }.second[Verdict.FINGERPRINT])
            assertEquals(listOf(todo.id to "review"), tracker.moves)
            // The check runs with the run and attempt of the host and the verification, never more.
            assertEquals("r-1", envs.single()["LOOP_RUN_ID"])
            assertEquals("a-1", envs.single()["LOOP_ATTEMPT_ID"])
            assertEquals("p", envs.single()["LOOP_PROJECT_ID"])
        }

    @Test
    fun `a human delivery starts its approval wait through the host`() =
        runTest {
            val kind = KindConfig(listOf(CheckConfig.Command("true")), delivery = DeliveryConfig(DeliveryPolicy.Human))
            val verification = verification(kind)

            assertTrue(verification.verify())
            assertNull(verification.deliver("review"))

            val (wait, reason) = host.approvalWaits.single()
            assertEquals(todo.id, wait.issueId)
            assertEquals(RunId("r-1"), wait.runId)
            assertEquals("a verified result waits for approval to move to review", reason)
            assertTrue(tracker.moves.isEmpty())
        }

    @Test
    fun `op-17 a diff scale git cannot count is logged at warn, and the approval wait starts without it`() =
        runTest {
            host.fingerprint = "git:${"a".repeat(40)}:${WorkspaceFingerprint.EMPTY_HASH}:${WorkspaceFingerprint.EMPTY_HASH}"
            host.diffStatError = IOException("git diff exited with code 128: fatal: bad object")
            tracker.thread = ChannelThread
            val kind = KindConfig(listOf(CheckConfig.Command("true")), delivery = DeliveryConfig(DeliveryPolicy.Human))
            val verification = verification(kind, ChannelConfig(comments = true))

            assertTrue(verification.verify())
            assertNull(verification.deliver("review"))

            val (wait, _) = host.approvalWaits.single()
            assertNull(wait.diff)
            val warned = host.logLines.filter { "event=diff_scale" in it }
            assertEquals(1, warned.size, host.logLines.joinToString("\n"))
            assertTrue("level=warn" in warned.single(), warned.single())
            assertTrue("fatal: bad object" in warned.single(), warned.single())
        }

    /** A comment thread with nothing in it, so the comment channel is on for the issue. */
    private object ChannelThread : CommentThread {
        override suspend fun comments(): Result<List<ThreadComment>> = Result.success(emptyList())

        override suspend fun tokenOwner(): Result<String> = Result.success("octocat")
    }

    @Test
    fun `a kind with no check is unverified with its reason`() =
        runTest {
            val verification = verification(KindConfig(emptyList()))

            verification.prepare()
            assertFalse(verification.hasChecks)
            assertFalse(verification.verify())

            assertEquals(Verification.NO_CHECK, verification.unverified)
            assertEquals(listOf(Verdict.name), names())
            assertEquals(Verification.UNVERIFIED, recorded.single().second[Verdict.VERDICT])
        }

    /** What an `ios_ui_test` gives when `xcodebuild` exits 0 and its filters matched no test. */
    private val noTestRan = CheckRunner { _, _, _ -> CheckResult(0, timedOut = false, durationMs = 1, startError = "no test ran") }

    @Test
    fun `a check that exits 0 with a start error is unverified with its reason and never reruns`() =
        runTest {
            val check = CheckConfig.IosUiTest(project = "App.xcodeproj", scheme = "App")
            val verification = verification(KindConfig(listOf(check)), runner = noTestRan)

            assertFalse(verification.verify())

            assertEquals("check 0 could not run: no test ran", verification.unverified)
            assertEquals(listOf(CheckStarted.name, CheckFinished.name, Verdict.name), names())
            assertEquals(Verification.UNVERIFIED, recorded.last().second[Verdict.VERDICT])
            assertTrue(tracker.moves.isEmpty())
        }

    @Test
    fun `a holdout that exits 0 with a start error could not run`() =
        runTest {
            val kind = KindConfig(listOf(CheckConfig.Command("true")), holdout = listOf(CheckConfig.Command("hidden")))
            val runner =
                CheckRunner.byProcess { check, cwd, env, process ->
                    (if (process == CheckProcess.HOLDOUT) noTestRan else passing).run(check, cwd, env)
                }
            val verification = verification(kind, runner = runner)

            assertFalse(verification.verify())

            assertEquals("hidden check 1 could not run", verification.unverified)
            val finished = recorded.filter { it.first == CheckFinished.name }
            assertEquals(2, finished.size)
            assertEquals(CheckEvent.COULD_NOT_RUN, finished.last().second[CheckEvent.RESULT])
        }
}
