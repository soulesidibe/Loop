package loop.core.verify

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import loop.api.AttemptId
import loop.api.FakeSandbox
import loop.api.FrozenAcceptanceCommands
import loop.api.FrozenCommands
import loop.api.IncompleteDenialsException
import loop.api.ProjectId
import loop.api.Redactor
import loop.api.RunId
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import loop.api.SecretRedactor
import loop.core.delivery.PullRequestDelivery
import loop.core.events.CheckFinished
import loop.core.events.EventDefinition
import loop.core.events.SandboxDenialsIncomplete
import loop.core.events.SandboxDenied
import loop.core.kinds.IssueKind
import loop.core.log.KeyValueLog
import loop.core.log.LogContext
import loop.core.orchestrator.FIXED_NOW
import loop.core.orchestrator.FakeTracker
import loop.core.orchestrator.FixedClock
import loop.core.orchestrator.issue
import loop.core.sandbox.CheckSandbox
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.SandboxConfig
import loop.core.waiting.Wait
import loop.core.workflow.AgentConfig
import loop.core.workflow.CheckConfig
import loop.core.workflow.KindConfig
import loop.core.workflow.KindsConfig
import loop.core.workflow.LiveTrackers
import loop.core.workflow.WorkflowConfig
import loop.core.workflow.WorkflowFile
import loop.core.workflow.commandRunner
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * m5-23: the checks and holdouts Loop starts itself go through the sandbox seam when the workflow has one, each in its
 * own profile, and the core records each denial the seam hands back as a `sandbox_denied` event of the kind `check` or
 * `holdout`. The fake sandbox runs the command unwrapped and hands back scripted denials, so this runs without macOS.
 * The root's name never starts with `loop`, which every profile denies in the temporary folders.
 */
class CheckSandboxDeniedTest {
    private val root: Path = createTempDirectory("check-sandbox").toRealPath()
    private val home: Path = root.resolve("home").createDirectories()
    private val loopHome: Path = home.resolve(".loop").createDirectories()
    private val workspaceRoot: Path = root.resolve("workspaces").createDirectories()
    private val workspace: Path = workspaceRoot.resolve("v-1").createDirectories()
    private val todo = issue("v-1", description = "Some work")
    private val tracker = FakeTracker(listOf(todo)).apply { definedStatesOverride = listOf("todo", "review", "done") }
    private val recorded = mutableListOf<Pair<String, Map<String, String>>>()
    private val denial = SandboxDenial("file-read-data", home.resolve(".ssh/id_ed25519").toString())

    private val hostPaths =
        HostPaths(
            home = home,
            userTemp = root.resolve("T").createDirectories(),
            userCache = root.resolve("C").createDirectories(),
            keychainFile = home.resolve("Library/Keychains/loop.keychain-db"),
            agentPath = "/usr/bin:/bin",
        )

    private fun runner(sandbox: Sandbox) =
        CoreCheckRunner(
            sandbox =
                Result.success(
                    CheckSandbox(
                        sandbox = sandbox,
                        config = SandboxConfig(kind = sandbox.kind),
                        deny = DenyList(),
                        loopHome = loopHome,
                        workspaceRoot = workspaceRoot,
                        host = hostPaths,
                        tempRoot = root.resolve("T"),
                    ),
                ),
        )

    private class FakeHost(
        override val tracker: FakeTracker,
        override val loopHome: Path,
    ) : VerificationHost {
        override val projectId = ProjectId("p")
        override val runId = RunId("r-1")
        override val log = KeyValueLog(out = {}, clock = FixedClock(), redactor = Redactor.NONE)
        override val clock = FixedClock()
        override val redactor = SecretRedactor()

        // Real time: the checks start real processes, whose timeout must not run on the test's virtual clock.
        override val io = Dispatchers.IO
        override val fingerprinter = Fingerprinter { Result.success("git:abc123") }
        override val evidence = EvidenceWriter.NONE
        override val frozenCommands = FrozenAcceptanceCommands.NONE
        override val model: String? = null
        override val postedDeliverables: MutableSet<String> = mutableSetOf()

        override suspend fun freezeAcceptanceCommands(
            issueId: String,
            identifier: String,
            commands: List<String>,
            digest: String,
            record: suspend (EventDefinition, Map<String, String>) -> Unit,
        ): Result<FrozenCommands> = Result.success(FrozenCommands(projectId, issueId, identifier, digest, commands.size, FIXED_NOW))

        override suspend fun fetchBase(workflow: WorkflowFile): Result<String> = Result.failure(IllegalStateException("no base"))

        override fun liveTrackers(workflow: WorkflowFile): LiveTrackers = LiveTrackers.of(workflow.trackers)

        override fun pullRequestDelivery(
            workflow: WorkflowFile,
            record: suspend (EventDefinition, Map<String, String>) -> Unit,
        ): PullRequestDelivery = error("no pull request delivery in this test")

        override fun awaitsApproval(issueId: String): Boolean = false

        override suspend fun startApprovalWait(
            wait: Wait.Approval,
            reason: String,
        ) = Unit
    }

