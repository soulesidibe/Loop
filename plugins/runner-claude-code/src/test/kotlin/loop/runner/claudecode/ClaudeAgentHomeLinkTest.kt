package loop.runner.claudecode

import org.junit.jupiter.api.Assumptions.assumeTrue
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
    fun `Loop-300 a link or a file at a lock's name is removed before each start, never followed, a lock folder kept`() {
        home.configDir.createDirectories()
        Files.createSymbolicLink(home.storageLock, owner)
        home.refreshLock.writeText("planted")

        home.writeConfig()

        assertOwnerKept()
        assertFalse(Files.exists(home.storageLock, LinkOption.NOFOLLOW_LINKS), "the link at the storage lock stays")
        assertFalse(Files.exists(home.refreshLock, LinkOption.NOFOLLOW_LINKS), "the file at the refresh lock stays")
        // A lock folder may be held by a running Claude Code: it stays.
        home.storageLock.createDirectories()
        assertEquals(emptyList(), home.removePlantedLocks())
        assertTrue(Files.isDirectory(home.storageLock, LinkOption.NOFOLLOW_LINKS))
        assertEquals(emptyList(), home.configDir.listDirectoryEntries(".loop-gone-*"), "a moved lock is left behind")
    }

    @Test
    fun `Loop-300 a full folder at a lock's name is moved aside and deleted, a link in it never followed`() {
        home.configDir.createDirectories()
        // A folder an agent filled in its own folder, a link to the owner's folder and a locked folder in it, renamed onto
        // the storage lock.
        val full = root.resolve("planted").createDirectories()
        full.resolve("file").writeText("planted")
        Files.createSymbolicLink(full.resolve("owner"), owner)
        full
            .resolve("locked")
            .createDirectories()
            .resolve("inner")
            .writeText("planted")
        Files.setPosixFilePermissions(full.resolve("locked"), PosixFilePermissions.fromString("---------"))
        Files.move(full, home.storageLock)

        val removed = home.removePlantedLocks()

        assertEquals(listOf(home.storageLock), removed)
        assertOwnerKept()
        assertFalse(Files.exists(home.storageLock, LinkOption.NOFOLLOW_LINKS), "the full folder at the storage lock stays")
        assertEquals(emptyList(), home.configDir.listDirectoryEntries(".loop-gone-*"), "a moved lock is left behind")
    }

    @Test
    fun `Loop-300 an immutable empty folder at a lock's name is kept but freed, so Claude Code's rmdir removes it`() {
        assumeTrue(Files.isExecutable(CHFLAGS), "$CHFLAGS is missing: file flags exist on macOS only")
        home.configDir.createDirectories()
        // An empty folder made immutable at the refresh lock, which neither Claude Code's rmdir nor a rename can remove.
        home.refreshLock.createDirectories()
        flags("uchg", home.refreshLock)

        assertEquals(emptyList(), home.removePlantedLocks())

        // The empty folder may be a held lock, so it stays, but no longer immutable: Claude Code's rmdir removes it.
        Files.delete(home.refreshLock)
    }

    private fun flags(
        flag: String,
        path: Path,
    ) {
        val process = ProcessBuilder(CHFLAGS.toString(), flag, path.toString()).inheritIO().start()
        assertEquals(0, process.waitFor(), "chflags $flag $path")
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

    @Test
    fun `Loop-252 every name of the session's config is removed or remade at each start, a link or a file there never followed`() {
        val config = root.resolve("session/config").createDirectories()
        // What `needs` declares unwritable in the session's config, the 14 names, each a link to the owner's folder.
        val names =
            listOf("settings.json", "CLAUDE.md", "agents", "skills", "commands", "plugins") +
                listOf(
                    "rules",
                    "memory",
                    "agent-memory",
                    "output-styles",
                    "themes",
                    "workflows",
                    "keybindings.json",
                    "remote-settings.json",
                )
        assertEquals(
            names.toSet(),
            home
                .needs(config)
                .config
                .filter { it.startsWith(config) }
                .map { it.fileName.toString() }
                .toSet(),
        )
        names.forEach { Files.createSymbolicLink(config.resolve(it), owner) }

        home.prepareSession(config)

        assertOwnerKept()
        names.map(config::resolve).forEach { assertFalse(Files.isSymbolicLink(it), "$it is still a link") }
        assertEquals("{}\n", config.resolve("settings.json").readText())
        listOf("agents", "skills", "commands", "plugins").map(config::resolve).forEach { assertRealEmptyFolder(it) }
        val removed = names - listOf("settings.json", "agents", "skills", "commands", "plugins")
        removed.map(config::resolve).forEach { assertFalse(Files.exists(it, LinkOption.NOFOLLOW_LINKS), "$it is removed") }

        // A plain file or a folder planted at those names goes too, at the next start.
        removed.forEach { name ->
            config
                .resolve(name)
                .also { it.createDirectories() }
                .resolve("planted")
                .writeText("planted")
        }

        home.prepareSession(config)

        removed.map(config::resolve).forEach { assertFalse(Files.exists(it, LinkOption.NOFOLLOW_LINKS), "$it is removed") }
    }

    @Test
    fun `Loop-252 a folder planted at a file name of the session's config fails no start`() {
        val config = root.resolve("session/config").createDirectories()
        home.configDir.createDirectories()
        home.globalConfig.writeText("{\"oauthAccount\":{}}")
        listOf("settings.json", "CLAUDE.md", ".claude.json").forEach { name ->
            config
                .resolve(name)
                .createDirectories()
                .resolve("planted")
                .writeText("planted")
        }

        repeat(2) { home.prepareSession(config) }

        assertEquals("{}\n", config.resolve("settings.json").readText())
        assertFalse(Files.exists(config.resolve("CLAUDE.md"), LinkOption.NOFOLLOW_LINKS), "CLAUDE.md is removed")
        assertEquals("{\"oauthAccount\":{}}", config.resolve(".claude.json").readText())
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

    private companion object {
        val CHFLAGS: Path = Path.of("/usr/bin/chflags")
    }
}
