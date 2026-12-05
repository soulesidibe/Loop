package loop.core.workspace

import loop.core.sandbox.SandboxConfig
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * A workspace held aside while Loop acts on it host side (m5-23). A process a check or the agent left running, one that
 * escaped its process group, can keep swapping a folder of the workspace for a link between two steps of Loop's, so a
 * check of the path and the act that follows it never see the same tree. Under a sandbox, Loop renames the workspace to
 * its held name beside it in the workspace root ([heldPath]), acts there, then renames it back. The agent's, the
 * reviewer's, the check and the holdout profiles deny the workspace root but the workspace's own path, and pin that path,
 * so while the workspace is held no sandboxed process reads or writes a file of it, and none makes a folder or a link at
 * its path: the tree Loop acts on stays as it was when the hold began. A link already in it is a link Loop sees, never a
 * link that appears after the check.
 *
 * Only under a sandbox kind other than `none`: with `none` nothing denies the held folder, and a process could make a
 * folder at the workspace's path while it is held, so the rename back would fail.
 */
object WorkspaceHold {
    /** The prefix of a held workspace's name. A hold whose held path is taken, by anything, is refused. */
    const val PREFIX = ".loop-held-"

    /**
     * Whether Loop holds a workspace aside under [sandbox], the workflow's: under a kind other than `none`, whose
     * profiles deny the held folder and pin the workspace's path.
     */
    fun appliesTo(sandbox: SandboxConfig?): Boolean = sandbox?.none == false

    /** Where [workspace] sits while it is held: beside it, under its name with [PREFIX]. */
    fun heldPath(workspace: Path): Path = workspace.resolveSibling(PREFIX + workspace.fileName)

    /**
     * Runs [act] on [workspace] held aside, given the held path, then puts the workspace back and returns what [act]
     * returned. Fails with nothing done when the workspace is a link or sits in one ([LinkedWorkspace]), is no folder, or
     * an earlier hold is still there. A failure to put it back is an [IOException] that names both paths, the one of
     * [act] kept as suppressed.
     */
    fun <T> hold(
        workspace: Path,
        act: (Path) -> T,
    ): T {
        val real = LinkedWorkspace.resolve(workspace).getOrElse { throw IOException(it.message, it) }
        if (!Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS)) throw NoSuchFileException(real.toString(), null, "no workspace folder")
        val held = heldPath(real)
        if (Files.exists(held, LinkOption.NOFOLLOW_LINKS)) {
            throw FileAlreadyExistsException(held.toString(), null, "an earlier hold of the workspace $real is still there")
        }
        Files.move(real, held, StandardCopyOption.ATOMIC_MOVE)
        val result =
            try {
                act(held)
            } catch (e: Throwable) {
                runCatching { putBack(held, real) }.exceptionOrNull()?.let(e::addSuppressed)
                throw e
            }
        putBack(held, real)
        return result
    }

    /**
     * Puts back a workspace an earlier hold left aside, a Loop stopped while it held it: true when [workspace] was missing
     * and its held folder, never a link, is moved back to it. False when there is nothing to put back.
     */
    fun recover(workspace: Path): Boolean {
        if (Files.exists(workspace, LinkOption.NOFOLLOW_LINKS)) return false
        val held = heldPath(workspace)
        if (!Files.isDirectory(held, LinkOption.NOFOLLOW_LINKS)) return false
        Files.move(held, workspace, StandardCopyOption.ATOMIC_MOVE)
        return true
    }

    private fun putBack(
        held: Path,
        real: Path,
    ) {
        try {
            // A rename onto an empty folder would replace it: something at the workspace's path is never overwritten.
            if (Files.exists(real, LinkOption.NOFOLLOW_LINKS)) throw FileAlreadyExistsException(real.toString())
            Files.move(held, real, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            throw IOException("cannot put the workspace back from $held to $real, move it back by hand: ${e.message}", e)
        }
    }
}
