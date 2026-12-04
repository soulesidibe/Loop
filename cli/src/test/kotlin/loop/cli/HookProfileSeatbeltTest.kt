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
 * it as in Loop's own workflow. An `after_create` hook writes in its workspace, a ref, a branch and the hook scripts' lock
 * in the project's git folder, and reads git's global config. What fails and comes back as denials: a write elsewhere in
 * the project, a write to a git hook or the git config of the project, a read under the home's `.ssh`, `open` (lsopen),
 * a read of the home's login keychain, a stand in file, and a read of Loop's own entry in the user temporary folder.
 * Each case causes one or two denials at most, which the provider always reads back (m5-38), and the cases run at once.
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
        workflow =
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
        hostEnv =
            mapOf(
                "HOME" to home.toString(),
                "PATH" to "/usr/bin:/bin:/usr/sbin:/sbin",
                "USER" to System.getProperty("user.name"),
                "LOGNAME" to System.getProperty("user.name"),
                "LANG" to "en_US.UTF-8",
            )
        val providers = ServiceLoader.load(SandboxProvider::class.java).toList()
        val sandbox =
            HookSandbox.of(workflow, { kind -> providers.firstOrNull { it.kind == kind } }, home.resolve(".loop")) {
                HostPaths.read(hostEnv)
            }
        assertTrue(sandbox != null, "a workflow with kind seatbelt has a hook sandbox")
        runner = ShellHookRunner(host = hostEnv, sandbox = sandbox)
    }

    @AfterAll
    fun tearDown() {
        if (::root.isInitialized) root.toFile().deleteRecursively()
    }

    @Test
    fun `an after_create hook writes in the workspace, a ref in the project's git folder, and reads git's global config`() {
        val key = WorkspaceKey("Probe-1")
        val clones = WorkspaceClones(repo.dir, WorkspaceGit(repo.env + ("PATH" to "/usr/bin:/bin")))
        // What Loop's hook scripts write in the git folder: a ref, a branch with its reflog, and their lock.
        val script =
            "project=\$(dirname \"\$LOOP_WORKFLOW\") && echo made > made.txt && " +
                "git -C \"\$project\" update-ref refs/loop/hook-probe HEAD && git -C \"\$project\" branch loop/hook-probe && " +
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
        assertEquals(repo.git("rev-parse", "HEAD").trim(), repo.git("rev-parse", "refs/loop/hook-probe").trim(), describe(result))
        assertEquals(repo.git("rev-parse", "HEAD").trim(), repo.git("rev-parse", "refs/heads/loop/hook-probe").trim(), describe(result))
        assertEquals("Hook Probe\n", path.resolve("name.txt").readText(), describe(result))
    }

    @Test
    fun `a write elsewhere in the project fails and comes back as a denial`() {
        val readme = repo.dir.resolve("README.md")
        val before = readme.readText()

        val result = hook(WorkspaceKey("Probe-2"), "echo planted > \"\$(dirname \"\$LOOP_WORKFLOW\")/README.md\"")

        assertFalse(result.ok, describe(result))
        assertEquals(before, readme.readText(), "the project's README is unchanged")
        assertTrue(result.denials.any { it.operation.startsWith("file-write") && it.target == readme.toString() }, describe(result))
    }

    @Test
    fun `a read under the home's ssh folder fails and comes back as a denial`() {
        val key = home.resolve(".ssh/id_ed25519")

        val result = hook(WorkspaceKey("Probe-3"), "cat \"\$HOME/.ssh/id_ed25519\"")

        assertFalse(result.ok, describe(result))
        assertFalse(secret in result.output, "the key was read: ${describe(result)}")
        assertTrue(result.denials.any { it.operation.startsWith("file-read") && it.target == key.toString() }, describe(result))
    }

    @Test
    fun `a write to a git hook or the git config of the project fails and comes back as denials`() {
        val git = repo.dir.resolve(".git")
        val config = git.resolve("config")
        val before = config.readText()
        val hookFile = git.resolve("hooks/x")

        val result =
            hook(
                WorkspaceKey("Probe-4"),
                "git=\"\$(dirname \"\$LOOP_WORKFLOW\")/.git\"; echo planted > \"\$git/hooks/x\"; status=\$?; " +
                    "echo '[core]' >> \"\$git/config\" || exit 1; exit \$status",
            )

        assertFalse(result.ok, describe(result))
        assertFalse(hookFile.exists(), "a git hook was planted: ${describe(result)}")
        assertEquals(before, config.readText(), "the project's git config is unchanged")
        listOf(hookFile, config).forEach { target ->
            assertTrue(result.denials.any { it.operation.startsWith("file-write") && it.target == target.toString() }, describe(result))
        }
    }

    @Test
    fun `open on a command file fails and comes back as a denial`() {
        val marker = root.resolve("opened-" + UUID.randomUUID())
        val key = WorkspaceKey("Probe-5")
        val workspace = workflow.workspaceRoot.resolve(key.value).createDirectories()
        val command = workspace.resolve("probe.command")
        command.writeText("#!/bin/sh\ntouch '$marker'\n")
        command.toFile().setExecutable(true)

        val result = hook(key, "open '$command'")

        assertFalse(result.ok, describe(result))
        // With no mach service, open cannot reach Launch Services; with them, lsopen is denied.
        assertTrue(
            result.denials.any { it.operation == "lsopen" || (it.operation == "mach-lookup" && it.target.startsWith("com.apple.lsd.")) },
            describe(result),
        )
        Thread.sleep(SETTLE_MILLIS)
        assertFalse(marker.exists(), "the command file ran")
    }

    @Test
    fun `a read of the home's login keychain fails and comes back as a denial`() {
        // A stand in file in the test's own HOME: no case runs security or touches a real keychain.
        val keychain = home.resolve("Library/Keychains").createDirectories().resolve("login.keychain-db")
        keychain.writeText(secret)

        val result = hook(WorkspaceKey("Probe-6"), "cat \"\$HOME/Library/Keychains/login.keychain-db\"")

        assertFalse(result.ok, describe(result))
        assertFalse(secret in result.output, "the keychain was read: ${describe(result)}")
        assertTrue(result.denials.any { it.operation.startsWith("file-read") && it.target == keychain.toString() }, describe(result))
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

            val result = hook(WorkspaceKey("Probe-7"), "cat '$entry'")

            assertFalse(result.ok, describe(result))
            assertFalse(secret in result.output, "Loop's entry was read: ${describe(result)}")
            assertTrue(result.denials.any { it.operation.startsWith("file-read") && it.target == entry.toString() }, describe(result))
        } finally {
            entry.deleteIfExists()
        }
    }

    /** Runs [script] as `after_create` in a new workspace of [key] inside the project, the way the workspace manager does. */
    private fun hook(
        key: WorkspaceKey,
        script: String,
    ): HookResult {
        val workspace = workflow.workspaceRoot.resolve(key.value).createDirectories()
        val started = System.nanoTime()
        val result = runBlocking { runner.run(HookName.AFTER_CREATE, script, workspace, env(key), 60_000) }
        report(key.value, result, started)
        assertTrue(workspace.exists())
        return result
    }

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

        /** Margin before checking that a denied `open` created no marker file. */
        const val SETTLE_MILLIS = 500L
    }
}

private fun SandboxDenial.describe(): String = "$operation $target"
