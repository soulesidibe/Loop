package loop.core.verify

import loop.core.workspace.WorkspaceHold
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.io.path.createDirectories
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** m2-05: the fingerprint of the workspace state a verification ran on, real git and real files. */
class WorkspaceFingerprintTest {
    private val workspace: Path = createTempDirectory("loop-fingerprint").toRealPath()

    private fun git(vararg args: String) {
        val process =
            ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@example.com") + args)
                .directory(workspace.toFile())
                .redirectErrorStream(true)
                .start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { "git ${args.toList()}: $output" }
    }

    private fun repo() {
        git("init", "-q")
        workspace.resolve(".gitignore").writeText("build/\n")
        workspace.resolve("a.txt").writeText("one\n")
        git("add", ".")
        git("commit", "-q", "-m", "first")
    }

    private fun fingerprint(): String = WorkspaceFingerprint.of(workspace).getOrThrow()

    @Test
    fun `two fingerprints of the same git state are the same`() {
        repo()
        workspace.resolve("a.txt").writeText("changed\n")
        workspace.resolve("new.txt").writeText("untracked\n")

        val first = fingerprint()

        assertEquals(first, fingerprint())
        assertTrue(first.startsWith("git:"), first)
    }

    @Test
    fun `a changed tracked file changes the fingerprint`() {
        repo()
        val before = fingerprint()

        workspace.resolve("a.txt").writeText("two\n")

        assertNotEquals(before, fingerprint())
    }

    @Test
    fun `a changed untracked file changes the fingerprint, an ignored one does not`() {
        repo()
        workspace.resolve("new.txt").writeText("first\n")
        workspace.resolve("build").createDirectories()
        val before = fingerprint()

        workspace.resolve("build/out.txt").writeText("ignored\n")
        assertEquals(before, fingerprint(), "ignored files are not workspace state")

        workspace.resolve("new.txt").writeText("second\n")
        assertNotEquals(before, fingerprint())
    }

    @Test
    fun `a commit changes the head part, staging does not change anything`() {
        repo()
        workspace.resolve("a.txt").writeText("two\n")
        val unstaged = fingerprint()

        git("add", "a.txt")
        assertEquals(unstaged, fingerprint(), "staged or not, the files are the same")

        git("commit", "-q", "-m", "second")
        assertNotEquals(unstaged.split(":")[1], fingerprint().split(":")[1])
    }

    @Test
    fun `a git fingerprint holds the head, the diff hash and the untracked hash`() {
        repo()

        val parts = fingerprint().split(":")

        assertEquals(4, parts.size, parts.toString())
        assertTrue(Regex("[0-9a-f]{40,64}").matches(parts[1]), parts[1])
        assertTrue(Regex("[0-9a-f]{16}").matches(parts[2]), parts[2])
        assertTrue(Regex("[0-9a-f]{16}").matches(parts[3]), parts[3])
    }

    @Test
    fun `a repository with no commit yet has no head`() {
        git("init", "-q")
        workspace.resolve("a.txt").writeText("one\n")

        val parts = fingerprint().split(":")

        assertEquals("none", parts[1])
    }

    @Test
    fun `a folder outside git gets a content hash that one changed file changes`() {
        workspace.resolve("a.txt").writeText("one\n")
        workspace.resolve("sub").createDirectories()
        workspace.resolve("sub/b.txt").writeText("two\n")

        val first = fingerprint()
        assertEquals(first, fingerprint())
        assertTrue(Regex("tree:[0-9a-f]{16}").matches(first), first)

        workspace.resolve("sub/b.txt").writeText("three\n")
        assertNotEquals(first, fingerprint())
    }

    @Test
    fun `a folder inside another repository is hashed on its own, not as that repository`() {
        repo()
        val inner = workspace.resolve("inner").createDirectories()
        inner.resolve("x.txt").writeText("x\n")

        val fingerprint = WorkspaceFingerprint.of(inner).getOrThrow()

        assertTrue(fingerprint.startsWith("tree:"), fingerprint)
    }

    @Test
    fun `the result file is not workspace state in a git work tree, other loop files are (m2-15)`() {
        repo()
        workspace.resolve(".loop/specs").createDirectories()
        workspace.resolve(".loop/specs/s.md").writeText("spec\n")
        git("add", ".")
        git("commit", "-q", "-m", "spec")
        val before = fingerprint()

        workspace.resolve(".loop/result.json").writeText("{\"status\": \"done\"}\n")
        assertEquals(before, fingerprint(), "the result file the agent writes is not the work")

        workspace.resolve(".loop/specs/s.md").writeText("changed\n")
        assertNotEquals(before, fingerprint(), "a tracked file under .loop/ is still the work")
    }

