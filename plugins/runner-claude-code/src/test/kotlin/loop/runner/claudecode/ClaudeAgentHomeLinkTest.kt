package loop.runner.claudecode

import loop.runner.process.AgentHome
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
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
        assertEquals(emptyList(), home.configNotes)
    }

    @Test
    fun `Loop-300 an empty folder at a lock's name is kept only while Claude Code may hold it, by its date`() {
        home.configDir.createDirectories()
        val now = Instant.parse("2026-12-07T16:30:00Z")
        val dated = { lock: Path, at: Instant ->
            Files.deleteIfExists(lock)
            Files.setLastModifiedTime(lock.createDirectories(), FileTime.from(at))
        }

        // Held: dated within the lock's stale time, 15 seconds for the storage lock and 60 for the refresh lock, and up
        // to two seconds ahead, as the lock library dates a lock it takes.
        dated(home.storageLock, now.minusSeconds(15))
        dated(home.refreshLock, now.plusSeconds(2))
        assertEquals(emptyList(), home.removePlantedLocks(now))
        dated(home.refreshLock, now.minusSeconds(60))
        assertEquals(emptyList(), home.removePlantedLocks(now))

        // Stale, which Claude Code would remove itself.
        dated(home.storageLock, now.minusSeconds(16))
        dated(home.refreshLock, now.minusSeconds(61))
        assertEquals(listOf(home.storageLock, home.refreshLock), home.removePlantedLocks(now))

        // Dated in the future, which Claude Code never takes for stale: an agent can set a lock's dates.
        dated(home.storageLock, now.plusSeconds(3))
        dated(home.refreshLock, now.plusSeconds(86_400))
        assertEquals(listOf(home.storageLock, home.refreshLock), home.removePlantedLocks(now))

        listOf(home.storageLock, home.refreshLock).forEach { assertFalse(Files.exists(it, LinkOption.NOFOLLOW_LINKS), "$it stays") }
        assertEquals(emptyList(), home.configDir.listDirectoryEntries(".loop-gone-*"), "a moved lock is left behind")
    }

    @Test
    fun `Loop-300 a moved lock an earlier start could not delete is deleted at the next, a link in it never followed`() {
        home.configDir.createDirectories()
        val left = home.configDir.resolve(".loop-gone-lock-1234abcd").createDirectories()
        left.resolve("file").writeText("planted")
        Files.createSymbolicLink(left.resolve("owner"), owner)
        Files.createSymbolicLink(home.configDir.resolve(".loop-gone-lock-5678abcd"), owner)

        assertEquals(emptyList(), home.removePlantedLocks())

        assertOwnerKept()
        assertEquals(emptyList(), home.configDir.listDirectoryEntries(".loop-gone-*"), "a moved lock is left behind")
        assertEquals(emptyList(), home.configNotes)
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

    @Test
    fun `Loop-300 an entry that denies its own deletion in its ACL at a lock's name is freed, a tree of them deleted`() {
        assumeTrue(Files.isExecutable(CHFLAGS), "$CHFLAGS is missing: the ACLs of chmod +a exist on macOS only")
        home.configDir.createDirectories()
        val deny = "everyone deny delete,list,search,add_file,add_subdirectory,delete_child"
        // An empty folder that denies its own deletion at the refresh lock: neither an rmdir nor a rename removes it.
        acl("everyone deny delete", home.refreshLock.createDirectories())
        // A full folder at the storage lock, a folder and a file in it denying theirs, the folder its listing too.
        val inner = home.storageLock.resolve("inner").createDirectories()
        inner.resolve("file").writeText("planted")
        Files.createSymbolicLink(inner.resolve("owner"), owner)
        acl("everyone deny delete", inner.resolve("file"))
        acl(deny, inner)

        assertEquals(listOf(home.storageLock), home.removePlantedLocks())

        assertOwnerKept()
        assertFalse(Files.exists(home.storageLock, LinkOption.NOFOLLOW_LINKS), "the full folder at the storage lock stays")
        assertEquals(emptyList(), home.configDir.listDirectoryEntries(".loop-gone-*"), "a moved lock is left behind")
        assertEquals(emptyList(), home.configNotes)
        // The empty folder may be a held lock, so it stays, but its ACL is gone: Claude Code's rmdir removes it.
        Files.delete(home.refreshLock)
    }

    private fun flags(
        flag: String,
        path: Path,
    ) = run(CHFLAGS.toString(), flag, path.toString())

    private fun acl(
        entry: String,
        path: Path,
    ) = run("/bin/chmod", "+a", entry, path.toString())

    private fun run(vararg command: String) {
        val process = ProcessBuilder(*command).inheritIO().start()
        assertEquals(0, process.waitFor(), command.joinToString(" "))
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

    @Test
    fun `Loop-340 writeConfig waits while another caller holds the agent home config lock`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(1)
        val error = AtomicReference<Throwable?>()
        val holder =
            Thread {
                runCatching {
                    AgentHome.withConfigLock(home.root) {
                        entered.countDown()
                        assertTrue(release.await(10, TimeUnit.SECONDS), "lock holder timed out")
                    }
                }.onFailure { error.compareAndSet(null, it) }
            }
        val writer =
            Thread {
                runCatching {
                    home.writeConfig()
                    done.countDown()
                }.onFailure { error.compareAndSet(null, it) }
            }
        holder.start()
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS), "lock holder did not acquire lock")
            writer.start()
            assertFalse(done.await(150, TimeUnit.MILLISECONDS), "writeConfig completed while the config lock was held")
        } finally {
            release.countDown()
            holder.join(10_000)
            writer.join(10_000)
        }
        error.get()?.let { throw it }
        assertTrue(done.await(10, TimeUnit.SECONDS), "writeConfig did not finish after lock release")
        assertTrue(home.settings.exists())
        assertRealEmptyFolder(home.configDir.resolve("commands"))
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
