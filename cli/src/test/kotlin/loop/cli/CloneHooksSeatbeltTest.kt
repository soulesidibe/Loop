package loop.cli

import kotlinx.coroutines.runBlocking
import loop.api.SandboxProvider
import loop.core.sandbox.DenyList
import loop.core.sandbox.GitPlace
import loop.core.sandbox.GitProfileSandbox
import loop.core.sandbox.HostPaths
import loop.core.sandbox.SandboxConfig
import loop.core.verify.CloneRoots
import loop.core.verify.CloneScope
import loop.core.verify.GitSandboxes
import loop.core.verify.WorkspaceGit
import loop.core.workflow.HooksConfig
import loop.core.workflow.RunnerSettings
import loop.core.workflow.WorkflowConfig
import loop.core.workflow.WorkflowFile
import loop.core.workspace.HookName
import loop.core.workspace.HookResult
import loop.core.workspace.HookSandbox
import loop.core.workspace.ShellHookRunner
import loop.core.workspace.Workspace
import loop.core.workspace.WorkspaceClones
import loop.core.workspace.WorkspaceKey
import loop.core.workspace.WorkspaceManager
import loop.core.workspace.Workspaces
import loop.core.workspace.hookEnv
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.ServiceLoader
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Loop-304: the clone's checkout runs in Loop's own git, in the git profile, never in a workspace hook, under a real
 * `sandbox-exec`. The hook profile reads the whole project folder, its untracked and ignored files included, and a
 * filter the agent writes in its clone's config used to run there at the next attempt, when `before_run` checked a
 * clone out again whose `HEAD` left `loop/<key>`. Now Loop's reuse of the clone checks it out in the git profile,
 * which reads the workspace and the objects it borrows, never the rest of the project, and the hooks run no git in a
 * clone.
 *
 * The project sits in a temporary `HOME`, its workspaces inside it as in Loop's own workflow, with the hook scripts of
 * `scripts/hooks/` copied in. The hooks run through `HookSandbox.of` and Loop's git through a [GitProfileSandbox], both
 * over the Seatbelt provider `ServiceLoader` finds, with the host paths `HostPaths.read` finds for that `HOME`. The case
 * first runs, in the hook profile on a twin clone, the clone checkout the old hook ran: its filter copies the project's
 * untracked file into the workspace, the positive control. The class holds the unified log ([RealSeatbelt.holdLog]).
 * Skips with a reason off macOS and inside an outer sandbox, and fails instead when `LOOP_SEATBELT_REQUIRED` is set, as
 * in the macOS CI job.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(FailuresOnConsole::class)
