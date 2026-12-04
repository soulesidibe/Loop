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
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Loop-244: the folders Loop empties before each start of Claude Code are written by the agent, so under a sandbox it
 * can replace one with a link. Emptying it then deletes the link, never what it points to, and makes a real folder.
 * Loop-246: a folder Loop makes and chmods there is never followed either, a link in its place deleted or refused.
 */
class ClaudeAgentHomeLinkTest {
    private val root: Path = createTempDirectory("loop-agent-home-link").toRealPath()
    private val home = ClaudeAgentHome(root.resolve("home"))

    /** The owner's folder a planted link points to, with a file in it. */
    private val owner: Path =
        root.resolve("owner").createDirectories().also {
            it.resolve("keep.txt").writeText("owner's")
            Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwxr-xr-x"))
        }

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

    @Test
    fun `a session config folder replaced by a link becomes a real folder, the owner's folder and its mode untouched`() {
        val session = root.resolve("session").createDirectories()
        val config = session.resolve("config")
        Files.createSymbolicLink(config, owner)

        home.prepareSession(config)

        assertOwnerKept()
        assertFalse(Files.isSymbolicLink(config), "$config is no longer a link")
        assertTrue(Files.isDirectory(config, LinkOption.NOFOLLOW_LINKS), "$config is a folder")
        assertEquals("{}\n", config.resolve("settings.json").readText())
        assertEquals("rwx------", mode(config))
    }

    @Test
    fun `a keychain folder replaced by a link fails the config's rewrite, the owner's folder and its mode untouched`() {
        home.writeConfig()
        Files.delete(home.keychains)
        Files.createSymbolicLink(home.keychains, owner)

        assertFails { home.writeConfig() }

        assertOwnerKept()
    }

    private fun assertOwnerKept() {
        assertTrue(owner.resolve("keep.txt").exists(), "the owner's file is kept")
        assertEquals("owner's", owner.resolve("keep.txt").readText())
        assertEquals(listOf(owner.resolve("keep.txt")), owner.listDirectoryEntries(), "the owner's folder holds what it held")
        assertEquals("rwxr-xr-x", mode(owner), "the owner's folder keeps its mode")
    }

    private fun mode(path: Path): String = PosixFilePermissions.toString(Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS))

    private fun assertRealEmptyFolder(folder: Path) {
        assertFalse(Files.isSymbolicLink(folder), "$folder is no longer a link")
        assertTrue(Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS), "$folder is a folder")
        assertEquals(emptyList(), folder.listDirectoryEntries(), "$folder is empty")
    }
}
