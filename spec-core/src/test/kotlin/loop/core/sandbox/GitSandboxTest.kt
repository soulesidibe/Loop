package loop.core.sandbox

import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import loop.core.verify.CloneRoots
import loop.core.verify.CoreChecks
import loop.core.verify.GitSandbox
import loop.core.verify.GitSandboxes
import loop.core.verify.GitStart
import loop.core.verify.WorkspaceGit
import loop.core.workflow.CheckConfig
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Loop-302: every git Loop runs for itself in a workspace, or in a folder inside one, starts through one seam
 * ([loop.core.verify.GitStart]) that asks the workflow's sandbox to wrap it in the git profile. The fake sandbox here
 * prefixes the command with a shell script that logs the folder it ran in and then runs it, so this runs without macOS;
 * the real Seatbelt cases are `WorkspaceGitSeatbeltTest` in the cli module. The root's name never starts with `loop`,
 * which every profile denies in the temporary folders.
 */
class GitSandboxTest {
    private val root: Path = createTempDirectory("git-sandbox").toRealPath()
    private val home: Path = root.resolve("home").createDirectories()
    private val userTemp: Path = root.resolve("T").createDirectories()
    private val loopHome: Path = home.resolve(".loop").createDirectories()
    private val workspaceRoot: Path = root.resolve("workspaces").createDirectories()
    private val workspace: Path = workspaceRoot.resolve("v-1").createDirectories()
    private val project: Path = root.resolve("project").createDirectories()
    private val tempRepo: Path = root.resolve("scratch").resolve("repo").createDirectories()
    private val log: Path = root.resolve("wrapped.log")
    private val hostEnv = mapOf("PATH" to System.getenv("PATH").orEmpty(), "HOME" to home.toString(), "LANG" to "C")

    private fun hostPaths(keychain: Path = home.resolve("Library/Keychains/loop.keychain-db")) =
        HostPaths(home = home, userTemp = userTemp, userCache = root.resolve("C"), keychainFile = keychain, agentPath = "")

    /** A script that logs its folder, then runs the command it wraps: the wrap the fake hands back. */
    private val wrapper: Path =
        root.resolve("wrap.sh").also {
            it.writeText("#!/bin/sh\npwd -P >> '$log'\nexec \"\$@\"\n")
            Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwx------"))
        }

    /** A fake provider: logs each wrap, hands back [argvOf]'s argv and [denials]; refuses when [refuse] is set. */
    private inner class FakeSandbox(
        val refuse: Boolean = false,
        val denials: List<SandboxDenial> = emptyList(),
        val argvOf: (SandboxCommand) -> List<String> = { listOf(wrapper.toString()) + it.argv },
    ) : Sandbox {
        override val kind = "fake"
        val profiles = mutableListOf<SandboxProfile>()
        val commands = mutableListOf<SandboxCommand>()
        val released = AtomicInteger()
        val read = AtomicInteger()

        override fun wrap(
            command: SandboxCommand,
            profile: SandboxProfile,
        ): SandboxedCommand {
            if (refuse) throw IllegalStateException("the fake refuses")
            profiles += profile
            commands += command
            return object : SandboxedCommand {
                override val argv = argvOf(command)
                override val environment = command.environment

                override fun denials(): List<SandboxDenial> {
                    read.incrementAndGet()
                    return this@FakeSandbox.denials
                }

                override fun release() {
                    released.incrementAndGet()
                }
            }
        }
    }

    private val recorded = mutableListOf<GitDenials>()

    private fun gitSandbox(
        fake: FakeSandbox = FakeSandbox(),
        host: HostPaths = hostPaths(),
    ) = GitProfileSandbox(
        sandbox = fake,
        config = SandboxConfig(kind = "fake"),
        deny = DenyList(),
        loopHome = loopHome,
        places = { listOf(GitPlace(workspaceRoot)) },
        host = { Result.success(host) },
        project = project,
        record = { recorded += it },
    )

