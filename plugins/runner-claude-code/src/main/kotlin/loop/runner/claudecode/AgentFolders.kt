package loop.runner.claudecode

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/**
 * Host side steps on a folder a sandboxed process can write (Loop-244, Loop-246): a link is never followed. Each step
 * is a call that does not follow a link at its last name: `unlink`, `mkdir`, and a chmod through an `O_NOFOLLOW` open,
 * so a link swapped in at that name fails the step instead of reaching what it points to. A name above it is still
 * followed, and [deleteTree] checks then acts, so on a folder a running process can write they are safe only once the
 * folder is out of that process's reach ([SessionHolder.claim]).
 */
internal object AgentFolders {
    private val NOFOLLOW = LinkOption.NOFOLLOW_LINKS

    /** Mode 0700, owner only. */
    const val FOLDER_MODE = "rwx------"

    /** [folder] as a folder of its own, mode 0700: a link or a file in its place deleted, never followed, a missing one made. */
    fun own(folder: Path) {
        if (Files.exists(folder, NOFOLLOW) && !Files.isDirectory(folder, NOFOLLOW)) Files.delete(folder)
        if (!Files.isDirectory(folder, NOFOLLOW)) Files.createDirectory(folder)
        chmod(folder, FOLDER_MODE)
    }

    /** Sets the mode of [path] itself, failing when it is a link. */
    fun chmod(
        path: Path,
        mode: String,
    ) {
        Files.getFileAttributeView(path, PosixFileAttributeView::class.java, NOFOLLOW).setPermissions(PosixFilePermissions.fromString(mode))
    }

    /** Deletes [path] and what it holds, nothing to do when it is not there; a link is deleted itself, never followed. */
    @OptIn(ExperimentalPathApi::class)
    fun deleteTree(path: Path) {
        if (Files.exists(path, NOFOLLOW)) path.deleteRecursively()
    }
}
