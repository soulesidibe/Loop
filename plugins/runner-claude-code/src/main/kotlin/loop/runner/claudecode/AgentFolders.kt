package loop.runner.claudecode

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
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
    private val OWNER_ALL = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)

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

    /**
     * Clears the file flags of [path] itself, `uchg` among them, with `chflags -h`, which never follows a link (Loop-300):
     * a profile that writes an entry by its literal path also lets its process set its flags, and an immutable entry can
     * be neither renamed nor removed. A failure is ignored, a missing [path] for example; the step after it says why.
     */
    fun clearFlags(path: Path) = run(CHFLAGS, "-h", "0", path.toString())

    /**
     * Clears the file flags and opens the folders to their owner in [tree], a tree no process of any profile can write any
     * more, moved aside: `chflags -R -P`, which never follows a link, then a walk that sets the mode of each entry that
     * is a folder and not a link. An agent can make the folders of a tree it renamed in unreadable or its files
     * immutable, which would fail their deletion. A failure is ignored. The walk is in Kotlin, since the `chmod -R -P` of
     * GNU coreutils before 9.5 refuses `-P`. It sets a mode by path, after a check that does not follow a link: the view
     * that does not follow one opens the entry for reading first, which a folder of mode 000 refuses. The check and the
     * chmod are two steps, safe only because no process can write in [tree] any more, as for `SafeTree.deleteTree`.
     */
    fun loosen(tree: Path) {
        run(CHFLAGS, "-R", "-P", "0", tree.toString())
        openToOwner(tree)
    }

    /** Adds read, write and search for the owner to [folder] and each folder under it, a link never followed. */
    private fun openToOwner(folder: Path) {
        if (!Files.isDirectory(folder, NOFOLLOW)) return
        runCatching { Files.setPosixFilePermissions(folder, Files.getPosixFilePermissions(folder, NOFOLLOW) + OWNER_ALL) }
        runCatching { Files.newDirectoryStream(folder).use { it.toList() } }.getOrDefault(emptyList()).forEach(::openToOwner)
    }

    /** Runs [command] with its output dropped, at most [COMMAND_SECONDS] seconds; its outcome is ignored. */
    private fun run(vararg command: String) {
        runCatching {
            val process =
                ProcessBuilder(*command)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectInput(ProcessBuilder.Redirect.from(java.io.File("/dev/null")))
                    .start()
            if (!process.waitFor(COMMAND_SECONDS, TimeUnit.SECONDS)) process.destroyForcibly()
        }
    }

    private const val CHFLAGS = "/usr/bin/chflags"
    private const val COMMAND_SECONDS = 30L

    /** Deletes [path] and what it holds, nothing to do when it is not there; a link is deleted itself, never followed. */
    @OptIn(ExperimentalPathApi::class)
    fun deleteTree(path: Path) {
        if (Files.exists(path, NOFOLLOW)) path.deleteRecursively()
    }
}
