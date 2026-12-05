package loop.runner.process

import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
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

    @Test
    fun `a removal walks the tree only once moved aside, so a swap at the old path after the move reaches nothing`() {
        val folder = root.resolve("temp/child").createDirectories()
        folder.resolve("own").writeText("own")
        var movedTo: Path? = null

        val said =
            SafeTree.remove(root.resolve("temp"), quarantine, "remove", movedPrefix = "loop-gone-") { moved ->
                movedTo = moved
                // A process left running makes the old path again, its child a link to the owner's folder.
                root.resolve("temp").createDirectories()
                Files.createSymbolicLink(root.resolve("temp/child"), owner)
            }

        assertNull(said)
        val moved = movedTo ?: error("nothing was moved")
        assertTrue(moved.fileName.toString().startsWith("loop-gone-"), "$moved")
        assertFalse(Files.exists(moved, LinkOption.NOFOLLOW_LINKS))
        assertEquals(listOf("keep"), owner.listDirectoryEntries().map { it.fileName.toString() })
        assertEquals("keep", owner.resolve("keep").readText())
    }

    /**
     * m5-22b, the review of PR #250: [SafeTree.deleteTree] walks by path on the JDK 21 of macOS, so it is only for a
     * folder no sandboxed process can write. Every caller in the main sources is listed here with why; a new one fails
     * this test until it is either routed through [SafeTree.remove] or added here with its reason.
     */
    @Test
    fun `every caller of the walk by path removes a folder no sandboxed process can write`() {
        val allowed =
            mapOf(
                // A tree a removal moved aside into the agy root, which no profile names; Loop's own staging folder there.
                "plugins/runner-acp/src/main/kotlin/loop/runner/acp/AgyIsolationDir.kt" to 2,
                // agy's default gemini dir in its agent home, config every profile reads only; what a removal moved aside
                // into the agent home's root, which no profile but the keychain setup writes.
                "plugins/runner-acp/src/main/kotlin/loop/runner/acp/AgyAgentHome.kt" to 2,
            )
        val repo = generateSequence(Path.of("").toAbsolutePath()) { it.parent }.first { it.resolve("settings.gradle.kts").exists() }
        val sources = mutableListOf<Path>()
        Files.walkFileTree(
            repo,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult =
                    if (dir != repo && dir.fileName.toString() in SKIPPED) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE

                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (file.toString().endsWith(".kt") && "/src/main/" in file.toString()) sources.add(file)
                    return FileVisitResult.CONTINUE
                }
            },
        )
        val found =
            sources
                .associate { file ->
                    repo.relativize(file).toString() to Regex("""SafeTree\s*\.\s*deleteTree\(""").findAll(file.readText()).count()
                }.filterValues { it > 0 }

        assertEquals(allowed, found)
    }

    private companion object {
        /** The folders the scan of the main sources skips: build output, git's, Gradle's and the scratch folder. */
        val SKIPPED = setOf("build", ".git", ".gradle", ".scratch", ".kotlin", "node_modules")
    }
}
