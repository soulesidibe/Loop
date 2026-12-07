package loop.runner.process

import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributeView
import java.util.UUID

/**
 * File operations of Loop in a folder an agent can write (Loop-244, m5-22b), which never follow a link. A process the
 * agent left running (a double fork with `setsid` survives the process group's end) can swap a folder for a link
 * between Loop's check and its next step by path, so Loop would then write or delete the owner's files.
 *
 * The JDK 21 Loop runs on has no [SecureDirectoryStream] on macOS, so the steps here do not rely on one:
 * - a removal ([remove]) first moves the tree, in one rename, into a folder no agent can write, where no process of any
 *   profile can change it any more, then deletes it without following a link ([deleteTree]);
 * - a write ([writeAtomically]) makes a new file beside the target without following a link and renames it over the
 *   target, which replaces a link there rather than writing through it. The folder written in must be one the agent
 *   cannot replace, a folder the profile makes read only by its literal path.
 */
object SafeTree {
    /**
     * Removes [dir], first moved into [quarantine], a folder no agent can write on the same volume, under a fresh name
     * starting with [movedPrefix], then deleted there without following a link. Every removal of a folder an agent can
     * write goes through here: a profile names a folder by its path, so once moved no process, one the agent left
     * running included, can write the tree or swap a folder in it for a link. The [movedPrefix] must be a name no profile
     * opens in [quarantine]: in the host's temporary folder one under the `loop` prefix, which every profile denies. A
     * link in place of [dir] is moved and removed alone. [afterMove] runs between the two steps, on the moved tree: for a
     * test, or to open what an agent locked in it before the deletion (Loop-300). Null when done, else why not, after
     * [prefix].
     */
    fun remove(
        dir: Path,
        quarantine: Path,
        prefix: String,
        movedPrefix: String = QUARANTINE_PREFIX,
        afterMove: (Path) -> Unit = {},
    ): String? {
        val moved = quarantine.resolve("$movedPrefix${UUID.randomUUID().toString().take(DIGITS)}")
        try {
            if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return null
            Files.createDirectories(quarantine)
            Files.move(dir, moved, StandardCopyOption.ATOMIC_MOVE)
            afterMove(moved)
        } catch (ignored: NoSuchFileException) {
            return null
        } catch (e: AtomicMoveNotSupportedException) {
            return "$prefix: it cannot be moved aside in one step: ${e.message}"
        } catch (e: IOException) {
            return "$prefix: ${e.message}"
        }
        return deleteTree(moved, prefix)
    }

    /**
     * Removes [dir] and what it holds without following a link, through a [SecureDirectoryStream] where the platform has
     * one, else by a walk by path. The JDK 21 of the toolchain has none on macOS, and a walk by path follows a folder a
     * process swapped for a link after the walk listed it, so this is only for a folder no sandboxed process can write:
     * a tree [remove] moved aside, Loop's own staging folder, a config folder every profile reads only. Every other
     * removal goes through [remove], and `SafeTreeTest` fails on a new caller. A link in place of [dir] is removed alone
     * and reported. Null when done, else why not, after [prefix].
     */
    fun deleteTree(
        dir: Path,
        prefix: String,
    ): String? {
        val absolute = dir.toAbsolutePath()
        return try {
            if (!Files.exists(absolute, LinkOption.NOFOLLOW_LINKS)) return null
            if (Files.isSymbolicLink(absolute)) {
                Files.deleteIfExists(absolute)
                return "$prefix: it is a link, only the link was removed"
            }
            val parent = absolute.parent ?: return "$prefix: it has no parent folder"
            Files.newDirectoryStream(parent).use { stream ->
                if (stream is SecureDirectoryStream<Path>) {
                    deleteEntry(stream, absolute.fileName)
                } else {
                    Files.walk(absolute).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
                }
            }
            null
        } catch (ignored: NoSuchFileException) {
            null
        } catch (e: IOException) {
            "$prefix: ${e.message}"
        } catch (e: UncheckedIOException) {
            if (e.cause is NoSuchFileException) null else "$prefix: ${e.cause?.message ?: e.message}"
        } catch (e: StackOverflowError) {
            "$prefix: its folders are nested too deep"
        }
    }

    /**
     * Writes [text] to [name] in [dir] through a new file beside it, made without following a link, and a rename over
     * [name] in one step, which replaces a link there rather than writing through it, so a reader never sees half of it.
     * [dir] must be a folder the agent cannot replace. Throws an [IOException] when it cannot, a folder in place of
     * [name] for example.
     */
    fun writeAtomically(
        dir: Path,
        name: String,
        text: String,
    ) {
        val file = dir.resolve(name)
        val temp = dir.resolve("$name.${UUID.randomUUID().toString().take(DIGITS)}")
        try {
            Files.write(
                temp,
                text.toByteArray(Charsets.UTF_8),
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS,
            )
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    /** The text of the regular file [file], never through a link at its last name; null when it is missing or not one. */
    fun read(file: Path): String? =
        try {
            Files.newByteChannel(file, setOf(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)).use { channel ->
                java.nio.channels.Channels
                    .newInputStream(channel)
                    .readAllBytes()
                    .decodeToString()
            }
        } catch (ignored: IOException) {
            null
        }

    /** The prefix of a tree [remove] moved aside, which a sweep of its folder removes. */
    const val QUARANTINE_PREFIX = ".loop-removed-"

    /** Removes [name] of [parent], a folder with what it holds, never following a link. Nothing to do when it is missing. */
    private fun deleteEntry(
        parent: SecureDirectoryStream<Path>,
        name: Path,
    ) {
        val attributes =
            try {
                parent.getFileAttributeView(name, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS).readAttributes()
            } catch (ignored: NoSuchFileException) {
                return
            }
        if (attributes.isDirectory) {
            parent.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS).use { folder ->
                folder.map { it.fileName }.toList().forEach { deleteEntry(folder, it) }
            }
            parent.deleteDirectory(name)
        } else {
            parent.deleteFile(name)
        }
    }

    private const val DIGITS = 8
}