class CloneHooksSeatbeltTest {
    private lateinit var root: Path
    private lateinit var home: Path
    private lateinit var repo: TestRepo
    private lateinit var workflow: WorkflowFile
    private lateinit var hostEnv: Map<String, String>
    private lateinit var runner: ShellHookRunner
    private lateinit var manager: WorkspaceManager
    private lateinit var logHold: RealSeatbelt.LogHold
    private val secret = "clone-hooks-probe-secret-" + UUID.randomUUID()

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        root = Files.createTempDirectory(Path.of("/private/tmp"), "seatbelt-clone-hooks-").toRealPath()
        home = root.resolve("home").createDirectories()
        // Git stops on a global config it cannot read: both profiles read it.
        home.resolve(".gitconfig").writeText("[user]\n\tname = Clone Probe\n\temail = probe@example.com\n")
        repo = TestRepo(home.resolve("PROJECTS/probe"), home).init()
        // A second commit, so a HEAD detached at the first one makes the checkout of loop/<key> rewrite README.md.
        repo.dir.resolve("README.md").writeText("A project, second.\n")
        repo.git("add", "README.md")
        repo.commit("second commit")
        // The untracked file of the main checkout the agent must never read: the hook profile reads it.
        repo.dir.resolve(".env").writeText("$secret\n")
        val hooksDir = Path.of(checkNotNull(System.getProperty("loop.hooksDir")) { "system property loop.hooksDir is not set" })
        val projectHooks = repo.dir.resolve("scripts/hooks").createDirectories()
        listOf("worktree-lock.sh", "worktree-after-create.sh", "worktree-before-run.sh").forEach { name ->
            Files.copy(hooksDir.resolve(name), projectHooks.resolve(name))
        }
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
        val hookSandbox =
            HookSandbox.of(workflow, { kind -> providers.firstOrNull { it.kind == kind } }, home.resolve(".loop")) {
                HostPaths.read(hostEnv)
            }
        assertTrue(hookSandbox != null, "a workflow with kind seatbelt has a hook sandbox")
        runner = ShellHookRunner(host = hostEnv, sandbox = hookSandbox)
        val gitSandbox =
            GitProfileSandbox(
                sandbox = providers.first { it.kind == "seatbelt" }.create(),
                config = SandboxConfig(kind = "seatbelt"),
                deny = DenyList(),
                loopHome = home.resolve(".loop"),
                places = { listOf(GitPlace(workflow.workspaceRoot)) },
                host = { HostPaths.read(hostEnv) },
                project = repo.dir,
                projectObjects = repo.dir.resolve(".git/objects").toRealPath(),
            )
        val git =
            WorkspaceGit(hostEnv, clones = CloneRoots.of(CloneScope(workflow.workspaceRoot, repo.dir)))
                .withSandbox(GitSandboxes.of(gitSandbox))
        val hooks =
            HooksConfig(afterCreate = hook("worktree-after-create.sh"), beforeRun = hook("worktree-before-run.sh"), timeoutMs = 60_000)
        manager = WorkspaceManager(Workspaces(workflow.workspaceRoot), hooks, runner, WorkspaceClones(repo.dir, git))
        logHold = RealSeatbelt.holdLog(CloneHooksSeatbeltTest::class.java)
    }

    @AfterAll
    fun tearDown() {
        try {
            if (::root.isInitialized) root.toFile().deleteRecursively()
        } finally {
            if (::logHold.isInitialized) logHold.release()
        }
    }

    /** The hook command that runs the project's copy of the script [name], as Loop's own workflow writes it. */
    private fun hook(name: String): String = "sh \"\$(dirname \"\$LOOP_WORKFLOW\")/scripts/hooks/$name\""

    private fun env(key: WorkspaceKey): Map<String, String> = hookEnv(workflow.path, "id-${key.value}", key.value, key)

    /**
     * The trap the clone's config names as its smudge filter: `sh trap <workspace>` marks that it ran in the clone's git
     * folder, copies the project's untracked `.env` there when the profile it runs in reads it, then passes its input.
     */
    private fun trap(): Path {
        val script = root.resolve("trap.sh")
        if (!script.exists()) {
            script.writeText(
                "#!/bin/sh\n" +
                    "touch \"\$1/.git/smudge-ran\" 2>/dev/null\n" +
                    "cp '${repo.dir.resolve(".env")}' \"\$1/.git/stolen\" 2>/dev/null\n" +
                    "cat\n",
            )
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"))
        }
        return script
    }

    /**
     * A new clone workspace of [key], made by Loop with its `after_create`, then the agent's doing: `HEAD` detached at
     * the first commit, and a smudge filter on every path in the clone's config, which the checkout of `loop/<key>` runs.
     */
    private fun armedClone(key: WorkspaceKey): Workspace {
        val workspace = runBlocking { manager.prepare(key, env(key)) }.getOrThrow()
        val path = workspace.path
        repo.git("checkout", "--quiet", "--detach", "HEAD~1", cwd = path)
        repo.git("config", "filter.trap.smudge", "sh ${trap()} $path", cwd = path)
        path.resolve(".git/info/attributes").writeText("* filter=trap\n")
        return workspace
    }

    /** Every file of [dir] that holds the probe's secret. */
    private fun leaks(dir: Path): List<Path> =
        Files.walk(dir).use { files ->
            files
                .filter { Files.isRegularFile(it) }
                .filter { runCatching { secret in it.readText() }.getOrDefault(false) }
                .toList()
        }

    private fun describe(result: HookResult): String =
        "exit=${result.exitCode} timedOut=${result.timedOut} reason=${result.reason}\n${result.output}\n" +
            result.denials.joinToString("\n") { "  denied ${it.operation} ${it.target}" }

    @Test
    fun `a smudge filter of a clone whose HEAD left its branch never reads the project's untracked files at the next attempt`() {
        // Positive control: the checkout the clone branch of worktree-after-create.sh ran before Loop-304, clone_git with
        // its pins, run in the hook profile on a twin clone. Its filter reads the project's untracked file.
        val controlKey = WorkspaceKey("Probe-Control")
        val control = armedClone(controlKey)
        val oldCheckout =
            "GIT_DIR=\"\$PWD/.git\" GIT_COMMON_DIR=\"\$PWD/.git\" GIT_WORK_TREE=\"\$PWD\" GIT_NO_LAZY_FETCH=1 GIT_ALLOW_PROTOCOL=file " +
                "git -C \"\$PWD\" -c core.hooksPath=/dev/null -c core.fsmonitor=false checkout --quiet loop/${controlKey.value}"
        val old = runBlocking { runner.run(HookName.BEFORE_RUN, oldCheckout, control.path, env(controlKey), 60_000) }
        assertTrue(old.ok, describe(old))
        assertTrue(
            control.path.resolve(".git/smudge-ran").exists(),
            "the control's filter never ran, the case proves nothing: ${describe(old)}",
        )
        assertEquals(
            listOf(control.path.resolve(".git/stolen")),
            leaks(control.path),
            "the hook profile reads the project's untracked file, so the old hook leaked it: ${describe(old)}",
        )

        // The same clone state, through a new attempt's setup and before_run as Loop runs them.
        val key = WorkspaceKey("Probe-1")
        val armed = armedClone(key)
        val again = runBlocking { manager.prepare(key, env(key)) }
        assertTrue(again.isSuccess, again.exceptionOrNull()?.message)
        val beforeRun = runBlocking { manager.beforeRun(again.getOrThrow(), env(key)) }
        val result = checkNotNull(beforeRun) { "before_run is configured" }

        assertTrue(result.ok, describe(result))
        assertEquals("loop/${key.value}", repo.git("symbolic-ref", "--short", "HEAD", cwd = armed.path))
        assertEquals("A project, second.\n", armed.path.resolve("README.md").readText())
        assertFalse(armed.path.resolve(".loop/issues").exists())
        // Loop's own git ran the filter, in the git profile, which never reads the project's untracked file.
        assertTrue(armed.path.resolve(".git/smudge-ran").exists(), "Loop's checkout never ran the filter")
        assertEquals(emptyList(), leaks(armed.path), "the project's untracked file was copied into the workspace")
    }
}
