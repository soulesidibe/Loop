package loop.runner.claudecode

import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import kotlin.io.path.listDirectoryEntries

/**
 * The folder that holds the session folder of one issue or review, and the move that puts a session out of every
 * sandboxed process's reach before Loop acts on it host side (Loop-246).
 *
 * A session folder is the temporary folder of its Claude Code process, so the agent's profile writes it, and a process
 * the agent left running (a double fork and `setsid` leave both the process group and the descendants Loop kills) keeps
 * that profile. Loop's check of a folder with `NOFOLLOW_LINKS` followed by a write, chmod or delete by path then races
 * it: it can swap the folder for a link to the owner's files in between (the m5-21 recheck won that race 9 times in 20
 * real trials). Java on macOS with JDK 21 has no `SecureDirectoryStream`, so Loop cannot act through a handle. It moves
 * the folder instead: [claim] renames the session folder to a fresh name, and a profile names the session folder by the
 * path it had when its process started. A rename moves a link itself, never what it points to, and Seatbelt checks a
 * write against the path a file has when it is written, so once renamed, a process left inside the old path, by its
 * working folder included, writes nothing there. The holder itself is named by no profile: under the `loop` prefix of
 * the user temporary folder for an issue, which every profile denies, or in the reviewer's settings folder.
 *
 * Each session folder is named by the time it was claimed and a random part, `<millis>-<16 hex digits>`; the latest is
 * the session, kept across the starts of the issue for `--resume`. Any other entry is what a running process made at
 * the path its profile names, or a step that did not end, and is renamed out of reach, then deleted.
 */
class SessionHolder(
    folder: Path,
) {
    /** The holder, absolute. */
    val folder: Path = folder.toAbsolutePath().normalize()

    /**
     * Moves the latest session folder of the holder, or a new one, to a fresh name and gives it, a folder of its own,
     * mode 0700, holding what it held; anything else in the holder is deleted, a link never followed. Throws when the
     * holder is not a folder of its own, a link for example.
     */
    fun claim(): Path {
        try {
            Files.createDirectory(folder)
        } catch (_: FileAlreadyExistsException) {
            // Kept across the starts of the issue.
        }
        check(Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) { "the session holder $folder is not a folder of its own" }
        AgentFolders.chmod(folder, AgentFolders.FOLDER_MODE)
        val entries = folder.listDirectoryEntries().map { it.fileName.toString() }
        val latest = entries.mapNotNull { name -> stampOf(name)?.let { name to it } }.maxWithOrNull(compareBy({ it.second }, { it.first }))
        val next = folder.resolve("${maxOf(System.currentTimeMillis(), (latest?.second ?: 0) + 1)}-${random()}")
        latest?.let { move(folder.resolve(it.first), next) }
        AgentFolders.own(next)
        entries.filter { it != latest?.first }.forEach { discard(folder.resolve(it)) }
        return next
    }

    /** Renames [entry] to a name no profile names, then deletes it. */
    private fun discard(entry: Path) {
        val gone = folder.resolve("$GONE${random()}")
        if (move(entry, gone)) AgentFolders.deleteTree(gone)
    }

    /** Renames [from] to [to], a link itself; false when [from] is gone, as a running process may have moved it. */
    private fun move(
        from: Path,
        to: Path,
    ): Boolean =
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE)
            true
        } catch (_: NoSuchFileException) {
            false
        }

    private fun random(): String {
        val bytes = ByteArray(RANDOM_BYTES).also(SECURE::nextBytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val RANDOM_BYTES = 8
        const val GONE = "gone-"
        val SECURE = SecureRandom()
        val NAME = Regex("""(\d{1,18})-[0-9a-f]{16}""")

        /** The claim time of a session folder's [name], null for any other name. */
        fun stampOf(name: String): Long? =
            NAME
                .matchEntire(name)
                ?.groupValues
                ?.get(1)
                ?.toLong()
    }
}
