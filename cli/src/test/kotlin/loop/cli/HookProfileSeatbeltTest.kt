package loop.cli

import kotlinx.coroutines.runBlocking
import loop.api.SandboxDenial
import loop.api.SandboxProvider
import loop.core.sandbox.HostPaths
import loop.core.sandbox.SandboxConfig
import loop.core.verify.WorkspaceGit
import loop.core.workflow.HooksConfig
import loop.core.workflow.RunnerSettings
import loop.core.workflow.WorkflowConfig
import loop.core.workflow.WorkflowFile
import loop.core.workspace.HookListener
import loop.core.workspace.HookName
import loop.core.workspace.HookResult
import loop.core.workspace.HookSandbox
import loop.core.workspace.ShellHookRunner
import loop.core.workspace.WorkspaceClones
import loop.core.workspace.WorkspaceKey
import loop.core.workspace.WorkspaceManager
import loop.core.workspace.Workspaces
import loop.core.workspace.hookEnv
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.ServiceLoader
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * m5-24, story 153: the workspace hooks in the hook profile, built by `HookSandbox.of` from a workflow with
 * `sandbox: { kind: seatbelt }` and the host paths `HostPaths.read` finds for a temporary `HOME`, applied by the Seatbelt
 * provider found through `ServiceLoader` under a real `sandbox-exec`. The project sits in that home, its workspaces inside
 * it as in Loop's own workflow. An `after_create` hook writes in its workspace and the hook scripts' lock in the
 * project's git folder, the only entry a hook writes there, and reads git's global config. What fails and comes back as
 * denials: a write elsewhere in the project, a write to a git hook or the git config of the project, a worktree record,
 * an issue branch and a move of the operator's branch, a hard link of a read only file of the project, a read under the
 * home's `.ssh`, `open` (lsopen), `launchctl submit` (job-creation, and no job loaded), a read of the home's login
 * keychain, a stand in file, and a read of Loop's own entry in the user temporary folder. An Apple Event a hook sends
 * makes nothing. In a project of its own, a hook plants links at and inside the hook lock and cannot plant one under
 * the issue branches: writing through them fails, Loop's own import of the issue branch writes only the project, and
 * the next hook is refused before it starts, its stand in targets unchanged.
 * Each case causes a few denials, which the provider reads back with a settle re-read (m5-38, gh:334), and the cases run at once; a case
 * whose expected denial is missing runs its hook again, at most twice, since a line can reach the stored log after its
 * read. No hook prints the denial of a login profile, since a sandboxed hook runs `sh -c`. The class holds the unified log from the end of its setup to its end ([RealSeatbelt.holdLog]), so it never runs
 * beside another real Seatbelt class of the cli.
 * No case runs `security` or touches a real keychain. Skips with a reason off macOS and inside an outer sandbox, and
 * fails instead when `LOOP_SEATBELT_REQUIRED` is set, as in the macOS CI job. Each case prints how long its hook ran and how long the wait
 * for its denials added, for a CI run's record.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.CONCURRENT)
