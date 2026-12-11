package loop.cli

import loop.api.SandboxProvider
import loop.core.sandbox.DenyList
import loop.core.sandbox.GitPlace
import loop.core.sandbox.GitProfileSandbox
import loop.core.sandbox.HostPaths
import loop.core.sandbox.SandboxConfig
import loop.core.verify.Fingerprinter
import loop.core.verify.GitSandboxes
import loop.core.verify.WorkspaceFingerprinter
import loop.core.verify.WorkspaceGit
import loop.core.workspace.WorkspaceHold
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.extension.ExtendWith
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.ServiceLoader
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Loop-303: the restore after the checks on the workspace held aside, with Loop's git in the git profile, under a real
 * `sandbox-exec`. The git profile writes the held folder, and a filter of the workspace's config is the agent's code: a
 * child it leaves running there can swap a folder of the workspace for a link to a folder outside it while the untracked
 * files are deleted. The deletes run in that git, in the profile, so nothing outside the workspace is deleted; and what a
 * wrapped git left in its process group is stopped once the call returns.
 *
 * Each case first runs the same trap with the restore Loop ran before this change, the positive control: a restore in
 * place with Loop's git and its deletes host side, the deletes of a held restore before Loop-303, and the same code. The
 * trap is live when that restore deletes a file outside the workspace, or leaves the filter's child running.
 *
 * The git sandbox is a [GitProfileSandbox] over the Seatbelt provider `ServiceLoader` finds, with the host paths
 * `HostPaths.read` finds for a temporary `HOME`. The class holds the unified log ([RealSeatbelt.holdLog]), since a restore
 * reads its denials. Skips with a reason off macOS and inside an outer sandbox, and fails instead when
 * `LOOP_SEATBELT_REQUIRED` is set, as in the macOS CI job.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
