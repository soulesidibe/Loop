package loop.core.workspace

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createDirectory
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** m5-23: a workspace held aside while Loop acts on it host side, then put back. */
class WorkspaceHoldTest {
    private val root: Path = createTempDirectory("loop-hold").toRealPath()
    private val workspace: Path = root.resolve("Loop-1").createDirectory().also { it.resolve("a.txt").writeText("work\n") }

    @Test
    fun `the act runs on the workspace under its held name, and the workspace is back after it`() {
        val seen =
            WorkspaceHold.hold(workspace) { held ->
                assertFalse(workspace.exists(), "the workspace's path is empty while it is held")
                assertEquals(root.resolve(".loop-held-Loop-1"), held)
                held.resolve("a.txt").readText()
            }

        assertEquals("work\n", seen)
        assertEquals("work\n", workspace.resolve("a.txt").readText())
        assertFalse(WorkspaceHold.heldPath(workspace).exists())
    }

    @Test
    fun `a failing act still puts the workspace back, and its failure is the one thrown`() {
        val failure = assertFailsWith<IllegalStateException> { WorkspaceHold.hold(workspace) { error("the act failed") } }

        assertEquals("the act failed", failure.message)
        assertTrue(Files.isDirectory(workspace, LinkOption.NOFOLLOW_LINKS))
        assertFalse(WorkspaceHold.heldPath(workspace).exists())
    }

    @Test
    fun `a workspace that is a link is refused, its target never moved`() {
        val target = root.resolve("other").createDirectory()
        val link = root.resolve("Loop-2").also { it.createSymbolicLinkPointingTo(target) }

        val failure = assertFailsWith<IOException> { WorkspaceHold.hold(link) { fail("acted on a link") } }

        assertContains(failure.message.orEmpty(), "is a link")
        assertTrue(target.exists())
        assertTrue(Files.isSymbolicLink(link))
    }

    @Test
    fun `an earlier hold still there is refused, nothing moved`() {
        WorkspaceHold.heldPath(workspace).createDirectories()

        assertFailsWith<IOException> { WorkspaceHold.hold(workspace) { fail("acted over an earlier hold") } }

        assertEquals("work\n", workspace.resolve("a.txt").readText())
    }

    @Test
    fun `something made at the workspace's path while it is held is never overwritten, the failure names both paths`() {
        val failure =
            assertFailsWith<IOException> {
                WorkspaceHold.hold(workspace) { workspace.createDirectory() }
            }

        assertContains(failure.message.orEmpty(), "move it back by hand")
        assertEquals("work\n", WorkspaceHold.heldPath(workspace).resolve("a.txt").readText(), "the work stays in the held folder")
    }

    @Test
    fun `a hold an earlier Loop left is put back when the workspace is missing, never a link`() {
        val held = WorkspaceHold.heldPath(workspace)
        Files.move(workspace, held)

        assertTrue(WorkspaceHold.recover(workspace))
        assertEquals("work\n", workspace.resolve("a.txt").readText())
        assertFalse(WorkspaceHold.recover(workspace), "nothing more to put back")

        val other = root.resolve("Loop-3")
        WorkspaceHold.heldPath(other).createSymbolicLinkPointingTo(workspace)
        assertFalse(WorkspaceHold.recover(other))
        assertFalse(other.exists())
    }

    private fun fail(message: String): Nothing = throw AssertionError(message)
}