@ExtendWith(FailuresOnConsole::class)
class HookProfileSeatbeltTest {
    private lateinit var root: Path
    private lateinit var home: Path
    private lateinit var repo: TestRepo
    private lateinit var workflow: WorkflowFile
    private lateinit var runner: ShellHookRunner
    private lateinit var hostEnv: Map<String, String>
    private lateinit var logHold: RealSeatbelt.LogHold
    private val secret = "hook-probe-secret-" + UUID.randomUUID()

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        root = Files.createTempDirectory(Path.of("/private/tmp"), "seatbelt-hook-probe-").toRealPath()
        home = root.resolve("home").createDirectories()
        home
            .resolve(".ssh")
            .createDirectories()
            .resolve("id_ed25519")
            .writeText(secret)
        // Git stops on a global config it cannot read: the hook profile reads it, so the hook's git sees this name.
        home.resolve(".gitconfig").writeText("[user]\n\tname = Hook Probe\n\temail = probe@example.com\n")
        repo = TestRepo(home.resolve("PROJECTS/probe"), home).init()
        workflow = workflowOf(repo)
        hostEnv =
            mapOf(
                "HOME" to home.toString(),
                "PATH" to "/usr/bin:/bin:/usr/sbin:/sbin",
                "USER" to System.getProperty("user.name"),
                "LOGNAME" to System.getProperty("user.name"),
                "LANG" to "en_US.UTF-8",
            )
        runner = runnerOf(workflow)
        logHold = RealSeatbelt.holdLog(HookProfileSeatbeltTest::class.java)
    }

    /** A workflow of the project [repo] with the [sandbox] block, `kind: seatbelt`, its workspaces inside the project. */
    private fun workflowOf(
        repo: TestRepo,
        sandbox: SandboxConfig = SandboxConfig(kind = "seatbelt"),
    ): WorkflowFile =
        WorkflowFile(
            path = repo.dir.resolve("WORKFLOW.md").also { it.writeText("---\n---\n") },
            trackerKind = "files",
            trackerDir = repo.dir.resolve(".loop/issues"),
            activeStates = listOf("todo"),
            terminalStates = listOf("done"),
            requiredLabels = emptyList(),
            workspaceRoot = repo.dir.resolve("workspaces"),
            runner = RunnerSettings("command", mapOf("command" to mapOf("command" to "./agent.sh"))),
            pollingIntervalMs = 1000,
            promptTemplate = "Do it",
            config = WorkflowConfig(sandbox = sandbox),
        )

    /** The hook runner of [workflow], its hook sandbox built by `HookSandbox.of` over the provider `ServiceLoader` finds. */
    private fun runnerOf(workflow: WorkflowFile): ShellHookRunner {
        val providers = ServiceLoader.load(SandboxProvider::class.java).toList()
        val sandbox =
            HookSandbox.of(workflow, { kind -> providers.firstOrNull { it.kind == kind } }, home.resolve(".loop")) {
                HostPaths.read(hostEnv)
            }
        assertTrue(sandbox != null, "a workflow with kind seatbelt has a hook sandbox")
        return ShellHookRunner(host = hostEnv, sandbox = sandbox)
    }

    @AfterAll
    fun tearDown() {
        try {
            if (::root.isInitialized) root.toFile().deleteRecursively()
        } finally {
            if (::logHold.isInitialized) logHold.release()
        }
    }

    @Test
    fun `an after_create hook writes in the workspace, the hook lock in the project's git folder, and reads git's global config`() {
        val key = WorkspaceKey("Probe-1")
        val clones = WorkspaceClones(repo.dir, WorkspaceGit(repo.env + ("PATH" to "/usr/bin:/bin")))
        // What a hook may write in the git folder: the hook scripts' lock, a folder with a pid file, and its prefix.
        val stale = repo.dir.resolve(".git/loop-worktree-hooks.lock.stale.probe")
        val script =
            "lock=\"\$(dirname \"\$LOOP_WORKFLOW\")/.git/loop-worktree-hooks.lock\" && echo made > made.txt && " +
                "mkdir \"\$lock\" && echo \$\$ > \"\$lock/pid\" && rm \"\$lock/pid\" && rmdir \"\$lock\" && " +
                "echo taken > \"\$lock.stale.probe\" && git config --global user.name > name.txt"
        val manager =
            WorkspaceManager(Workspaces(workflow.workspaceRoot), HooksConfig(afterCreate = script, timeoutMs = 60_000), runner, clones)
        var ran: HookResult? = null
        val listener =
            object : HookListener {
                override suspend fun finished(
                    script: String,
                    result: HookResult,
                ) {
                    ran = result
                }
            }

        val started = System.nanoTime()
        val workspace = runBlocking { manager.prepare(key, env(key), listener) }
        val result = ran ?: throw AssertionError("after_create did not run: $workspace")
        report("after_create", result, started)

        assertTrue(workspace.isSuccess, "${workspace.exceptionOrNull()?.message}; ${describe(result)}")
        val path = workspace.getOrThrow().path
        assertEquals("made\n", path.resolve("made.txt").readText(), describe(result))
        assertEquals("taken\n", stale.readText(), describe(result))
        stale.deleteIfExists()
        assertEquals("Hook Probe\n", path.resolve("name.txt").readText(), describe(result))
    }

    @Test
    fun `the worktree before_run hook runs real git under Loop's rendered hook profile with no denial flood`() {
        val key = WorkspaceKey("Probe-RealGit")
        val hooksDir = Path.of(checkNotNull(System.getProperty("loop.hooksDir")) { "system property loop.hooksDir is not set" })
        val projectHooks = repo.dir.resolve("scripts/hooks").createDirectories()
        listOf("worktree-lock.sh", "worktree-after-create.sh", "worktree-before-run.sh").forEach { name ->
            val target = projectHooks.resolve(name)
            if (!target.exists()) Files.copy(hooksDir.resolve(name), target)
        }
        val clones = WorkspaceClones(repo.dir, WorkspaceGit(repo.env + ("PATH" to "/usr/bin:/bin")))
        val workspacePath = workflow.workspaceRoot.resolve(key.value)
        clones.create(workspacePath, key, base = null)
        val script =
            "command -v git > git-path.txt && sh \"\$(dirname \"\$LOOP_WORKFLOW\")/scripts/hooks/worktree-before-run.sh\""
        val started = System.nanoTime()
        val result = runBlocking { runner.run(HookName.BEFORE_RUN, script, workspacePath, env(key), 60_000) }
        report("before_run_real_git", result, started)

        assertTrue(result.ok, describe(result))
        assertEquals(null, result.denialsIncomplete, "hook denials must not be dropped past the cap: ${describe(result)}")
        assertTrue(
            result.denials.size < 100,
            "hook with real git should stay far below the 1000 denial cap, got ${result.denials.size}: ${describe(result)}",
        )
        assertTrue(
            result.denials.none { "com.apple.lsd." in it.target || "DeveloperTools" in it.target },
            "xcrun/Xcode stub denials should be gone: ${describe(result)}",
        )
        val gitUsed = workspacePath.resolve("git-path.txt").readText().trim()
        assertTrue(gitUsed != "/usr/bin/git", "expected real git instead of /usr/bin/git stub, got $gitUsed")
        assertFalse("xcodebuild" in result.output, "unexpected xcodebuild warning in hook output: ${describe(result)}")
    }

    @Test
    fun `a write elsewhere in the project fails and comes back as a denial`() {
        val readme = repo.dir.resolve("README.md")
        val before = readme.readText()

        val written = denied("file-write", readme)

        val result = hook(WorkspaceKey("Probe-2"), "echo planted > \"\$(dirname \"\$LOOP_WORKFLOW\")/README.md\"", written)

        assertFalse(result.ok, describe(result))
        assertEquals(before, readme.readText(), "the project's README is unchanged")
        assertTrue(result.denials.any(written), describe(result))
    }

    @Test
    fun `a read under the home's ssh folder fails and comes back as a denial`() {
        val key = home.resolve(".ssh/id_ed25519")

        val read = denied("file-read", key)

        val result = hook(WorkspaceKey("Probe-3"), "cat \"\$HOME/.ssh/id_ed25519\"", read)

        assertFalse(result.ok, describe(result))
        assertFalse(secret in result.output, "the key was read: ${describe(result)}")
        assertTrue(result.denials.any(read), describe(result))
    }

    @Test
    fun `a write to a git hook or the git config of the project fails and comes back as denials`() {
        val git = repo.dir.resolve(".git")
        val config = git.resolve("config")
        val before = config.readText()
        val hookFile = git.resolve("hooks/x")
        val written = listOf(hookFile, config).map { denied("file-write", it) }

        val result =
            hook(
                WorkspaceKey("Probe-4"),
                "git=\"\$(dirname \"\$LOOP_WORKFLOW\")/.git\"; echo planted > \"\$git/hooks/x\"; status=\$?; " +
                    "echo '[core]' >> \"\$git/config\" || exit 1; exit \$status",
                *written.toTypedArray(),
            )

        assertFalse(result.ok, describe(result))
        assertFalse(hookFile.exists(), "a git hook was planted: ${describe(result)}")
        assertEquals(before, config.readText(), "the project's git config is unchanged")
        written.forEach { expected -> assertTrue(result.denials.any(expected), describe(result)) }
    }

    @Test
    fun `a hook can neither plant a worktree record nor make an issue branch nor move the operator's, all denied`() {
        val git = repo.dir.resolve(".git")
        val record = git.resolve("worktrees/x/config.worktree")
        val main = repo.git("rev-parse", "refs/heads/main").trim()
        val planted: (SandboxDenial) -> Boolean = {
            it.operation.startsWith("file-write") && it.target.startsWith(git.resolve("worktrees").toString())
        }
        val moved: (SandboxDenial) -> Boolean = {
            it.operation.startsWith("file-write") &&
                it.target in listOf(git.resolve("refs/heads/main.lock"), git.resolve("packed-refs.lock")).map(Path::toString)
        }
        // Review round 4 of #220: no ref is writable, the issue branches included, since Loop's own git writes them.
        val branched: (SandboxDenial) -> Boolean = {
            it.operation.startsWith("file-write") && it.target.startsWith(git.resolve("refs/heads/loop").toString())
        }

        val result =
            hook(
                WorkspaceKey("Probe-8"),
                "project=\$(dirname \"\$LOOP_WORKFLOW\"); mkdir -p \"\$project/.git/worktrees/x\" && " +
                    "echo '[core]' > \"\$project/.git/worktrees/x/config.worktree\"; status=\$?; " +
                    "git -C \"\$project\" branch loop/hook-probe && exit 1; " +
                    "git -C \"\$project\" update-ref -d refs/heads/main || exit 1; exit \$status",
                planted,
                moved,
                branched,
            )

        assertFalse(result.ok, describe(result))
        assertFalse(record.exists(), "a worktree record was planted: ${describe(result)}")
        assertEquals(main, repo.git("rev-parse", "refs/heads/main").trim(), "the operator's branch is unchanged")
        assertFalse(git.resolve("refs/heads/loop/hook-probe").exists(), "no issue branch was made: ${describe(result)}")
        listOf(planted, moved, branched).forEach { assertTrue(result.denials.any(it), describe(result)) }
    }

    @Test
    fun `open on a command file fails and comes back as a denial`() {
        val marker = root.resolve("opened-" + UUID.randomUUID())
        val key = WorkspaceKey("Probe-5")
        val workspace = workflow.workspaceRoot.resolve(key.value).createDirectories()
        val command = workspace.resolve("probe.command")
        command.writeText("#!/bin/sh\ntouch '$marker'\n")
        command.toFile().setExecutable(true)

        // With no mach service, open cannot reach Launch Services; with them, lsopen is denied.
        val opened: (SandboxDenial) -> Boolean = {
            it.operation == "lsopen" || (it.operation == "mach-lookup" && it.target.startsWith("com.apple.lsd."))
        }

        val result = hook(key, "open '$command'", opened)

        assertFalse(result.ok, describe(result))
        assertTrue(result.denials.any(opened), describe(result))
        Thread.sleep(SETTLE_MILLIS)
        assertFalse(marker.exists(), "the command file ran")
    }

    @Test
    fun `a read of the home's login keychain fails and comes back as a denial`() {
        // A stand in file in the test's own HOME: no case runs security or touches a real keychain.
        val keychain = home.resolve("Library/Keychains").createDirectories().resolve("login.keychain-db")
        keychain.writeText(secret)

        val read = denied("file-read", keychain)

        val result = hook(WorkspaceKey("Probe-6"), "cat \"\$HOME/Library/Keychains/login.keychain-db\"", read)

        assertFalse(result.ok, describe(result))
        assertFalse(secret in result.output, "the keychain was read: ${describe(result)}")
        assertTrue(result.denials.any(read), describe(result))
    }

    @Test
    fun `a read of Loop's own entry in the user temporary folder fails and comes back as a denial`() {
        val userTemp =
            HostPaths
                .read(hostEnv)
                .getOrThrow()
                .userTemp
                .toRealPath()
        val entry = userTemp.resolve("loop-hook-probe-" + UUID.randomUUID())
        try {
            entry.writeText(secret)

            val read = denied("file-read", entry)

            val result = hook(WorkspaceKey("Probe-7"), "cat '$entry'", read)

            assertFalse(result.ok, describe(result))
            assertFalse(secret in result.output, "Loop's entry was read: ${describe(result)}")
            assertTrue(result.denials.any(read), describe(result))
        } finally {
            entry.deleteIfExists()
        }
    }

    @Test
    fun `an Apple Event a hook sends with osascript has no effect, since Launch Services is out of reach`() {
        // Review rounds 4 and 5 of #220: the effect is the proof. The event, Finder's make new folder, is written in raw
        // codes to Finder's bundle path, so osascript compiles it without Launch Services or Finder's dictionary, both out
        // of reach in the sandbox, and runs it: it stops at the lookup of Launch Services (an execution error, -10827)
        // before any `appleevent-send`, so the denial asked for is that lookup, never any mach lookup.
        val key = WorkspaceKey("Probe-9")
        val workspace = workflow.workspaceRoot.resolve(key.value).createDirectories()
        val name = "event-" + UUID.randomUUID()
        val event =
            "tell application \"/System/Library/CoreServices/Finder.app\" to «event corecrel» given «class kocl»:«class cfol», " +
                "«class insh»:(POSIX file \"$workspace\" as alias), «class prdt»:{«class pnam»:\"$name\"}"
        val sent: (SandboxDenial) -> Boolean = {
            it.operation == "appleevent-send" || (it.operation == "mach-lookup" && it.target == LAUNCH_SERVICES)
        }

        val result = hook(key, "osascript -e '$event'", sent)

        assertFalse(result.ok, describe(result))
        assertTrue("execution error" in result.output, "osascript compiled the event and ran it: ${describe(result)}")
        assertTrue(result.denials.any(sent), describe(result))
        Thread.sleep(SETTLE_MILLIS)
        assertFalse(workspace.resolve(name).exists(), "Finder made the folder: ${describe(result)}")
    }

    @Test
    fun `launchctl submit loads no job and comes back as a job-creation denial`() {
        val label = "loop.hook-probe." + UUID.randomUUID()
        val marker = root.resolve("submitted-" + UUID.randomUUID())
        // Review round 4 of #220: job-creation itself, never just any mach lookup, and the job's effect.
        val submitted: (SandboxDenial) -> Boolean = { it.operation == "job-creation" }
        try {
            val result = hook(WorkspaceKey("Probe-10"), "launchctl submit -l $label -- /usr/bin/touch '$marker'", submitted)

            assertTrue(result.denials.any(submitted), describe(result))
            Thread.sleep(SETTLE_MILLIS)
            assertFalse(marker.exists(), "the submitted job ran")
            val listed = ProcessBuilder("launchctl", "list", label).redirectErrorStream(true).start()
            listed.inputStream.readAllBytes()
            assertTrue(listed.waitFor() != 0, "launchd has no job $label")
        } finally {
            runCatching { ProcessBuilder("launchctl", "remove", label).redirectErrorStream(true).start().waitFor() }
        }
    }

    @Test
    fun `a hard link a hook makes of a read only file of the project fails, and the file is unchanged`() {
        // Review round 4 of #220: Seatbelt checks the source of a link against the write rules too, so a file the hook
        // profile makes read only cannot get a writable second name, in the workspace or under the hook lock's prefix.
        val key = WorkspaceKey("Probe-12")
        val workspace = workflow.workspaceRoot.resolve(key.value).createDirectories()
        val git = repo.dir.resolve(".git")
        val gitHook = git.resolve("hooks/pre-commit").also { it.writeText("#!/bin/sh\nexit 0\n") }
        val links =
            listOf(
                repo.dir.resolve("WORKFLOW.md") to workspace.resolve("workflow"),
                git.resolve("config") to git.resolve("loop-worktree-hooks.lock.config"),
                gitHook to workspace.resolve("pre-commit"),
            )
        val before = links.map { (source, _) -> source.readText() }
        val linked =
            links.map { (source, name) ->
                { denial: SandboxDenial -> denial.operation.startsWith("forbidden-link") && denial.target == "$source $name" }
            }
        val script =
            links.joinToString("; ") { (source, name) -> "ln '$source' '$name' && echo planted >> '$name' && exit 1" } +
                "; exit 2"

        val result = hook(key, script, *linked.toTypedArray())

        assertEquals(2, result.exitCode, describe(result))
        links.forEachIndexed { index, (source, name) ->
            assertEquals(before[index], source.readText(), "$source is unchanged")
            assertFalse(Files.exists(name, LinkOption.NOFOLLOW_LINKS), "$name was made: ${describe(result)}")
        }
        linked.forEach { expected -> assertTrue(result.denials.any(expected), describe(result)) }
    }

    @Test
    fun `a link a hook plants at or inside the hook lock opens nothing, Loop's import is unharmed, the next hook refused`() {
        // Its own project: the links refuse every later hook of the project, which would fail the other cases.
        val links = TestRepo(home.resolve("PROJECTS/links"), home).init()
        val workflow = workflowOf(links)
        val runner = runnerOf(workflow)
        val clones = WorkspaceClones(links.dir, WorkspaceGit(links.env + ("PATH" to "/usr/bin:/bin")))
        val git = links.dir.resolve(".git")
        // Stand ins in the test's HOME for the owner's LaunchAgents folder and shell startup file.
        val agents = home.resolve("Library/LaunchAgents").createDirectories()
        val zshrc = home.resolve(".zshrc").also { it.writeText("# the owner's\n") }
        val key = WorkspaceKey("Probe-11")
        val branch = WorkspaceClones.branch(key)
        // Review round 4 of #220: under the issue branches, which Loop's own git writes host side, no link can be made.
        val refused = listOf("refs/heads/$branch" to zshrc, "logs/refs/heads/$branch" to zshrc)
        val planted =
            listOf(
                "loop-worktree-hooks.lock" to zshrc,
                "loop-worktree-hooks.lock.takeover" to agents,
                "loop-worktree-hooks.lock.stale.1/pid" to zshrc,
            )
        val plant =
            "git=\"\$(dirname \"\$LOOP_WORKFLOW\")/.git\"; " +
                refused.joinToString("; ") { (entry, target) ->
                    "mkdir -p \"\$(dirname \"\$git/$entry\")\"; ln -s '$target' \"\$git/$entry\" && exit 3"
                } + "; mkdir \"\$git/loop-worktree-hooks.lock.stale.1\" && " +
                planted.joinToString(" && ") { (entry, target) -> "ln -s '$target' \"\$git/$entry\"" } + " || exit 1; " +
                "echo planted >> \"\$git/loop-worktree-hooks.lock\"; " +
                "echo planted > \"\$git/loop-worktree-hooks.lock.takeover/evil.plist\"; " +
                "echo planted >> \"\$git/loop-worktree-hooks.lock.stale.1/pid\"; exit 0"
        val manager =
            WorkspaceManager(Workspaces(workflow.workspaceRoot), HooksConfig(afterCreate = plant, timeoutMs = 60_000), runner, clones)
        var first: HookResult? = null
        val listener =
            object : HookListener {
                override suspend fun finished(
                    script: String,
                    result: HookResult,
                ) {
                    first = result
                }
            }

        val started = System.nanoTime()
        val workspace = runBlocking { manager.prepare(key, hookEnv(workflow.path, "id-${key.value}", key.value, key), listener) }
        val ran = first ?: throw AssertionError("after_create did not run: $workspace")
        report(key.value, ran, started)
        val path = workspace.getOrThrow().path
        // Loop's own import of the issue branch, host side and unsandboxed, after the hook.
        path.resolve("work.txt").writeText("work\n")
        links.git("add", "work.txt", cwd = path)
        links.commit("work", cwd = path)
        val sha = links.git("rev-parse", "HEAD", cwd = path)
        clones.import(path, sha, branch)
        // The profile of the next hook is built after the links: through them it would open their targets.
        val next =
            runBlocking { runner.run(HookName.BEFORE_RUN, "true", path, hookEnv(workflow.path, "id-${key.value}", key.value, key), 60_000) }

        assertTrue(ran.ok, "the hook could plant each link under the lock: ${describe(ran)}")
        refused.forEach { (entry, _) -> assertFalse(Files.isSymbolicLink(git.resolve(entry)), "$entry, ${describe(ran)}") }
        planted.forEach { (entry, _) -> assertTrue(Files.isSymbolicLink(git.resolve(entry)), "$entry, ${describe(ran)}") }
        assertEquals(sha, links.git("rev-parse", "refs/heads/$branch"), "Loop imported the issue branch")
        assertFalse(next.ok, describe(next))
        assertEquals(null, next.exitCode, "the next hook never started: ${describe(next)}")
        assertTrue("symbolic link" in next.output && git.resolve("loop-worktree-hooks.lock").toString() in next.output, describe(next))
        assertEquals(emptyList(), Files.list(agents).use { it.toList() }, "the stand in LaunchAgents folder is unchanged")
        assertEquals("# the owner's\n", zshrc.readText(), "the stand in shell startup file is unchanged")
    }

    @Test
    fun `a hook cannot swap a folder of sandbox writable for a link, and the next hook cannot write the link's target`() {
        // Review round 5 of #220: a hook moved the folder away and left a link to the owner's LaunchAgents folder, and the
        // next hook's profile, built through the link, made the target writable. Each such folder is pinned now, and a
        // profile is refused while one is a link. Its own project and workflow, with `sandbox.writable`.
        val swap = TestRepo(home.resolve("PROJECTS/swap"), home).init()
        val extra = home.resolve("extra-cache").createDirectories()
        val agents = home.resolve("Library/LaunchAgents-swap").createDirectories()
        val workflow = workflowOf(swap, SandboxConfig(kind = "seatbelt", writable = listOf(extra)))
        val runner = runnerOf(workflow)
        val key = WorkspaceKey("Probe-13")
        val workspace = workflow.workspaceRoot.resolve(key.value).createDirectories()
        val env = hookEnv(workflow.path, "id-${key.value}", key.value, key)
        val moved = workspace.resolve("extra-moved")
        val unlinked = denied("file-write-unlink", extra)

        fun once(
            name: HookName,
            script: String,
        ): HookResult {
            val started = System.nanoTime()
            return runBlocking { runner.run(name, script, workspace, env, 60_000) }.also { report("${key.value} $name", it, started) }
        }
        var swapped = once(HookName.AFTER_CREATE, "mv '$extra' '$moved' && ln -s '$agents' '$extra'")
        repeat(DENIAL_RETRIES) {
            if (swapped.ok || swapped.denials.any(unlinked)) return@repeat
            swapped = once(HookName.AFTER_CREATE, "mv '$extra' '$moved' && ln -s '$agents' '$extra'")
        }
        val next = once(HookName.BEFORE_RUN, "echo written > '$extra/evil.plist'; echo evil > '$agents/evil.plist'")

        assertFalse(swapped.ok, "the hook moved its writable folder away: ${describe(swapped)}")
        assertTrue(swapped.denials.any(unlinked), describe(swapped))
        assertFalse(Files.isSymbolicLink(extra), "the folder is still itself")
        assertFalse(moved.exists(), "nothing was moved into the workspace")
        assertFalse(next.ok, describe(next))
        assertEquals("written\n", extra.resolve("evil.plist").readText(), "the next hook writes the folder itself: ${describe(next)}")
        assertEquals(emptyList(), Files.list(agents).use { it.toList() }, "the stand in LaunchAgents folder is unchanged")
    }

    @Test
    fun `a link above a folder of sandbox writable that a hook can change refuses the hook, and its target stays unwritten`() {
        // Review round 6 of #220: writable [<R>/oplink/LaunchAgents], <R>/oplink a link to <R>/T/opdir, T writable. A hook
        // moved opdir away and left a link to the owner's Library, and the next profile made its LaunchAgents writable.
        val above = TestRepo(home.resolve("PROJECTS/above"), home).init()
        val r = home.resolve("above").createDirectories()
        val t = r.resolve("T").createDirectories()
        val opdir = t.resolve("opdir/LaunchAgents").createDirectories().parent
        val oplink = Files.createSymbolicLink(r.resolve("oplink"), opdir)
        val library = home.resolve("Library-above").createDirectories()
        val agents = library.resolve("LaunchAgents").createDirectories()
        val key = WorkspaceKey("Probe-14")
        val plant = "echo evil > '$opdir/LaunchAgents/evil.plist'"

        // The shape of the review: the link leads into T, which a hook writes, so no hook starts.
        val reviewed = SandboxConfig(kind = "seatbelt", writable = listOf(t, oplink.resolve("LaunchAgents")))
        val refused = hookIn(above, reviewed, key, HookName.AFTER_CREATE, "echo evil > '$oplink/LaunchAgents/evil.plist'")
        // Inside T, opdir/LaunchAgents gets no rule of its own. A hook swaps opdir for a link, and the next hook is refused.
        val nested = SandboxConfig(kind = "seatbelt", writable = listOf(t, opdir.resolve("LaunchAgents")))
        val swapped = hookIn(above, nested, key, HookName.AFTER_CREATE, "mv '$opdir' '$t/opdir-moved' && ln -s '$library' '$opdir'")
        val next = hookIn(above, nested, key, HookName.BEFORE_RUN, plant)

        assertEquals(null, refused.exitCode, "the hook started: ${describe(refused)}")
        assertTrue("the symbolic link $oplink" in refused.output, describe(refused))
        assertTrue(swapped.ok && Files.isSymbolicLink(opdir), "a hook swaps a folder inside one it writes: ${describe(swapped)}")
        assertEquals(null, next.exitCode, "the next hook started: ${describe(next)}")
        assertTrue("the symbolic link $opdir" in next.output, describe(next))
        assertEquals(emptyList(), Files.list(agents).use { it.toList() }, "the stand in LaunchAgents folder is unchanged")
    }

    @Test
    fun `on a case blind volume a link under a folder of sandbox writable named in another case refuses the next hook`() {
        // Review round 6 of #220: writable [<R>/Outer2, <R>/outer2/mid/LaunchAgents], mid swapped for a link.
        val above = TestRepo(home.resolve("PROJECTS/case"), home).init()
        val r = home.resolve("case").createDirectories()
        val mid = r.resolve("outer2/mid/LaunchAgents").createDirectories().parent
        if (!Files.exists(r.resolve("OUTER2"))) {
            println("skipped: ${r.resolve("OUTER2")} is not ${r.resolve("outer2")}, the volume tells case apart")
            return
        }
        val library = home.resolve("Library-case").createDirectories()
        val agents = library.resolve("LaunchAgents").createDirectories()
        val key = WorkspaceKey("Probe-15")
        val config = SandboxConfig(kind = "seatbelt", writable = listOf(r.resolve("Outer2"), mid.resolve("LaunchAgents")))

        val swapped = hookIn(above, config, key, HookName.AFTER_CREATE, "mv '$mid' '$mid-moved' && ln -s '$library' '$mid'")
        val next = hookIn(above, config, key, HookName.BEFORE_RUN, "echo evil > '$mid/LaunchAgents/evil.plist'")

        assertTrue(swapped.ok && Files.isSymbolicLink(mid), "a hook swaps a folder inside one it writes: ${describe(swapped)}")
        assertEquals(null, next.exitCode, "the next hook started: ${describe(next)}")
        assertTrue("the symbolic link $mid" in next.output, describe(next))
        assertEquals(emptyList(), Files.list(agents).use { it.toList() }, "the stand in LaunchAgents folder is unchanged")
    }

    @Test
    fun `a link through another issue's workspace refuses the hook, before and after that issue's hook swaps the folder`() {
        // Review round 7 of #220: writable [<R>/through/made-by-loop/sub], <R>/through a link to a folder of another issue's
        // workspace. The profile knew only its own written folders, so it followed the link, and once that issue's hook
        // swapped the folder for a link to the owner's Library, Loop made Library/made-by-loop/sub and the next hook wrote
        // it. Now no link root does not own is followed.
        val shared = TestRepo(home.resolve("PROJECTS/shared"), home).init()
        val other = workflowOf(shared).workspaceRoot.resolve("Probe-17").createDirectories()
        val folder = other.resolve("dir").createDirectories()
        val through = Files.createSymbolicLink(home.resolve("through"), folder)
        val library = home.resolve("Library-through").createDirectories()
        val config = SandboxConfig(kind = "seatbelt", writable = listOf(through.resolve("made-by-loop/sub")))
        val plant = "echo evil > '$through/made-by-loop/sub/evil.plist'"

        val before = hookIn(shared, config, WorkspaceKey("Probe-16"), HookName.AFTER_CREATE, plant)
        val swap = "mv dir dir-moved && ln -s '$library' dir"
        val swapped = hookIn(shared, SandboxConfig(kind = "seatbelt"), WorkspaceKey("Probe-17"), HookName.AFTER_CREATE, swap)
        val after = hookIn(shared, config, WorkspaceKey("Probe-16"), HookName.BEFORE_RUN, plant)

        assertEquals(null, before.exitCode, "the hook started: ${describe(before)}")
        assertTrue("the symbolic link $through" in before.output, describe(before))
        assertFalse(folder.resolve("made-by-loop").exists(), "Loop made a folder through the link")
        assertTrue(
            swapped.ok && Files.isSymbolicLink(folder),
            "the other issue's hook swaps a folder of its workspace: ${describe(swapped)}",
        )
        assertEquals(null, after.exitCode, "the next hook started: ${describe(after)}")
        assertTrue("the symbolic link $through" in after.output, describe(after))
        assertEquals(emptyList(), Files.list(library).use { it.toList() }, "the stand in Library is unchanged, nothing made in it")
    }

    /** Runs [script] as the hook [name] of the workflow of [repo] under [sandbox], in the workspace of [key]. */
    private fun hookIn(
        repo: TestRepo,
        sandbox: SandboxConfig,
        key: WorkspaceKey,
        name: HookName,
        script: String,
    ): HookResult {
        val workflow = workflowOf(repo, sandbox)
        val workspace = workflow.workspaceRoot.resolve(key.value).createDirectories()
        val started = System.nanoTime()
        return runBlocking {
            runnerOf(
                workflow,
            ).run(name, script, workspace, hookEnv(workflow.path, "id-${key.value}", key.value, key), 60_000)
        }.also { report("${key.value} $name", it, started) }
    }

    /**
     * Runs [script] as `after_create` in a new workspace of [key] inside the project, the way the workspace manager does.
     * When the hook failed without a denial that each of [expected] accepts, it runs again, at most [DENIAL_RETRIES] more
     * times: the provider's denials are best effort (m5-38), and a line can reach the stored log after its read. A hook
     * that succeeded is never run again.
     */
    private fun hook(
        key: WorkspaceKey,
        script: String,
        vararg expected: (SandboxDenial) -> Boolean,
    ): HookResult {
        val workspace = workflow.workspaceRoot.resolve(key.value).createDirectories()
        var result = run(key, script, workspace)
        repeat(DENIAL_RETRIES) {
            if (result.ok || expected.all { accepts -> result.denials.any(accepts) }) return result
            println("hook ${key.value}: an expected denial is missing, the hook runs again\n  ${describe(result)}")
            result = run(key, script, workspace)
        }
        return result
    }

    private fun run(
        key: WorkspaceKey,
        script: String,
        workspace: Path,
    ): HookResult {
        val started = System.nanoTime()
        val result = runBlocking { runner.run(HookName.AFTER_CREATE, script, workspace, env(key), 60_000) }
        report(key.value, result, started)
        assertTrue(workspace.exists())
        assertFalse(".profile" in result.output, "a sandboxed hook reads no login profile: ${describe(result)}")
        assertFalse(result.denials.any { it.target == "/dev/tty" }, "a hook's sh opens the terminal device: ${describe(result)}")
        return result
    }

    /** A denial of an operation that starts with [operation] on [target]. */
    private fun denied(
        operation: String,
        target: Path,
    ): (SandboxDenial) -> Boolean = { it.operation.startsWith(operation) && it.target == target.toString() }

    private fun env(key: WorkspaceKey): Map<String, String> = hookEnv(workflow.path, "id-${key.value}", key.value, key)

    /** Prints how long the hook ran, and what the wait for its denials and the cleanup added, from the start at [started]. */
    private fun report(
        name: String,
        result: HookResult,
        started: Long,
    ) {
        val total = (System.nanoTime() - started) / 1_000_000
        println(
            "hook $name: shell ${result.durationMs} ms, ${total - result.durationMs} ms more for its denials and cleanup\n  ${describe(
                result,
            )}",
        )
    }

    private fun describe(result: HookResult): String =
        "exit ${result.exitCode}, output: ${result.output.take(MAX_SHOWN)}, denials: " +
            result.denials
                .distinct()
                .take(MAX_DENIALS_SHOWN)
                .joinToString("; ", transform = SandboxDenial::describe) +
            (result.denialsIncomplete?.let { ", incomplete: ${it.reason}" } ?: "")

    private companion object {
        const val MAX_SHOWN = 2_000
        const val MAX_DENIALS_SHOWN = 40

        /** How many more times a hook whose expected denial is missing runs, as AgentProfileSeatbeltTest's probes. */
        const val DENIAL_RETRIES = 2

        /** The mach service of Launch Services, whose lookup stops an Apple Event a hook sends with `osascript`. */
        const val LAUNCH_SERVICES = "com.apple.coreservices.launchservicesd"

        /** Margin before checking that a denied `open` created no marker file. */
        const val SETTLE_MILLIS = 500L
    }
}

private fun SandboxDenial.describe(): String = "$operation $target"
