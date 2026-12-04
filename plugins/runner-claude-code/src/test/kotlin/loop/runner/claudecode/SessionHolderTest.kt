package loop.runner.claudecode

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Loop-246: before Loop acts on a session folder host side, [SessionHolder.claim] moves it to a fresh name that no
 * profile of a running process names, so a process the agent left running cannot swap a folder for a link between
 * Loop's check and its write. The real race, under `sandbox-exec`, is `loop.cli.ClaudeCodeSeatbeltTest`.
 */
class SessionHolderTest {
    private val root: Path = createTempDirectory("loop-session-holder").toRealPath()
    private val holder = SessionHolder(root.resolve("loop-claude-issue-1"))

    /** The owner's folder a planted link points to, mode 0755, with a file in it. */
    private val owner: Path =
        root.resolve("owner").createDirectories().also {
            it.resolve("keep.txt").writeText("owner's")
            Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwxr-xr-x"))
        }

    @Test
    fun `each claim moves the session to a fresh name in the holder, keeping what it holds, mode 0700`() {
        val first = holder.claim()
        first
            .resolve("config/projects")
            .createDirectories()
            .resolve("s-1.jsonl")
            .writeText("{}")

        val second = holder.claim()

        assertNotEquals(first, second, "a fresh path, which no running profile names")
        assertEquals(holder.folder, second.parent)
        assertFalse(first.exists(), "the old path is gone")
        assertEquals("{}", second.resolve("config/projects/s-1.jsonl").readText(), "the transcripts move with it")
        assertEquals(listOf(second), holder.folder.listDirectoryEntries())
        assertEquals("rwx------", mode(holder.folder))
        assertEquals("rwx------", mode(second))
    }

    @Test
    fun `what a leftover remakes at an old path is deleted, a link there never followed`() {
        val first = holder.claim()
        val second = holder.claim()
        // A process whose profile names the first path remakes it: a link to the owner's folder.
        Files.createSymbolicLink(first, owner)

        val third = holder.claim()

        assertEquals(listOf(third), holder.folder.listDirectoryEntries())
        assertFalse(second.exists())
        assertOwnerKept()
    }

    @Test
    fun `a folder remade at an old path holding a link is deleted, never what the link points to`() {
        val first = holder.claim()
        holder.claim()
        first.createDirectories()
        Files.createSymbolicLink(first.resolve("config"), owner)

        val third = holder.claim()

        assertEquals(listOf(third), holder.folder.listDirectoryEntries())
        assertOwnerKept()
    }

    @Test
    fun `a session replaced by a link becomes a fresh folder, the link deleted, never followed`() {
        val first = holder.claim()
        Files.delete(first)
        Files.createSymbolicLink(first, owner)

        val second = holder.claim()

        assertTrue(Files.isDirectory(second, LinkOption.NOFOLLOW_LINKS), "$second is a folder")
        assertEquals(emptyList(), second.listDirectoryEntries())
        assertEquals(listOf(second), holder.folder.listDirectoryEntries())
        assertOwnerKept()
    }

    @Test
    fun `the folders of the layout before Loop-246 are deleted, a fresh session made`() {
        val old = holder.folder.createDirectories()
        old
            .resolve("config")
            .createDirectories()
            .resolve("settings.json")
            .writeText("{}")
        old.resolve("tmp").createDirectories()

        val session = holder.claim()

        assertEquals(listOf(session), holder.folder.listDirectoryEntries())
        assertEquals(emptyList(), session.listDirectoryEntries())
    }

    @Test
    fun `a holder that is a link is refused, what it points to untouched`() {
        Files.createSymbolicLink(holder.folder, owner)

        assertFailsWith<IllegalStateException> { holder.claim() }

        assertOwnerKept()
    }

    private fun assertOwnerKept() {
        assertEquals(listOf(owner.resolve("keep.txt")), owner.listDirectoryEntries(), "the owner's folder holds what it held")
        assertEquals("owner's", owner.resolve("keep.txt").readText())
        assertEquals("rwxr-xr-x", mode(owner), "the owner's folder keeps its mode")
    }

    private fun mode(path: Path): String = PosixFilePermissions.toString(Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS))
}
