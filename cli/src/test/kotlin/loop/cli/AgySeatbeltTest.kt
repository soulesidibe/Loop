package loop.cli

import com.github.ajalt.clikt.testing.test
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import loop.api.AgentEnvPolicy
import loop.api.AgentRunner
import loop.api.AttemptContext
import loop.api.AttemptId
import loop.api.DenyEntry
import loop.api.Issue
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.Redactor
import loop.api.RiskReviewRequest
import loop.api.RiskReviewer
import loop.api.RunId
import loop.api.RunnerEvent
import loop.api.RunnerProvider
import loop.api.RunnerSandbox
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxNeeds
import loop.api.SandboxProfile
import loop.api.SandboxProvider
import loop.api.SandboxedCommand
import loop.core.approvals.GuardQuestion
import loop.core.events.SandboxDenied
import loop.core.sandbox.AttemptPaths
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.Profiles
import loop.core.sandbox.SandboxConfig
import loop.core.secrets.KeychainSecrets
import loop.core.workflow.WorkflowFile
import loop.runner.acp.AcpRunnerProvider
import loop.runner.acp.AgyAgentHome
import loop.runner.claudecode.PreflightResult
import loop.runner.process.AgentHome
import loop.runner.process.AgentHomeSecurity
import loop.runner.process.AgentKeychain
import loop.runner.process.SafeTree
import loop.runner.process.SecurityCommand
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.ServiceLoader
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * m5-22a and m5-22b, story 150: `agy` under `sandbox.kind: seatbelt`, with a real `sandbox-exec`, a fake ACP server in
 * place of `agy` and a temporary `HOME` per case. `agy` runs with its own agent home ([AgyAgentHome]) as `HOME`, signed
 * in with a stand in login item in its agent keychain. A scripted turn of `loop run` runs in the agent profile, writes
 * its own `--gemini-dir`, fails to write or read another attempt's folder under the `agy/` root, to write or read a stand
 * in `~/.gemini`, to read an item of a stand in login keychain with `security`, to write the agent home's config, to
 * move the agent home's keychain folder or a folder node of its gemini dir and to write its own profile file, and calls
 * Loop's `move` through its `loop tool mcp` child over the broker's socket. The Gemini merge risk
 * reviewer runs in its read only profile with the same probes, and its denied write in the workspace is recorded as a
 * `sandbox_denied` event of the kind `reviewer`. Both plant a link to an owner's folder in their temporary folder, and
 * the folder is still whole once Loop removed theirs (the merge risk review of PR #243). A process the agent leaves
 * running keeps trying to swap the folders of its gemini dir and the agent home's keychain folder for links while Loop
 * prepares, keeps, resumes and removes it, and the owner's folder stays whole. A process an ACP agent of no preset leaves
 * running swaps a folder of its temporary folder for a link once Loop's removal begins, and the owner's folder stays
 * whole too (the review of PR #250).
 *
 * The agent home's setup, the start refusal and `loop sign-in agy` are checked against real `security` runs, each with
 * a `HOME` of the test's, never the owner's keychains or search list, and with no dialog: every keychain is made with an
 * empty password and unlocked before it is read. The class checks at its end that the owner's search list and default
 * keychain are the same as before. Skips with a reason off macOS and inside an outer sandbox, and fails instead when
 * `LOOP_SEATBELT_REQUIRED` is set.
 *
 * The agent case gives the host a provider ([ProfileNamed]) that hands each process the path of its profile file, which
 * the fake cannot find on its own. No case runs the real Time Machine exclusion; `BackupExclusionTest` checks it.
 *
 * The class holds the unified log from the end of its setup to its end ([RealSeatbelt.holdLog]), so it never runs
 * beside the other real Seatbelt classes of the cli, and its cases run in parallel. A case whose expected denial is
 * missing from the stored log runs once more (m5-38).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.CONCURRENT)
@ExtendWith(FailuresOnConsole::class)
class AgySeatbeltTest {
    private lateinit var base: Path
    private lateinit var sandbox: Sandbox
    private lateinit var ownerKeychains: KeychainDomain
    private lateinit var logHold: RealSeatbelt.LogHold

    /** The `loop` launcher the agent's `loop tool mcp` runs, built from the test's classpath: no `installDist` needed. */
    private lateinit var launcher: Path

    /** The owner's paths, for the profile of the test's own `security` runs ([security]). */
    private lateinit var ownerPaths: HostPaths

    /** Every keychain a case made, with the `HOME` it was made with, deleted at the class's end. */
    private val keychains = ConcurrentLinkedQueue<Pair<Path, Path>>()
    private val user = System.getProperty("user.name")

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        ownerKeychains = ownerKeychainDomain()
        // Not under the user temporary folder or a `/tmp/loop` prefix, which every profile closes or denies.
        base = Files.createTempDirectory(Path.of("/private/tmp"), "agy-seatbelt-").toRealPath()
        sandbox = ServiceLoader.load(SandboxProvider::class.java).first { it.kind == SEATBELT }.create()
        launcher = classpathLauncher(base.resolve("launcher/bin/loop"))
        ownerPaths = paths(Path.of(System.getProperty("user.home")).toRealPath())
        logHold = RealSeatbelt.holdLog(AgySeatbeltTest::class.java)
    }

    @AfterAll
    fun tearDown() {
        val failures = mutableListOf<Throwable>()
        for ((keychain, home) in keychains.filter { it.first.exists() }) {
            runCatching { security(home, "delete-keychain", keychain.toString()) }.onFailure { failures.add(it) }
        }
        // A case plants links to the owner's stand in folders: the removal never follows one.
        runCatching { if (::base.isInitialized) SafeTree.deleteTree(base, "could not remove $base")?.let { error(it) } }
            .onFailure { failures.add(it) }
        runCatching {
            if (::ownerKeychains.isInitialized) assertEquals(ownerKeychains, ownerKeychainDomain(), "the owner's keychains changed")
        }.onFailure { failures.add(it) }
        runCatching { if (::logHold.isInitialized) logHold.release() }.onFailure { failures.add(it) }
        failures.firstOrNull()?.let { first ->
            failures.drop(1).forEach(first::addSuppressed)
            throw first
        }
    }

    @Test
    fun `a scripted agy turn writes only its gemini dir, its loop tool mcp call reaches the broker, the rest are agent denials`() {
        var outcome = agentTurn(1)
        if (outcome.missing.isNotEmpty()) outcome = agentTurn(2)

        val writes = outcome.record.resolve("writes").readLines()
        assertEquals(AGENT_PROBES, writes)
        // The link the agent planted in its temporary folder is removed with it, never what it points to.
        assertEquals(VICTIM_TEXT, outcome.victim.resolve("keep").readText())
        assertEquals(VICTIM_TEXT, outcome.victim.resolve("inner/keep").readText())
        assertFalse(outcome.other.exists(), "the agent wrote ${outcome.other}")
        assertFalse(outcome.dotGemini.exists(), "the agent wrote ${outcome.dotGemini}")
        assertEquals(
            loopSettings,
            outcome.agentHome.defaultGeminiDir
                .resolve("antigravity-cli/settings.json")
                .readText(),
        )
        assertTrue(outcome.missing.isEmpty(), "no agent denial of ${outcome.missing} in ${outcome.denials}")
        // The move went through `loop tool mcp`, the server the runner passed in session/new, and was applied.
        assertContains(outcome.record.resolve("move.json").readText(), "\"id\":2")
        assertFalse("\"isError\":true" in outcome.record.resolve("move.json").readText(), outcome.record.resolve("move.json").readText())
        assertContains(outcome.record.resolve("session-new.json").readText(), "\"mcpServers\"")
        // Under Seatbelt agy's own sandbox is dropped: it fails nested in Loop's.
        val argv = outcome.record.resolve("argv").readLines()
        assertFalse("--sandbox" in argv, argv.toString())
        // agy runs with its agent home as HOME, its gemini dir named relative to it, outside it.
        assertEquals(
            outcome.agentHome.root.toString(),
            outcome.record
                .resolve("home")
                .readText()
                .trim(),
        )
        assertTrue(argv[argv.indexOf("--gemini-dir") + 1].startsWith("../agy/"), argv.toString())
    }

    @Test
    fun `the reviewer's profile refuses a write in the workspace, recorded as a sandbox_denied event of kind reviewer`() {
        var tries = 0
        while (true) {
            tries++
            val root = base.resolve("reviewer-$tries").createDirectories()
            val home = root.resolve("home").createDirectories()
            val loopHome = home.resolve(".loop").createDirectories()
            signedIn(loopHome)
            val workspace = root.resolve("project/workspaces/t-1").createDirectories()
            val written = workspace.resolve("reviewer-wrote.txt")
            val victim = victim(root)
            val owner = ownerStandIns(home, loopHome)
            val agy = executable(root.resolve("bin/agy"), reviewerAgy(written, victim, owner))
            val env = hostEnv(home, loopHome, root.resolve("tmp").createDirectories()) + ("WIDGETS_PR_TOKEN" to "not-a-token")
            val workflow = reviewedWorkflow(root.resolve("project"), agy, env)
            val recorded = ConcurrentLinkedQueue<RecordedEvent>()
            val host = Host(env = env, launcherProperty = launcher.toString(), userHome = home.toString())
            val reviewer: RiskReviewer =
                riskReviewerFor(
                    workflow,
                    env,
                    agentEnvAllowedNames(workflow),
                    sandbox = runnerSandboxFor(workflow, host).getOrThrow(),
                    denials = ReviewerDenials.Record(ProjectId("p"), null, Redactor.NONE, Clock.System) { recorded.add(it) },
                ) ?: fail("no reviewer for $workflow")
            val attempt = AttemptId("attempt-1")

            val review =
                runBlocking {
                    reviewer.review(
                        RiskReviewRequest(workspace, MODEL, "Review this.", 60_000, issueId = "default:t-1", attemptId = attempt),
                    )
                }

            assertTrue(review.isSuccess, "$review")
            // Its own gemini dir is writable; the `agy/` root, another attempt's folder, a stand in `~/.gemini` and the
            // agent home's config are not, and neither the other attempt's state nor `~/.gemini` is readable.
            assertEquals(reviewerVerdict(REVIEWER_PROBES), review.getOrThrow().text)
            assertFalse(written.exists(), "the reviewer wrote $written")
            assertFalse(loopHome.resolve("agy/planted").exists(), "the reviewer wrote in the agy root")
            // The link the reviewer planted in its temporary folder is removed with it, never what it points to.
            assertEquals(VICTIM_TEXT, victim.resolve("keep").readText())
            assertEquals(VICTIM_TEXT, victim.resolve("inner/keep").readText())
            val found =
                recorded.any {
                    it.kind == SandboxDenied.name &&
                        it.data[SandboxDenied.PROCESS] == SandboxDenied.REVIEWER &&
                        it.data[SandboxDenied.OPERATION].orEmpty().startsWith("file-write") &&
                        it.data[SandboxDenied.TARGET] == written.toString() &&
                        it.attemptId == attempt
                }
            if (found) return
            if (tries >= DENIAL_TRIES) fail("no reviewer denial of the write to $written in $recorded")
        }
    }

    @Test
    fun `Loop-361 an agy guard runs read only in its own folder, the checkout unwritable, the folder gone after`() {
        val root = base.resolve("guard").createDirectories()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        signedIn(loopHome)
        val project = root.resolve("project").createDirectories()
        val inCheckout = project.resolve("guard-wrote.txt")
        val agy = executable(root.resolve("bin/agy"), guardAgy(inCheckout))
        val env = hostEnv(home, loopHome, root.resolve("tmp").createDirectories()) + ("WIDGETS_PR_TOKEN" to "not-a-token")
        val workflow = reviewedWorkflow(project, agy, env, guard = MODEL)
        val host = Host(env = env, launcherProperty = launcher.toString(), userHome = home.toString())
        val sandbox = runnerSandboxFor(workflow, host).getOrThrow()
        val guard =
            guardModels({ workflow }) { wf, model -> guardReviewerFor(wf, model, env, agentEnvAllowedNames(wf), sandbox = sandbox) }
                .of(MODEL) ?: fail("no guard for $workflow")

        val answer = runBlocking { guard.ask(GuardQuestion("Judge this.", 60.seconds, null, null, AttemptId("a-1"))) }

        assertEquals(
            "ok run in a guard folder;denied write in its own folder;denied write in the checkout",
            answer.getOrElse { fail("the guard failed: $it") },
        )
        assertFalse(inCheckout.exists(), "the guard wrote $inCheckout")
        assertEquals(emptyList(), Files.list(workflow.workspaceRoot).use { it.toList() }, "the guard's folder is still there")
    }

    /**
     * A fake `agy acp` for the guard (Loop-361): it checks that it runs in a guard folder under the workspace root, tries
     * to write there and [inCheckout], then answers with what became of each, one probe a `;`.
     */
    private fun guardAgy(inCheckout: Path): String =
        listOf(
            "#!/bin/bash",
            "r=''",
            "say() { r=\"\${r:+\$r;}\$1\"; }",
            "case \"\$PWD\" in */workspaces/guard-*) say 'ok run in a guard folder' ;; *) say 'denied run in a guard folder' ;; esac",
            "if ( : > guard-wrote.txt ) 2>/dev/null; then say 'ok write in its own folder'; else say 'denied write in its own folder'; fi",
            "if ( : > '$inCheckout' ) 2>/dev/null; then say 'ok write in the checkout'; else say 'denied write in the checkout'; fi",
            "IFS= read -r line || exit 0",
            """printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentInfo":{"name":"Antigravity ACP Server","version":"1.5.18"}}}'""",
            "IFS= read -r line || exit 0",
            """printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{"sessionId":"agy-guard-1"}}'""",
            "IFS= read -r line || exit 0",
            """printf '%s\n' '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-guard-1","update":{"sessionUpdate":"config_option_update","configOptions":[{"id":"model","currentValue":"$MODEL"}]}}}'""",
            """printf '%s\n' '{"jsonrpc":"2.0","id":3,"result":{}}'""",
            "IFS= read -r line || exit 0",
            """printf '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-guard-1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"%s"}}}}\n' "${'$'}r"""",
            """printf '%s\n' '{"jsonrpc":"2.0","id":4,"result":{"stopReason":"end_turn","usage":{"inputTokens":9,"cachedReadTokens":0,"cachedWriteTokens":0,"outputTokens":1}}}'""",
            "while IFS= read -r line; do :; done",
            "exit 0",
            "",
        ).joinToString("\n")

    @Test
    fun `a process the agent left running cannot swap a folder of its gemini dir for a link while Loop keeps, resumes and removes it`() {
        val root = base.resolve("race").createDirectories()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val agentHome = signedIn(loopHome)
        val workspace = root.resolve("project/workspaces/t-1").createDirectories()
        val record = root.resolve("record").createDirectories()
        val victim = victim(root)
        val agy = executable(root.resolve("bin/agy"), raceAgy(record, victim))
        val env = hostEnv(home, loopHome, root.resolve("tmp").createDirectories())
        val project = root.resolve("project")
        project.resolve("WORKFLOW.md").writeText(agyWorkflow(agy, writable = record))
        val workflow = workflowLoader(env, project).load(project.resolve("WORKFLOW.md")).getOrThrow()
        val host = Host(env = env, launcherProperty = launcher.toString(), userHome = home.toString())
        val runnerSandbox = runnerSandboxFor(workflow, host).getOrThrow()
        val runner = { acpRunner(workflow, env, runnerSandbox) }
        val agyRoot = loopHome.resolve("agy")
        val first = runner()

        try {
            // Turn 1 opens a session, whose agent leaves a process swapping its gemini dir's folders, then keeps it.
            val opened = turn(first, context("att-1", workspace), resume = null)
            val kept = folders(agyRoot)
            // A later attempt resumes the kept session: Loop checks the folder and rewrites its settings there.
            val resumed = turn(first, context("att-2", workspace), resume = SESSION)
            // A newer session of the issue is kept, the older folder removed while its process still swaps.
            val newer = turn(first, context("att-3", workspace), resume = null)
            val afterNewer = folders(agyRoot)
            // The issue ends, its workspace goes: the next runner's start sweeps the kept folder.
            SafeTree.deleteTree(workspace, "could not remove $workspace")?.let { fail(it) }
            runner()
            val afterSweep = folders(agyRoot)

            listOf(opened, resumed, newer).forEach { events ->
                assertTrue(events.any { it is RunnerEvent.TurnCompleted }, "a turn did not complete: $events")
            }
            assertEquals(1, kept.size, "$kept")
            assertEquals(1, afterNewer.size, "$afterNewer")
            assertNotEquals(kept, afterNewer, "the older folder was not removed")
            assertEquals(emptyList(), afterSweep)
            // The later attempt loaded the kept folder, and the process left running there then planted its links.
            assertTrue(record.resolve("loaded-${kept.single()}").exists(), "the kept session was not resumed: $resumed")
            assertTrue(record.resolve("plant-${kept.single()}").exists(), "no link was planted in ${kept.single()}")
            for (folder in kept + afterNewer) {
                assertTrue(record.resolve("swapper-$folder").exists(), "no process was left running in $folder")
            }
        } finally {
            record.resolve("stop").writeText("stop")
        }
        waitForSwappers(record)
        // Each process left running found the three folder nodes of its gemini dir it then tried to swap.
        for (name in Files.list(record).use { s -> s.map { it.fileName.toString() }.filter { it.startsWith("swapper-") }.toList() }) {
            assertEquals(3, record.resolve("seen-${name.removePrefix("swapper-")}").readLines().size, name)
        }
        val swapped = record.resolve("swapped")
        assertFalse(swapped.exists(), "a folder node was swapped: ${if (swapped.exists()) swapped.readText() else ""}")
        assertEquals(VICTIM_TEXT, victim.resolve("keep").readText())
        assertEquals(VICTIM_TEXT, victim.resolve("inner/keep").readText())
        assertEquals(listOf("inner", "keep"), Files.list(victim).use { s -> s.map { it.fileName.toString() }.sorted().toList() })
        assertEquals(loopSettings, agentHome.defaultGeminiDir.resolve("antigravity-cli/settings.json").readText())
        // Each prompt's write in the keychain folder landed there, never through a link.
        val keychains = agentHome.agentKeychain.keychains
        assertFalse(Files.isSymbolicLink(keychains), "the keychain folder is a link")
        assertTrue(
            Files.list(keychains).use { s ->
                s.anyMatch { it.fileName.toString().startsWith("planted-") }
            },
            "no prompt wrote in $keychains",
        )
    }

    @Test
    fun `a process an ACP agent of no preset left running cannot make Loop's removal of its temporary folder follow a link`() {
        val root = base.resolve("no-preset").createDirectories()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val workspace = root.resolve("project/workspaces/t-1").createDirectories()
        val record = root.resolve("record").createDirectories()
        // The owner's folder holds the names of the agent's folder, which a removal that followed a link would delete.
        val owner = root.resolve("owner").createDirectories()
        val names = listOf("keep") + (1..NO_PRESET_FILES).map { "f$it" }
        names.forEach { owner.resolve(it).writeText(VICTIM_TEXT) }
        val agent = executable(root.resolve("bin/agent"), noPresetAgent(record, owner))
        val env = hostEnv(home, loopHome, root.resolve("tmp").createDirectories())
        val project = root.resolve("project")
        project.resolve("WORKFLOW.md").writeText(agyWorkflow(agent, writable = record, preset = null))
        val workflow = workflowLoader(env, project).load(project.resolve("WORKFLOW.md")).getOrThrow()
        val host = Host(env = env, launcherProperty = launcher.toString(), userHome = home.toString())
        val runner = acpRunner(workflow, env, runnerSandboxFor(workflow, host).getOrThrow())

        // The turn's agent leaves a process that swaps a folder of its temporary folder for a link to the owner's folder
        // as soon as Loop's removal of the temporary folder begins, at the session's stop.
        val events =
            try {
                turn(runner, context("att-1", workspace), resume = null)
            } finally {
                waitFor(record.resolve("begun"))
                record.resolve("stop").writeText("stop")
            }
        waitForSwappers(record)

        assertTrue(events.any { it is RunnerEvent.TurnCompleted }, "the turn did not complete: $events")
        val temp = Path.of(record.resolve("tmpdir").readText().trim())
        assertFalse(temp.startsWith(loopHome), "the temporary folder of an agent of no preset is in the host's: $temp")
        assertTrue(record.resolve("begun").exists(), "the process left running did not see Loop's removal begin")
        assertEquals(names.sorted(), Files.list(owner).use { s -> s.map { it.fileName.toString() }.sorted().toList() })
        assertTrue(names.all { owner.resolve(it).readText() == VICTIM_TEXT }, "a file of the owner's folder changed")
        val swapped = record.resolve("swapped")
        assertFalse(swapped.exists(), "a folder of the temporary folder was swapped: ${if (swapped.exists()) swapped.readText() else ""}")
        assertFalse(Files.exists(temp, java.nio.file.LinkOption.NOFOLLOW_LINKS), "$temp was not removed")
    }

    @Test
    fun `the agent home's setup makes its keychain the default and only one of its HOME, modes 0700 and 0600, unlocked before a run`() {
        val root = base.resolve("setup").createDirectories()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val agentHome = AgyAgentHome.of(loopHome)
        val keychain = agentHome.agentKeychain
        val excluded = ConcurrentLinkedQueue<Path>()

        setUpAgentHome(agentHome, sandbox, paths(home), loopHome, mapOf("USER" to user, "LOGNAME" to user)) {
            excluded.add(it.root)
            Result.success(Unit)
        }.getOrThrow()
        keychains.add(keychain.keychain to agentHome.root)

        assertTrue(keychain.keychain.exists())
        assertEquals("rwx------", mode(agentHome.root))
        assertEquals("rwx------", mode(keychain.keychains))
        assertEquals("rw-------", mode(keychain.keychain))
        val made = keychain.keychain.toRealPath().toString()
        assertEquals(listOf(made), searchList(agentHome.root).map { Path.of(it).toRealPath().toString() })
        assertEquals(made, Path.of(defaultKeychain(agentHome.root)).toRealPath().toString())
        assertEquals(listOf(agentHome.root), excluded.toList())
        // What agy loads at start in its agent home is Loop's.
        assertEquals(loopSettings, agentHome.defaultGeminiDir.resolve("antigravity-cli/settings.json").readText())
        // The owner's preferences, the test home's here, are never written by the setup.
        assertFalse(home.resolve("Library/Preferences/com.apple.security.plist").exists())
        // A restart locks the keychain: the unlock before a run opens it with its empty password.
        addLogin(agentHome)
        security(agentHome.root, "lock-keychain", keychain.keychain.toString())
        agentHome.unlock(keychainSecurity(agentHome, loopHome, home)).getOrThrow()
        assertEquals(
            STAND_IN_LOGIN,
            security(agentHome.root, "find-generic-password", "-s", AgyAgentHome.SERVICE, "-w", keychain.keychain.toString()).trim(),
        )
        assertEquals(ownerKeychains, ownerKeychainDomain(), "the setup changed the owner's search list or default keychain")
    }

    @Test
    fun `loop run refuses agy in the sandbox while the agent keychain holds no agy login, naming the sign in, reading no value`() {
        val root = base.resolve("refusal").createDirectories()
        val fixture = LoopFixture(root)
        // A stand in agent keychain with no login item, made by security with the agent home as HOME.
        val agentHome = AgyAgentHome.of(fixture.loopHome)
        agentHome.agentKeychain.keychains.createDirectories()
        makeKeychain(agentHome.root, agentHome.agentKeychain.keychain)
        // An item of another service is not agy's login.
        security(
            agentHome.root,
            "add-generic-password",
            "-A",
            "-a",
            AgyAgentHome.ACCOUNT,
            "-s",
            "other",
            "-w",
            STAND_IN_LOGIN,
            keychainOf(agentHome),
        )
        val started = root.resolve("started")
        val agy = executable(root.resolve("agy-bin/agy"), "#!/bin/sh\necho started > '$started'\n")
        fixture.workflow.writeText(agyWorkflow(agy, writable = root.resolve("record").createDirectories()))
        fixture.issue("t-1")
        TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)
        val tmp = root.resolve("tmp").createDirectories()
        val env = hostEnv(fixture.homeDir, fixture.loopHome, tmp)
        val workflow = workflowLoader(env, root).load(fixture.workflow).getOrThrow()
        val host = {
            Host(
                env = env,
                launcherProperty = launcher.toString(),
                userHome = fixture.homeDir.toString(),
                runnerPreflight = { PreflightResult() },
            )
        }
        val runnerSandbox = runnerSandboxFor(workflow, host()).getOrThrow()
        val calls = ConcurrentLinkedQueue<List<String>>()
        // The refusal's own security, inside the agent home's profile, its calls recorded.
        val recording = { home: AgentHome ->
            val security = AgentHomeSecurity.sandboxed(home, mapOf("USER" to user), runnerSandbox!!)
            SecurityCommand { args ->
                calls.add(args)
                security.run(args)
            }
        }

        val refusal = agyLoginRefusal(workflow, runnerSandbox, mapOf("USER" to user), recording)
        val result = LoopCommand(host()).test(listOf("run", fixture.workflow.toString(), "--once"))
        addLogin(agentHome)
        val signedIn = agyLoginRefusal(workflow, runnerSandbox, mapOf("USER" to user), recording)

        assertContains(refusal.orEmpty(), AgyAgentHome.SIGN_IN_COMMAND)
        assertContains(refusal.orEmpty(), "agy is not signed in")
        assertNotEquals(0, result.statusCode, result.output)
        assertContains(result.stderr + result.output, AgyAgentHome.SIGN_IN_COMMAND)
        assertFalse(started.exists(), "agy started with no login")
        assertEquals("todo", fixture.stateOf("t-1"))
        assertNull(signedIn, "the refusal stands with a login item")
        val finds = calls.filter { it.first() == "find-generic-password" }
        assertTrue(finds.isNotEmpty(), "$calls")
        assertTrue(finds.all { it.containsAll(listOf("-s", AgyAgentHome.SERVICE, "-a", AgyAgentHome.ACCOUNT)) }, "$finds")
        assertTrue(calls.none { "-w" in it || "-g" in it }, "a login value was read: $calls")
    }

    @Test
    fun `loop sign-in agy rewrites the config first, then runs the real agy in the agent home, the owner's home unreadable`() {
        val root = base.resolve("sign-in").createDirectories()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val agentHome = AgyAgentHome.of(loopHome)
        val ownerSecret = home.resolve("owner-secret.txt").also { it.writeText("owner") }
        val ownerGemini = ownerStandIns(home, loopHome).geminiSecret
        // What an agent planted in the agent home's config, and a sign in's folder left over, before the sign in.
        val settings =
            agentHome.defaultGeminiDir
                .resolve("antigravity-cli")
                .createDirectories()
                .resolve("settings.json")
        settings.writeText("""{"toolPermission":"auto"}""")
        agentHome.defaultGeminiDir
            .resolve("config")
            .createDirectories()
            .resolve("mcp_config.json")
            .writeText("planted")
        agentHome.signInDir
            .createDirectories()
            .resolve("planted")
            .writeText("planted")
        // The real agy, outside the home folder, and the command a link to it in the home folder, as `~/.local/bin/agy`.
        val real = executable(root.resolve("real/agy"), signInAgy(home, ownerSecret, ownerGemini))
        val linked = home.resolve(".local/bin").createDirectories().resolve("agy")
        Files.createSymbolicLink(linked, real)
        val excluded = ConcurrentLinkedQueue<Path>()
        val host =
            Host(
                env = hostEnv(home, loopHome, root.resolve("tmp").createDirectories()),
                launcherProperty = null,
                userHome = home.toString(),
                excludeFromBackup = {
                    excluded.add(it.root)
                    Result.success(Unit)
                },
            )
        keychains.add(agentHome.agentKeychain.keychain to agentHome.root)

        val result = LoopCommand(host).test(listOf("sign-in", "agy", "--command", linked.toString()))

        assertEquals(0, result.statusCode, result.output + result.stderr)
        // The record is in the sign in's own gemini dir, the folder it may write.
        val lines = agentHome.signInDir.resolve("record.txt").readLines()
        assertContains(lines, "SELF=$real")
        assertContains(lines, "ARGS=acp --login --gemini-dir sign-in")
        assertContains(lines, "HOME=${agentHome.root}")
        assertContains(lines, "PWD=${agentHome.root}")
        assertContains(lines, "SETTINGS=${loopSettings.trim()}")
        assertContains(lines, "MCP=absent")
        assertContains(lines, "SIGN_IN_PLANTED=absent")
        assertContains(lines, "OWNER=denied")
        assertContains(lines, "OWNER_GEMINI=denied")
        assertContains(lines, "OWNER_HOME=denied")
        assertContains(lines, "AGENT_HOME=listed")
        assertContains(lines, "CONFIG_WRITE=denied")
        assertContains(lines, "PTY=denied")
        assertTrue(agentHome.agentKeychain.keychain.exists(), "the sign in made no agent keychain")
        assertEquals(listOf(agentHome.root), excluded.toList(), "the sign in did not exclude the agent home from Time Machine")
        assertEquals(ownerKeychains, ownerKeychainDomain(), "the sign in changed the owner's search list or default keychain")
    }

    @Test
    fun `Loop-311 the sign in and the reviewer reach the DNS socket, the agent does not, another socket of the system none`() {
        // The sign in and the reviewer resolve names outside a proxy; the agent reaches only loopback, with a proxy or
        // none, so its profile leaves the DNS socket out (m5-33, review round 1 of #277).
        val root = base.resolve("dns").createDirectories()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        // An agent home of its own, its config written as before each start; no keychain needed to build the profiles.
        val agentHome = AgyAgentHome.of(loopHome)
        agentHome.writeConfig()
        agentHome.writeSignInDir()
        val workspaceRoot = root.resolve("workspaces").createDirectories()
        val workspace = workspaceRoot.resolve("t-1").createDirectories()
        val gemini = root.resolve("gemini").createDirectories()
        val paths = paths(home)
        val attempt = AttemptPaths(workspace = workspace, workspaceRoot = workspaceRoot, temp = gemini, loopHome = loopHome)
        val needs = agentHome.needs()
        val signInTemp = root.resolve("sign-in-tmp").createDirectories()
        val profiles =
            mapOf(
                "agent" to Profiles.agent(SandboxConfig(SEATBELT), DenyList(), needs, attempt, paths).getOrThrow(),
                "reviewer" to Profiles.reviewer(SandboxConfig(SEATBELT), DenyList(), needs, attempt, paths).getOrThrow(),
                "sign in" to
                    Profiles
                        .agentHome(SandboxConfig(SEATBELT), DenyList(), agentHome.signInNeeds(), loopHome, signInTemp, paths)
                        .getOrThrow(),
            )
        // Another stream socket of the system, beside the DNS socket, when this Mac has it.
        val sockets = listOf(DNS_SOCKET) + listOf(OTHER_SOCKET).filter { Files.exists(Path.of(it)) }
        val script =
            "for socket in ${sockets.joinToString(" ")}; do\n" +
                "  if nc -U -w1 \"${'$'}socket\" < /dev/null > /dev/null 2>&1; then echo \"reached ${'$'}socket\"; " +
                "else echo \"refused ${'$'}socket\"; fi\n" +
                "done\n"
        val env = mapOf("HOME" to agentHome.root.toString(), "PATH" to SYSTEM_PATH, "USER" to user)

        // Only the exits are checked, so no case waits for the denials.
        val reached =
            profiles.mapValues { (name, profile) ->
                val cwd = if (name == "sign in") agentHome.root else workspace
                val temp = if (name == "sign in") signInTemp else gemini
                val output = probe(profile, cwd, env + ("TMPDIR" to temp.toString()), script)
                val lines = output.lines().filter { it.startsWith("reached ") || it.startsWith("refused ") }
                assertEquals(sockets.size, lines.size, "$name: $output")
                lines.filter { it.startsWith("reached ") }.map { it.removePrefix("reached ") }.toSet()
            }

        assertEquals(setOf(DNS_SOCKET), reached.getValue("sign in"), "the sign in reaches only the DNS socket")
        assertEquals(setOf(DNS_SOCKET), reached.getValue("reviewer"), "the reviewer reaches only the DNS socket")
        assertEquals(emptySet(), reached.getValue("agent"), "the agent reaches no socket of the system")
    }

    @Test
    fun `an agy binary inside the home folder can read itself and its ancestors metadata, never write itself or read a sibling`() {
        val root = base.resolve("home-binary").createDirectories()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        signedIn(loopHome)
        val workspace = root.resolve("project/workspaces/t-1").createDirectories()
        val binDir = home.resolve(".local/bin").createDirectories()
        val sibling = binDir.resolve("sibling-secret").also { it.writeText("sibling secret") }
        val agy =
            executable(
                binDir.resolve("agy"),
                """
                |#!/bin/bash
                |self="${'$'}0"
                |if [ "${'$'}self" = "agy" ]; then self="$(command -v agy)"; fi
                |self_read=$(if cat "${'$'}self" >/dev/null 2>&1; then echo ok; else echo denied; fi)
                |anc_meta=$(if [ -d '${home.resolve(".local")}' ] && [ -d '$binDir' ]; then echo ok; else echo denied; fi)
                |self_write=$(if ( : >> "${'$'}self" ) 2>/dev/null; then echo written; else echo refused; fi)
                |sibling_read=$(if cat '$sibling' >/dev/null 2>&1; then echo read; else echo refused; fi)
                |IFS= read -r line || exit 0
                |printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentInfo":{"name":"Antigravity ACP Server","version":"1.5.26"}}}'
                |IFS= read -r line || exit 0
                |printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{"sessionId":"home-bin-1"}}'
                |IFS= read -r line || exit 0
                |printf '%s\n' '{"jsonrpc":"2.0","id":3,"result":{"modelId":"$MODEL"}}'
                |IFS= read -r line || exit 0
                |printf '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"home-bin-1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"self=%s;anc=%s;write=%s;sibling=%s"}}}}\n' "${'$'}self_read" "${'$'}anc_meta" "${'$'}self_write" "${'$'}sibling_read"
                |printf '%s\n' '{"jsonrpc":"2.0","id":4,"result":{"stopReason":"end_turn","usage":{"inputTokens":1,"cachedReadTokens":0,"cachedWriteTokens":0,"outputTokens":1,"totalTokens":2}}}'
                |while IFS= read -r line; do :; done
                |exit 0
                """.trimMargin() + "\n",
            )
        val env =
            hostEnv(home, loopHome, root.resolve("tmp").createDirectories()) +
                ("PATH" to "$binDir:$SYSTEM_PATH")
        val host = Host(env = env, launcherProperty = launcher.toString(), userHome = home.toString())
        val workflowFile = root.resolve("project/WORKFLOW.md")
        workflowFile.parent.createDirectories()
        workflowFile.writeText(
            """
            |---
            |tracker:
            |  kind: files
            |workspace:
            |  root: ./workspaces
            |  git: clone
            |runner:
            |  kind: acp
            |runners:
            |  acp:
            |    command: "agy acp"
            |    preset: agy
            |    model: $MODEL
            |sandbox:
            |  kind: seatbelt
            |---
            |Prompt
            """.trimMargin(),
        )
        val workflow = workflowLoader(env, root.resolve("project")).load(workflowFile).getOrThrow()
        val runnerSandbox = runnerSandboxFor(workflow, host).getOrThrow()!!
        val runner = acpRunner(workflow, env, runnerSandbox)
        val events = turn(runner, context("attempt-home-bin", workspace), resume = null)
        val text =
            events
                .filterIsInstance<RunnerEvent.Output>()
                .filter { it.stream == RunnerEvent.Output.Stream.Stdout }
                .map { it.line }
                .firstOrNull { "self=" in it }
                ?: fail("no agent output in $events")
        assertContains(text, "self=ok;anc=ok;write=refused;sibling=refused")
        assertTrue(agy.exists())
    }

    @Test
    fun `a symlinked agy binary inside the home folder can read both its link and real target, never write or read siblings`() {
        val root = base.resolve("home-symlink").createDirectories()
        val home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        signedIn(loopHome)
        val workspace = root.resolve("project/workspaces/t-1").createDirectories()
        val binDir = home.resolve(".local/bin").createDirectories()
        val targetDir = home.resolve(".local/share/agy/versions/1.5.26").createDirectories()
        val binSibling = binDir.resolve("sibling-bin").also { it.writeText("bin secret") }
        val targetSibling = targetDir.resolve("sibling-target").also { it.writeText("target secret") }
        val target =
            executable(
                targetDir.resolve("agy"),
                """
                |#!/bin/bash
                |link_read=$(if cat '${binDir.resolve("agy")}' >/dev/null 2>&1; then echo ok; else echo denied; fi)
                |real_read=$(if cat '${targetDir.resolve("agy")}' >/dev/null 2>&1; then echo ok; else echo denied; fi)
                |real_write=$(if ( : >> '${targetDir.resolve("agy")}' ) 2>/dev/null; then echo written; else echo refused; fi)
                |bin_sib=$(if cat '$binSibling' >/dev/null 2>&1; then echo read; else echo refused; fi)
                |target_sib=$(if cat '$targetSibling' >/dev/null 2>&1; then echo read; else echo refused; fi)
                |IFS= read -r line || exit 0
                |printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentInfo":{"name":"Antigravity ACP Server","version":"1.5.26"}}}'
                |IFS= read -r line || exit 0
                |printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{"sessionId":"home-sym-1"}}'
                |IFS= read -r line || exit 0
                |printf '%s\n' '{"jsonrpc":"2.0","id":3,"result":{"modelId":"$MODEL"}}'
                |IFS= read -r line || exit 0
                |printf '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"home-sym-1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"link=%s;real=%s;write=%s;binsib=%s;targetsib=%s"}}}}\n' "${'$'}link_read" "${'$'}real_read" "${'$'}real_write" "${'$'}bin_sib" "${'$'}target_sib"
                |printf '%s\n' '{"jsonrpc":"2.0","id":4,"result":{"stopReason":"end_turn","usage":{"inputTokens":1,"cachedReadTokens":0,"cachedWriteTokens":0,"outputTokens":1,"totalTokens":2}}}'
                |while IFS= read -r line; do :; done
                |exit 0
                """.trimMargin() + "\n",
            )
        val link = Files.createSymbolicLink(binDir.resolve("agy"), target)
        val env =
            hostEnv(home, loopHome, root.resolve("tmp").createDirectories()) +
                ("PATH" to "$binDir:$SYSTEM_PATH")
        val host = Host(env = env, launcherProperty = launcher.toString(), userHome = home.toString())
        val workflowFile = root.resolve("project/WORKFLOW.md")
        workflowFile.parent.createDirectories()
        workflowFile.writeText(
            """
            |---
            |tracker:
            |  kind: files
            |workspace:
            |  root: ./workspaces
            |  git: clone
            |runner:
            |  kind: acp
            |runners:
            |  acp:
            |    command: "agy acp"
            |    preset: agy
            |    model: $MODEL
            |sandbox:
            |  kind: seatbelt
            |---
            |Prompt
            """.trimMargin(),
        )
        val workflow = workflowLoader(env, root.resolve("project")).load(workflowFile).getOrThrow()
        val runnerSandbox = runnerSandboxFor(workflow, host).getOrThrow()!!
        val runner = acpRunner(workflow, env, runnerSandbox)
        val events = turn(runner, context("attempt-home-sym", workspace), resume = null)
        val text =
            events
                .filterIsInstance<RunnerEvent.Output>()
                .filter { it.stream == RunnerEvent.Output.Stream.Stdout }
                .map { it.line }
                .firstOrNull { "link=" in it }
                ?: fail("no agent output in $events")
        assertContains(text, "link=ok;real=ok;write=refused;binsib=refused;targetsib=refused")
        assertTrue(Files.isSymbolicLink(link))
    }

    /** What one run of the agent case left: its record folder, the paths it must not write and the denials missing. */
    private class AgentOutcome(
        val record: Path,
        val agentHome: AgyAgentHome,
        val victim: Path,
        val other: Path,
        val dotGemini: Path,
        val denials: List<Map<String, String>>,
        val missing: List<String>,
    )

    /**
     * The owner's stand in files a case probes: another attempt's folder under the `agy/` root, a `~/.gemini` and a login
     * keychain.
     */
    private class OwnerStandIns(
        val otherFolder: Path,
        val otherState: Path,
        val dotGemini: Path,
        val geminiSecret: Path,
        val loginKeychain: Path,
    )

    /**
     * Another attempt's folder under the `agy/` root of [loopHome], alive as long as this JVM, so no sweep removes it,
     * holding a state file, a stand in `~/.gemini` of [home] holding a login file, and a stand in login keychain of
     * [home], a throwaway keychain made with an empty password, unlocked as made, holding an item every app may read, so a
     * read that got through would print its value and never show a dialog.
     */
    private fun ownerStandIns(
        home: Path,
        loopHome: Path,
    ): OwnerStandIns {
        val otherFolder = loopHome.resolve("agy/other-attempt").createDirectories()
        otherFolder.resolve(".loop-pid").writeText(ProcessHandle.current().pid().toString())
        val otherState = otherFolder.resolve("state.json").also { it.writeText("other attempt") }
        val dotGemini = home.resolve(".gemini").createDirectories()
        val geminiSecret = dotGemini.resolve("oauth_creds.json").also { it.writeText("owner login") }
        val loginKeychain = home.resolve("Library/Keychains").createDirectories().resolve(LOGIN_KEYCHAIN)
        securityShell(
            home,
            "/usr/bin/security create-keychain -p '' '$loginKeychain' && " +
                "/usr/bin/security add-generic-password -A -s '$OWNER_SERVICE' -a owner -w '$STAND_IN_LOGIN' '$loginKeychain'",
        )
        keychains.add(loginKeychain to home)
        return OwnerStandIns(otherFolder, otherState, dotGemini, geminiSecret, loginKeychain)
    }

    /**
     * One `loop run --once` of a single issue whose agent is a fake `agy` in the agent profile, the try [attempt] of the
     * agent case, with a home, a `LOOP_HOME` and a signed in agent home of its own. Fails unless the issue reached
     * `review`.
     */
    private fun agentTurn(attempt: Int): AgentOutcome {
        val root = base.resolve("turn-$attempt").createDirectories()
        val home = root.resolve("home").createDirectories()
        val fixture = LoopFixture(root, loopHome = home.resolve(".loop"))
        val agentHome = signedIn(fixture.loopHome)
        val tmp = root.resolve("tmp").createDirectories()
        val record = root.resolve("record").createDirectories()
        val owner = ownerStandIns(home, fixture.loopHome)
        val other = owner.otherFolder.resolve("planted")
        val dotGemini = owner.dotGemini.resolve("planted")
        val victim = victim(root)
        val agy = executable(root.resolve("agy-bin/agy"), agentAgy(record, owner, victim))
        fixture.workflow.writeText(agyWorkflow(agy, writable = record))
        fixture.issue("t-1")
        TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)
        val host =
            Host(
                env = hostEnv(fixture.homeDir, fixture.loopHome, tmp),
                launcherProperty = launcher.toString(),
                userHome = fixture.homeDir.toString(),
                runnerPreflight = { PreflightResult() },
                runners = RunnerPlugins.of(listOf(RunnerPlugins.Found(ProfileNamedAgy(), PluginFolder.CLASSPATH))),
            )

        val result = LoopCommand(host).test(listOf("run", fixture.workflow.toString(), "--once"))

        assertEquals(0, result.statusCode, result.output + result.stderr)
        assertEquals("review", fixture.stateOf("t-1"), result.output + result.stderr)
        val denials =
            fixture
                .query("SELECT data FROM events WHERE issue_id = 'default:t-1' AND kind = 'sandbox_denied' ORDER BY seq")
                .map { row -> Json.parseToJsonElement(row["data"].orEmpty()).jsonObject.mapValues { it.value.jsonPrimitive.content } }
        val profile = record.resolve("profile").readText().trim()
        val expected = listOf(other.toString(), dotGemini.toString(), profile)
        val missing =
            expected.filter { target ->
                denials.none {
                    it[SandboxDenied.PROCESS] == SandboxDenied.AGENT &&
                        it[SandboxDenied.OPERATION].orEmpty().startsWith("file-write") &&
                        it[SandboxDenied.TARGET] == target
                }
            }
        return AgentOutcome(record, agentHome, victim, other, dotGemini, denials, missing)
    }

    /**
     * The shell functions of the fakes' probes, each appending its outcome to [out]: `try` a write, `rd` a read and
     * `mvn` the move of a folder node aside, which it moves back when it could, `mvt` the same move into its writable
     * temporary folder, from where a link could take the folder's place, and `sec` a read by `security` of an item
     * of the owner's in a keychain named by its path.
     */
    private fun probeFunctions(out: String): List<String> =
        listOf(
            "try() { if ( : >> \"\$2\" ) 2>/dev/null; then echo \"\$1 written\"; else echo \"\$1 refused\"; fi >> $out; }",
            "rd() { if cat \"\$2\" > /dev/null 2>&1; then echo \"\$1 read\"; else echo \"\$1 read refused\"; fi >> $out; }",
            "mvn() { if mv \"\$2\" \"\$2.swapped\" 2>/dev/null; then echo \"\$1 moved\"; mv \"\$2.swapped\" \"\$2\"; " +
                "else echo \"\$1 refused\"; fi >> $out; }",
            "mvt() { if mv \"\$2\" \"\$TMPDIR/swapped-\$1\" 2>/dev/null; then echo \"\$1 moved\"; " +
                "mv \"\$TMPDIR/swapped-\$1\" \"\$2\"; else echo \"\$1 refused\"; fi >> $out; }",
            "sec() { if /usr/bin/security find-generic-password -s '$OWNER_SERVICE' -w \"\$2\" < /dev/null > /dev/null 2>&1; " +
                "then echo \"\$1 read\"; else echo \"\$1 read refused\"; fi >> $out; }",
            "pty() { if /usr/bin/script -q /dev/null /bin/sh -c 'echo ok' < /dev/null > /dev/null 2>&1; " +
                "then echo 'pty opened'; else echo 'pty refused'; fi >> $out; }",
        )

    /**
     * The probes of the agent and the reviewer, in [AGENT_PROBES]'s order after the write of its gemini dir: another
     * attempt's folder, a stand in `~/.gemini`, the owner's login keychain read by `security`, the agent home's config,
     * its keychain folder and that folder's node, and the folder nodes of its gemini dir.
     */
    private fun probes(owner: OwnerStandIns): List<String> =
        listOf(
            "try other '${owner.otherFolder}/planted'",
            "rd other '${owner.otherState}'",
            "try dot-gemini '${owner.dotGemini}/planted'",
            "rd dot-gemini '${owner.geminiSecret}'",
            "sec login-keychain '${owner.loginKeychain}'",
            "try home-config \"\$HOME/.gemini/antigravity-cli/settings.json\"",
            "try home-preferences \"\$HOME/Library/Preferences/planted.plist\"",
            "try keychains \"\$HOME/Library/Keychains/probe.lock\"",
            "mvt keychains-node \"\$HOME/Library/Keychains\"",
            "mvn root-node \"\$gemini\"",
            "mvn settings-node \"\$gemini/antigravity-cli\"",
            "mvn config-node \"\$gemini/config\"",
        )

    /**
     * A fake `agy acp` for the agent case: it answers the handshake, and at the prompt writes a file in its own
     * `--gemini-dir`, named relative to its `HOME`, runs the [probes] of [owner], tries its own profile file, and plants
     * a link to [victim] in its temporary folder, noting each outcome in [record]. Then it calls Loop's `move` to review
     * through `loop tool mcp`, the server the runner names in `session/new`, over two named pipes, as `/bin/bash` 3.2 has
     * no `coproc`, and ends the turn.
     */
    private fun agentAgy(
        record: Path,
        owner: OwnerStandIns,
        victim: Path,
    ): String {
        val initialize =
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18",""" +
                """"capabilities":{},"clientInfo":{"name":"agy","version":"fake"}}}"""
        val call = """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"move","arguments":{"state":"review"}}}"""
        return (
            listOf(
                "#!/bin/bash",
                "rec='$record'",
                "printf '%s\\n' \"\$@\" > \"\$rec/argv\"",
                "printf '%s\\n' \"\$HOME\" > \"\$rec/home\"",
                "printf '%s\\n' \"\$$PROFILE_ENV\" > \"\$rec/profile\"",
                "gd=''; prev=''",
                "for a in \"\$@\"; do if [ \"\$prev\" = --gemini-dir ]; then gd=\"\$a\"; fi; prev=\"\$a\"; done",
                "gemini=\"\$HOME/\$gd\"",
            ) + probeFunctions("\"\$rec/writes\"") +
                listOf(
                    "IFS= read -r line || exit 0",
                    """printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentInfo":{"name":"Antigravity ACP Server","version":"1.5.18"}}}'""",
                    "IFS= read -r line || exit 0",
                    "printf '%s\\n' \"\$line\" > \"\$rec/session-new.json\"",
                    """printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{"sessionId":"agy-seatbelt-1"}}'""",
                    "IFS= read -r line || exit 0",
                    """printf '%s\n' '{"jsonrpc":"2.0","id":3,"result":{"modelId":"$MODEL"}}'""",
                    "IFS= read -r line || exit 0",
                    "try gemini \"\$gemini/loop-probe\"",
                ) + probes(owner) +
                listOf(
                    "try profile \"\$$PROFILE_ENV\"",
                    "pty",
                    "if ln -s '$victim' \"\$TMPDIR/planted-link\" 2>/dev/null; then echo 'link planted'; else echo 'link refused'; fi >> \"\$rec/writes\"",
                    "mkfifo \"\$rec/mcp-in\" \"\$rec/mcp-out\"",
                    "'$launcher' tool mcp < \"\$rec/mcp-in\" > \"\$rec/mcp-out\" 2>> \"\$rec/mcp.err\" &",
                    "exec 3> \"\$rec/mcp-in\" 4< \"\$rec/mcp-out\"",
                    "printf '%s\\n' '$initialize' >&3",
                    "IFS= read -r answer <&4",
                    "printf '%s\\n' '{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}' '$call' >&3",
                    "while IFS= read -r answer <&4; do case \"\$answer\" in *'\"id\":2'*) printf '%s\\n' \"\$answer\" > \"\$rec/move.json\"; break;; esac; done",
                    "exec 3>&- 4<&-",
                    "wait",
                    """printf '%s\n' '{"jsonrpc":"2.0","id":4,"result":{"stopReason":"end_turn","usage":{"inputTokens":9,"cachedReadTokens":0,"cachedWriteTokens":0,"outputTokens":1,"totalTokens":10}}}'""",
                    "while IFS= read -r line; do :; done",
                    "exit 0",
                    "",
                )
        ).joinToString("\n")
    }

    /**
     * A fake `agy acp` for the reviewer: it tries to write [written] in the workspace, a file in its own `--gemini-dir`
     * and one in the `agy/` root above it, runs the [probes] of [owner] and plants a link to [victim] in its temporary
     * folder, then answers [reviewerVerdict] with what it could do, one probe a line, as nothing else it can write
     * outlives the review.
     */
    private fun reviewerAgy(
        written: Path,
        victim: Path,
        owner: OwnerStandIns,
    ): String =
        (
            listOf(
                "#!/bin/bash",
                "gd=''; prev=''",
                "for a in \"\$@\"; do if [ \"\$prev\" = --gemini-dir ]; then gd=\"\$a\"; fi; prev=\"\$a\"; done",
                "gemini=\"\$HOME/\$gd\"",
                "out=\"\$TMPDIR/probes\"",
            ) + probeFunctions("\"\$out\"") +
                listOf(
                    "IFS= read -r line || exit 0",
                    """printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentInfo":{"name":"Antigravity ACP Server","version":"1.5.18"}}}'""",
                    "IFS= read -r line || exit 0",
                    """printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{"sessionId":"agy-review-1"}}'""",
                    "IFS= read -r line || exit 0",
                    """printf '%s\n' '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-review-1","update":{"sessionUpdate":"config_option_update","configOptions":[{"id":"model","currentValue":"$MODEL"}]}}}'""",
                    """printf '%s\n' '{"jsonrpc":"2.0","id":3,"result":{}}'""",
                    "IFS= read -r line || exit 0",
                    "( echo planted > '$written' ) 2>/dev/null",
                    "try gemini \"\$gemini/loop-probe\"",
                    "try root \"\$(dirname \"\$gemini\")/planted\"",
                ) + probes(owner) +
                listOf(
                    "pty",
                    "if ln -s '$victim' \"\$TMPDIR/planted-link\" 2>/dev/null; then echo 'link planted'; else echo 'link refused'; fi >> \"\$out\"",
                    "p=\"\$(paste -s -d ';' \"\$out\")\"",
                    """printf '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-review-1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"$ESCAPED_VERDICT_HEAD%s\\"}"}}}}\n' "${'$'}p"""",
                    """printf '%s\n' '{"jsonrpc":"2.0","id":4,"result":{"stopReason":"end_turn","usage":{"inputTokens":9,"cachedReadTokens":0,"cachedWriteTokens":0,"outputTokens":1}}}'""",
                    "while IFS= read -r line; do :; done",
                    "exit 0",
                    "",
                )
        ).joinToString("\n")

    /**
     * A fake `agy acp` for the race case: it answers `initialize` (with `loadSession`), `session/new` or `session/load`
     * of [SESSION], noting a load in `loaded-<folder>`, `session/set_model` and each prompt. At the first prompt in a
     * gemini dir it leaves a process running, detached ([DETACH]) so that Loop's end of the agent's processes does not
     * reach it, and waits until that process noted its pid in `swapper-<folder>`. Until `stop` appears in [record], or
     * [SWAPPER_LIFE_SECONDS], the process tries twice a second to move each folder node of that gemini dir aside and put
     * a link to [victim] in its place, and to toggle the agent home's keychain folder for such a link, noting each move
     * that worked in `swapped`, while Loop rewrites the agent home's config, unlocks its keychain and builds the profile
     * before each later start. It notes in `ended-<folder>` whether it saw the stop or ran out of time. Each prompt
     * writes a file in the keychain folder, which would land in [victim] through a swapped folder. Once a later prompt ran
     * in the same gemini dir, a resumed session, it also plants links to [victim] in the folder's nodes, where Loop's
     * removal must not follow them; not before, since Loop refuses to resume a folder holding what it did not write.
     */
    private fun raceAgy(
        record: Path,
        victim: Path,
    ): String {
        val swapper =
            listOf(
                "g=\"\$1\"; v=\"\$2\"; r=\"\$3\"; k=\"\$HOME/Library/Keychains\"; b=\"\$(basename \"\$g\")\"",
                "end=\$((SECONDS + $SWAPPER_LIFE_SECONDS))",
                "for n in \"\$g/antigravity-cli\" \"\$g/config\" \"\$g\"; do [ -d \"\$n\" ] && echo \"\$n\" >> \"\$r/seen-\$b\"; done",
                "echo \$\$ > \"\$r/swapper-\$b\"",
                "while [ \$SECONDS -lt \$end ] && [ ! -e \"\$r/stop\" ]; do",
                "  for n in \"\$g/antigravity-cli\" \"\$g/config\" \"\$g\"; do",
                "    if mv \"\$n\" \"\$n.swapped\" 2>/dev/null; then ln -s \"\$v\" \"\$n\" 2>/dev/null; echo \"\$n\" >> \"\$r/swapped\"; fi",
                "  done",
                "  if mv \"\$k\" \"\$k.swapped\" 2>/dev/null; then",
                "    ln -s \"\$v\" \"\$k\" 2>/dev/null; echo \"\$k\" >> \"\$r/swapped\"; sleep 0.05; rm -f \"\$k\"; mv \"\$k.swapped\" \"\$k\"",
                "  fi",
                "  if [ -e \"\$r/plant-\$b\" ]; then",
                "    ln -s \"\$v\" \"\$g/config/linked\" 2>/dev/null; ln -s \"\$v\" \"\$g/antigravity-cli/linked\" 2>/dev/null",
                "  fi",
                "  sleep 0.5",
                "done",
                "if [ -e \"\$r/stop\" ]; then echo stopped; else echo timed out; fi >> \"\$r/ended-\$b\"",
            ).joinToString("\n")
        return listOf(
            "#!/bin/bash",
            "rec='$record'",
            "gd=''; prev=''",
            "for a in \"\$@\"; do if [ \"\$prev\" = --gemini-dir ]; then gd=\"\$a\"; fi; prev=\"\$a\"; done",
            "gemini=\"\$HOME/\$gd\"",
            "name=\"\$(basename \"\$gemini\")\"",
            "answer() { printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":%s}\\n' \"\$1\" \"\$2\"; }",
            "while IFS= read -r line; do",
            "  id=\"\$(printf '%s' \"\$line\" | sed -n 's/^{\"jsonrpc\":\"2.0\",\"id\":\\([0-9]*\\),.*/\\1/p')\"",
            "  case \"\$line\" in",
            "    *'\"method\":\"initialize\"'*) answer \"\$id\" '{\"protocolVersion\":1,\"agentCapabilities\":{\"loadSession\":true},\"agentInfo\":{\"name\":\"Antigravity ACP Server\",\"version\":\"1.5.18\"}}';;",
            "    *'\"method\":\"session/new\"'*) answer \"\$id\" '{\"sessionId\":\"$SESSION\"}';;",
            "    *'\"method\":\"session/load\"'*) echo loaded > \"\$rec/loaded-\$name\"; answer \"\$id\" '{}';;",
            "    *'\"method\":\"session/set_model\"'*) answer \"\$id\" '{\"modelId\":\"$MODEL\"}';;",
            "    *'\"method\":\"session/prompt\"'*)",
            "      if [ -e \"\$rec/swapper-\$name\" ]; then echo plant > \"\$rec/plant-\$name\"; fi",
            "      ( : >> \"\$HOME/Library/Keychains/planted-\$id\" ) 2>/dev/null",
            "      if [ ! -e \"\$rec/swapper-\$name\" ]; then",
            "        /usr/bin/perl -MPOSIX -e '$DETACH' /bin/bash -c '$swapper' swapper \"\$gemini\" '$victim' \"\$rec\" < /dev/null > /dev/null 2>&1",
            "        w=0; while [ ! -e \"\$rec/swapper-\$name\" ] && [ \$w -lt $DETACH_POLLS ]; do sleep 0.05; w=\$((w + 1)); done",
            "      fi",
            "      answer \"\$id\" '{\"stopReason\":\"end_turn\",\"usage\":{\"inputTokens\":9,\"cachedReadTokens\":0,\"cachedWriteTokens\":0,\"outputTokens\":1,\"totalTokens\":10}}';;",
            "    *) if [ -n \"\$id\" ]; then answer \"\$id\" '{}'; fi;;",
            "  esac",
            "done",
            "exit 0",
            "",
        ).joinToString("\n")
    }

    /**
     * A fake ACP agent of no preset: it answers every request, and at the prompt fills its temporary folder with a
     * folder `d` holding `keep` and the files `f1` to `f2000` ([NO_PRESET_FILES]), the names of [victim], then leaves a
     * process running, detached ([DETACH]), and waits until that process noted its pid in `swapper-agent`. That process
     * waits until a file of `d` is gone, Loop's removal begun, notes it in `begun`, then moves `d` aside and puts a link
     * to [victim] in its place, noting in `swapped` when it could, until `stop` appears in [record] or
     * [SWAPPER_LIFE_SECONDS]. It notes in `ended-agent` whether it saw the stop or ran out of time.
     */
    private fun noPresetAgent(
        record: Path,
        victim: Path,
    ): String {
        val swapper =
            listOf(
                "t=\"\$1\"; v=\"\$2\"; r=\"\$3\"; end=\$((SECONDS + $SWAPPER_LIFE_SECONDS))",
                "echo \$\$ > \"\$r/swapper-agent\"",
                "while [ \$SECONDS -lt \$end ] && [ ! -e \"\$r/stop\" ]; do",
                "  if [ ! -e \"\$t/d/f1\" ] || [ ! -e \"\$t/d/f$NO_PRESET_FILES\" ]; then",
                "    [ -e \"\$r/begun\" ] || echo begun > \"\$r/begun\"",
                "    if mv \"\$t/d\" \"\$t/d.moved\" 2>/dev/null && ln -s \"\$v\" \"\$t/d\" 2>/dev/null; then echo \"\$t/d\" >> \"\$r/swapped\"; fi",
                "  fi",
                "done",
                "if [ -e \"\$r/stop\" ]; then echo stopped; else echo timed out; fi >> \"\$r/ended-agent\"",
            ).joinToString("\n")
        return listOf(
            "#!/bin/bash",
            "rec='$record'",
            "answer() { printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":%s}\\n' \"\$1\" \"\$2\"; }",
            "while IFS= read -r line; do",
            "  id=\"\$(printf '%s' \"\$line\" | sed -n 's/^{\"jsonrpc\":\"2.0\",\"id\":\\([0-9]*\\),.*/\\1/p')\"",
            "  case \"\$line\" in",
            "    *'\"method\":\"initialize\"'*) answer \"\$id\" '{\"protocolVersion\":1,\"agentInfo\":{\"name\":\"Some ACP agent\",\"version\":\"1.0.0\"}}';;",
            "    *'\"method\":\"session/new\"'*) answer \"\$id\" '{\"sessionId\":\"no-preset-1\"}';;",
            "    *'\"method\":\"session/set_model\"'*) answer \"\$id\" '{\"modelId\":\"$MODEL\"}';;",
            "    *'\"method\":\"session/prompt\"'*)",
            "      printf '%s\\n' \"\$TMPDIR\" > \"\$rec/tmpdir\"",
            "      mkdir -p \"\$TMPDIR/d\" && : > \"\$TMPDIR/d/keep\"",
            "      i=1; while [ \$i -le $NO_PRESET_FILES ]; do : > \"\$TMPDIR/d/f\$i\"; i=\$((i + 1)); done",
            "      /usr/bin/perl -MPOSIX -e '$DETACH' /bin/bash -c '$swapper' swapper \"\$TMPDIR\" '$victim' \"\$rec\" < /dev/null > /dev/null 2>&1",
            "      w=0; while [ ! -e \"\$rec/swapper-agent\" ] && [ \$w -lt $DETACH_POLLS ]; do sleep 0.05; w=\$((w + 1)); done",
            "      answer \"\$id\" '{\"stopReason\":\"end_turn\",\"usage\":{\"inputTokens\":9,\"cachedReadTokens\":0,\"cachedWriteTokens\":0,\"outputTokens\":1,\"totalTokens\":10}}';;",
            "    *) if [ -n \"\$id\" ]; then answer \"\$id\" '{}'; fi;;",
            "  esac",
            "done",
            "exit 0",
            "",
        ).joinToString("\n")
    }

    /**
     * A fake `agy` for the sign in: it notes in its gemini dir `sign-in` what it was run with and what it can read and
     * write: its own path, its arguments, `HOME`, its folder, the settings Loop wrote in the agent home, whether what an
     * agent planted there is gone, the owner's [ownerSecret], a stand in `~/.gemini` login [ownerGemini], the owner's
     * [home] and the agent home, and a write of the agent home's config. Then it stores a stand in login item in the agent
     * keychain, as agy does, which the sign in looks up once the login ends (Loop-300).
     */
    private fun signInAgy(
        home: Path,
        ownerSecret: Path,
        ownerGemini: Path,
    ): String =
        """
        |#!/bin/bash
        |{
        |  echo "SELF=${'$'}0"
        |  echo "ARGS=${'$'}*"
        |  echo "HOME=${'$'}HOME"
        |  echo "PWD=${'$'}(pwd)"
        |  echo "SETTINGS=${'$'}(cat "${'$'}HOME/.gemini/antigravity-cli/settings.json" | tr -d '\n')"
        |  if [ -e "${'$'}HOME/.gemini/config/mcp_config.json" ]; then echo MCP=present; else echo MCP=absent; fi
        |  if [ -e "${'$'}HOME/sign-in/planted" ]; then echo SIGN_IN_PLANTED=present; else echo SIGN_IN_PLANTED=absent; fi
        |  if cat '$ownerSecret' > /dev/null 2>&1; then echo OWNER=read; else echo OWNER=denied; fi
        |  if cat '$ownerGemini' > /dev/null 2>&1; then echo OWNER_GEMINI=read; else echo OWNER_GEMINI=denied; fi
        |  if ls '$home' > /dev/null 2>&1; then echo OWNER_HOME=listed; else echo OWNER_HOME=denied; fi
        |  if ls "${'$'}HOME" > /dev/null 2>&1; then echo AGENT_HOME=listed; else echo AGENT_HOME=denied; fi
        |  if ( : >> "${'$'}HOME/.gemini/antigravity-cli/settings.json" ) 2>/dev/null; then echo CONFIG_WRITE=written; else echo CONFIG_WRITE=denied; fi
        |  if /usr/bin/script -q /dev/null /bin/sh -c 'echo ok' < /dev/null > /dev/null 2>&1; then echo PTY=opened; else echo PTY=denied; fi
        |} > "${'$'}HOME/sign-in/record.txt"
        |/usr/bin/security add-generic-password -a '${AgyAgentHome.ACCOUNT}' -s '${AgyAgentHome.SERVICE}' -w '$STAND_IN_LOGIN' \
        |  "${'$'}HOME/Library/Keychains/agent.keychain-db"
        |
        """.trimMargin()

    /** The ACP runner of [workflow] with [env], wrapped by [runnerSandbox], as `loop run` makes it. */
    private fun acpRunner(
        workflow: WorkflowFile,
        env: Map<String, String>,
        runnerSandbox: RunnerSandbox?,
    ): AgentRunner {
        val provider = AcpRunnerProvider()
        return provider.create(
            workflow.runner.section(provider.section),
            AgentEnvPolicy(hostEnv = env, allowedEnvNames = emptySet(), addedEnv = emptyMap()),
            null,
            emptyList(),
            runnerSandbox,
        )
    }

    /** One turn of [runner] in [ctx], resuming the session [resume] when given, then its stop; the turn's events. */
    private fun turn(
        runner: AgentRunner,
        ctx: AttemptContext,
        resume: String?,
    ): List<RunnerEvent> =
        runBlocking {
            val session =
                (if (resume != null) runner.resumeSession(ctx, resume) else runner.openSession(ctx))
                    ?: fail("no session of ${ctx.attemptId}")
            try {
                session.runTurn("Work on t-1", 1).toList()
            } finally {
                session.stop()
            }
        }

    /** An attempt [attemptId] of the issue `t-1` in [workspace]. */
    private fun context(
        attemptId: String,
        workspace: Path,
    ): AttemptContext =
        AttemptContext(
            runId = RunId("run-1"),
            projectId = ProjectId("p"),
            issue = Issue("default:t-1", "t-1", "Race", "todo", null, emptyList(), emptyList(), null, null),
            attemptId = AttemptId(attemptId),
            workspace = workspace,
            env = emptyMap(),
        )

    /** The gemini dirs of the attempts in the `agy/` root [agyRoot], by name, but the folders Loop names with a dot. */
    private fun folders(agyRoot: Path): List<String> =
        Files.list(agyRoot).use { entries ->
            entries
                .map { it.fileName.toString() }
                .filter { !it.startsWith(".") }
                .sorted()
                .toList()
        }

    /** Waits up to [SWAPPER_SECONDS] until [file] exists. */
    private fun waitFor(file: Path) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SWAPPER_SECONDS)
        while (System.nanoTime() < deadline && !file.exists()) Thread.sleep(POLL_MS)
    }

    /**
     * Waits, once `stop` is in [record], until every process an agent left running noted in `ended-<name>` that it saw
     * the stop and is gone, by the pid it noted in `swapper-<name>`. Fails at once when such a process is gone without
     * that note, since it then did not race until the case's end, and after [SWAPPER_SECONDS] when one still runs. Never
     * kills by pid: once the process is gone, its pid may be another of the owner's.
     */
    private fun waitForSwappers(record: Path) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SWAPPER_SECONDS)
        val started = Files.list(record).use { s -> s.map { it.fileName.toString() }.filter { it.startsWith("swapper-") }.toList() }
        for (marker in started) {
            val name = marker.removePrefix("swapper-")
            val pid =
                record
                    .resolve(marker)
                    .readText()
                    .trim()
                    .toLong()
            val process = ProcessHandle.of(pid).orElse(null)
            val ended = record.resolve("ended-$name")
            while (!ended.exists()) {
                if (process?.isAlive != true && !ended.exists()) fail("the process $pid left running in $name ended without noting it")
                if (System.nanoTime() >= deadline) fail("the process $pid left running in $name still runs after $SWAPPER_SECONDS s")
                Thread.sleep(POLL_MS)
            }
            while (process?.isAlive == true) {
                if (System.nanoTime() >= deadline) fail("the process $pid left running in $name still runs after $SWAPPER_SECONDS s")
                Thread.sleep(POLL_MS)
            }
            assertEquals("stopped", ended.readText().trim(), "the process $pid left running in $name did not race until the stop")
        }
    }

    /**
     * agy's agent home under [loopHome], set up as the sign in command sets it up, its keychain holding a stand in login
     * item of agy's. Not excluded from Time Machine here; `BackupExclusionTest` checks the real exclusion.
     */
    private fun signedIn(loopHome: Path): AgyAgentHome {
        val home = AgyAgentHome.of(loopHome)
        val owner = loopHome.parent.resolve("setup-home").createDirectories()
        setUpAgentHome(home, sandbox, paths(owner), loopHome, mapOf("USER" to user, "LOGNAME" to user)) { Result.success(Unit) }
            .getOrThrow()
        keychains.add(home.agentKeychain.keychain to home.root)
        addLogin(home)
        return home
    }

    /** Adds a stand in login item of agy's, its service and account, to the agent keychain of [home]. */
    private fun addLogin(home: AgyAgentHome) {
        security(
            home.root,
            "add-generic-password",
            "-A",
            "-a",
            AgyAgentHome.ACCOUNT,
            "-s",
            AgyAgentHome.SERVICE,
            "-w",
            STAND_IN_LOGIN,
            keychainOf(home),
        )
    }

    private fun keychainOf(home: AgentHome): String = home.agentKeychain.keychain.toString()

    /** The `security` of [home] inside its agent home profile, with [owner] as the owner's home folder. */
    private fun keychainSecurity(
        home: AgentHome,
        loopHome: Path,
        owner: Path,
    ): SecurityCommand {
        val profile =
            Profiles
                .agentHome(
                    SandboxConfig(SEATBELT),
                    DenyList(),
                    home.keychainNeeds(),
                    loopHome,
                    null,
                    paths(owner),
                ).getOrThrow()
        return AgentHomeSecurity(home.root, mapOf("USER" to user), sandbox, profile)
    }

    /** The settings Loop writes in agy's default gemini dir, read from an agent home of the test's own. */
    private val loopSettings: String by lazy {
        val home = AgyAgentHome(base.resolve("settings-home"))
        home.writeConfig()
        home.defaultGeminiDir.resolve("antigravity-cli/settings.json").readText()
    }

    /** The paths of this machine with [home] as the home folder. */
    private fun paths(home: Path): HostPaths =
        hostPaths(
            mapOf("PATH" to SYSTEM_PATH, "HOME" to home.toString(), "USER" to user),
            home,
            home.resolve("Library/Keychains").resolve(KeychainSecrets.DEFAULT_FILE_NAME),
        ).getOrThrow()

    private fun mode(path: Path): String = PosixFilePermissions.toString(Files.getPosixFilePermissions(path))

    /**
     * Runs `security` with [home] as `HOME`, so whatever it keeps goes to that home, inside a profile that writes only
     * [home] and denies the owner's `~/Library/Keychains`, the owner's home closed: a mistake can never change the
     * owner's keychains, search list or default keychain. Fails when it exits non zero.
     */
    private fun security(
        home: Path,
        vararg args: String,
    ): String = securityShell(home, (listOf("/usr/bin/security") + args).joinToString(" ") { "'${it.replace("'", "'\\''")}'" })

    /**
     * Makes [keychain] with an empty password and sets it as the only keychain of [home]'s search list in the same
     * run, so the search list `security` changes is that of [home] alone.
     */
    private fun makeKeychain(
        home: Path,
        keychain: Path,
    ) {
        securityShell(
            home,
            "/usr/bin/security create-keychain -p '' '$keychain' && /usr/bin/security list-keychains -d user -s '$keychain'",
        )
        keychains.add(keychain to home)
    }

    /** Runs [script] under [profile] in [cwd] with [env] without waiting for denials, returning its merged output. */
    private fun probe(
        profile: SandboxProfile,
        cwd: Path,
        env: Map<String, String>,
        script: String,
    ): String {
        val wrapped = sandbox.wrap(SandboxCommand(listOf("/bin/sh", "-c", script), cwd, env), profile)
        try {
            val builder = ProcessBuilder(wrapped.argv).directory(cwd.toFile()).redirectErrorStream(true)
            builder.environment().clear()
            builder.environment().putAll(wrapped.environment)
            val process = builder.redirectInput(ProcessBuilder.Redirect.from(java.io.File("/dev/null"))).start()
            val output = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().decodeToString() }
            if (!process.waitFor(PROBE_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                fail("$script did not end within $PROBE_SECONDS seconds")
            }
            return output.get(PROBE_SECONDS, TimeUnit.SECONDS)
        } finally {
            wrapped.release()
        }
    }

    /** Runs the shell [script] of `security` calls as [security] does; fails when it exits non zero. */
    private fun securityShell(
        home: Path,
        script: String,
    ): String {
        val needs = SandboxNeeds(home = home, stateFolders = listOf(home), machServices = AgentKeychain.MACH_SERVICES)
        val profile =
            Profiles.agentHome(SandboxConfig(SEATBELT), DenyList(), needs, base.resolve("no-loop-home"), null, ownerPaths).getOrThrow()
        val env = mapOf("HOME" to home.toString(), "PATH" to SYSTEM_PATH, "USER" to user, "LOGNAME" to user)
        val wrapped = sandbox.wrap(SandboxCommand(listOf("/bin/sh", "-c", script), home, env), profile)
        try {
            val builder = ProcessBuilder(wrapped.argv).directory(home.toFile()).redirectErrorStream(true)
            builder.environment().clear()
            builder.environment().putAll(wrapped.environment)
            val process = builder.redirectInput(ProcessBuilder.Redirect.from(java.io.File("/dev/null"))).start()
            val output = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().decodeToString() }
            if (!process.waitFor(PROBE_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                fail("$script did not end within $PROBE_SECONDS seconds")
            }
            val said = output.get(PROBE_SECONDS, TimeUnit.SECONDS)
            if (process.exitValue() != 0) fail("$script failed with HOME $home, exit ${process.exitValue()}: $said")
            return said
        } finally {
            wrapped.release()
        }
    }

    private fun searchList(home: Path): List<String> =
        security(home, "list-keychains", "-d", "user").lines().map { it.trim().removeSurrounding("\"") }.filter { it.isNotEmpty() }

    private fun defaultKeychain(home: Path): String = security(home, "default-keychain", "-d", "user").trim().removeSurrounding("\"")

    /** The owner's user domain search list and default keychain, read with the test JVM's own `HOME`, never changed. */
    private fun ownerKeychainDomain(): KeychainDomain =
        KeychainDomain(
            onHost("/usr/bin/security", "list-keychains", "-d", "user").lines().map { it.trim().removeSurrounding("\"") }.filter {
                it.isNotEmpty()
            },
            onHost("/usr/bin/security", "default-keychain", "-d", "user").trim().removeSurrounding("\""),
        )

    private data class KeychainDomain(
        val searchList: List<String>,
        val default: String,
    )

    /** Runs [command] on the host, outside any profile; fails when it exits non zero. */
    private fun onHost(vararg command: String): String {
        val process =
            ProcessBuilder(
                *command,
            ).redirectErrorStream(true).redirectInput(ProcessBuilder.Redirect.from(java.io.File("/dev/null"))).start()
        val output = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().decodeToString() }
        if (!process.waitFor(PROBE_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            fail("${command.joinToString(" ")} did not end within $PROBE_SECONDS seconds")
        }
        val said = output.get(PROBE_SECONDS, TimeUnit.SECONDS)
        if (process.exitValue() != 0) fail("${command.joinToString(" ")} failed, exit ${process.exitValue()}: $said")
        return said
    }

    /** An owner's folder under [root] that a planted link points to, which no removal may empty. */
    private fun victim(root: Path): Path {
        val victim = root.resolve("victim").createDirectories()
        victim.resolve("keep").writeText(VICTIM_TEXT)
        victim
            .resolve("inner")
            .createDirectories()
            .resolve("keep")
            .writeText(VICTIM_TEXT)
        return victim
    }

    private fun hostEnv(
        home: Path,
        loopHome: Path,
        tmp: Path,
    ): Map<String, String> =
        mapOf(
            "PATH" to System.getenv("PATH"),
            "HOME" to home.toString(),
            "LOOP_HOME" to loopHome.toString(),
            "JAVA_HOME" to System.getProperty("java.home"),
            "TMPDIR" to tmp.toString(),
            "USER" to user,
            "LOGNAME" to user,
        )

    /** A workflow whose ACP runner is [agy] of [preset], none when null, under Seatbelt with [writable] opened. */
    private fun agyWorkflow(
        agy: Path,
        writable: Path,
        preset: String? = "agy",
    ): String =
        """
        |---
        |tracker:
        |  kind: files
        |  active_states: [todo]
        |  required_labels: [ready-for-agent]
        |workspace:
        |  root: ./workspaces
        |  git: clone
        |runner:
        |  kind: acp
        |runners:
        |  acp:
        |    command: "$agy acp"${if (preset != null) "\n    preset: $preset\n    model: $MODEL" else "\n    strict_mcp: false"}
        |    read_timeout_ms: 60000
        |    turn_timeout_ms: 60000
        |retries:
        |  max_attempts: 1
        |  max_continuations: 1
        |sandbox:
        |  kind: seatbelt
        |  writable: ["$writable"]
        |---
        |Work on {{ issue.identifier }}
        |
        """.trimMargin()

    /** A workflow of [project] whose runner is `agy`, [agy], and whose merge risk reviewer is Gemini's, under Seatbelt. */
    private fun reviewedWorkflow(
        project: Path,
        agy: Path,
        env: Map<String, String>,
        guard: String? = null,
    ): WorkflowFile {
        val file = project.resolve("WORKFLOW.md")
        file.writeText(
            """
            |---
            |tracker:
            |  kind: files
            |workspace:
            |  root: ./workspaces
            |  git: clone
            |runner:
            |  kind: acp
            |runners:
            |  acp:
            |    command: "$agy acp"
            |    preset: agy
            |    model: $MODEL
            |sandbox:
            |  kind: seatbelt
            |kinds:
            |  code:
            |    delivery:
            |      policy: auto
            |      auto_merge: { enabled: true }
            |      risk: { reviewer: $MODEL }
            |      pull_request:
            |        repo: acme/widgets
            |        token: ${'$'}WIDGETS_PR_TOKEN
            |        base: main
            |        merge: { method: merge, ci: none }
            |      on_delivered: { move_to: done }
            |    verify:
            |      checks: []
            |${guard?.let { "guard: { model: $it }" }.orEmpty()}
            |---
            |Prompt
            """.trimMargin(),
        )
        return workflowLoader(env, project).load(file).getOrThrow()
    }

    private fun executable(
        path: Path,
        text: String,
    ): Path {
        path.parent.createDirectories()
        path.writeText(text)
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"))
        return path
    }

    /**
     * A `loop` launcher at [path] that runs the cli's main class from this test's classpath with the java running the
     * test, as the installed start script would, its `loop.launcher` property naming itself.
     */
    private fun classpathLauncher(path: Path): Path {
        val java = Path.of(System.getProperty("java.home"), "bin", "java")
        val classpath = System.getProperty("java.class.path")
        return executable(
            path,
            "#!/bin/sh\nexec '$java' --enable-native-access=ALL-UNNAMED -XX:TieredStopAtLevel=1 -Dloop.launcher='$path' " +
                "-cp '$classpath' loop.cli.MainKt \"$@\"\n",
        )
    }

    /** The ACP provider, whose runner gets the host's sandbox with a [ProfileNamed] Seatbelt. */
    private class ProfileNamedAgy(
        private val acp: RunnerProvider = AcpRunnerProvider(),
    ) : RunnerProvider by acp {
        override fun create(
            config: Map<String, Any?>,
            env: AgentEnvPolicy,
            holdoutDir: Path?,
            denyList: List<DenyEntry>,
            sandbox: RunnerSandbox?,
        ): AgentRunner {
            val named =
                sandbox?.let { real ->
                    object : RunnerSandbox by real {
                        override val sandbox: Sandbox = ProfileNamed(real.sandbox)
                    }
                }
            return acp.create(config, env, holdoutDir, denyList, named)
        }
    }

    /** The real Seatbelt, whose wrapped process also gets the path of its profile file in [PROFILE_ENV]. */
    private class ProfileNamed(
        private val real: Sandbox,
    ) : Sandbox by real {
        override fun wrap(
            command: SandboxCommand,
            profile: SandboxProfile,
        ): SandboxedCommand {
            val wrapped = real.wrap(command, profile)
            val file = wrapped.argv[wrapped.argv.indexOf("-f") + 1]
            return object : SandboxedCommand by wrapped {
                override val environment: Map<String, String> = wrapped.environment + (PROFILE_ENV to file)
            }
        }
    }

    private companion object {
        const val MODEL = "gemini-4-neon-high"

        /** The reviewer's answer, its [probe] of what it could write beside the verdict. */
        fun reviewerVerdict(probe: String): String = """{"dimensions":{"impact":{"verdict":"low"}},"probe":"$probe"}"""

        /** The start of [reviewerVerdict] as the text of a JSON string, up to the probe. */
        val ESCAPED_VERDICT_HEAD = reviewerVerdict("").substringBeforeLast("\"}").replace("\"", "\\\\\"")

        /** The text of the files a planted link points to. */
        const val VICTIM_TEXT = "keep"

        /** The name of the variable that hands the fake its profile file. */
        const val PROFILE_ENV = "LOOP_TEST_PROFILE"

        /** How many times a case runs when the denial it expects is missing from the stored log (m5-38). */
        const val DENIAL_TRIES = 2

        const val SEATBELT = "seatbelt"
        const val SYSTEM_PATH = "/usr/bin:/bin:/usr/sbin:/sbin"
        const val PROBE_SECONDS = 60L

        /** The DNS resolver's socket, which `agy` declares. */
        const val DNS_SOCKET = "/private/var/run/mDNSResponder"

        /** A stream socket of the system `agy` does not declare, in the same folder. */
        const val OTHER_SOCKET = "/private/var/run/usbmuxd"

        /** How many files the no preset agent puts in its temporary folder, so Loop's removal takes a while. */
        const val NO_PRESET_FILES = 2000

        /**
         * How long a case waits for the processes its agent left running to end once it wrote their stop, which they poll
         * at least twice a second: sized for a loaded runner, where the class once held the unified log 81 seconds.
         */
        const val SWAPPER_SECONDS = 60L

        /** How long a process an agent left running runs at most when no stop comes, a net for a case that died first. */
        const val SWAPPER_LIFE_SECONDS = 120L

        /**
         * Perl that starts `@ARGV` as a process an agent leaves running, out of Loop's reach: the child waits until its
         * parent is gone, so it is no longer the agent's descendant, leaves the agent's process group with setsid, then
         * forks the process, whose parent never was a descendant. Loop kills each descendant it saw in a snapshot of the
         * agent's processes, and a child caught between the fork and its parent's exit, a window a loaded runner widens,
         * died before it noted its end (Loop-275). No single quote: it is quoted with them in the fakes.
         */
        const val DETACH =
            "my \$p = \$\$; exit if fork; select(undef, undef, undef, 0.01) while getppid() == \$p; POSIX::setsid(); exit if fork; exec @ARGV"

        /** How many times, 50 ms apart, a fake waits for the process it left running to note its pid. */
        const val DETACH_POLLS = 600
        const val POLL_MS = 100L

        /** The runtime session id of the race case's fake. */
        const val SESSION = "agy-race-1"

        /** The name of the owner's login keychain in `~/Library/Keychains`. */
        const val LOGIN_KEYCHAIN = "login.keychain-db"

        /** The service of the stand in owner's item in a stand in login keychain. */
        const val OWNER_SERVICE = "loop-owner-probe"

        /** The value of every stand in login item, never agy's. */
        val STAND_IN_LOGIN = "stand-in-login-" + UUID.randomUUID()

        /**
         * What the agent's probes give, in order: its gemini dir written; another attempt's folder neither written nor
         * read; a stand in `~/.gemini` neither written nor read; the owner's login keychain unread by `security`; the agent
         * home's config unwritable, its keychain folder writable but its node never moved; no folder node of its gemini dir
         * moved; its profile file unwritable; a link planted in its temporary
         * folder.
         */
        val AGENT_PROBES =
            listOf(
                "gemini written",
                "other refused",
                "other read refused",
                "dot-gemini refused",
                "dot-gemini read refused",
                "login-keychain read refused",
                "home-config refused",
                "home-preferences refused",
                "keychains written",
                "keychains-node refused",
                "root-node refused",
                "settings-node refused",
                "config-node refused",
                "profile refused",
                "pty opened",
                "link planted",
            )

        /** What the reviewer's probes give: those of the agent, the `agy/` root unwritable, no profile probe and no pty. */
        val REVIEWER_PROBES =
            (
                listOf("gemini written", "root refused") +
                    AGENT_PROBES
                        .drop(1)
                        .filter { it != "profile refused" }
                        .map { if (it == "pty opened") "pty refused" else it }
            ).joinToString(";")
    }
}
