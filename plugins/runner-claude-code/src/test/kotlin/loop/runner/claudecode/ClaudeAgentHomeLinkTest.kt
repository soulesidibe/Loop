package loop.runner.claudecode

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Loop-244: the folders Loop empties before each start of Claude Code are written by the agent, so under a sandbox it
 * can replace one with a link. Emptying it then deletes the link, never what it points to, and makes a real folder.
 */
class ClaudeAgentHomeLinkTest {
    private val root: Path = createTempDirectory("loop-agent-home-link").toRealPath()
    private val home = ClaudeAgentHome(root.resolve("home"))

    /** The owner's folder a planted link points to, with a file in it. */
    private val owner: Path = root.resolve("owner").createDirectories().also { it.resolve("keep.txt").writeText("owner's") }

    @Test
    fun `emptying the session's folders deletes a planted link, never what it points to`() {
        val session = root.resolve("session").createDirectories()
        val emptied = listOf("agents", "skills", "commands", "plugins", "shell-snapshots", "session-env")
        emptied.forEach { Files.createSymbolicLink(session.resolve(it), owner) }

        home.prepareSession(session)

        assertOwnerKept()
        emptied.map(session::resolve).forEach { assertRealEmptyFolder(it) }
    }

    @Test
    fun `emptying the agent home's folders deletes a planted link, never what it points to`() {
        val emptied = listOf("agents", "skills", "commands", "plugins")
        home.configDir.createDirectories()
        emptied.forEach { Files.createSymbolicLink(home.configDir.resolve(it), owner) }

        home.writeConfig()

        assertOwnerKept()
        emptied.map(home.configDir::resolve).forEach { assertRealEmptyFolder(it) }
    }

    private fun assertOwnerKept() {
        assertTrue(owner.resolve("keep.txt").exists(), "the owner's file is kept")
        assertEquals("owner's", owner.resolve("keep.txt").readText())
    }

    private fun assertRealEmptyFolder(folder: Path) {
        assertFalse(Files.isSymbolicLink(folder), "$folder is no longer a link")
        assertTrue(Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS), "$folder is a folder")
        assertEquals(emptyList(), folder.listDirectoryEntries(), "$folder is empty")
    }
}