    @Test
    fun `an untracked file under the loop folder is workspace state in a git work tree (m2-15)`() {
        repo()
        val before = fingerprint()

        workspace.resolve(".loop").createDirectories()
        workspace.resolve(".loop/result.json").writeText("{}\n")
        assertEquals(before, fingerprint())

        workspace.resolve(".loop/notes.md").writeText("note\n")
        assertNotEquals(before, fingerprint(), "only .loop/result.json is left out")
    }

    @Test
    fun `the result file is not workspace state in a folder outside git, other loop files are (m2-15)`() {
        workspace.resolve("a.txt").writeText("one\n")
        workspace.resolve("sub/.loop").createDirectories()
        workspace.resolve("sub/.loop/result.json").writeText("{}\n")
        val before = fingerprint()

        workspace.resolve(".loop").createDirectories()
        workspace.resolve(".loop/result.json").writeText("{}\n")
        assertEquals(before, fingerprint())

        workspace.resolve(".loop/notes.md").writeText("note\n")
        val withNotes = fingerprint()
        assertNotEquals(before, withNotes, "only .loop/result.json is left out")

        workspace.resolve("sub/.loop/result.json").writeText("{\"status\": \"done\"}\n")
        assertNotEquals(withNotes, fingerprint(), "only the result file at the top of the workspace is left out")
    }

    @Test
    fun `the uncommitted files are the changed tracked ones and the untracked ones, never ignored ones or the result file (m2-25)`() {
        repo()
        assertEquals(UncommittedFiles(emptyList(), emptyList()), WorkspaceFingerprint.uncommitted(workspace).getOrThrow())

        workspace.resolve("a.txt").writeText("changed\n")
        workspace.resolve("staged.txt").writeText("staged\n")
        git("add", "staged.txt")
        workspace.resolve("dir").createDirectories()
        workspace.resolve("dir/new file.txt").writeText("untracked\n")
        workspace.resolve("build").createDirectories()
        workspace.resolve("build/out.txt").writeText("ignored\n")
        workspace.resolve(".loop").createDirectories()
        workspace.resolve(".loop/result.json").writeText("{}")

        val files = WorkspaceFingerprint.uncommitted(workspace).getOrThrow()

        assertEquals(listOf("a.txt", "staged.txt"), files.changed)
        assertEquals(listOf("dir/new file.txt"), files.untracked)
    }

    @Test
    fun `a work tree with no commit lists its staged and unstaged files as changed (m2-25)`() {
        git("init", "-q")
        workspace.resolve("a.txt").writeText("one\n")
        git("add", "a.txt")
        workspace.resolve("a.txt").writeText("two\n")
        workspace.resolve("b.txt").writeText("b\n")

        val files = WorkspaceFingerprint.uncommitted(workspace).getOrThrow()

        assertEquals(listOf("a.txt"), files.changed)
        assertEquals(listOf("b.txt"), files.untracked)
    }

    @Test
    fun `restore puts back the committed tree, keeping ignored files and the result file (m2-25)`() {
        repo()
        val clean = fingerprint()
        workspace.resolve("a.txt").writeText("regenerated by a check\n")
        workspace.resolve("staged.txt").writeText("staged\n")
        git("add", "staged.txt")
        workspace.resolve("dir").createDirectories()
        workspace.resolve("dir/new file.txt").writeText("untracked\n")
        workspace.resolve("build").createDirectories()
        workspace.resolve("build/out.txt").writeText("ignored\n")
        workspace.resolve(".loop").createDirectories()
        workspace.resolve(".loop/result.json").writeText("{}")

        WorkspaceFingerprint.restore(workspace).getOrThrow()

        assertEquals(clean, fingerprint())
        assertEquals("one\n", workspace.resolve("a.txt").readText())
        assertFalse(workspace.resolve("staged.txt").exists())
        assertFalse(workspace.resolve("dir").exists())
        assertEquals("ignored\n", workspace.resolve("build/out.txt").readText(), "an ignored file stays")
        assertEquals("{}", workspace.resolve(".loop/result.json").readText(), "the result file stays")
    }

