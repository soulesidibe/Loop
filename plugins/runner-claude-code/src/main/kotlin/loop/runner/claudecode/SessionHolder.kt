package loop.runner.claudecode

import java.nio.ByteBuffer
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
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
 * working folder included, can open nothing new there. A file it opened before the claim stays open, so it can still
 * write that file, which moved with the folder: Loop removes or remakes every name it reads as config, and the profile
 * of each start makes the session's folders themselves unreplaceable (Loop-252). The holder itself is named by no
 * profile: under the `loop` prefix of the user temporary folder for an issue, which every profile denies, or in the
 * reviewer's settings folder.
 *
 * Each session folder is named by the time it was claimed and a random part, `<millis>-<16 hex digits>`; the latest is
 * the session, kept across the starts of the issue for `--resume`. The holder may also keep Loop's record of the issue's
 * workspace ([record]), which no profile writes, so the holder goes once the workspace does. Any other entry is what a
 * running process made at the path its profile names, or a step that did not end, and is renamed out of reach, then
 * deleted.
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
        entries.filter { it != latest?.first && it != RECORD }.forEach { discard(folder.resolve(it)) }
        return next
    }

    /**
     * Records [workspace] in the holder, through a temporary file and a rename, both in the holder, which no profile
     * writes (Loop-252): an issue's holder goes once its workspace does ([recorded]).
     */
    fun record(workspace: Path) {
        val temp = folder.resolve("$RECORD.loop.${random()}.tmp")
        try {
            Files
                .newByteChannel(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
                .use { it.write(ByteBuffer.wrap((workspace.toAbsolutePath().normalize().toString() + "\n").toByteArray(Charsets.UTF_8))) }
            Files.move(temp, folder.resolve(RECORD), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    /** The workspace [record] wrote, null when there is none, or it is a link, empty or unreadable. */
    fun recorded(): Path? =
        runCatching {
            Files.newByteChannel(folder.resolve(RECORD), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
                val buffer = ByteBuffer.allocate(RECORD_BYTES)
                var read = 0
                while (read >= 0 && buffer.hasRemaining()) read = channel.read(buffer)
                String(buffer.array(), 0, buffer.position(), Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }?.let { Path.of(it) }
            }
        }.getOrNull()

    /**
     * Moves every session of the holder out of reach, then deletes it, a link never followed: the review's, once it
     * ended (Loop-252), since a process the reviewer left running can still write the session's path. Nothing to do when
     * the holder is missing; throws when it is not a folder of its own.
     */
    fun discardAll() {
        if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) return
        check(Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) { "the session holder $folder is not a folder of its own" }
        folder.listDirectoryEntries().forEach(::discard)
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

        /** Loop's record of the issue's workspace in the holder. */
        const val RECORD = "workspace"

        /** The most a record holds: a path. */
        const val RECORD_BYTES = 64 * 1024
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