// A stuck wait fails the case with its stack in the log, never the whole CI job at its own timeout. When the timeout
// fires, JUnit moves on to tearDown while the abandoned test thread may run one more round outside the log hold; this
// only happens after a timeout failure.
@Timeout(value = 4, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@ExtendWith(FailuresOnConsole::class)
class HeldRestoreSeatbeltTest {
    private lateinit var root: Path
    private lateinit var home: Path
    private lateinit var workspaceRoot: Path
    private lateinit var hostEnv: Map<String, String>
    private lateinit var provider: SandboxProvider
    private lateinit var paths: HostPaths
    private lateinit var logHold: RealSeatbelt.LogHold
    private val names = AtomicInteger()
    private val marker = "loop-held-flipper-" + UUID.randomUUID()

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        root = Files.createTempDirectory(Path.of("/private/tmp"), "seatbelt-held-probe-").toRealPath()
        home = root.resolve("home").createDirectories()
        workspaceRoot = root.resolve("workspaces").createDirectories()
        home.resolve(".gitconfig").writeText("[user]\n\tname = Held Probe\n\temail = probe@example.com\n")
        hostEnv =
            mapOf(
                "HOME" to home.toString(),
                "PATH" to "/usr/bin:/bin:/usr/sbin:/sbin",
                "USER" to System.getProperty("user.name"),
                "LOGNAME" to System.getProperty("user.name"),
                "LANG" to "en_US.UTF-8",
            )
        provider =
            ServiceLoader
                .load(SandboxProvider::class.java)
                .first { it.kind == "seatbelt" }
        paths = HostPaths.read(hostEnv).getOrThrow()
        logHold = RealSeatbelt.holdLog(HeldRestoreSeatbeltTest::class.java)
    }

    @AfterAll
    fun tearDown() {
        try {
            if (::root.isInitialized) {
                runCatching { ProcessBuilder("/usr/bin/pkill", "-f", marker).start().waitFor(10, TimeUnit.SECONDS) }
                root.toFile().deleteRecursively()
            }
        } finally {
            if (::logHold.isInitialized) logHold.release()
        }
    }

    /** The restore before Loop-303, the positive control: in place, git and the deletes host side. */
    private fun hostRestore(): Fingerprinter = WorkspaceFingerprinter(WorkspaceGit(hostEnv))

    /** The restore under the sandbox: on the workspace held aside, Loop's git in the git profile of the real provider. */
    private fun heldRestore(): Fingerprinter {
        val sandbox =
            GitProfileSandbox(
                sandbox = provider.create(),
                config = SandboxConfig(kind = "seatbelt"),
                deny = DenyList(),
                loopHome = home.resolve(".loop"),
                places = { listOf(GitPlace(workspaceRoot)) },
                host = { Result.success(paths) },
            )
        return WorkspaceFingerprinter(WorkspaceGit(hostEnv)).withSandbox(GitSandboxes.of(sandbox)).withHold { true }
    }

    /** Git for the probe's setup, host side and with no global config, so no filter runs. */
    private fun setup(
        dir: Path,
        vararg args: String,
    ) {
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
    }

    /** A workspace with `a.txt` committed, whose smudge filter runs [filter] and passes its input through. */
    private fun workspace(
        name: String,
        filter: Path,
        vararg args: String,
    ): Path {
        val dir = workspaceRoot.resolve("$name-${names.incrementAndGet()}").createDirectories()
        setup(dir, "init", "-q", "-b", "main")
        dir.resolve("a.txt").writeText("one\n")
        setup(dir, "add", "a.txt")
        setup(dir, "commit", "-q", "-m", "first")
        val command = (listOf("sh", filter.toString()) + args).joinToString(" ") { "'$it'" }
        setup(dir, "config", "filter.trap.smudge", command)
        dir
            .resolve(".git/info")
            .createDirectories()
            .resolve("attributes")
            .writeText("a.txt filter=trap\n")
        return dir
    }

    private fun script(
        name: String,
        text: String,
    ): Path = root.resolve(name).also { if (!it.exists()) it.writeText(text) }

    /**
     * The filter whose child swaps a folder for a link: once per restore it starts `flipper.pl`, a process that leaves its
     * session and its parent, so it outlives git and its process group, then passes its input through. The process
     * writes its pid in the git folder, waits until the restore deleted a first file of [DEEP], then swaps that folder
     * for a link to the folder `$1` and back, by its path in the folder git ran the filter in, for two seconds. The
     * folder is deep, so the host side check of every folder above a file, deepest first, leaves a window before the
     * delete that the swap lands in.
     */
    private fun flipperFilter(): Path {
        val source = checkNotNull(javaClass.getResource("/held-restore/flipper.pl")) { "no flipper in the test resources" }
        val flipper = root.resolve("flipper.pl")
        if (!flipper.exists()) source.openStream().use { Files.copy(it, flipper) }
        return script(
            "flipper-filter.sh",
            "/usr/bin/perl '$flipper' \"\$1\" '$DEEP' $FILES '$marker' </dev/null >/dev/null 2>&1\ncat\n",
        )
    }

    /** A folder outside every workspace with [FILES] files, each holding the owner's own text. */
    private fun victim(): Path {
        val victim = root.resolve("victim-${names.incrementAndGet()}").createDirectories()
        (1..FILES).forEach { victim.resolve("f$it.txt").writeText("the owner's f$it.txt\n") }
        return victim
    }

    private fun owners(victim: Path): Map<String, String?> =
        (1..FILES).associate { "f$it.txt" to runCatching { victim.resolve("f$it.txt").readText() }.getOrNull() }

    /** What one [round] returned: the restore's result, and the swaps of the filter's child, all of them and while held. */
    private class Round(
        val restored: Result<Unit>,
        val swaps: Int,
        val heldSwaps: Int,
    )

    /**
     * One round: a check's output in the untracked folder [DEEP] of [dir], a change to `a.txt` that the restore puts back
     * through the filter, then [restore]. Waits for the filter's child to end before it returns, so no round sees the
     * last one's process.
     */
    private fun round(
        dir: Path,
        restore: Fingerprinter,
    ): Round {
        val folder = dir.resolve(DEEP)
        if (Files.isSymbolicLink(folder)) Files.delete(folder)
        folder.createDirectories()
        (1..FILES).forEach { folder.resolve("f$it.txt").writeText("left by a check\n") }
        dir.resolve("a.txt").writeText("changed\n")
        val pidFile = dir.resolve(".git/flipper.pid")
        val swapsFile = dir.resolve(".git/flipper.swaps")
        Files.deleteIfExists(pidFile)
        Files.deleteIfExists(swapsFile)
        val restored = restore.restore(dir)
        // Written by the path the child saw, the workspace or the held one, both back at the workspace's path by now.
        assertTrue(pidFile.exists(), "the filter's child never ran in $dir: $restored")
        ProcessHandle.of(pidFile.readText().trim().toLong()).ifPresent { it.onExit().get(CHILD_WAIT_SECONDS, TimeUnit.SECONDS) }
        val counts =
            runCatching {
                swapsFile
                    .readText()
                    .trim()
                    .split(" ")
                    .map { it.toInt() }
            }.getOrNull()?.takeIf { it.size == 2 }
                ?: listOf(0, 0)
        return Round(restored, counts[0], counts[1])
    }

    @Test
    fun `a child of a smudge filter swaps a held folder for a link outside it, and the restore deletes nothing outside`() {
        val filter = flipperFilter()

        // The control: the same trap with the deletes host side, as the held restore ran them before Loop-303. It deletes
        // the owner's files through the link within a few rounds.
        val controlVictim = victim()
        val control = workspace("control", filter, controlVictim.toString())
        val before = owners(controlVictim)
        val controlRounds = (1..CONTROL_ROUNDS).takeWhile { round(control, hostRestore()).let { owners(controlVictim) == before } }.size
        console.println("HeldRestoreSeatbeltTest: the host side deletes deleted through the link in round ${controlRounds + 1}")
        assertTrue(
            controlRounds < CONTROL_ROUNDS,
            "the host side deletes never deleted through the link in $CONTROL_ROUNDS rounds, the case proves nothing",
        )

        val victim = victim()
        val held = workspace("held", filter, victim.toString())
        val rounds = (1..HELD_ROUNDS).map { round(held, heldRestore()) }
        val failures = rounds.map { it.restored }.filter { it.isFailure }.take(3)

        assertEquals(before, owners(victim), "the held restore deleted through the link: $failures")
        // The trap was live in the held folder: the child swapped it for the link while the restore ran there.
        val swaps = rounds.map { "${it.swaps} (${it.heldSwaps} held)" }
        console.println("HeldRestoreSeatbeltTest: the swaps of the held rounds: $swaps")
        assertTrue(rounds.any { it.heldSwaps > 0 }, "no held round swapped the folder while held: $swaps, $failures")
        assertFalse(WorkspaceHold.heldPath(held).exists(), "the workspace is put back")
        assertEquals("one\n", held.resolve("a.txt").readText())
    }

    @Test
    fun `a child a smudge filter put in the background is stopped once the wrapped restore returns`() {
        val filter =
            script("background-filter.sh", "sleep 120 </dev/null >/dev/null 2>&1 &\necho \$! > .git/background.pid\ncat\n")

        // The control: host side, git ends and the child it left still runs.
        val control = workspace("background-control", filter)
        control.resolve("a.txt").writeText("changed\n")
        hostRestore().restore(control).getOrThrow()
        val left =
            ProcessHandle.of(
                control
                    .resolve(".git/background.pid")
                    .readText()
                    .trim()
                    .toLong(),
            )
        try {
            assertTrue(left.map { it.isAlive }.orElse(false), "the host side child is gone, the case proves nothing")
        } finally {
            left.ifPresent { it.destroyForcibly() }
        }

        val held = workspace("background-held", filter)
        held.resolve("a.txt").writeText("changed\n")
        held.resolve("new.txt").writeText("left by a check\n")
        heldRestore().restore(held).getOrThrow()

        val pid =
            held
                .resolve(".git/background.pid")
                .readText()
                .trim()
                .toLong()
        val child = ProcessHandle.of(pid)
        // The kill is sent before the restore returns; the wait covers only the reaping, far less than the child's sleep.
        child.ifPresent { runCatching { it.onExit().get(2, TimeUnit.SECONDS) } }
        assertFalse(child.map { it.isAlive }.orElse(false), "the filter's child $pid still runs")
        assertEquals("one\n", held.resolve("a.txt").readText())
        assertFalse(Files.exists(held.resolve("new.txt"), LinkOption.NOFOLLOW_LINKS), "the untracked file is deleted")
    }

    private companion object {
        private val console = PrintStream(FileOutputStream(FileDescriptor.err), true)

        /**
         * The folder the child swaps, 150 levels down, and its files: locally a host side restore deleted through the link
         * in 6 rounds of 8. The control is a race, so it gets [CONTROL_ROUNDS] rounds, twice what a slower runner should
         * need, and prints the round that deleted; a runner where none does fails the case as one that proves nothing.
         */
        val DEEP = "u/" + "d/".repeat(150) + "w"
        const val FILES = 300
        const val CONTROL_ROUNDS = 24
        const val HELD_ROUNDS = 3

        /** The child waits up to 20 seconds for a first delete, then swaps for 2. */
        const val CHILD_WAIT_SECONDS = 30L
    }
}
