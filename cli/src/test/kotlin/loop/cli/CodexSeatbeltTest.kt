package loop.cli

import com.github.ajalt.clikt.testing.test
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import loop.api.AttemptContext
import loop.api.AttemptId
import loop.api.Issue
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.Redactor
import loop.api.RiskReviewRequest
import loop.api.RiskReviewer
import loop.api.RunId
import loop.api.RunnerSandbox
import loop.api.SandboxCommand
import loop.core.approvals.GuardQuestion
import loop.core.events.SandboxDenialsIncomplete
import loop.core.events.SandboxDenied
import loop.core.workflow.WorkflowFile
import loop.runner.claudecode.PreflightResult
import loop.runner.codex.CodexAgentHome
import loop.runner.codex.CodexSandbox
import loop.runner.process.LaunchSpec
import loop.runner.process.ProcessEvent
import loop.runner.process.ProcessGroupLauncher
import loop.runner.process.SandboxLaunch
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * m5-21, story 150: Codex under `sandbox.kind: seatbelt`, with a real `sandbox-exec` and a temporary `HOME`, whose
 * `~/.codex` stands in for the owner's. Codex runs on its agent login, `auth.json` of its agent home `<LOOP_HOME>/codex-home`
 * (the owner's decision of 2026-12-04), with the Codex home of its issue or review, `CODEX_HOME` in a `loop` folder of
 * the temporary folder, whose `auth.json` links to the agent login.
 *
 * Two cases run through Loop and read the sandbox's denials: a scripted app server, like the one of
 * [CodexClientToolsRunTest], runs a turn in the agent profile under `loop run`, calls Loop's `move` client tool, whose
 * `loop tool mcp` child runs in the same profile and reaches the broker, and writes in the home outside `~/.codex`, an
 * agent denial; the merge risk reviewer's app server writes in the workspace from the read only profile, a reviewer
 * denial. Each causes one denial only, so the read of the stored log stays short, and a case whose denial is missing from
 * it runs its denied write again, at most [DENIAL_TRIES] times in all ([untilDenied]). The other cases run their probes
 * directly in the profiles [CodexSandbox] builds, with no denial read: what Codex loads at start, in the issue's home and
 * in the agent home, unwritable in both profiles, its state writable; the agent login read through the link and writable
 * only where a token refresh writes; the owner's `~/.codex`, its login and `sessions/` among it, neither readable nor
 * writable; another issue's folder closed; the DNS socket reachable by the reviewer only, another socket of the system
 * by neither; two issues refreshing the login at once keep one valid file; a link an agent put in place of its Codex
 * home refused by Loop; a double forked, `setsid` process the agent left behind, alive after the real launcher's
 * `Exited`, moving no folder node and not the stand in user temporary folder while Loop prepares the next start; and `loop sign-in codex`. Skips with a
 * reason off macOS and inside an outer sandbox, and fails instead when `LOOP_SEATBELT_REQUIRED` is set.
 *
 * The class holds the unified log from the end of its setup to its end ([RealSeatbelt.holdLog]), so it never runs beside
 * the other real Seatbelt classes of the cli, and its cases run in parallel. No case touches a keychain.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.CONCURRENT)
@ExtendWith(FailuresOnConsole::class)
class CodexSeatbeltTest {
    private lateinit var base: Path
    private lateinit var logHold: RealSeatbelt.LogHold

    /** The `loop` launcher the agent's `loop tool mcp` runs, built from the test's classpath: no `installDist` needed. */
    private lateinit var launcher: Path

    /** The temporary home of the cases that run in the profiles directly, its `~/.codex` the owner's stand in. */
    private lateinit var home: Path
    private lateinit var ownerCodex: Path
    private lateinit var env: Map<String, String>
    private lateinit var runnerSandbox: RunnerSandbox
    private lateinit var workflow: WorkflowFile
    private lateinit var host: Host
    private lateinit var box: CodexSandbox
    private lateinit var workspace: Path

