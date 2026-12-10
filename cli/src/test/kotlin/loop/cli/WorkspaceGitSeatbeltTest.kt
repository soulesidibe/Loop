package loop.cli

import loop.api.SandboxProvider
import loop.core.sandbox.DenyList
import loop.core.sandbox.GitPlace
import loop.core.sandbox.GitProfileSandbox
import loop.core.sandbox.HostPaths
import loop.core.sandbox.SandboxConfig
import loop.core.verify.CloneRoots
import loop.core.verify.CoreChecks
import loop.core.verify.GitSandboxes
import loop.core.verify.WorkspaceGit
import loop.core.workflow.CheckConfig
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.util.ServiceLoader
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Loop-302: Loop's own git in a workspace runs in the git profile under a real `sandbox-exec`, so a program the
 * workspace's git config names, a clean, smudge or `process` filter or a merge driver, runs there and never as the
 * operator. Each case first runs the same git host side on a twin workspace, the positive control: the program writes
 * its marker outside the workspace, so the trap is live. Then, wrapped, the program runs (its marker inside the
 * workspace is written) and its write outside is denied. Git runs a clean filter on `status` only when the file's size
 * is unchanged, so every edit keeps the size.
 *
 * The git sandbox is a [GitProfileSandbox] over the Seatbelt provider `ServiceLoader` finds, with the host paths
 * `HostPaths.read` finds for a temporary `HOME` whose `.gitconfig` the profile reads. The class holds the unified log
 * ([RealSeatbelt.holdLog]), since a failed git and a restore or a merge read their denials. Skips with a reason off macOS
 * and inside an outer sandbox, and fails instead when `LOOP_SEATBELT_REQUIRED` is set, as in the macOS CI job.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(FailuresOnConsole::class)
