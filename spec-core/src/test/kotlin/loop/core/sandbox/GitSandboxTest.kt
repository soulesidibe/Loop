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
import loop.core.verify.WorkspaceFingerprinter
import loop.core.verify.WorkspaceGit
import loop.core.workflow.CheckConfig
import loop.core.workspace.WorkspaceHold
import org.junit.jupiter.api.Assumptions.abort
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.TimeUnit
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
import kotlin.test.fail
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
        assertNull(stillRuns(pid), "the child of the wrapped git still runs")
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

    /**
     * Null when the process whose pid [pid] holds is stopped, else what it still is: its pid, its state and how long it
     * was waited for.
     *
     * Loop-348: the call returns only once the group kill's `/bin/kill` exited, so the `SIGKILL`, which the child cannot
     * catch, was delivered. The kernel may still be ending the child then, and once ended it stays a zombie until its
     * new parent, init once git exited, reaps it on its own schedule. On Linux [ProcessHandle.isAlive] reads
     * `/proc/<pid>/stat` without its state, so a zombie counts as alive, and a check right when the call returned failed
     * once on a loaded CI runner. A zombie runs no code, so it counts as stopped here.
     *
     * On Linux the first sample, taken right when the call returned, fails on a sleeping state, `S` or `I`: a delivered
     * `SIGKILL` makes a sleeping task runnable, so a child the kill reached is `R`, `D`, `Z` or gone. A kill that lands
     * only after the call returned fails there. Then, and on macOS from the start, a process still ending is given
     * [STOP_GRACE_MS], far less than the 30 s or 60 s the children sleep: a child the kill missed still fails the check.
     */
    private fun stillRuns(pid: Path): String? = stillRuns(pid.readText().trim().toLong())

    private fun stillRuns(id: Long): String? {
        // One handle for every sample: it keeps the start time, so a pid reused by another process reads as gone.
        val handle = ProcessHandle.of(id).orElse(null) ?: return null
        if (Files.isDirectory(Path.of("/proc/self"))) {
            val first = stateOf(handle)
            if (first != null && (first.startsWith("S") || first.startsWith("I"))) {
                return "pid $id in state $first right when the call returned, the kill had not landed"
            }
        }
        val start = System.nanoTime()
        var state: String? = null
        while (true) {
            if (!handle.isAlive) return null
            state = stateOf(handle) ?: state
            if (state == GONE || state?.startsWith("Z") == true) return null
            val waited = (System.nanoTime() - start) / 1_000_000
            if (waited >= STOP_GRACE_MS) return "pid $id in state ${state ?: "unknown"} after $waited ms"
            Thread.sleep(20)
        }
    }

    /**
     * The state of the process of [handle], `S` or `Z` for example, [GONE] once it is gone, or null when it could not be
     * read, which leaves the next sample to decide.
     */
    private fun stateOf(handle: ProcessHandle): String? {
        if (!handle.isAlive) return GONE
        val state =
            if (Files.isDirectory(Path.of("/proc/self"))) {
                // The state is the field after the command in parentheses, which may itself hold spaces or parentheses.
                val text = runCatching { Path.of("/proc/${handle.pid()}/stat").readText() }.getOrNull() ?: return null
                text.substringAfterLast(')').trim().substringBefore(' ')
            } else {
                psState(handle.pid()) ?: return null
            }
        // The pid may have been reused between the alive check and the read.
        return if (handle.isAlive) state else GONE
    }

    /** The state `ps` gives for [id], [GONE] only on exit 1 with no output, or null when `ps` did not start or said nothing sure in 5 s. */
    private fun psState(id: Long): String? {
        val ps =
            runCatching { ProcessBuilder("ps", "-o", "stat=", "-p", id.toString()).redirectErrorStream(true).start() }
                .getOrNull() ?: return null
        // A few bytes at most, far below a pipe's buffer, so the output is read once ps exited.
        if (!ps.waitFor(5, TimeUnit.SECONDS)) {
            ps.destroyForcibly()
            return null
        }
        val text =
            ps.inputStream
                .bufferedReader()
                .readText()
                .trim()
        return when {
            ps.exitValue() == 0 && text.isNotEmpty() -> text
            ps.exitValue() == 1 && text.isEmpty() -> GONE
            else -> null
        }
    }

    @Test
    fun `stillRuns counts a process a kill stopped as stopped (Loop-348)`() {
        val sleep = ProcessBuilder("sleep", "60").start()

        sleep.destroyForcibly()

        assertNull(stillRuns(sleep.pid()))
    }

    @Test
    fun `stillRuns names the sleeping state of a process that still runs (Loop-348)`() {
        assumeStateReadable()
        val sleep = ProcessBuilder("sleep", "60").start()
        try {
            val message = stillRuns(sleep.pid())

            assertTrue(message != null && "in state S" in message, message)
        } finally {
            sleep.destroyForcibly().waitFor()
        }
    }

    /** Aborts the test where no state can be read: no `/proc` and a `ps` that cannot start, as in Loop's check sandbox. */
    private fun assumeStateReadable() {
        if (Files.isDirectory(Path.of("/proc/self"))) return
        if (psState(ProcessHandle.current().pid()) != null) return
        val why = "this process has no /proc and cannot run ps, as inside Loop's check sandbox on macOS"
        if (!System.getenv("CI").isNullOrBlank()) fail("$why, and CI is set: CI must run this test")
        abort<Unit>(why)
    }

    @Test
    fun `a child a smudge filter put in the background is stopped when the wrapped git ends on its own (Loop-303)`() {
        repository(workspace)
        val pid = root.resolve("filter-child.pid")
        // The agent's filter: a child in the background, out of every pipe of git's, so git ends with it still running.
        git(workspace, "config", "filter.bg.smudge", "sh -c 'sleep 60 </dev/null >/dev/null 2>&1 & echo \$! > \"$pid\"; cat'")
        workspace.resolve(".git/info/attributes").writeText("* filter=bg\n")
        workspace.resolve("a.txt").writeText("changed\n")
        val git = WorkspaceGit(hostEnv).withSandbox(GitSandboxes.of(gitSandbox()))

        val restore = git.run(workspace, "restore", "--source=HEAD", "--staged", "--worktree", "--", ".")

        assertEquals(0, restore.code, restore.stderr)
        assertTrue(pid.exists(), "the filter never ran")
        assertNull(stillRuns(pid), "the filter's child still runs once the restore returned")
    }

    @Test
    fun `a child a wrapped git left is stopped when it exits 0, a streamed read and a check's git alike (Loop-303)`() {
        repository(workspace)
        val pid = root.resolve("left.pid")
        val fake = FakeSandbox(argvOf = { listOf("sh", "-c", "sleep 60 </dev/null >/dev/null 2>&1 & echo \$! > '$pid'; exit 0") })
        val git = WorkspaceGit(hostEnv).withSandbox(GitSandboxes.of(gitSandbox(fake)))

        assertEquals(0, git.stream(workspace, listOf("ls-files", "-z")) { it.readAllBytes() })
        assertNull(stillRuns(pid), "the child of a streamed read still runs")

        Files.delete(pid)
        CoreChecks.diffPolicy(
            CheckConfig.DiffPolicy(protect = emptyList(), base = "HEAD"),
            workspace,
            hostEnv,
            CloneRoots.NONE,
            sandboxes = GitSandboxes.of(gitSandbox(fake)),
        )
        assertTrue(pid.exists(), "the check's git never ran")
        assertNull(stillRuns(pid), "the child of a check's git still runs")
    }

    @Test
    fun `a child a wrapped git left with its stdout and stderr open is stopped once git exits, the call returns on time (Loop-303)`() {
        val held = maxOf(0, ForkJoinPool.getCommonPoolParallelism() - 2)
        withCommonPoolHeld(held) {
            assertPipeHolderStoppedOnTime()
        }
    }

    @Test
    fun `a wrapped git stops a child holding its pipes and finishes even when the whole common pool is busy (Loop-303)`() {
        withCommonPoolHeld(ForkJoinPool.getCommonPoolParallelism()) {
            assertPipeHolderStoppedOnTime()
        }
    }

    private fun assertPipeHolderStoppedOnTime() {
        repository(workspace)
        val pid = root.resolve("holder.pid")
        // The child keeps git's stdout and stderr: a read to the end of either waits for it, unless its group is killed.
        val fake =
            FakeSandbox(argvOf = { listOf("sh", "-c", "sleep 30 & echo \$! > '$pid'; exec \"\$@\"", "sh") + it.argv })
        val git = WorkspaceGit(hostEnv).withSandbox(GitSandboxes.of(gitSandbox(fake)))

        fun timed(
            what: String,
            call: () -> Unit,
        ) {
            if (pid.exists()) Files.delete(pid)
            val start = System.nanoTime()
            call()
            val took = (System.nanoTime() - start) / 1_000_000_000.0
            // The bound is far above a call's usual time, well under a second even with the common pool held, and far
            // below the 30 s the child holds the pipes: a call that waits for the child fails it, a slow runner does not.
            assertTrue(took < 10, "the time check: $what returned after $took s, 10 s or more, the child kept its pipe")
            assertTrue(pid.exists(), "the pid check: $what never ran the wrapped command, no $pid after $took s")
            assertNull(stillRuns(pid), "the alive check: the child of $what still runs, the call took $took s")
        }

        timed("run") { assertEquals(0, git.run(workspace, "status", "--porcelain").code) }
        timed("stream") { assertEquals(0, git.stream(workspace, listOf("ls-files", "-z")) { it.readAllBytes() }) }
        timed("diff_policy") {
            CoreChecks.diffPolicy(
                CheckConfig.DiffPolicy(protect = emptyList(), base = "HEAD"),
                workspace,
                hostEnv,
                CloneRoots.NONE,
                sandboxes = GitSandboxes.of(gitSandbox(fake)),
            )
        }
    }

    /** Holds [count] threads of [ForkJoinPool.commonPool] on a latch for the duration of [block]. */
    private fun withCommonPoolHeld(
        count: Int,
        block: () -> Unit,
    ) {
        if (count <= 0) {
            block()
            return
        }
        val entered = CountDownLatch(count)
        val release = CountDownLatch(1)
        val tasks =
            List(count) {
                ForkJoinPool.commonPool().submit {
                    entered.countDown()
                    release.await()
                }
            }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS), "could not hold $count common pool threads")
            block()
        } finally {
            release.countDown()
            tasks.forEach { runCatching { it.get(10, TimeUnit.SECONDS) } }
        }
    }

    @Test
    fun `a locale the host lacks leaves the first stderr line git's, the group launcher stays quiet (Loop-303)`() {
        repository(workspace)
        val env = hostEnv + ("LC_ALL" to "zz_ZZ.UTF-8")
        // The wrapped command tells on stdout whether perl's variable reached it: it must not.
        val shows = listOf("sh", "-c", "echo \"badlang=\${PERL_BADLANG-unset}\"; exec \"\$@\"", "sh")
        val git = WorkspaceGit(env).withSandbox(GitSandboxes.of(gitSandbox(FakeSandbox(argvOf = { shows + it.argv }))))

        val failed = git.run(workspace, "rev-parse", "--verify", "--quiet", "no-such-ref")

        assertTrue(failed.code != 0)
        assertEquals("", failed.stderr, "perl spoke on git's stderr")
        assertEquals("badlang=unset", failed.stdout.trim())
    }

    @Test
    fun `the restore on the workspace held aside deletes in the wrapped git, with the result of an in place restore (Loop-303)`() {
        val inPlace = workspaceRoot.resolve("v-2").createDirectories()
        for (dir in listOf(workspace, inPlace)) {
            repository(dir)
            dir.resolve(".gitignore").writeText("build/\n")
            git(dir, "add", ".gitignore")
            git(dir, "commit", "-q", "-m", "ignore")
            dir.resolve("a.txt").writeText("regenerated by a check\n")
            dir.resolve("staged.txt").writeText("staged\n")
            git(dir, "add", "staged.txt")
            dir.resolve("dir/deep/er").createDirectories()
            dir.resolve("dir/deep/er/new file.txt").writeText("untracked\n")
            dir.resolve("dir/other.txt").writeText("untracked\n")
            dir.resolve("kept/empty").createDirectories()
            dir.resolve("kept/new.txt").writeText("untracked\n")
            dir.resolve("build").createDirectories()
            dir.resolve("build/out.txt").writeText("ignored\n")
            dir.resolve(".loop").createDirectories()
            dir.resolve(".loop/result.json").writeText("{}")
            dir.resolve(".loop/other.txt").writeText("untracked\n")
            repository(dir.resolve("nested").createDirectories())
        }
        val fake = FakeSandbox()
        val sandboxes = GitSandboxes.of(gitSandbox(fake))

        WorkspaceFingerprinter(WorkspaceGit(hostEnv)).restore(inPlace).getOrThrow()
        WorkspaceFingerprinter(WorkspaceGit(hostEnv))
            .withSandbox(sandboxes)
            .withHold { true }
            .restore(workspace)
            .getOrThrow()

        assertEquals(tree(inPlace), tree(workspace))
        assertFalse(workspace.resolve("dir").exists())
        assertTrue(workspace.resolve("kept/empty").exists(), "a folder the deletes did not empty stays")
        assertEquals("{}", workspace.resolve(".loop/result.json").readText())
        val cleans = fake.commands.filter { "clean" in it.argv }
        assertTrue(cleans.isNotEmpty(), "no delete ran in the wrapped git: ${fake.commands.map { it.argv.takeLast(4) }}")
        val held = WorkspaceHold.heldPath(workspace)
        assertTrue(cleans.all { it.cwd == held }, "${cleans.map { it.cwd }}")
        assertFalse(held.exists())
    }

    @Test
    fun `a failed delete of the held restore names the first stderr line of the wrapped git (Loop-303)`() {
        repository(workspace)
        workspace.resolve("new.txt").writeText("untracked\n")
        val failing = listOf("sh", "-c", "echo 'fatal: the clean failed here' >&2; exit 1")
        val fake = FakeSandbox(argvOf = { if ("clean" in it.argv) failing else listOf(wrapper.toString()) + it.argv })

        val failure =
            WorkspaceFingerprinter(WorkspaceGit(hostEnv))
                .withSandbox(GitSandboxes.of(gitSandbox(fake)))
                .withHold { true }
                .restore(workspace)
                .exceptionOrNull()

        val message = failure?.message.orEmpty()
        assertTrue("git clean exited with code 1" in message && "fatal: the clean failed here" in message, message)
    }

    /** Every path under [dir] but git's own folders, with the text of each file, never through a link. */
    private fun tree(dir: Path): Map<String, String?> =
        Files.walk(dir).use { paths ->
            paths
                .filter { it != dir && ".git" !in dir.relativize(it).map(Path::toString) }
                .toList()
                .associate { dir.relativize(it).toString() to if (Files.isRegularFile(it)) it.readText() else null }
        }

    private companion object {
        /** How long a child the group kill stopped may take to end, in milliseconds ([stillRuns]). */
        const val STOP_GRACE_MS = 5_000L

        /** The state [stateOf] gives a process that is gone. */
        const val GONE = "gone"
    }
}