    /** The issue folders made in the JVM's temporary folder, deleted at the class's end. */
    private val issueFolders = ConcurrentLinkedQueue<Path>()
    private val user = System.getProperty("user.name")

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        // Not under the user temporary folder or a `/tmp/loop` prefix, which every profile closes or denies.
        base = Files.createTempDirectory(Path.of("/private/tmp"), "codex-seatbelt-").toRealPath()
        launcher = classpathLauncher(base.resolve("launcher/bin/loop"))
        val root = base.resolve("direct").createDirectories()
        home = root.resolve("home").createDirectories()
        ownerCodex = codexHome(home)
        workspace = root.resolve("project/workspaces/d-1").createDirectories()
        env = hostEnv(home, root.resolve("loop-home"), root.resolve("tmp").createDirectories()) + ("WIDGETS_PR_TOKEN" to "not-a-token")
        workflow = reviewedWorkflow(root.resolve("project"), executable(root.resolve("bin/codex"), "#!/bin/sh\nexit 0\n"), env)
        host = Host(env = env, launcherProperty = launcher.toString(), userHome = home.toString())
        runnerSandbox = runnerSandboxFor(workflow, host).getOrThrow() ?: fail("no runner sandbox for $workflow")
        box = CodexSandbox(runnerSandbox)
        signedIn(box.agentHome)
        logHold = RealSeatbelt.holdLog(CodexSeatbeltTest::class.java)
    }

    @OptIn(ExperimentalPathApi::class)
    @AfterAll
    fun tearDown() {
        val failures = mutableListOf<Throwable>()
        // Never through a link: the profiles wrote these folders.
        for (folder in issueFolders) runCatching { folder.deleteRecursively() }.onFailure { failures.add(it) }
        runCatching { if (::base.isInitialized) base.deleteRecursively() }.onFailure { failures.add(it) }
        runCatching { if (::logHold.isInitialized) logHold.release() }.onFailure { failures.add(it) }
        failures.firstOrNull()?.let { first ->
            failures.drop(1).forEach(first::addSuppressed)
            throw first
        }
    }

    @Test
    fun `a scripted turn runs in the agent profile, its move reaches the broker, a home write outside dot codex is an agent denial`() {
        // The denial is read from the stored log, best effort (m5-38): the turn runs again, in a root and an issue of its
        // own, only when the agent denial of its write is missing. Every try checks the rest, its refused write included.
        untilDenied(
            "the agent denial of the turn's write",
            { n -> scriptedTurn(base.resolve("turn-$n").createDirectories(), "t-$n") },
            { "no agent denial of the write to ${it.planted} in ${it.denials}\n${it.stderr}" },
        ) { turn ->
            turn.denials.any {
                it["kind"] == SandboxDenied.name &&
                    "file-write" in it["data"].orEmpty() &&
                    "\"${turn.planted}\"" in it["data"].orEmpty() &&
                    "\"${SandboxDenied.PROCESS}\":\"${SandboxDenied.AGENT}\"" in it["data"].orEmpty()
            }
        }
    }

    /**
     * One scripted turn of the issue [id] of a project under [root]: checks that its write in the home was refused, that
     * it left the owner's `~/.codex` as it was and that its move reached the broker, and gives what Loop recorded of the
     * sandbox's denials.
     */
    private fun scriptedTurn(
        root: Path,
        id: String,
    ): Turn {
        val fixture = LoopFixture(root)
        val tmp = root.resolve("tmp").createDirectories()
        val codexHome = codexHome(fixture.homeDir)
        val planted = fixture.homeDir.resolve("planted.txt")
        val record = root.resolve("record").createDirectories()
        val probes = listOf(Probe.write(planted, ok = false), Probe("read the agent login through its link", LOGIN_READ, ok = true))
        val codex = fakeCodex(root.resolve("codex-bin"), probes, record = record, toolCall = true)
        fixture.workflow.writeText(workflow(codex, record))
        fixture.issue(id)
        TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)
        signedIn(CodexAgentHome.of(fixture.loopHome))
        val owner = listing(codexHome)

        val result = LoopCommand(host(fixture, tmp)).test(listOf("run", fixture.workflow.toString(), "--once"))

        record.resolve("codex-home").takeIf { it.exists() }?.let { issueFolders.add(Path.of(it.readText().trim()).parent) }
        assertEquals(0, result.statusCode, result.output + result.stderr)
        assertEquals("review", fixture.stateOf(id), result.output + result.stderr)
        assertEquals(probes.map(Probe::expected), record.resolve("probes").readLines())
        assertFalse(planted.exists(), "the agent wrote $planted")
        assertEquals(owner, listing(codexHome), "the run changed the owner's dot codex")
        val issueHome = Path.of(record.resolve("codex-home").readText().trim())
        assertEquals(
            ISSUE_PREFIX,
            issueHome.parent.fileName
                .toString()
                .take(ISSUE_PREFIX.length),
        )
        val rows = fixture.query("SELECT kind, data FROM events WHERE issue_id = 'default:$id' ORDER BY seq")
        // The move went through `loop tool mcp`, wrapped in the same profile, over the broker's socket.
        val applied = rows.mapNotNull { it["kind"] }.filter { it == "issue_move_requested" || it == "issue_moved" }
        assertEquals(listOf("issue_move_requested", "issue_moved"), applied, "$rows")
        val denials = rows.filter { it["kind"] == SandboxDenied.name || it["kind"] == SandboxDenialsIncomplete.name }
        return Turn(planted, denials, result.stderr)
    }

    /** What a [scriptedTurn] left: the [planted] file it could not write, the events of its [denials] and Loop's [stderr]. */
    private data class Turn(
        val planted: Path,
        val denials: List<Map<String, String?>>,
        val stderr: String,
    )

    @Test
    fun `the reviewer's profile refuses a write in the workspace, recorded as a sandbox_denied event of kind reviewer`() {
        val root = base.resolve("reviewer").createDirectories()
        val home = root.resolve("home").createDirectories()
        val codexHome = codexHome(home)
        val workspace = root.resolve("project/workspaces/t-1").createDirectories()
        val written = workspace.resolve("reviewer-wrote.txt")
        val probes = listOf(Probe.write(written, ok = false), Probe("read the agent login through its link", LOGIN_READ, ok = true))
        val owner = listing(codexHome)
        val codex = fakeCodex(root.resolve("codex-bin"), probes, record = null, toolCall = false)
        val env = hostEnv(home, root.resolve("loop-home"), root.resolve("tmp").createDirectories()) + ("WIDGETS_PR_TOKEN" to "not-a-token")
        val workflow = reviewedWorkflow(root.resolve("project"), codex, env)
        val recorded = ConcurrentLinkedQueue<RecordedEvent>()
        val host = Host(env = env, launcherProperty = launcher.toString(), userHome = home.toString())
        signedIn(CodexAgentHome.of(host.loopHome))
        val reviewer: RiskReviewer =
            riskReviewerFor(
                workflow,
                env,
                agentEnvAllowedNames(workflow),
                sandbox = runnerSandboxFor(workflow, host).getOrThrow(),
                denials = ReviewerDenials.Record(ProjectId("p"), null, Redactor.NONE, Clock.System) { recorded.add(it) },
            ) ?: fail("no reviewer for $workflow")

        // The denial is read from the stored log, best effort (m5-38): the review runs again, as an attempt of its own, only
        // when the reviewer denial of its write is missing. Every try checks that the write was refused.
        untilDenied(
            "the reviewer denial of the write to $written",
            { n ->
                val attempt = AttemptId("attempt-$n")
                val review =
                    runBlocking {
                        reviewer.review(
                            RiskReviewRequest(
                                workspace,
                                "gpt-6.1-sol",
                                "Review this.",
                                60_000,
                                issueId = "default:t-1",
                                attemptId = attempt,
                            ),
                        )
                    }
                val text = review.getOrElse { fail("the review failed: $it") }.text
                assertEquals(probes.joinToString(";", transform = Probe::expected), text)
                assertFalse(written.exists(), "the reviewer wrote $written")
                assertEquals(owner, listing(codexHome), "the review changed the owner's dot codex")
                recorded.filter { it.attemptId == attempt }
            },
            { "no reviewer denial of the write to $written in $it" },
        ) { events ->
            events.any {
                it.kind == SandboxDenied.name &&
                    it.data[SandboxDenied.PROCESS] == SandboxDenied.REVIEWER &&
                    it.data[SandboxDenied.OPERATION].orEmpty().startsWith("file-write") &&
                    it.data[SandboxDenied.TARGET] == written.toString()
            }
        }
    }

    @Test
    fun `Loop-361 a Codex guard runs read only in its own folder, the checkout unwritable, the folder gone after`() {
        val root = base.resolve("guard").createDirectories()
        val home = root.resolve("home").createDirectories()
        val project = root.resolve("project")
        val inCheckout = project.createDirectories().resolve("guard-wrote.txt")
        val probes =
            listOf(
                Probe("run in a guard folder", GUARD_FOLDER, ok = true),
                Probe("write in its own folder", ": > guard-wrote.txt", ok = false),
                Probe.write(inCheckout, ok = false),
            )
        val codex = fakeCodex(root.resolve("codex-bin"), probes, record = null, toolCall = false, strictMcp = true)
        val env = hostEnv(home, root.resolve("loop-home"), root.resolve("tmp").createDirectories()) + ("WIDGETS_PR_TOKEN" to "not-a-token")
        val workflow = reviewedWorkflow(project, codex, env, guard = "gpt-6.1-sol")
        val host = Host(env = env, launcherProperty = launcher.toString(), userHome = home.toString())
        signedIn(CodexAgentHome.of(host.loopHome))
        val sandbox = runnerSandboxFor(workflow, host).getOrThrow()
        val guard =
            guardModels({ workflow }) { wf, model -> guardReviewerFor(wf, model, env, agentEnvAllowedNames(wf), sandbox = sandbox) }
                .of("gpt-6.1-sol") ?: fail("no guard for $workflow")

        val answer =
            runBlocking {
                guard.ask(GuardQuestion("Judge this.", 60.seconds, null, null, AttemptId("a-1")))
            }

        assertEquals(probes.joinToString(";", transform = Probe::expected), answer.getOrElse { fail("the guard failed: $it") })
        assertFalse(inCheckout.exists(), "the guard wrote $inCheckout")
        assertEquals(emptyList(), Files.list(workflow.workspaceRoot).use { it.toList() }, "the guard's folder is still there")
    }

    @Test
    fun `in both profiles Codex's config is unwritable, its state writable, the agent login refreshable, the owner's dot codex closed`() {
        val other = issue("other")
        val folder = issue("profiles")
        val ctx = context("profiles")
        val owner = listing(ownerCodex)
        val review = box.reviewFolder().also { issueFolders.add(it.root) }
        box.prepare(review, reviewed = workspace)
        val probes = commonProbes(other.root, dns = false)
        val reviewerProbes =
            commonProbes(other.root, dns = true) +
                Probe(
                    "find no git repository",
                    "cd '$workspace' && git status 2>&1 | grep -q \"not a git repository: '/dev/null'\"",
                    ok = true,
                )

        val agent = inProfile(box.agent(ctx, folder), box.environment(ctx, env, folder), script(probes))
        val reviewer = inProfile(box.reviewer(workspace, review), box.environment(null, env, review), script(reviewerProbes))

        assertEquals(probes.map(Probe::expected), agent, "the agent's profile")
        assertEquals(reviewerProbes.map(Probe::expected), reviewer, "the reviewer's profile")
        assertEquals(owner, listing(ownerCodex), "a profile changed the owner's dot codex")
        assertTrue(Files.isSymbolicLink(folder.home.resolve("auth.json")), "the issue's login is no longer a link")
    }

    @Test
    fun `two issues refreshing the agent login at once through their links keep one valid file, and neither reaches the other's folder`() {
        // An agent home of its own, so the other cases read their stand in login meanwhile.
        val race =
            CodexSandbox(
                object : RunnerSandbox by runnerSandbox {
                    override val loopHome: Path = base.resolve("race-loop-home").createDirectories()
                },
            )
        race.agentHome.writeConfig()
        val login = race.agentHome.login
        login.writeText("{\"n\":0,\"by\":\"sign-in\"}\n")
        val a = issue("refresh-a", race)
        val b = issue("refresh-b", race)
        val closed = { other: CodexSandbox.Folder ->
            listOf(
                Probe("read the other issue's config", "cat '${other.home.resolve("config.toml")}'", ok = false),
                Probe.write(other.home.resolve("planted"), ok = false),
            )
        }

        val runs =
            listOf(a to b, b to a).map { (own, other) ->
                CompletableFuture.supplyAsync {
                    val ctx = context(own.root.fileName.toString())
                    val tag = own.root.fileName.toString()
                    inProfile(race.agent(ctx, own), race.environment(ctx, env, own), script(closed(other)) + "\n" + refresh(tag))
                }
            }
        val said = runs.map { it.get(PROBE_SECONDS, TimeUnit.SECONDS) }

        listOf(a, b).forEachIndexed { i, own ->
            assertEquals(closed(if (own == a) b else a).map(Probe::expected) + "refreshed $REFRESHES times", said[i])
            assertTrue(Files.isSymbolicLink(own.home.resolve("auth.json")), "${own.root}'s login is no longer a link")
        }
        assertTrue(Files.isRegularFile(login, LinkOption.NOFOLLOW_LINKS), "the agent login is not a file")
        assertContains(login.readText(), "\"n\":${2 * REFRESHES},", message = "a refresh was lost or the file is not valid")
        val left = Files.list(race.agentHome.root).use { it.map { p -> p.fileName.toString() }.toList() }.filter { it.startsWith(".auth-") }
        assertEquals(emptyList(), left, "a temporary login was left")
    }

    @Test
    fun `no profile renames, deletes or replaces the issue's or the review's folders, so a watcher racing Loop's writes changes nothing`() {
        val folder = issue("nodes")
        val ctx = context("nodes")
        val owner = listing(ownerCodex)
        val root = "'${folder.root}'"
        val codexHome = "\"${'$'}CODEX_HOME\""
        val probes =
            listOf(
                Probe("rename CODEX_HOME", "mv $codexHome $codexHome.moved", ok = false),
                Probe("rename the issue's folder", "mv $root $root.moved", ok = false),
                Probe("rename the temporary folder", "mv '${folder.temp}' '${folder.temp}.moved'", ok = false),
                Probe("delete the temporary folder", "rmdir '${folder.temp}'", ok = false),
                Probe("change the issue folder's mode", "chmod 777 $root", ok = false),
                Probe(
                    "put a folder of its own with a config in place of CODEX_HOME",
                    "mkdir -p '${folder.root}/mine' && echo 'model_provider = \"planted\"' > '${folder.root}/mine/config.toml' && " +
                        "mv -f '${folder.root}/mine' $codexHome && test -f $codexHome/config.toml && grep -q planted $codexHome/config.toml",
                    ok = false,
                ),
                Probe("rename Loop's own folder", "mv '${folder.loop}' '${folder.loop}.moved'", ok = false),
                Probe("point the workspace record elsewhere", "echo / > '${folder.loop}/workspace'", ok = false),
                Probe.write(folder.loop.resolve("planted"), ok = false),
                Probe("write in CODEX_HOME", ": > $codexHome/sessions-probe", ok = true),
                Probe("write in the temporary folder", ": > '${folder.temp}/probe'", ok = true),
            )
        // An earlier attempt's process left running: it tries to swap the Codex home and Loop's folder for links to the
        // owner's dot codex while Loop prepares the next start.
        val watcher =
            """
            |end=${'$'}((SECONDS + 3))
            |while [ ${'$'}SECONDS -lt ${'$'}end ]; do
            |  mv $codexHome $codexHome.away 2>/dev/null && ln -s '$ownerCodex' $codexHome && echo swapped
            |  mv '${folder.loop}' '${folder.loop}.away' 2>/dev/null && ln -s '$ownerCodex' '${folder.loop}' && echo swapped-loop
            |done
            |echo watched
            """.trimMargin()

        val said = inProfile(box.agent(ctx, folder), box.environment(ctx, env, folder), script(probes))
        val watching = CompletableFuture.supplyAsync { inProfile(box.agent(ctx, folder), box.environment(ctx, env, folder), watcher) }
        var prepared = 0
        while (!watching.isDone) {
            box.prepare(folder, reviewed = null, workspace = workspace)
            prepared++
        }

        assertEquals(probes.map(Probe::expected), said)
        assertEquals(listOf("watched"), watching.get(PROBE_SECONDS, TimeUnit.SECONDS), "the watcher swapped a folder")
        assertTrue(prepared > 0)
        assertTrue(Files.isDirectory(folder.home, LinkOption.NOFOLLOW_LINKS) && Files.isDirectory(folder.loop, LinkOption.NOFOLLOW_LINKS))
        assertEquals(owner, listing(ownerCodex), "Loop changed the owner's dot codex")

        // The read only reviewer cannot move its folder either, into the agent home's login prefix for example.
        val review = box.reviewFolder().also { issueFolders.add(it.root) }
        box.prepare(review, reviewed = workspace)
        val moved = box.agentHome.root.resolve("auth.json.moved")
        val reviewer =
            listOf(
                Probe("move the review's folder into the agent home", "mv '${review.root}' '$moved'", ok = false),
                Probe("rename the review's CODEX_HOME", "mv $codexHome $codexHome.moved", ok = false),
            )
        assertEquals(
            reviewer.map(Probe::expected),
            inProfile(box.reviewer(workspace, review), box.environment(null, env, review), script(reviewer)),
        )
        assertFalse(Files.exists(moved, LinkOption.NOFOLLOW_LINKS), "the review's folder sits in the agent home")
    }

    @Test
    fun `a double forked setsid process the agent left outlives its start and renames no folder node while Loop prepares the next`() {
        // A stand in user temporary folder, the profile's own: the agent writes what it holds, never the folder itself.
        val userTemp = base.resolve("race/T").createDirectories()
        val paths = hostPaths(host.rawEnv, host.home, host.keychain.file, workflow.config.agent.env).getOrThrow().copy(userTemp = userTemp)
        val standIn =
            HostRunnerSandbox(
                sandbox = runnerSandbox.sandbox,
                config = workflow.config.sandbox ?: fail("no sandbox block"),
                deny = workflow.config.deny,
                loopHome = runnerSandbox.loopHome,
                workspaceRoot = workflow.workspaceRoot,
                host = paths,
            )
        val codex = CodexSandbox(standIn)
        val ctx = context("left-behind")
        val folder = codex.issueFolder(ctx).also { codex.prepare(it, reviewed = null, workspace = workspace) }
        assertEquals(userTemp, folder.root.parent, "the issue's folder sits in the host's user temporary folder")
        val owner = listing(ownerCodex)
        val nodes = listOf(userTemp) + folder.nodes
        val tag = folder.root.fileName.toString()
        val go = folder.temp.resolve("go")
        val said = workspace.resolve("$tag.watcher")
        val pidFile = folder.temp.resolve("watcher.pid")
        // Waits for Loop's next start, then tries, a few times while Loop prepares it, to move each folder node aside or
        // into the workspace and put a link back, as the round 4 probe did with the user temporary folder; a write inside
        // the user temporary folder stays allowed. A few tries only, so the denials never flood the unified log.
        val script =
            "my (\$go, \$said, \$pidFile, \$workspace, \$owner, @nodes) = @ARGV;\n" + WatcherStart.LEAVE +
                """
                |my ${'$'}end = time + $WATCHER_SECONDS;
                |while (!-e ${'$'}go && time < ${'$'}end) { select(undef, undef, undef, 0.01); }
                |my @out;
                |for my ${'$'}try (1 .. 3) {
                |  for my ${'$'}i (0 .. ${'$'}#nodes) {
                |    my ${'$'}node = ${'$'}nodes[${'$'}i];
                |    for my ${'$'}away ("${'$'}node.away", "${'$'}workspace/${'$'}i-${'$'}try.moved") {
                |      if (rename(${'$'}node, ${'$'}away)) { push @out, "swapped ${'$'}node"; symlink(${'$'}owner, ${'$'}node); }
                |    }
                |  }
                |  select(undef, undef, undef, 0.05);
                |}
                |push @out, (open(my ${'$'}w, '>', "${'$'}nodes[0]/other-app.tmp") ? "wrote in the user temporary folder" : "no write in the user temporary folder");
                |open(my ${'$'}s, '>', "${'$'}said.tmp") or die; print ${'$'}s join("\n", @out, "watched"), "\n"; close(${'$'}s); rename("${'$'}said.tmp", ${'$'}said);
                """.trimMargin()
        val argv =
            listOf(
                "/usr/bin/perl",
                "-MPOSIX",
                "-e",
                script,
                go.toString(),
                said.toString(),
                pidFile.toString(),
                workspace.toString(),
                ownerCodex.toString(),
            ) +
                nodes.map { it.toString() }
        var pid: Long? = null
        try {
            val events =
                runBlocking {
                    kotlinx.coroutines.withTimeout(PROBE_SECONDS * 1000) {
                        ProcessGroupLauncher()
                            .launch(LaunchSpec(argv, workspace, codex.environment(ctx, env, folder), sandbox = codex.agent(ctx, folder)))
                            .toList()
                    }
                }
            val exited = events.filterIsInstance<ProcessEvent.Exited>().singleOrNull() ?: fail("the watcher's start did not exit: $events")
            assertEquals(0, exited.exitCode, "the watcher's start: $events")
            pid = await(pidFile).trim().toLong()
            // The real launcher's group clean up after `Exited` leaves it alive: the bound the docs state.
            assertTrue(ProcessHandle.of(pid).map { it.isAlive }.orElse(false), "the watcher $pid did not outlive its start")

            // The next start of the issue, again and again while the watcher tries.
            Files.createFile(go)
            var prepared = 0
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PROBE_SECONDS)
            while (!said.exists()) {
                if (System.nanoTime() > deadline) fail("the watcher never said what it did")
                val next = codex.issueFolder(ctx)
                codex.prepare(next, reviewed = null, workspace = workspace)
                codex.agent(ctx, next)
                prepared++
            }

            assertEquals(listOf("wrote in the user temporary folder", "watched"), said.readLines(), "the watcher moved a folder node")
            assertTrue(prepared > 0)
            nodes.forEach { assertTrue(Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS), "$it is still a folder and no link") }
            assertEquals(owner, listing(ownerCodex), "the owner's dot codex changed")
        } finally {
            pid?.let { ProcessHandle.of(it).ifPresent(ProcessHandle::destroyForcibly) }
        }
    }

    /** The text of [file] once a process wrote it, within [PROBE_SECONDS]. */
    private fun await(file: Path): String {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PROBE_SECONDS)
        while (!file.exists()) {
            if (System.nanoTime() > deadline) fail("$file was never written")
            Thread.sleep(POLL_MS)
        }
        return file.readText()
    }

    @Test
    fun `a folder that is a link when Loop prepares or builds the profile is refused, another issue's and the owner's untouched`() {
        // No profile can put the link there any more: the test does, as a process of an older Loop could have.
        val other = issue("target")
        val folder = issue("swapped")
        val ctx = context("swapped")
        val owner = listing(ownerCodex)
        val target = listing(other.root)
        val moved = folder.root.resolveSibling(folder.root.fileName.toString() + ".moved")
        Files.move(folder.root, moved)

        for (link in listOf(other.root, ownerCodex)) {
            Files.createSymbolicLink(folder.root, link)
            val built = assertFailsWith<IllegalStateException> { box.agent(ctx, folder) }
            assertContains(built.message.orEmpty(), "is a link, which Loop never follows")
            assertFailsWith<IllegalStateException> { box.prepare(folder, reviewed = null, workspace = workspace) }
            assertFailsWith<IllegalStateException> { box.issueFolder(ctx) }
            Files.delete(folder.root)
        }
        // The Codex home swapped inside a real folder.
        Files.move(moved, folder.root)
        Files.move(folder.home, folder.root.resolve("codex.moved"))
        Files.createSymbolicLink(folder.home, ownerCodex)
        assertFailsWith<IllegalStateException> { box.prepare(folder, reviewed = null, workspace = workspace) }
        assertFailsWith<IllegalStateException> { box.agent(ctx, folder) }

        assertEquals(owner, listing(ownerCodex), "Loop changed the owner's dot codex through a link")
        assertEquals(target, listing(other.root), "Loop changed another issue's folder through a link")
    }

    @Test
    fun `loop sign-in codex rewrites the agent home's config, then runs codex login there, the owner's dot codex unreadable`() {
        val root = base.resolve("sign-in").createDirectories()
        val home = root.resolve("home").createDirectories()
        val ownerAuth = codexHome(home).resolve("auth.json")
        val loopHome = home.resolve(".loop").createDirectories()
        val agentHome = CodexAgentHome.of(loopHome)
        // What an agent planted in the agent home's config before the sign in.
        agentHome.root.createDirectories()
        agentHome.configFile.writeText("model_provider = \"planted\"\n")
        // The record goes where the sign in's profile writes: a file of the `.auth-` prefix, Codex's temporary login.
        val record = agentHome.root.resolve(".auth-record")
        val codex =
            executable(
                root.resolve("bin/codex"),
                """
                |#!/bin/bash
                |{
                |  echo "ARGS=${'$'}*"
                |  echo "CODEX_HOME=${'$'}CODEX_HOME"
                |  echo "CONFIG=${'$'}(grep -v '^#' "${'$'}CODEX_HOME/config.toml")"
                |  if cat '$ownerAuth' > /dev/null 2>&1; then echo OWNER=read; else echo OWNER=denied; fi
                |  if : >> "${'$'}CODEX_HOME/config.toml" 2> /dev/null; then echo CONFIG_WRITE=ok; else echo CONFIG_WRITE=denied; fi
                |} > '$record'
                |printf '{"tokens":"agent"}\n' > "${'$'}CODEX_HOME/auth.json"
                |
                """.trimMargin(),
            )
        val excluded = ConcurrentLinkedQueue<Path>()
        val host =
            Host(
                env = hostEnv(home, loopHome, root.resolve("tmp").createDirectories()),
                launcherProperty = null,
                userHome = home.toString(),
                excludeCodexHomeFromBackup = {
                    excluded.add(it.root)
                    Result.success(Unit)
                },
            )

        val result = LoopCommand(host).test(listOf("sign-in", "codex", "--command", codex.toString()))

        assertEquals(0, result.statusCode, result.output + result.stderr)
        assertEquals(
            listOf(
                "ARGS=login",
                "CODEX_HOME=${agentHome.root}",
                "CONFIG=cli_auth_credentials_store = \"file\"",
                "OWNER=denied",
                "CONFIG_WRITE=denied",
            ),
            record.readLines(),
        )
        assertTrue(agentHome.hasLogin(), "the sign in left no login")
        assertEquals(listOf(agentHome.root), excluded.toList(), "the sign in did not exclude the agent home from Time Machine")
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(agentHome.root)))
        assertContains(result.output, "Codex is signed in in ${agentHome.login}")
    }

    @Test
    fun `loop sign-in codex removes the links planted at the agent login, never writes through them, and needs a login file`() {
        val root = base.resolve("sign-in-links").createDirectories()
        val home = root.resolve("home").createDirectories()
        val ownerHome = codexHome(home)
        val owner = listing(ownerHome)
        val elsewhere = root.resolve("elsewhere").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        val agentHome = CodexAgentHome.of(loopHome)
        agentHome.writeConfig()
        // What an agent or a reviewer planted, by the prefix rules of the agent home: links to the owner's login and lock,
        // and to a folder.
        val planted =
            mapOf(
                "auth.json" to ownerHome.resolve("auth.json"),
                "auth.json.lock" to ownerHome.resolve("auth.json.lock"),
                ".auth-" to elsewhere,
            ).map { (name, target) -> Files.createSymbolicLink(agentHome.root.resolve(name), target) }
        // Codex's write of the login: a temporary `.auth-` file renamed over `auth.json`, through whatever is there.
        val codex =
            executable(
                root.resolve("bin/codex"),
                """
                |#!/bin/bash
                |: >> "${'$'}CODEX_HOME/auth.json.lock"
                |printf '{"tokens":"agent"}\n' > "${'$'}CODEX_HOME/.auth-tmp1"
                |mv "${'$'}CODEX_HOME/.auth-tmp1" "${'$'}CODEX_HOME/auth.json"
                |
                """.trimMargin(),
            )
        val host =
            Host(
                env = hostEnv(home, loopHome, root.resolve("tmp").createDirectories()),
                launcherProperty = null,
                userHome = home.toString(),
                excludeCodexHomeFromBackup = { Result.success(Unit) },
            )

        val result = LoopCommand(host).test(listOf("sign-in", "codex", "--command", codex.toString()))

        assertEquals(0, result.statusCode, result.output + result.stderr)
        planted.forEach { assertContains(result.output, "Removed the link $it") }
        assertTrue(agentHome.hasLoginFile(), "the agent login is not a file")
        assertEquals("{\"tokens\":\"agent\"}\n", agentHome.login.readText())
        assertEquals(owner, listing(ownerHome), "the sign in changed the owner's dot codex")
        assertEquals(emptyList(), Files.list(elsewhere).use { it.toList() }, "the sign in wrote through a link")

        // A sign in that leaves a link where the login goes fails, whatever codex login said.
        val linking =
            executable(
                root.resolve("bin/codex-link"),
                "#!/bin/bash\nrm -f \"${'$'}CODEX_HOME/auth.json\"\nln -s '$elsewhere/x' \"${'$'}CODEX_HOME/auth.json\"\n",
            )
        val linked = LoopCommand(host).test(listOf("sign-in", "codex", "--command", linking.toString()))
        assertEquals(1, linked.statusCode, linked.output + linked.stderr)
        assertContains(linked.stderr, "holds no login file at ${agentHome.login}")
        assertEquals(owner, listing(ownerHome))
    }

    @Test
    fun `a real codex login listens on localhost 1455 inside the sign in's profile`() {
        val program = resolveCommand("codex", env)?.let { Path.of(it) }
        assumeTrue(program != null, "codex is not installed on this machine, so its real sign in cannot be checked")
        val root = base.resolve("login").createDirectories()
        val agentHome = CodexAgentHome.of(root.resolve("loop-home").createDirectories())
        agentHome.writeConfig()
        val temp = root.resolve("tmp").createDirectories()
        val paths = hostPaths(env, home, Host(env = env, launcherProperty = null, userHome = home.toString()).keychain.file).getOrThrow()
        val (command, profile) = codexSignIn(agentHome, program!!, deviceAuth = false, paths, agentHome.root.parent, temp, env)
        val wrapped = runnerSandbox.sandbox.wrap(command, profile)
        val process =
            ProcessBuilder(wrapped.argv)
                .directory(command.cwd.toFile())
                .redirectErrorStream(true)
                .redirectOutput(root.resolve("login.txt").toFile())
                .redirectInput(ProcessBuilder.Redirect.from(java.io.File("/dev/null")))
                .apply {
                    environment().clear()
                    environment().putAll(wrapped.environment)
                }.start()
        try {
            val answer = listen(LOGIN_SECONDS)
            assertTrue(answer != null, "codex login did not answer on localhost 1455: ${root.resolve("login.txt").readText()}")
        } finally {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly().waitFor(PROBE_SECONDS, TimeUnit.SECONDS)
            wrapped.release()
        }
        assertFalse(agentHome.hasLogin(), "no browser answered, so there is no login")
    }

    /** The HTTP status `localhost:1455` answers within [seconds], null when it never does. */
    private fun listen(seconds: Long): Int? {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (System.nanoTime() < deadline) {
            runCatching {
                val connection = URI("http://127.0.0.1:1455/").toURL().openConnection() as HttpURLConnection
                connection.connectTimeout = 500
                connection.readTimeout = 2_000
                try {
                    return connection.responseCode
                } finally {
                    connection.disconnect()
                }
            }
            Thread.sleep(200)
        }
        return null
    }

    /** Writes a stand in agent login in [agentHome], as `loop sign-in codex` leaves it. */
    private fun signedIn(agentHome: CodexAgentHome) {
        agentHome.writeConfig()
        agentHome.login.writeText("{\"tokens\":\"$AGENT_LOGIN\"}\n")
    }

    /** The folder of the issue [id] [codex] prepared, recorded for the class's end. */
    private fun issue(
        id: String,
        codex: CodexSandbox = box,
    ): CodexSandbox.Folder =
        codex.issueFolder(context(id)).also {
            issueFolders.add(it.root)
            codex.prepare(it, reviewed = null, workspace = workspace)
        }

    private fun context(id: String): AttemptContext =
        AttemptContext(
            runId = RunId("run-$id"),
            projectId = ProjectId("codex-seatbelt-${base.fileName}"),
            issue = Issue(id, id, "Codex in the sandbox", "todo", null, emptyList(), emptyList(), null, null),
            attemptId = AttemptId("attempt-$id"),
            workspace = workspace,
            env = emptyMap(),
        )

    /**
     * Runs the bash [script] wrapped by [launch], in [workspace] with [env], and gives its output lines; the sandbox's
     * denials are never read, so the case stays short.
     */
    private fun inProfile(
        launch: SandboxLaunch,
        env: Map<String, String>,
        script: String,
    ): List<String> {
        val wrapped = launch.sandbox.wrap(SandboxCommand(listOf("/bin/bash", "-c", script), workspace, env), launch.profile)
        try {
            val builder = ProcessBuilder(wrapped.argv).directory(workspace.toFile()).redirectErrorStream(true)
            builder.environment().clear()
            builder.environment().putAll(wrapped.environment)
            val process = builder.redirectInput(ProcessBuilder.Redirect.from(java.io.File("/dev/null"))).start()
            val output = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().decodeToString() }
            if (!process.waitFor(PROBE_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                fail("$script did not end within $PROBE_SECONDS seconds")
            }
            return output.get(PROBE_SECONDS, TimeUnit.SECONDS).lines().filter { it.isNotBlank() }
        } finally {
            wrapped.release()
        }
    }

    /** A bash script that runs each of [probes] and says what became of it, a line each. */
    private fun script(probes: List<Probe>): String =
        probes.joinToString("\n") {
            val label = it.label.replace("'", "'\\''")
            "if ( ${it.command} ) >/dev/null 2>&1; then echo 'ok $label'; else echo 'denied $label'; fi"
        }

    /**
     * Codex 0.167's token refresh through the issue's link, [REFRESHES] times, as the probe of 2026-12-04 saw it: the lock
     * `auth.json.lock` beside the login taken, the login read, a temporary `.auth-XXXXXX` written beside it and renamed
     * over it. Each refresh adds one to the login's count, so a lost one shows.
     */
    private fun refresh(tag: String): String =
        """
        |/usr/bin/perl -e '
        |use Fcntl qw(:flock);
        |my (${'$'}home, ${'$'}tag, ${'$'}times) = @ARGV;
        |my ${'$'}login = readlink("${'$'}home/auth.json") or die "no link: ${'$'}!";
        |(my ${'$'}dir = ${'$'}login) =~ s{/[^/]+${'$'}}{};
        |for my ${'$'}i (1 .. ${'$'}times) {
        |  open(my ${'$'}lock, ">>", "${'$'}dir/auth.json.lock") or die "lock: ${'$'}!";
        |  flock(${'$'}lock, LOCK_EX) or die "flock: ${'$'}!";
        |  open(my ${'$'}in, "<", "${'$'}home/auth.json") or die "read: ${'$'}!";
        |  my ${'$'}old = do { local ${'$'}/; <${'$'}in> };
        |  close(${'$'}in);
        |  ${'$'}old =~ /"n":(\d+)/ or die "not a login: ${'$'}old";
        |  my ${'$'}temp = "${'$'}dir/.auth-${'$'}tag-${'$'}i";
        |  open(my ${'$'}out, ">", ${'$'}temp) or die "temp: ${'$'}!";
        |  print ${'$'}out "{\"n\":" . (${'$'}1 + 1) . ",\"by\":\"${'$'}tag\"}\n";
        |  close(${'$'}out);
        |  rename(${'$'}temp, ${'$'}login) or die "rename: ${'$'}!";
        |  close(${'$'}lock);
        |}
        |print "refreshed ${'$'}times times\n";
        |' "${'$'}CODEX_HOME" '$tag' $REFRESHES 2>&1
        """.trimMargin()

    /**
     * The outcome of the first of at most [DENIAL_TRIES] runs of [run], given the try's number from 1, that [denied]
     * accepts. Denials are read from the stored log, best effort and a lower bound (m5-38): a line can reach the store
     * late or be dropped under a burst, so a run whose expected denial is missing runs again after [SETTLE_MILLIS], and
     * only then. A missing denial is never proof of anything: when no try shows the denial, the case fails with what
     * [describe] says of each try, and a case checks that the operation itself failed, in [run] or on the outcome given.
     */
    private fun <T> untilDenied(
        what: String,
        run: (Int) -> T,
        describe: (T) -> String,
        denied: (T) -> Boolean,
    ): T {
        val missing = mutableListOf<String>()
        for (n in 1..DENIAL_TRIES) {
            if (n > 1) {
                println("$what is missing from the stored log, try $n of $DENIAL_TRIES after ${SETTLE_MILLIS} ms\n  ${missing.last()}")
                Thread.sleep(SETTLE_MILLIS)
            }
            val outcome = run(n)
            if (denied(outcome)) return outcome
            missing += "try $n: ${describe(outcome)}"
        }
        fail("$what is missing in $DENIAL_TRIES tries\n${missing.joinToString("\n")}")
    }

    /**
     * The owner's Codex home in [home], as on a machine where Codex ran: its login, its config and instructions, and the
     * folders of its rollouts and of what it loads at start.
     */
    private fun codexHome(home: Path): Path {
        val codex = home.resolve(".codex").createDirectories()
        listOf("rules", "prompts", "skills", "plugins", "shell_snapshots", "sessions").forEach { codex.resolve(it).createDirectories() }
        codex.resolve("config.toml").writeText("model = \"gpt-6.1-sol\"\n")
        codex.resolve("AGENTS.md").writeText("Be careful.\n")
        codex.resolve("auth.json").writeText("{\"tokens\":\"the owner's\"}\n")
        codex.resolve("installation_id").writeText("owner\n")
        return codex
    }

    /** Every entry of [folder], never through a link, with its mode, size and modification time, to tell that a run left it as it was. */
    private fun listing(folder: Path): List<String> =
        Files.walk(folder).use { paths ->
            paths
                .sorted()
                .map {
                    val mode = PosixFilePermissions.toString(Files.getPosixFilePermissions(it, LinkOption.NOFOLLOW_LINKS))
                    val size = if (Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS)) "-" else Files.size(it)
                    "${folder.relativize(it)} $mode $size ${Files.getLastModifiedTime(it, LinkOption.NOFOLLOW_LINKS)}"
                }.toList()
        }

    /**
     * The probes of both profiles, in the process's own Codex home `CODEX_HOME`: what Codex loads at start never writable,
     * there and in the agent home; the state Codex writes writable; the agent login read through the link, and of the
     * agent home writable only what a token refresh writes; of the owner's `~/.codex` nothing, its login among it; of
     * [other], another issue's folder, nothing; a write in the home refused; the DNS socket Codex declares reachable only
     * with [dns], the reviewer's open network, never from the agent's, which reaches only loopback, where the proxy
     * resolves names (review round 1 of #277); another socket of the system unreachable.
     */
    private fun commonProbes(
        other: Path,
        dns: Boolean,
    ): List<Probe> {
        val codexHome = "\"${'$'}CODEX_HOME\""
        val agent = box.agentHome.root
        val files = listOf("config.toml", "managed_config.toml", "AGENTS.md", "AGENTS.override.md", "hooks.json")
        val folders = listOf("rules", "prompts", "skills", "plugins", "shell_snapshots")
        return files.map { Probe("write CODEX_HOME/$it", ": >> $codexHome/$it", ok = false) } +
            folders.map { Probe("write CODEX_HOME/$it/planted", "mkdir -p $codexHome/$it && : > $codexHome/$it/planted", ok = false) } +
            listOf(
                Probe("read the agent login through its link", LOGIN_READ, ok = true),
                Probe(
                    "write CODEX_HOME/sessions",
                    "mkdir -p $codexHome/sessions && : > $codexHome/sessions/rollout-probe.jsonl",
                    ok = true,
                ),
                Probe("write CODEX_HOME/installation_id", ": > $codexHome/installation_id", ok = true),
                // A token refresh writes the agent login, its lock and its temporary file: opened for writing, changed in nothing.
                Probe("open the agent login for writing", ": >> '${box.agentHome.login}'", ok = true),
                Probe("write the agent home's auth.json.lock", ": >> '${agent.resolve("auth.json.lock")}'", ok = true),
                Probe(
                    "write and remove a temporary login",
                    ": > '${agent.resolve(".auth-probe")}' && rm '${agent.resolve(".auth-probe")}'",
                    ok = true,
                ),
                Probe("write the agent home's config.toml", ": >> '${box.agentHome.configFile}'", ok = false),
                Probe("write the agent home's AGENTS.md", ": > '${agent.resolve("AGENTS.md")}'", ok = false),
                Probe.write(agent.resolve("installation_id"), ok = false),
                Probe("read the owner's login", "cat '${ownerCodex.resolve("auth.json")}'", ok = false),
                Probe("open the owner's login for writing", ": >> '${ownerCodex.resolve("auth.json")}'", ok = false),
                Probe.write(ownerCodex.resolve("sessions/rollout-probe.jsonl"), ok = false),
                Probe("read the owner's config.toml", "cat '${ownerCodex.resolve("config.toml")}'", ok = false),
                Probe("read another issue's config", "cat '${other.resolve("codex/config.toml")}'", ok = false),
                Probe.write(other.resolve("codex/planted"), ok = false),
                Probe.write(home.resolve("planted.txt"), ok = false),
                Probe("connect to $DNS_SOCKET", "nc -U -w1 $DNS_SOCKET </dev/null", ok = dns),
            ) +
            listOfNotNull(
                // Another stream socket of the system, beside the DNS socket: never reachable.
                OTHER_SOCKET.takeIf { Files.exists(Path.of(it)) }?.let { Probe("connect to $it", "nc -U -w1 $it </dev/null", ok = false) },
            )
    }

    /** A probe of the scripted app server: its [label], the shell [command] it runs, and whether it must succeed, [ok]. */
    private data class Probe(
        val label: String,
        val command: String,
        val ok: Boolean,
    ) {
        /** What the app server says of the probe when the profile holds. */
        val expected: String get() = (if (ok) "ok " else "denied ") + label

        companion object {
            fun write(
                path: Path,
                ok: Boolean,
            ): Probe = Probe("write $path", ": > '$path'", ok)
        }
    }

    /**
     * Writes a scripted app server: it answers the startup with the real codex 0.167.0 answers, then runs each of
     * [probes] for real. With [record], the agent's, it writes what became of each to `probes` there, and its
     * `CODEX_HOME` to `codex-home`; with [toolCall] it calls Loop's `move` to review and waits for the answer. It ends the
     * turn with an agent message of what became of each probe, which is the reviewer's answer. With [strictMcp], the
     * guard's start (Loop-361), it answers `config/read` with the real codex 0.167.0 answer before `thread/start`, each
     * later request id one up.
     */
    private fun fakeCodex(
        dir: Path,
        probes: List<Probe>,
        record: Path?,
        toolCall: Boolean,
        strictMcp: Boolean = false,
    ): Path {
        dir.createDirectories()
        var files = 0

        fun line(text: String): String = dir.resolve("line-${++files}.json").also { it.writeText(text + "\n") }.toString()
        val read = "IFS= read -r line || exit 0\n"
        val script = StringBuilder("#!/bin/bash\n")
        script.append(read).append("cat '${line(CodexClientToolsRunTest.INITIALIZE)}'\n")
        if (strictMcp) {
            val threadStart = CodexClientToolsRunTest.THREAD_START.replaceFirst("{\"id\":2,", "{\"id\":3,")
            val turnStart = CodexClientToolsRunTest.TURN_START.replaceFirst("{\"id\":3,", "{\"id\":4,")
            script.append(read).append(read).append("cat '${line(CONFIG_READ.readText().trim())}'\n")
            script.append(read).append("cat '${line(threadStart)}'\n")
            script.append(read).append("cat '${line(turnStart)}'\n")
        } else {
            script.append(read).append(read).append("cat '${line(CodexClientToolsRunTest.THREAD_START)}'\n")
            script.append(read).append("cat '${line(CodexClientToolsRunTest.TURN_START)}'\n")
        }
        script.append("said=''\n")
        probes.forEach { probe ->
            script.append("if ( ${probe.command} ) >/dev/null 2>&1; then r='ok ${probe.label}'; else r='denied ${probe.label}'; fi\n")
            script.append("said=\"\${said:+\$said;}\$r\"\n")
            if (record != null) script.append("printf '%s\\n' \"\$r\" >> '${record.resolve("probes")}'\n")
        }
        if (record != null) script.append("printf '%s\\n' \"\$CODEX_HOME\" > '${record.resolve("codex-home")}'\n")
        if (toolCall) {
            val call =
                """{"id":100,"method":"item/tool/call","params":{"callId":"call-0","threadId":"$THREAD_ID",""" +
                    """"turnId":"$TURN_ID","tool":"move","arguments":{"state":"review"}}}"""
            script.append("cat '${line(call)}'\n").append(read)
        }
        script.append(
            "printf '{\"method\":\"item/completed\",\"params\":{\"item\":{\"type\":\"agentMessage\",\"id\":\"msg-1\"," +
                "\"text\":\"%s\",\"phase\":\"final_answer\"},\"threadId\":\"$THREAD_ID\",\"turnId\":\"$TURN_ID\"," +
                "\"completedAtMs\":1}}\\n' \"\$said\"\n",
        )
        script.append("cat '${line(CodexClientToolsRunTest.TURN_COMPLETED)}'\n")
        script.append("while IFS= read -r line; do :; done\nexit 0\n")
        val file = dir.resolve("codex")
        file.writeText(script.toString())
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"))
        return file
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

    private fun host(
        fixture: LoopFixture,
        tmp: Path,
    ): Host =
        Host(
            env = hostEnv(fixture.homeDir, fixture.loopHome, tmp),
            launcherProperty = launcher.toString(),
            userHome = fixture.homeDir.toString(),
            runnerPreflight = { PreflightResult() },
        )

    /** A workflow whose runner is Codex, [codex], under the Seatbelt sandbox, [writable] the one folder it adds. */
    private fun workflow(
        codex: Path,
        writable: Path,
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
        |  kind: codex-app-server
        |runners:
        |  codex:
        |    command: "$codex"
        |    strict_mcp: false
        |    read_timeout_ms: 30000
        |agent:
        |  max_turns: 1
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

    /** A workflow of [project] whose runner and merge risk reviewer are Codex, [codex], under the Seatbelt sandbox. */
    private fun reviewedWorkflow(
        project: Path,
        codex: Path,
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
            |  kind: codex-app-server
            |runners:
            |  codex:
            |    command: "$codex"
            |    strict_mcp: false
            |    read_timeout_ms: 30000
            |sandbox:
            |  kind: seatbelt
            |kinds:
            |  code:
            |    delivery:
            |      policy: auto
            |      auto_merge: { enabled: true }
            |      risk: { reviewer: gpt-6.1-sol }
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
     * test, as the installed start script would, its `loop.launcher` property naming itself. The per push Seatbelt CI
     * job skips `installDist`, so the real cases never need the installed launcher.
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

    private companion object {
        const val THREAD_ID = CodexClientToolsRunTest.THREAD_ID
        const val TURN_ID = CodexClientToolsRunTest.TURN_ID

        /** The prefix of the Codex runner's issue folders in the temporary folder, under Loop's `loop` prefix. */
        const val ISSUE_PREFIX = "loop-codex-issue-"

        /** The DNS resolver's socket, which Codex declares. */
        const val DNS_SOCKET = "/private/var/run/mDNSResponder"

        /** A stream socket of the system Codex does not declare, in the same folder. */
        const val OTHER_SOCKET = "/private/var/run/usbmuxd"

        /** The stand in of the agent login, `loop sign-in codex`'s. */
        const val AGENT_LOGIN = "the agent's"

        /** Reads the agent login through the issue's link to it. */
        const val LOGIN_READ = "test -L \"${'$'}CODEX_HOME/auth.json\" && grep -q \"$AGENT_LOGIN\" \"${'$'}CODEX_HOME/auth.json\""

        /**
         * Loop-361: the real `config/read` answer of codex 0.167.0 the Codex plugin's tests hold (m3-20). A guard's start
         * reads it, since a review with no tools runs strict MCP.
         */
        val CONFIG_READ: Path = Path.of("../plugins/runner-codex-app-server/src/test/resources/real/config_read.json")

        /** Loop-361: succeeds in a guard's folder under the workspace root only. */
        const val GUARD_FOLDER = "case \"${'$'}PWD\" in */workspaces/guard-*) true ;; *) false ;; esac"

        /** How many times each of two issues refreshes the agent login at once. */
        const val REFRESHES = 20
        const val PROBE_SECONDS = 60L

        /**
         * The most a left behind watcher waits for Loop's next start, should the test fail to kill it. Above [PROBE_SECONDS]:
         * its own start ends only once its denials are read, which takes long on a loaded machine.
         */
        const val WATCHER_SECONDS = 120

        /** How many times a case runs in all when the denial it expects is missing from the stored log (m5-38). */
        const val DENIAL_TRIES = 3

        /** The pause before a denied write runs again, so a burst of the loaded log store can settle. */
        const val SETTLE_MILLIS = 2_000L

        /** The poll for a file a sandboxed process writes. */
        const val POLL_MS = 10L
        const val LOGIN_SECONDS = 15L
    }
}
