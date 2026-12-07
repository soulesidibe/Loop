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
     * an immutable entry can be neither renamed nor removed. A failure is ignored, a missing [path] for example; the step
     * after it says why.
     */
    fun clearFlags(path: Path) = run(listOf(CHFLAGS, "-h", "0", path.toString()))

    /**
     * Removes the ACL of [path] itself with `chmod -h -N`, which never follows a link (Loop-300): an entry that denies its
     * own `delete` can be neither renamed nor removed, by its owner either. A failure is ignored: the form that does not
     * follow a link opens the entry first, which a folder that denies `list` refuses, but such a folder can still be
     * renamed, and [loosen] clears it once it is moved aside.
     */
    fun clearAcl(path: Path) = run(listOf(CHMOD, "-h", "-N", path.toString()))

    /**
     * Clears the file flags and ACLs of [tree] and of what it holds, and opens its folders to their owner, so it can be
     * deleted (Loop-300): an agent can make the folders of a tree it renamed in unreadable, or an entry immutable or
     * denying its own deletion, and renamed the tree in, which an ACL that denies `delete` on its top would refuse. [tree]
     * is a tree no process of any profile can write any more, moved aside. A walk, a level of folders at a time: each
     * folder's flags and ACL cleared and its mode opened, by path, then its entries listed; then the flags and ACLs of
     * every other entry, by path for a file and with `-h` for a link, so a link is never followed. By path, since the
     * forms that do not follow a link open the entry first, which a folder of mode 000 or one that denies `list`
     * refuses; each by path only after a check that does not follow a link, two steps, safe only because no process can
     * write in [tree] any more, as for `SafeTree.deleteTree`. The modes are set in Kotlin, since the `chmod -R -P` of GNU
     * coreutils before 9.5 refuses `-P`; `chflags` and `chmod -N` exist only on macOS, and elsewhere their failure is
     * ignored, as is any other. The commands take [BATCH] paths each, so a large tree costs few processes.
     */
    fun loosen(tree: Path) {
        val others = mutableListOf<Path>()
        val links = mutableListOf<Path>()
        var level = listOf(tree)
        while (level.isNotEmpty()) {
            val (folders, rest) = level.partition { Files.isDirectory(it, NOFOLLOW) }
            rest.forEach { if (Files.isSymbolicLink(it)) links.add(it) else others.add(it) }
            runEach(listOf(CHFLAGS, "0"), folders)
            runEach(listOf(CHMOD, "-N"), folders)
            folders.forEach { folder ->
                runCatching { Files.setPosixFilePermissions(folder, Files.getPosixFilePermissions(folder, NOFOLLOW) + OWNER_ALL) }
            }
            level = folders.flatMap(::entries)
        }
        runEach(listOf(CHFLAGS, "0"), others)
        runEach(listOf(CHMOD, "-N"), others)
        runEach(listOf(CHFLAGS, "-h", "0"), links)
        runEach(listOf(CHMOD, "-h", "-N"), links)
    }

    /** What [folder] holds, nothing when it cannot be listed. */
    private fun entries(folder: Path): List<Path> =
        runCatching { Files.newDirectoryStream(folder).use { it.toList() } }.getOrDefault(emptyList())

    /** Runs [command] on [paths], [BATCH] at a time, each run's outcome ignored. */
    private fun runEach(
        command: List<String>,
        paths: List<Path>,
    ) = paths.chunked(BATCH).forEach { batch -> run(command + batch.map { it.toString() }) }

    /** Runs [command] with its output dropped, at most [COMMAND_SECONDS] seconds; its outcome is ignored. */
    private fun run(command: List<String>) {
        runCatching {
            val process =
                ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectInput(ProcessBuilder.Redirect.from(java.io.File("/dev/null")))
                    .start()
            if (!process.waitFor(COMMAND_SECONDS, TimeUnit.SECONDS)) process.destroyForcibly()
        }
    }

    private const val CHFLAGS = "/usr/bin/chflags"
    private const val CHMOD = "/bin/chmod"
    private const val BATCH = 200
    private const val COMMAND_SECONDS = 30L

    /** Deletes [path] and what it holds, nothing to do when it is not there; a link is deleted itself, never followed. */
    @OptIn(ExperimentalPathApi::class)
    fun deleteTree(path: Path) {
        if (Files.exists(path, NOFOLLOW)) path.deleteRecursively()
    }
}