    private fun git(
        dir: Path,
        vararg args: String,
    ): String {
        val process =
            ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@example.com") + args)
                .directory(dir.toFile())
                .redirectErrorStream(true)
                .apply {
                    environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
                    environment()["GIT_CONFIG_SYSTEM"] = "/dev/null"
                }.start()
        val out = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${args.toList()} failed: $out" }
        return out.trim()
    }

    private fun repository(dir: Path): Path {
        git(dir, "init", "-q", "-b", "main")
        dir.resolve("a.txt").writeText("one\n")
        git(dir, "add", "a.txt")
        git(dir, "commit", "-q", "-m", "first")
        return dir
    }

    private fun wrappedIn(): List<String> = if (log.exists()) log.readLines() else emptyList()

    @Test
    fun `the wrap is asked for a workspace and a folder inside it, never for the project or a temporary repository`() {
        repository(workspace)
        val inside = workspace.resolve("sub").createDirectories()
        repository(project)
        repository(tempRepo)
        val fake = FakeSandbox()
        val git = WorkspaceGit(hostEnv).withSandbox(GitSandboxes.of(gitSandbox(fake)))

        assertEquals(0, git.run(workspace, "rev-parse", "HEAD").code)
        assertEquals(0, git.run(inside, "rev-parse", "HEAD").code)
        assertEquals(0, git.run(project, "rev-parse", "HEAD").code)
        assertEquals(0, git.run(tempRepo, "rev-parse", "HEAD").code)

        assertEquals(listOf(workspace.toString(), inside.toString()), wrappedIn())
        // The folder inside runs with its enclosing workspace as the profile's workspace.
        assertEquals(2, fake.profiles.size)
        fake.profiles.forEach { profile -> assertTrue(profile.pinned.any { it.path == workspace.toString() }, "$profile") }
        // The environment stays WorkspaceGit's minimal one, pins last, plus TMPDIR, a folder removed after.
        val env = fake.commands.first().environment
        assertEquals("1", env["GIT_NO_LAZY_FETCH"])
        assertFalse("LOOP_PR_TOKEN" in env)
        val temp = Path.of(env.getValue("TMPDIR"))
        assertTrue(temp.startsWith(userTemp), "$temp")
        assertFalse(temp.exists(), "the temporary folder of a git call is removed after it")
        assertEquals(2, fake.released.get())
    }

    @Test
    fun `the git of diff_policy in a workspace starts in the git profile`() {
        repository(workspace)
        val git = GitSandboxes.of(gitSandbox())

        CoreChecks.diffPolicy(
            CheckConfig.DiffPolicy(protect = emptyList(), base = "HEAD"),
            workspace,
            hostEnv,
            CloneRoots.NONE,
            sandboxes = git,
        )

        assertTrue(wrappedIn().isNotEmpty() && wrappedIn().all { it == workspace.toString() }, "${wrappedIn()}")
    }

    @Test
    fun `a refused wrap fails the call before any git starts`() {
        repository(workspace)
        val started = AtomicInteger()
        val git =
            WorkspaceGit(hostEnv, startProcess = {
                started.incrementAndGet()
                it.start()
            })
                .withSandbox(GitSandboxes.of(gitSandbox(FakeSandbox(refuse = true))))

        val error = assertFailsWith<IOException> { git.hasCommit(workspace, "HEAD") }

        assertTrue("cannot wrap" in error.message!!, error.message)
        assertEquals(0, started.get())
        assertEquals(emptyList(), wrappedIn())
        assertEquals(emptyList(), userTemp.toFile().list()!!.toList(), "no temporary folder is left")
    }

    @Test
    fun `a profile that cannot be built fails the call before any git starts`() {
        repository(workspace)
        val started = AtomicInteger()
        val fake = FakeSandbox()
        // Loop's keychain file inside the workspace: the git profile refuses to open it.
        val sandbox = gitSandbox(fake, hostPaths(keychain = workspace.resolve("loop.keychain-db")))
        val git =
            WorkspaceGit(hostEnv, startProcess = {
                started.incrementAndGet()
                it.start()
            }).withSandbox(GitSandboxes.of(sandbox))

        val error = assertFailsWith<IOException> { git.run(workspace, "status") }

        assertTrue("git profile cannot be built" in error.message!!, error.message)
        assertEquals(0, started.get())
        assertEquals(emptyList(), fake.commands)
    }