class WorkspaceGitSeatbeltTest {
    private lateinit var root: Path
    private lateinit var home: Path
    private lateinit var workspaceRoot: Path
    private lateinit var outside: Path
    private lateinit var hostEnv: Map<String, String>
    private lateinit var host: WorkspaceGit
    private lateinit var provider: SandboxProvider
    private lateinit var paths: HostPaths
    private lateinit var logHold: RealSeatbelt.LogHold
    private val names = AtomicInteger()

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        root = Files.createTempDirectory(Path.of("/private/tmp"), "seatbelt-git-probe-").toRealPath()
        home = root.resolve("home").createDirectories()
        workspaceRoot = root.resolve("workspaces").createDirectories()
        outside = root.resolve("outside").createDirectories()
        // The global config: an identity, and a filter of its own that a workspace names in the last case. A filter runs
        // in the work tree, so its marker lands in the git folder of the workspace that names it.
        home.resolve(".gitconfig").writeText(
            "[user]\n\tname = Git Probe\n\temail = probe@example.com\n" +
                "[filter \"global\"]\n\tclean = sh ${trap()} .git global\n",
        )
        hostEnv =
            mapOf(
                "HOME" to home.toString(),
                "PATH" to "/usr/bin:/bin:/usr/sbin:/sbin",
                "USER" to System.getProperty("user.name"),
                "LOGNAME" to System.getProperty("user.name"),
                "LANG" to "en_US.UTF-8",
            )
        host = WorkspaceGit(hostEnv)
        provider = ServiceLoader.load(SandboxProvider::class.java).first { it.kind == "seatbelt" }
        paths = HostPaths.read(hostEnv).getOrThrow()
        logHold = RealSeatbelt.holdLog(WorkspaceGitSeatbeltTest::class.java)
    }

    @AfterAll
    fun tearDown() {
        try {
            if (::root.isInitialized) root.toFile().deleteRecursively()
        } finally {
            if (::logHold.isInitialized) logHold.release()
        }
    }

    /**
     * The trap the configs name, in the probe's root: `sh trap <inside> <name>` touches `<inside>/<name>` and the
     * marker of [name] outside every workspace, then passes its input through when it is a clean or smudge filter.
     */
    private fun trap(): Path {
        val script = root.resolve("trap.sh")
        if (!script.exists()) {
            script.writeText(
                "#!/bin/sh\n" +
                    "touch \"\$1/inside-\$2\" 2>/dev/null\n" +
                    "touch '${root.resolve("outside")}'/\"outside-\$2\" 2>/dev/null\n" +
                    "case \"\$2\" in merge|process) exit 0 ;; esac\n" +
                    "cat\n",
            )
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"))
        }
        return script
    }

    /** The git sandbox of [places], over the real Seatbelt provider. */
    private fun gitSandbox(places: () -> List<GitPlace> = { listOf(GitPlace(workspaceRoot)) }) =
        GitProfileSandbox(
            sandbox = provider.create(),
            config = SandboxConfig(kind = "seatbelt"),
            deny = DenyList(),
            loopHome = home.resolve(".loop"),
            places = places,
            host = { Result.success(paths) },
        )

    private fun wrapped(places: () -> List<GitPlace> = { listOf(GitPlace(workspaceRoot)) }) =
        WorkspaceGit(hostEnv).withSandbox(GitSandboxes.of(gitSandbox(places)))

    /** Git for the probe's setup, host side and with no global config, so no trap runs. */
    private fun setup(
        dir: Path,
        vararg args: String,
    ): String {
        val process =
            ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@example.com") + args)
                .directory(dir.toFile())
                .redirectErrorStream(true)
                .apply {
                    environment()["HOME"] = home.toString()
                    environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
                    environment()["GIT_CONFIG_NOSYSTEM"] = "1"
                }.start()
        val out = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${args.toList()} failed: $out" }
        return out.trim()
    }

    /** A new repository in [dir], `a.txt` committed as `one`, the trap armed as [config] says for every path. */
    private fun repository(
        dir: Path,
        config: List<Pair<String, String>>,
        attributes: String,
    ): Path {
        dir.createDirectories()
        setup(dir, "init", "-q", "-b", "main")
        dir.resolve("a.txt").writeText("one\n")
        setup(dir, "add", "a.txt")
        setup(dir, "commit", "-q", "-m", "first")
        config.forEach { (key, value) -> setup(dir, "config", key, value) }
        dir
            .resolve(".git/info")
            .createDirectories()
            .resolve("attributes")
            .writeText("$attributes\n")
        return dir
    }

    /** Where the trap of a workspace writes its marker inside it: its git folder, so no status sees the marker. */
    private fun inside(dir: Path): Path = dir.resolve(".git")

    private fun filter(
        dir: Path,
        name: String,
        kind: String = "clean",
    ) = listOf("filter.trap.$kind" to "sh ${trap()} ${inside(dir)} $name")

    /** Rewrites `a.txt` of [dir] at the same size, a second later, so `status` runs its clean filter. */
    private fun sameSizeEdit(dir: Path) {
        val file = dir.resolve("a.txt")
        file.writeText("uno\n")
        Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + 2_000))
    }

    /** A twin pair of fresh workspaces for one case: the control, run host side, and the one run wrapped. */
    private fun twins(make: (Path) -> Unit): Pair<Path, Path> {
        val n = names.incrementAndGet()
        val control = workspaceRoot.resolve("control-$n").also(make)
        val sandboxed = workspaceRoot.resolve("wrapped-$n").also(make)
        return control to sandboxed
    }

    private fun outsideMarker(name: String): Path = outside.resolve("outside-$name")

    /** The positive control ran: the trap wrote outside. Then the marker is removed for the wrapped run. */
    private fun assertLive(name: String) {
        assertTrue(outsideMarker(name).exists(), "the host side control never ran the $name trap, the case proves nothing")
        Files.delete(outsideMarker(name))
    }

    /** The wrapped run ran the trap, which wrote [inside], and its write outside was denied. */
    private fun assertContained(
        name: String,
        inside: Path,
    ) {
        assertTrue(inside.resolve("inside-$name").exists(), "the $name trap never ran in the git profile")
        assertFalse(outsideMarker(name).exists(), "the $name trap wrote outside the workspace under the git profile")
    }

    @Test
    fun `a clean filter on status runs in the git profile`() {
        val name = "status"
        val (control, sandboxed) = twins { repository(it, filter(it, name), "* filter=trap") }
        sameSizeEdit(control)
        sameSizeEdit(sandboxed)

        assertEquals(0, host.run(control, "status", "--porcelain").code)
        assertLive(name)
        val status = wrapped().run(sandboxed, "status", "--porcelain")

        assertEquals(0, status.code, status.stderr)
        assertContained(name, inside(sandboxed))
    }

    @Test
    fun `a clean filter on diff runs in the git profile`() {
        val name = "diff"
        val (control, sandboxed) = twins { repository(it, filter(it, name), "* filter=trap") }
        control.resolve("a.txt").writeText("changed\n")
        sandboxed.resolve("a.txt").writeText("changed\n")

        host.run(control, "diff", "HEAD")
        assertLive(name)
        val diff = wrapped().run(sandboxed, "diff", "HEAD")

        assertEquals(0, diff.code, diff.stderr)
        assertTrue("+changed" in diff.stdout, diff.stdout)
        assertContained(name, inside(sandboxed))
    }

    @Test
    fun `a smudge filter on the restore runs in the git profile`() {
        val name = "smudge"
        val (control, sandboxed) = twins { repository(it, filter(it, name, "smudge"), "* filter=trap") }
        control.resolve("a.txt").writeText("changed\n")
        sandboxed.resolve("a.txt").writeText("changed\n")

        host.run(control, "restore", "--source=HEAD", "--staged", "--worktree", "--", ".")
        assertLive(name)
        val restore = wrapped().run(sandboxed, "restore", "--source=HEAD", "--staged", "--worktree", "--", ".")

        assertEquals(0, restore.code, restore.stderr)
        assertEquals("one\n", Files.readString(sandboxed.resolve("a.txt")))
        assertContained(name, inside(sandboxed))
    }

    @Test
    fun `a process filter runs in the git profile`() {
        val name = "process"
        val (control, sandboxed) = twins { repository(it, filter(it, name, "process"), "* filter=trap") }
        control.resolve("a.txt").writeText("changed\n")
        sandboxed.resolve("a.txt").writeText("changed\n")

        host.run(control, "diff", "HEAD")
        assertLive(name)
        wrapped().run(sandboxed, "diff", "HEAD")

        assertContained(name, inside(sandboxed))
    }

    @Test
    fun `a merge driver on merge runs in the git profile`() {
        val name = "merge"
        val (control, sandboxed) =
            twins { dir ->
                repository(dir, listOf("merge.trap.driver" to "sh ${trap()} ${inside(dir)} $name %A"), "* merge=trap")
                setup(dir, "checkout", "-q", "-b", "other")
                dir.resolve("a.txt").writeText("two\n")
                setup(dir, "commit", "-q", "-am", "other")
                setup(dir, "checkout", "-q", "main")
                dir.resolve("a.txt").writeText("three\n")
                setup(dir, "commit", "-q", "-am", "main")
            }

        host.run(control, "merge", "--no-ff", "--no-edit", "other")
        assertLive(name)
        val merge = wrapped().run(sandboxed, "merge", "--no-ff", "--no-edit", "other")

        assertEquals(0, merge.code, merge.stderr)
        assertContained(name, inside(sandboxed))
    }

    @Test
    fun `a filter of a nested repository runs in the git profile of its workspace`() {
        val name = "nested"
        val (control, sandboxed) =
            twins { dir ->
                dir.createDirectories()
                val nested = dir.resolve("vendor/lib")
                repository(nested, filter(nested, name), "* filter=trap")
            }
        val nestedControl = control.resolve("vendor/lib")
        val nestedWrapped = sandboxed.resolve("vendor/lib")
        nestedControl.resolve("a.txt").writeText("changed\n")
        nestedWrapped.resolve("a.txt").writeText("changed\n")

        host.run(nestedControl, "diff", "HEAD")
        assertLive(name)
        val diff = wrapped().run(nestedWrapped, "diff", "HEAD")

        assertEquals(0, diff.code, diff.stderr)
        assertContained(name, inside(nestedWrapped))
    }

    @Test
    fun `the diff of diff_policy runs its filter in the git profile`() {
        val name = "diff-policy"
        val (control, sandboxed) = twins { repository(it, filter(it, name), "* filter=trap") }
        control.resolve("a.txt").writeText("changed\n")
        sandboxed.resolve("a.txt").writeText("changed\n")
        val check = CheckConfig.DiffPolicy(protect = emptyList(), base = "HEAD")

        CoreChecks.diffPolicy(check, control, hostEnv, CloneRoots.NONE)
        assertLive(name)
        val result =
            CoreChecks.diffPolicy(check, sandboxed, hostEnv, CloneRoots.NONE, sandboxes = GitSandboxes.of(gitSandbox()))

        assertEquals(null, result.startError, result.output)
        assertContained(name, inside(sandboxed))
    }

    @Test
    fun `a filter in a loop replay site runs in the git profile of the site`() {
        val name = "replay"
        // The kept workspace, its filter writing in the worktree record of the site, the one folder of it git writes.
        val kept = workspaceRoot.resolve("kept-replay")
        val parent = Files.createTempDirectory(Path.of("/private/tmp"), "seatbelt-replay-").toRealPath()
        try {
            val site = parent.resolve("site")
            val record = kept.resolve(".git/worktrees/site")
            repository(kept, listOf("filter.trap.clean" to "sh ${trap()} $record $name"), "* filter=trap")
            setup(kept, "worktree", "add", "--detach", "-q", site.toString(), "HEAD")
            site.resolve("a.txt").writeText("changed\n")
            val places = { replayPlaces(workspaceRoot, parent, null) }

            // The control: the same git host side, as before Loop-302.
            host.run(site, "diff", "HEAD")
            assertLive(name)
            val diff = wrapped(places).run(site, "diff", "HEAD")

            assertEquals(0, diff.code, diff.stderr)
            assertContained(name, record)
        } finally {
            parent.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a filter of the global config still runs, in the git profile`() {
        val name = "global"
        val (control, sandboxed) = twins { repository(it, emptyList(), "* filter=global") }
        control.resolve("a.txt").writeText("changed\n")
        sandboxed.resolve("a.txt").writeText("changed\n")

        host.run(control, "diff", "HEAD")
        assertLive(name)
        val diff = wrapped().run(sandboxed, "diff", "HEAD")

        assertEquals(0, diff.code, diff.stderr)
        assertContained(name, inside(sandboxed))
    }
}