    private fun verification(
        kind: KindConfig,
        checks: CheckRunner,
    ): Verification {
        val workflow =
            WorkflowFile(
                config = WorkflowConfig(agent = AgentConfig(maxTurns = 1), kinds = KindsConfig(linkedMapOf(KindsConfig.CODE to kind))),
                path = root.resolve("WORKFLOW.md"),
                trackerKind = "files",
                trackerDir = root.resolve(".loop/issues"),
                activeStates = listOf("todo"),
                terminalStates = listOf("done"),
                requiredLabels = listOf("ready-for-agent"),
                workspaceRoot = workspaceRoot,
                runner = commandRunner("./agent.sh"),
                pollingIntervalMs = 1_000,
                promptTemplate = "Work on {{ issue.identifier }}",
            )
        return Verification(
            todo.id,
            todo.identifier,
            todo.description,
            AttemptId("a-1"),
            workflow,
            IssueKind(KindsConfig.CODE, kind),
            workspace,
            checks,
            { definition, data -> recorded += definition.name to data },
            { LogContext() },
            blockedReason = null,
            host = FakeHost(tracker, loopHome),
        )
    }

    private fun denied() = recorded.filter { it.first == SandboxDenied.name }.map { it.second }

    @Test
    fun `a denial on a visible check ends as a sandbox_denied event of the kind check`() =
        runTest {
            val sandbox = FakeSandbox(denials = listOf(denial))
            val kind = KindConfig(listOf(CheckConfig.Command("true")))

            assertTrue(verification(kind, runner(sandbox)).verify(), recorded.toString())

            val event = denied().single()
            assertEquals(SandboxDenied.CHECK, event[SandboxDenied.PROCESS])
            assertEquals("file-read-data", event[SandboxDenied.OPERATION])
            assertEquals(denial.target, event[SandboxDenied.TARGET])
            // Recorded with the check it belongs to, before the check's own end.
            assertTrue(recorded.indexOfFirst { it.first == SandboxDenied.name } < recorded.indexOfFirst { it.first == CheckFinished.name })
            val wrapped = sandbox.wrapped.single()
            assertEquals(listOf("sh", "-lc", "true"), wrapped.command.argv)
            assertEquals(workspace, wrapped.command.cwd)
            assertFalse(readsHoldouts(wrapped.profile), "a visible check reads the holdout folder")
        }

    @Test
    fun `a denial on a holdout check ends as a sandbox_denied event of the kind holdout`() =
        runTest {
            val sandbox = FakeSandbox(denials = listOf(denial))
            val kind = KindConfig(emptyList(), holdout = listOf(CheckConfig.Command("test -n \"\$LOOP_HOLDOUT\"")))

            assertTrue(verification(kind, runner(sandbox)).verify(), recorded.toString())

            val event = denied().single()
            assertEquals(SandboxDenied.HOLDOUT, event[SandboxDenied.PROCESS])
            assertEquals("file-read-data", event[SandboxDenied.OPERATION])
            assertEquals(denial.target, event[SandboxDenied.TARGET])
            val wrapped = sandbox.wrapped.single()
            assertEquals(Holdouts.dir(loopHome).toString(), wrapped.command.environment[Holdouts.ENV])
            assertTrue(readsHoldouts(wrapped.profile), "a holdout check cannot read the holdout folder")
        }

    @Test
    fun `denials a sandbox read only in part are kept, and the gap is a sandbox_denials_incomplete of the check`() =
        runTest {
            val partial =
                object : Sandbox {
                    override val kind = "fake"

                    override fun wrap(
                        command: SandboxCommand,
                        profile: SandboxProfile,
                    ): SandboxedCommand =
                        object : SandboxedCommand {
                            override val argv = command.argv
                            override val environment = command.environment

                            override fun denials(): List<SandboxDenial> =
                                throw IncompleteDenialsException("the end marker is missing", listOf(denial))
                        }
                }

            assertTrue(verification(KindConfig(listOf(CheckConfig.Command("true"))), runner(partial)).verify(), recorded.toString())

            assertEquals(SandboxDenied.CHECK, denied().single()[SandboxDenied.PROCESS])
            val gap = recorded.single { it.first == SandboxDenialsIncomplete.name }.second
            assertEquals(SandboxDenied.CHECK, gap[SandboxDenialsIncomplete.PROCESS])
            assertEquals(SandboxDenialsIncomplete.UNKNOWN, gap[SandboxDenialsIncomplete.DROPPED])
            assertTrue("the end marker is missing" in gap[SandboxDenialsIncomplete.REASON].orEmpty(), gap.toString())
        }

    @Test
    fun `a check whose sandbox cannot wrap it could not run, and never runs outside it`() =
        runTest {
            val refusing =
                object : Sandbox {
                    override val kind = "fake"

                    override fun wrap(
                        command: SandboxCommand,
                        profile: SandboxProfile,
                    ): SandboxedCommand = throw loop.api.SandboxException("the fake sandbox refuses")
                }
            val marker = workspace.resolve("ran.txt")

            val result = runner(refusing).run(CheckConfig.Command("touch '$marker'"), workspace, emptyMap(), CheckProcess.CHECK)

            assertTrue(result.couldNotRun.orEmpty().contains("the fake sandbox refuses"), result.toString())
            assertFalse(marker.toFile().exists(), "the check ran outside the sandbox")
        }

    /** Whether a process under [profile] reads the holdout folder: it is an exception, and not a secret. */
    private fun readsHoldouts(profile: SandboxProfile): Boolean {
        val dir = Holdouts.dir(loopHome).toString()
        return profile.exceptions.any { it.path == dir } && profile.secrets.none { it.path == dir }
    }
}