    @Test
    fun `a sandbox that cannot be had fails every git, none runs host side`() {
        repository(workspace)
        repository(project)
        val git = WorkspaceGit(hostEnv).withSandbox(GitSandboxes { Result.failure(IllegalStateException("no plugin")) })

        val error = assertFailsWith<IOException> { git.run(workspace, "status") }

        assertTrue("no plugin" in error.message!!, error.message)
        // The failed sandbox is never asked where a root is, so the project fails too: no git guesses its way host side.
        assertFailsWith<IOException> { git.run(project, "status") }
    }

    @Test
    fun `an exit of 65 or 71 with a sandbox-exec line fails the call, whatever the caller reads`() {
        repository(workspace)
        for (code in listOf(65, 71)) {
            val failing =
                FakeSandbox(argvOf = { listOf("sh", "-c", "echo 'sandbox-exec: cannot apply the profile' >&2; exit $code") })
            val git = WorkspaceGit(hostEnv).withSandbox(GitSandboxes.of(gitSandbox(failing)))

            val run = assertFailsWith<IOException> { git.run(workspace, "status") }
            assertTrue("exit $code" in run.message!!, run.message)
            // hasCommit reads a non zero exit as "no such commit": it must never see this one.
            assertFailsWith<IOException> { git.hasCommit(workspace, "HEAD") }
            // A streamed read discards stderr; the seam still reads the wrapper's line.
            assertFailsWith<IOException> { git.stream(workspace, listOf("ls-files", "-z")) { it.readAllBytes() } }
        }
    }

    @Test
    fun `an exit of 65 without a sandbox-exec line is git's own answer`() {
        repository(workspace)
        val fake = FakeSandbox(argvOf = { listOf("sh", "-c", "echo 'fatal: something' >&2; exit 65") })
        val git = WorkspaceGit(hostEnv).withSandbox(GitSandboxes.of(gitSandbox(fake)))

        assertEquals(65, git.run(workspace, "status").code)
    }

    @Test
    fun `a timeout stops the wrapped git and what it started`() {
        repository(workspace)
        val pid = root.resolve("child.pid")
        val fake = FakeSandbox(argvOf = { listOf("sh", "-c", "sleep 60 & echo \$! > '$pid'; wait") })
        val git = WorkspaceGit(hostEnv, timeout = 2.seconds).withSandbox(GitSandboxes.of(gitSandbox(fake)))

        val error = assertFailsWith<IOException> { git.run(workspace, "status") }

        assertTrue("did not finish" in error.message!!, error.message)
        assertChildStopped(pid)
        assertEquals(1, fake.released.get())
    }

    @Test
    fun `a cancellation stops the wrapped git and what it started`() {
        repository(workspace)
        val pid = root.resolve("child.pid")
        val fake = FakeSandbox(argvOf = { listOf("sh", "-c", "sleep 60 & echo \$! > '$pid'; wait") })
        val git = WorkspaceGit(hostEnv, timeout = 60.seconds).withSandbox(GitSandboxes.of(gitSandbox(fake)))
        val cancellation = WorkspaceGit.Cancellation()
        val canceller =
            Thread {
                repeat(100) { if (!pid.exists()) Thread.sleep(50) }
                Thread.sleep(100)
                cancellation.cancel()
            }.apply { start() }

        assertFailsWith<IOException> { git.run(workspace, "status", cancellation = cancellation) }
        canceller.join()

        assertChildStopped(pid)
        assertEquals(1, fake.released.get())
    }

    private fun assertChildStopped(pid: Path) {
        val child = pid.readText().trim().toLong()
        val handle = ProcessHandle.of(child)
        repeat(50) { if (handle.map { it.isAlive }.orElse(false)) Thread.sleep(100) }
        assertFalse(handle.map { it.isAlive }.orElse(false), "the child $child of the wrapped git still runs")
    }

