package loop.core.verify

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import loop.api.AttemptId
import loop.api.FakeSandbox
import loop.api.FrozenAcceptanceCommands
import loop.api.FrozenCommands
import loop.api.IncompleteDenialsException
import loop.api.IsolatedGit
import loop.api.ProjectId
import loop.api.Redactor
import loop.api.RunId
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxPath.Match
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import loop.api.SecretRedactor
import loop.core.delivery.PullRequestDelivery
import loop.core.events.CheckFinished
import loop.core.events.EventDefinition
import loop.core.events.SandboxDenialsIncomplete
import loop.core.events.SandboxDenied
import loop.core.events.Verdict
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
import loop.core.sandbox.Profiles
import loop.core.sandbox.SandboxConfig
import loop.core.waiting.Wait
import loop.core.workflow.AgentConfig
import loop.core.workflow.CheckConfig
import loop.core.workflow.DeliveryConfig
import loop.core.workflow.DeliveryPolicy
import loop.core.workflow.KindConfig
import loop.core.workflow.KindsConfig
import loop.core.workflow.LiveTrackers
import loop.core.workflow.PullRequestConfig
import loop.core.workflow.WorkflowConfig
import loop.core.workflow.WorkflowFile
import loop.core.workflow.commandRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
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

    /** The project's object folder, which a `clone --shared` workspace borrows. */
    private val projectObjects: Path = root.resolve("project/.git/objects").createDirectories()

    private fun checkSandbox(sandbox: Sandbox) =
        CheckSandbox(
            sandbox = sandbox,
            config = SandboxConfig(kind = sandbox.kind),
            deny = DenyList(),
            loopHome = loopHome,
            workspaceRoot = workspaceRoot,
            host = hostPaths,
            tempRoot = hostPaths.userTemp,
            projectObjects = projectObjects,
        )

    private fun runner(sandbox: Sandbox) = CoreCheckRunner(sandbox = Result.success(checkSandbox(sandbox)))

    private class FakeHost(
        override val tracker: FakeTracker,
        override val loopHome: Path,
        override val fingerprinter: Fingerprinter = Fingerprinter { Result.success("git:abc123") },
    ) : VerificationHost {
        override val projectId = ProjectId("p")
        override val runId = RunId("r-1")
        override val log = KeyValueLog(out = {}, clock = FixedClock(), redactor = Redactor.NONE)
        override val clock = FixedClock()
        override val redactor = SecretRedactor()

        // Real time: the checks start real processes, whose timeout must not run on the test's virtual clock.
        override val io = Dispatchers.IO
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

        override fun awaitsApproval(issueId: String): Boolean = false

        override suspend fun startApprovalWait(
            wait: Wait.Approval,
            reason: String,
        ) = Unit
    }

    private fun verification(
        kind: KindConfig,
        checks: CheckRunner,
        fingerprinter: Fingerprinter? = null,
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
            host = fingerprinter?.let { FakeHost(tracker, loopHome, it) } ?: FakeHost(tracker, loopHome),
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
            assertEquals(sandboxedCheckCommand("true", wrapped.command.environment["PATH"]), wrapped.command.argv)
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

    @Test
    fun `a link a check leaves in its TMPDIR never makes Loop delete the link's target, and the folder goes`() =
        // Real time: the check is a real process, whose timeout must not run on runTest's virtual clock.
        runBlocking {
            val victim = home.resolve("Documents/victim").createDirectories()
            val file = victim.resolve("thesis.txt").also { it.writeText("keep me") }

            val result =
                runner(FakeSandbox()).run(
                    CheckConfig.Command("ln -s '$victim' \"\$TMPDIR/l\" && test -f \"\$TMPDIR/l/thesis.txt\""),
                    workspace,
                    emptyMap(),
                    CheckProcess.CHECK,
                )

            assertTrue(result.passed, result.toString())
            assertTrue(file.exists(), "Loop deleted the target of the check's link")
            assertEquals("keep me", file.readText())
            assertEquals(emptyList(), hostPaths.userTemp.listDirectoryEntries(), "the check's temporary folder stayed")
        }

    /** An `ios_ui_test` whose build runs [script] through [sandbox], with the [env] of the check. */
    private suspend fun iosBuild(
        sandbox: Sandbox?,
        script: String,
        env: Map<String, String> = emptyMap(),
        process: CheckProcess = CheckProcess.CHECK,
    ): CheckResult =
        CoreCheckRunner(
            sandbox = sandbox?.let { Result.success(checkSandbox(it)) },
            iosUiTestRunner = { check, cwd, given, build -> build.run(listOf("/bin/sh", "-c", script), cwd, given, check.timeoutMs) },
        ).run(CheckConfig.IosUiTest(project = "App.xcodeproj", scheme = "App"), workspace, env, process)

    @Test
    fun `the build of an iOS check keeps its user caches in its own temporary folder, which goes with it`() =
        // Real time: the build is a real process, whose timeout must not run on runTest's virtual clock.
        runBlocking {
            val script = "mkdir -p \"\$CFFIXED_USER_HOME/Library/Caches\" && echo \"\$CFFIXED_USER_HOME|\$TMPDIR|\$HOME\""

            for (process in listOf(CheckProcess.CHECK, CheckProcess.HOLDOUT)) {
                val sandbox = FakeSandbox()
                val result = iosBuild(sandbox, script, mapOf("HOME" to home.toString()), process)

                assertEquals(0, result.exitCode, result.toString())
                val (userHome, temp, homeOfBuild) = result.output.trim().split('|')
                assertEquals("$temp/user-home", userHome)
                assertEquals(home.toString(), homeOfBuild)
                assertTrue(
                    sandbox.wrapped
                        .single()
                        .profile.writable
                        .any { userHome.startsWith(it.path) },
                    "the build cannot write $userHome",
                )
                assertEquals(emptyList(), hostPaths.userTemp.listDirectoryEntries(), "the caches of the build stayed")
            }
        }

    @Test
    fun `a user home that the workflow names stays, and a build outside the sandbox gets none`() =
        runBlocking {
            val script = "echo \"[\$CFFIXED_USER_HOME]\""

            assertEquals("[/caches]", iosBuild(FakeSandbox(), script, mapOf("CFFIXED_USER_HOME" to "/caches")).output.trim())
            assertEquals("[]", iosBuild(sandbox = null, script).output.trim())
            // An empty value names no folder, so the build gets its own.
            val own = iosBuild(FakeSandbox(), script, mapOf("CFFIXED_USER_HOME" to "")).output.trim()
            assertTrue(own.endsWith("/user-home]"), own)
        }

    @Test
    fun `a check's temporary folder is named under Loop's prefix, so another check's profile denies it`() {
        val checks = checkSandbox(FakeSandbox())
        val mine = checks.newTemp()
        val other = checks.newTemp()

        assertTrue(mine.fileName.toString().startsWith(Profiles.LOOP_ENTRY_PREFIX), mine.toString())
        for (process in listOf(CheckProcess.CHECK, CheckProcess.HOLDOUT)) {
            val profile = checks.profile(process, workspace, mine)
            val denied = profile.denied.filter { it.match == Match.Prefix }.map { it.path }
            assertTrue(denied.any { other.toString().startsWith(it) }, "$process: the other check's folder $other is not denied: $denied")
            assertFalse(profile.exceptions.any { other.toString().startsWith(it.path) }, "$process: the other check's folder is excepted")
            assertTrue(profile.exceptions.any { it.path == mine.toString() }, "$process: the check's own folder is not excepted")
        }
    }

    @Test
    fun `an alternates line naming another folder than the project's objects adds no readable path`() {
        val info = workspace.resolve(".git/objects/info").createDirectories()
        val link = root.resolve("objects-link").also { Files.createSymbolicLink(it, projectObjects) }
        info.resolve("alternates").writeText("$projectObjects\n$home\n../../../../home\n$link\n$root\n")

        assertEquals(listOf(projectObjects), CheckSandbox.sharedObjects(workspace, projectObjects))
        assertEquals(emptyList(), CheckSandbox.sharedObjects(workspace, null), "no project objects, nothing shared")

        val profile = checkSandbox(FakeSandbox()).profile(CheckProcess.CHECK, workspace, hostPaths.userTemp.resolve("loop-check-1"))
        assertTrue(profile.readable.any { it.path == projectObjects.toString() }, "the project's objects are not readable")
        listOf(home, root).forEach { folder ->
            assertFalse(profile.readable.any { it.path == folder.toString() }, "$folder is readable through the alternates")
        }
    }

    @Test
    fun `a check that swaps the workspace for a link to a repository fails the verification, and the repository's work survives`() =
        // Real time: the check and git are real processes, whose timeout must not run on runTest's virtual clock.
        runBlocking {
            git(workspace, "init", "-q")
            workspace.resolve("a.txt").writeText("one\n")
            git(workspace, "add", ".")
            git(workspace, "commit", "-q", "-m", "first")
            val target = root.resolve("operator-checkout").createDirectories()
            git(target, "init", "-q")
            target.resolve("a.txt").writeText("committed\n")
            git(target, "add", ".")
            git(target, "commit", "-q", "-m", "first")
            target.resolve("a.txt").writeText("uncommitted work\n")
            target.resolve("untracked.txt").writeText("untracked work\n")
            val swap = "mv '$workspace' '${root.resolve("moved")}' && ln -s '$target' '$workspace'"
            val pullRequest = DeliveryConfig(DeliveryPolicy.Human, PullRequestConfig("acme/widgets", "LOOP_PR_TOKEN"))
            val kind = KindConfig(listOf(CheckConfig.Command(swap)), delivery = pullRequest)

            val verified = verification(kind, runner(FakeSandbox()), WorkspaceFingerprinter(WorkspaceGit(IsolatedGit.env()))).verify()

            assertFalse(verified, recorded.toString())
            val verdict = recorded.last { it.first == Verdict.name }.second
            assertEquals(Verification.UNVERIFIED, verdict[Verdict.VERDICT])
            assertTrue("is a link" in verdict[Verdict.REASON].orEmpty(), verdict.toString())
            assertEquals("uncommitted work\n", target.resolve("a.txt").readText())
            assertEquals("untracked work\n", target.resolve("untracked.txt").readText())
        }

    private fun git(
        dir: Path,
        vararg args: String,
    ) {
        IsolatedGit.run(dir, *args)
    }

    /** Whether a process under [profile] reads the holdout folder: it is an exception, and not a secret. */
    private fun readsHoldouts(profile: SandboxProfile): Boolean {
        val dir = Holdouts.dir(loopHome).toString()
        return profile.exceptions.any { it.path == dir } && profile.secrets.none { it.path == dir }
    }
}
