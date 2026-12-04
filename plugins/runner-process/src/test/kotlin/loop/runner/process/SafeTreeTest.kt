package loop.runner.process

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** m5-22b: Loop's file operations in a folder an agent can write never follow a link. */
class SafeTreeTest {
    private val base: Path = Files.createTempDirectory("safe-tree").toRealPath()
    private val root: Path = base.resolve("root").createDirectories()
    private val quarantine: Path = base.resolve("quarantine")
    private val owner: Path = base.resolve("owner").createDirectories().also { it.resolve("keep").writeText("keep") }

    @AfterTest
    fun tearDown() {
        SafeTree.deleteTree(base, "cleanup")
    }

    @Test
    fun `a write replaces a link in place of the file, never writing through it`() {
        val folder = root.resolve("gemini").createDirectories()
        Files.createSymbolicLink(folder.resolve("settings.json"), owner.resolve("keep"))

        SafeTree.writeAtomically(folder, "settings.json", "strict")

        assertFalse(folder.resolve("settings.json").isSymbolicLink())
        assertEquals("strict", folder.resolve("settings.json").readText())
        assertEquals("keep", owner.resolve("keep").readText())
        assertEquals(listOf("settings.json"), folder.listDirectoryEntries().map { it.fileName.toString() })
    }

    @Test
    fun `a read through a link gives nothing, a regular file its text`() {
        val folder = root.resolve("gemini").createDirectories()
        Files.createSymbolicLink(folder.resolve("record.json"), owner.resolve("keep"))
        folder.resolve("pid").writeText("42")

        assertNull(SafeTree.read(folder.resolve("record.json")))
        assertEquals("42", SafeTree.read(folder.resolve("pid")))
        assertNull(SafeTree.read(folder.resolve("missing")))
    }

    @Test
    fun `a tree holding a link is removed with the link, never what it points to`() {
        val folder = root.resolve("gemini/inner").createDirectories()
        Files.createSymbolicLink(folder.resolve("planted"), owner)

        assertNull(SafeTree.deleteTree(root.resolve("gemini"), "remove"))

        assertFalse(root.resolve("gemini").exists())
        assertEquals("keep", owner.resolve("keep").readText())
    }

    @Test
    fun `a link in place of the tree is removed alone and reported`() {
        Files.createSymbolicLink(root.resolve("gemini"), owner)

        val said = SafeTree.deleteTree(root.resolve("gemini"), "remove")

        assertTrue(said.orEmpty().contains("only the link was removed"), "$said")
        assertFalse(Files.exists(root.resolve("gemini"), LinkOption.NOFOLLOW_LINKS))
        assertEquals("keep", owner.resolve("keep").readText())
    }

    @Test
    fun `a removal moves the tree into the quarantine first and leaves nothing behind`() {
        val folder = root.resolve("gemini/inner").createDirectories()
        Files.createSymbolicLink(folder.resolve("planted"), owner)

        assertNull(SafeTree.remove(root.resolve("gemini"), quarantine, "remove"))

        assertFalse(root.resolve("gemini").exists())
        assertEquals(emptyList(), quarantine.listDirectoryEntries())
        assertEquals("keep", owner.resolve("keep").readText())
    }

    @Test
    fun `a removal of a link moves and removes the link alone`() {
        Files.createSymbolicLink(root.resolve("gemini"), owner)

        val said = SafeTree.remove(root.resolve("gemini"), quarantine, "remove")

        assertTrue(said.orEmpty().contains("only the link was removed"), "$said")
        assertFalse(Files.exists(root.resolve("gemini"), LinkOption.NOFOLLOW_LINKS))
        assertEquals(listOf("keep"), owner.listDirectoryEntries().map { it.fileName.toString() })
    }

    @Test
    fun `a removal of what is missing does nothing`() {
        assertNull(SafeTree.remove(root.resolve("missing"), quarantine, "remove"))
    }
}