    @Test
    fun `a reload from none to a sandbox kind and back changes how the next git starts`() {
        repository(workspace)
        val sandbox = gitSandbox()
        // As the orchestrator reads the workflow in effect at each git call.
        val effective = AtomicReference<GitSandbox?>(null)
        val git = WorkspaceGit(hostEnv).withSandbox(GitSandboxes { effective.get()?.let { Result.success(it) } })

        git.run(workspace, "rev-parse", "HEAD")
        assertEquals(0, wrappedIn().size, "kind: none starts git host side")
        effective.set(sandbox)
        git.run(workspace, "rev-parse", "HEAD")
        assertEquals(1, wrappedIn().size, "the reload to a sandbox kind wraps the next git")
        effective.set(null)
        git.run(workspace, "rev-parse", "HEAD")
        assertEquals(1, wrappedIn().size, "the reload back to none starts the next git host side")
    }

    @Test
    fun `the denials are read after a failed git and after a restore, never after a read that exits 0`() {
        repository(workspace)
        val denial = SandboxDenial("file-write-create", "/outside")
        val fake = FakeSandbox(denials = listOf(denial))
        val git = WorkspaceGit(hostEnv).withSandbox(GitSandboxes.of(gitSandbox(fake)))

        git.run(workspace, "status")
        assertEquals(0, fake.read.get())
        assertEquals(1, fake.released.get(), "released even when no denial is read")

        git.run(workspace, "rev-parse", "no-such-ref")
        assertEquals(1, fake.read.get())

        git.run(workspace, "restore", "--source=HEAD", "--staged", "--worktree", "--", ".")
        assertEquals(2, fake.read.get())

        assertEquals(listOf(listOf(denial), listOf(denial)), recorded.map { it.denials })
        assertEquals(listOf(workspace, workspace), recorded.map { it.workspace })
        assertEquals(3, fake.released.get())
    }

    @Test
    fun `Loop-304 denials are read after sparse-checkout writes and never after sparse-checkout list that exits 0`() {
        repository(workspace)
        val denial = SandboxDenial("file-read-data", "/outside")
        val fake = FakeSandbox(denials = listOf(denial))
        val git = WorkspaceGit(hostEnv).withSandbox(GitSandboxes.of(gitSandbox(fake)))

        assertEquals(0, git.run(workspace, "sparse-checkout", "set", "--no-cone", "/*", "!/.loop/issues/").code)
        assertEquals(1, fake.read.get())

        assertEquals(0, git.run(workspace, "sparse-checkout", "list").code)
        assertEquals(1, fake.read.get())

        assertEquals(0, git.run(workspace, "sparse-checkout", "disable").code)
        assertEquals(2, fake.read.get())

        assertEquals(listOf(listOf(denial), listOf(denial)), recorded.map { it.denials })
        assertEquals(3, fake.released.get())

        assertFalse(GitStart.readsDenials(listOf("sparse-checkout", "list"), 0))
        assertTrue(GitStart.readsDenials(listOf("sparse-checkout", "list"), 1))
        assertTrue(GitStart.readsDenials(listOf("sparse-checkout", "set", "--no-cone", "list"), 0))
        assertTrue(GitStart.readsDenials(listOf("sparse-checkout", "reapply"), 0))
        assertTrue(GitStart.readsDenials(listOf("sparse-checkout", "init"), 0))
        assertTrue(GitStart.readsDenials(listOf("sparse-checkout"), 0))
    }

    @Test
    fun `the workspace root itself and a folder outside every place stay host side`() {
        val sandbox = gitSandbox()

        assertNull(sandbox.enclosing(workspaceRoot))
        assertNull(sandbox.enclosing(root))
        assertEquals(workspace, sandbox.enclosing(workspace.resolve("a/b")))
    }

    @Test
    fun `the canary runs git version in the git profile and names why it cannot`() {
        assertNull(gitSandbox().canary(hostEnv))

        val failing = FakeSandbox(argvOf = { listOf("sh", "-c", "echo 'sandbox-exec: execvp() of git failed' >&2; exit 71") })
        val reason = gitSandbox(failing).canary(hostEnv)

        assertTrue(reason != null && "exit 71" in reason, reason)
        assertEquals(listOf("v-1"), workspaceRoot.toFile().list()!!.toList(), "the canary leaves no folder")
    }
}