    @Test
    fun `restore outside the top of a git work tree fails and changes nothing (m2-25)`() {
        workspace.resolve("a.txt").writeText("one\n")

        assertTrue(WorkspaceFingerprint.restore(workspace).isFailure)
        assertEquals("one\n", workspace.resolve("a.txt").readText())
    }

    @Test
    fun `a workspace swapped for a link to a repository is refused, and the target's uncommitted and untracked files survive (m5-23)`() {
        repo()
        workspace.resolve("a.txt").writeText("uncommitted work\n")
        workspace.resolve("untracked.txt").writeText("untracked work\n")
        val parent = createTempDirectory("loop-fingerprint-root").toRealPath()
        val swapped = parent.resolve("Loop-1")
        swapped.createSymbolicLinkPointingTo(workspace)

        val restored = WorkspaceFingerprint.restore(swapped)
        val read = WorkspaceFingerprint.of(swapped)
        val tree = WorkspaceFingerprint.tree(swapped)
        val listed = WorkspaceFingerprint.uncommitted(swapped)

        for (result in listOf(restored, read, tree, listed)) {
            assertTrue(result.isFailure, "a linked workspace is refused, got $result")
            assertContains(result.exceptionOrNull()?.message.orEmpty(), "is a link")
        }
        assertEquals("uncommitted work\n", workspace.resolve("a.txt").readText())
        assertEquals("untracked work\n", workspace.resolve("untracked.txt").readText())
    }

    /**
     * A fingerprinter whose git runs [swap] once its `ls-files --others` has ended: the restore has run `git restore` and
     * listed the untracked files, and has not deleted them yet. A process that left the check's process group can do it then.
     */
    private fun swappingFingerprinter(swap: () -> Unit): WorkspaceFingerprinter {
        var swapped = false
        val start: (ProcessBuilder) -> Process = { builder ->
            val process = builder.start()
            if (!swapped && "ls-files" in builder.command() && "--others" in builder.command()) {
                // The output is a few names, well under a pipe's buffer, so git ends without its output being read.
                process.waitFor(30, TimeUnit.SECONDS)
                swapped = true
                swap()
            }
            process
        }
        return WorkspaceFingerprinter(WorkspaceGit(startProcess = start))
    }

    /** A throwaway repository with the work an operator would lose: an uncommitted change and the [untracked] files. */
    private fun victim(vararg untracked: String): Path {
        val victim = createTempDirectory("loop-fingerprint-victim").toRealPath()
        ProcessBuilder("git", "init", "-q").directory(victim.toFile()).start().waitFor(30, TimeUnit.SECONDS)
        victim.resolve("a.txt").writeText("uncommitted work\n")
        untracked.forEach { victim.resolve(it).also { file -> file.parent.createDirectories() }.writeText("untracked work\n") }
        return victim
    }

    @Test
    fun `a workspace swapped for a link between the restore's git and its deletes is refused, the target's files survive (m5-23)`() {
        repo()
        workspace.resolve("untracked.txt").writeText("left by a check\n")
        workspace.resolve("dir").createDirectories()
        workspace.resolve("dir/new.txt").writeText("left by a check\n")
        val victim = victim("untracked.txt", "dir/new.txt")
        val moved = workspace.resolveSibling("${workspace.fileName}-moved")

        val restored =
            swappingFingerprinter {
                Files.move(workspace, moved)
                workspace.createSymbolicLinkPointingTo(victim)
            }.restore(workspace)

        assertTrue(restored.isFailure, "a restore that acted through the swapped link: $restored")
        assertContains(restored.exceptionOrNull()?.message.orEmpty(), "is a link")
        assertEquals("untracked work\n", victim.resolve("untracked.txt").readText())
        assertEquals("untracked work\n", victim.resolve("dir/new.txt").readText())
        assertEquals("uncommitted work\n", victim.resolve("a.txt").readText())
    }

    @Test
    fun `a folder of the workspace swapped for a link before the restore's deletes is skipped, never followed (m5-23)`() {
        repo()
        workspace.resolve("dir").createDirectories()
        workspace.resolve("dir/new.txt").writeText("left by a check\n")
        workspace.resolve("untracked.txt").writeText("left by a check\n")
        val victim = victim("new.txt")

        val restored =
            swappingFingerprinter {
                Files.move(workspace.resolve("dir"), workspace.resolve("dir-moved"))
                workspace.resolve("dir").createSymbolicLinkPointingTo(victim)
            }.restore(workspace)

        assertTrue(restored.isSuccess, "$restored")
        assertEquals("untracked work\n", victim.resolve("new.txt").readText(), "the restore deleted through a link")
        assertFalse(workspace.resolve("untracked.txt").exists(), "an untracked file outside the link is still deleted")
    }

