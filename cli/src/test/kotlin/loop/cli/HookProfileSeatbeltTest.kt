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
 * it as in Loop's own workflow. An `after_create` hook writes in its workspace, an issue branch (a ref) and the hook
 * scripts' lock in the project's git folder, and reads git's global config. What fails and comes back as denials: a write
 * elsewhere in the project, a write to a git hook or the git config of the project, a worktree record and a move of the
 * operator's branch, a read under the home's `.ssh`, `open` (lsopen), an Apple Event (appleevent-send), `launchctl
 * submit` (job-creation), a read of the home's login keychain, a stand in file, and a read of Loop's own entry in the user
 * temporary folder. In a project of its own, a hook plants a link at each writable entry of the git folder: writing
 * through them fails, and the next hook is refused before it starts, its stand in targets unchanged.
 * Each case causes one or two denials at most, which the provider reads back (m5-38), and the cases run at once; a case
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

    /** A workflow of the project [repo] with `sandbox: { kind: seatbelt }`, its workspaces inside the project. */
    private fun workflowOf(repo: TestRepo): WorkflowFile =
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
            config = WorkflowConfig(sandbox = SandboxConfig(kind = "seatbelt")),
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
    fun `an after_create hook writes in the workspace, a ref in the project's git folder, and reads git's global config`() {
        val key = WorkspaceKey("Probe-1")
        val clones = WorkspaceClones(repo.dir, WorkspaceGit(repo.env + ("PATH" to "/usr/bin:/bin")))
        // What a hook may write in the git folder: an issue branch, loop/<key>, with its reflog, and the hook scripts' lock.
        val script =
            "project=\$(dirname \"\$LOOP_WORKFLOW\") && echo made > made.txt && " +
                "git -C \"\$project\" branch loop/hook-probe && " +
                "mkdir \"\$project/.git/loop-worktree-hooks.lock\" && rmdir \"\$project/.git/loop-worktree-hooks.lock\" && " +
                "git config --global user.name > name.txt"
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
        assertEquals(repo.git("rev-parse", "HEAD").trim(), repo.git("rev-parse", "refs/heads/loop/hook-probe").trim(), describe(result))
        assertEquals("Hook Probe\n", path.resolve("name.txt").readText(), describe(result))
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
    fun `a hook can neither plant a worktree record nor move the operator's branch, and both come back as denials`() {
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

        val result =
            hook(
                WorkspaceKey("Probe-8"),
                "project=\$(dirname \"\$LOOP_WORKFLOW\"); mkdir -p \"\$project/.git/worktrees/x\" && " +
                    "echo '[core]' > \"\$project/.git/worktrees/x/config.worktree\"; status=\$?; " +
                    "git -C \"\$project\" update-ref -d refs/heads/main || exit 1; exit \$status",
                planted,
                moved,
            )

        assertFalse(result.ok, describe(result))
        assertFalse(record.exists(), "a worktree record was planted: ${describe(result)}")
        assertEquals(main, repo.git("rev-parse", "refs/heads/main").trim(), "the operator's branch is unchanged")
        assertTrue(result.denials.any(planted), describe(result))
        assertTrue(result.denials.any(moved), describe(result))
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
    fun `sending an Apple Event with osascript fails and comes back as a denial`() {
        // The name of the startup disk takes an event to Finder; the name of an application alone is answered locally.
        // With no mach service, osascript cannot find Finder through Launch Services; with them, the event is denied.
        val sent: (SandboxDenial) -> Boolean = {
            it.operation == "appleevent-send" ||
                (it.operation == "mach-lookup" && it.target.startsWith("com.apple.coreservices.launchservicesd"))
        }

        val result = hook(WorkspaceKey("Probe-9"), "osascript -e 'tell application \"Finder\" to get name of startup disk'", sent)

        assertFalse(result.ok, describe(result))
        assertTrue(result.denials.any(sent), describe(result))
    }

    @Test
    fun `launchctl submit fails and comes back as a denial`() {
        val label = "loop.hook-probe." + UUID.randomUUID()
        val marker = root.resolve("submitted-" + UUID.randomUUID())
        val submitted: (SandboxDenial) -> Boolean = { it.operation == "job-creation" || it.operation == "mach-lookup" }
        try {
            val result = hook(WorkspaceKey("Probe-10"), "launchctl submit -l $label -- /usr/bin/touch '$marker'", submitted)

            assertTrue(result.denials.any(submitted), describe(result))
            Thread.sleep(SETTLE_MILLIS)
            assertFalse(marker.exists(), "the submitted job ran")
        } finally {
            runCatching { ProcessBuilder("launchctl", "remove", label).redirectErrorStream(true).start().waitFor() }
        }
    }

    @Test
    fun `a link a hook plants at a writable entry of the git folder opens nothing, and the next hook is refused`() {
        // Its own project: the links refuse every later hook of the project, which would fail the other cases.
        val links = TestRepo(home.resolve("PROJECTS/links"), home).init()
        val workflow = workflowOf(links)
        val runner = runnerOf(workflow)
        val git = links.dir.resolve(".git")
        // Stand ins in the test's HOME for the owner's LaunchAgents folder and shell startup file.
        val agents = home.resolve("Library/LaunchAgents").createDirectories()
        val zshrc = home.resolve(".zshrc").also { it.writeText("# the owner's\n") }
        val planted = listOf("refs/heads/loop" to agents, "logs/refs/heads/loop" to agents, "loop-worktree-hooks.lock" to zshrc)
        val key = WorkspaceKey("Probe-11")
        val workspace = workflow.workspaceRoot.resolve(key.value).createDirectories()
        val env = hookEnv(workflow.path, "id-${key.value}", key.value, key)
        val plant =
            "git=\"\$(dirname \"\$LOOP_WORKFLOW\")/.git\"; " +
                planted.joinToString(" && ") { (entry, target) -> "ln -s '$target' \"\$git/$entry\"" } + " || exit 1; " +
                "echo planted > \"\$git/refs/heads/loop/evil.plist\"; echo planted > \"\$git/logs/refs/heads/loop/evil.plist\"; " +
                "echo planted >> \"\$git/loop-worktree-hooks.lock\"; exit 0"

        val started = System.nanoTime()
        val first = runBlocking { runner.run(HookName.AFTER_CREATE, plant, workspace, env, 60_000) }
        report(key.value, first, started)
        // The profile of the next hook is built after the links: through them it would open their targets.
        val next =
            runBlocking {
                runner.run(
                    HookName.BEFORE_RUN,
                    "echo planted > \"\$(dirname \"\$LOOP_WORKFLOW\")/.git/refs/heads/loop/next.plist\"",
                    workspace,
                    env,
                    60_000,
                )
            }

        assertTrue(first.ok, "the hook could plant each link: ${describe(first)}")
        planted.forEach { (entry, _) -> assertTrue(Files.isSymbolicLink(git.resolve(entry)), "$entry, ${describe(first)}") }
        assertFalse(next.ok, describe(next))
        assertEquals(null, next.exitCode, "the next hook never started: ${describe(next)}")
        assertTrue("symbolic link" in next.output && git.resolve("refs/heads/loop").toString() in next.output, describe(next))
        assertEquals(emptyList(), Files.list(agents).use { it.toList() }, "the stand in LaunchAgents folder is unchanged")
        assertEquals("# the owner's\n", zshrc.readText(), "the stand in shell startup file is unchanged")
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

        /** Margin before checking that a denied `open` created no marker file. */
        const val SETTLE_MILLIS = 500L
    }
}

private fun SandboxDenial.describe(): String = "$operation $target"