    /**
     * A process a check left (m5-23), one that escaped its process group: it swaps [folder] of the workspace, by the
     * workspace's path, between a real folder and a link to [victim], again and again until closed. Each swap ends with
     * the real folder back, and runs whole under [lock], which a test takes to set the folder up between restores.
     */
    private class Flipper(
        private val folder: Path,
        private val victim: Path,
    ) : AutoCloseable {
        val lock = ReentrantLock(true)

        @Volatile private var running = true
        private val aside = folder.resolveSibling("${folder.fileName}.aside")
        private val thread =
            thread(isDaemon = true) {
                while (running) {
                    lock.withLock {
                        // Each step by path, as a process would: a step whose path is gone fails, and the next one runs.
                        runCatching { Files.move(folder, aside) }
                        runCatching { folder.createSymbolicLinkPointingTo(victim) }
                        LockSupport.parkNanos(PHASE_NANOS)
                        runCatching { if (Files.isSymbolicLink(folder)) Files.delete(folder) }
                        runCatching { Files.move(aside, folder) }
                    }
                    LockSupport.parkNanos(PHASE_NANOS)
                }
            }

        override fun close() {
            running = false
            thread.join(10_000)
        }

        private companion object {
            /** How long the link stays, and then the real folder: long enough for a step of the restore to land in each. */
            const val PHASE_NANOS = 200_000L
        }
    }

    /** What [folder] holds, each file's name and text, never through a link. */
    private fun contents(folder: Path): Map<String, String> =
        Files.list(folder).use { files -> files.toList() }.associate { it.fileName.toString() to it.readText() }

    /** A folder outside the workspace with the [names] of the workspace's files, each holding the owner's own text. */
    private fun victimFolder(names: List<String>): Path {
        val victim = createTempDirectory("loop-fingerprint-victim").toRealPath()
        names.forEach { victim.resolve(it).writeText("the owner's $it\n") }
        return victim
    }

    @Test
    fun `a tracked folder swapped for a link while the restore's git runs leaves the link's target unchanged (m5-23)`() {
        val names = (1..FLIP_FILES).map { "f$it.txt" }
        repo()
        val tracked = workspace.resolve("g").createDirectories()
        names.forEach { tracked.resolve(it).writeText("committed $it\n") }
        git("add", ".")
        git("commit", "-q", "-m", "tracked folder")
        val victim = victimFolder(names)
        val before = contents(victim)

        val restores =
            Flipper(tracked, victim).use {
                (1..FLIP_RESTORES).map { WorkspaceFingerprinter(hold = { true }).restore(workspace) }
            }

        assertEquals(before, contents(victim), "the restore's git wrote through the link")
        assertTrue(restores.all { it.isSuccess }, "${restores.filter { it.isFailure }.take(3)}")
        assertEquals(names.associateWith { "committed $it\n" }, contents(tracked))
        assertFalse(WorkspaceHold.heldPath(workspace).exists())
    }

    @Test
    fun `an untracked folder swapped for a link while the restore deletes leaves the link's target unchanged (m5-23)`() {
        val names = (1..FLIP_FILES).map { "f$it.txt" }
        repo()
        val untracked = workspace.resolve("u")
        val victim = victimFolder(names)
        val before = contents(victim)

        val restores =
            Flipper(untracked, victim).use { flipper ->
                (1..FLIP_RESTORES).map {
                    flipper.lock.withLock {
                        // A check's output again, in a real folder: the last restore deleted it.
                        if (Files.isSymbolicLink(untracked)) Files.delete(untracked)
                        untracked.createDirectories()
                        names.forEach { name -> untracked.resolve(name).writeText("left by a check\n") }
                    }
                    WorkspaceFingerprinter(hold = { true }).restore(workspace)
                }
            }

        assertEquals(before, contents(victim), "the restore deleted through the link")
        assertTrue(restores.all { it.isSuccess }, "${restores.filter { it.isFailure }.take(3)}")
        assertFalse(Files.exists(untracked, LinkOption.NOFOLLOW_LINKS), "the check's output is deleted")
    }

    private companion object {
        /** Restores under a flipping process, and files in its folder: a restore that followed the link did in a few. */
        const val FLIP_RESTORES = 40
        const val FLIP_FILES = 30
    }
}
