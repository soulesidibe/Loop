package loop.core.verify

import loop.core.workspace.WorkspaceHold
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * The result file of a runner without tools (m2-15, PLAN section 7): `.loop/result.json` in the workspace.
 * Loop takes it once: it reads the text, then deletes the file, so a later turn never submits it again.
 */
object ResultFile {
    const val PATH = ".loop/result.json"

    /** The folder of the result file in the workspace. */
    private const val FOLDER = ".loop"

    /** The largest result file Loop reads; a result is a few hundred bytes. */
    const val MAX_BYTES = 1L shl 20

    /**
     * Takes the result file of [workspace]: null when there is none, else its text, or a failure whose message
     * says why it cannot be read (a symlink, not a regular file, larger than [MAX_BYTES]). The file is deleted in
     * every case it exists, never through a symlink; a failed delete is a failure too, so a file Loop cannot take
     * once is never taken twice in silence. A `.loop` folder that is a link is a failure too, nothing read or deleted
     * through it (m5-23): a sandboxed process can make it a link to a folder of the owner's. With [hold], under a
     * sandbox, the file is taken from the workspace held aside ([WorkspaceHold]), so no process swaps `.loop` for a link
     * between the check and the read or the delete; a workspace that cannot be held is a thrown failure.
     */
    fun take(
        workspace: Path,
        hold: Boolean = false,
    ): Result<String>? = if (hold) WorkspaceHold.hold(workspace, ::takeIn) else takeIn(workspace)

    private fun takeIn(workspace: Path): Result<String>? {
        if (linkedFolder(workspace)) return Result.failure(SubmittedResult.Invalid("$FOLDER is a symlink"))
        val file = workspace.resolve(PATH)
        val attributes =
            try {
                Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (e: NoSuchFileException) {
                return null
            }
        val read =
            when {
                attributes.isSymbolicLink -> Result.failure(SubmittedResult.Invalid("$PATH is a symlink"))
                !attributes.isRegularFile -> Result.failure(SubmittedResult.Invalid("$PATH is not a regular file"))
                attributes.size() > MAX_BYTES -> Result.failure(SubmittedResult.Invalid("$PATH is larger than 1 MiB"))
                else -> runCatching { readBounded(file) }
            }
        return try {
            if (!attributes.isDirectory) Files.deleteIfExists(file)
            read
        } catch (e: Exception) {
            Result.failure(SubmittedResult.Invalid("cannot remove $PATH: ${e.message ?: e::class.simpleName}"))
        }
    }

    /**
     * Removes a result file left in [workspace] by an earlier turn, never through a symlink, without reading it:
     * true when one was removed, false when there is none or the path is a folder, which [take] reports as invalid.
     * A failed delete throws. A `.loop` folder that is a link is left too, nothing deleted through it (m5-23). With
     * [hold], as for [take], the file is removed from the workspace held aside.
     */
    fun discard(
        workspace: Path,
        hold: Boolean = false,
    ): Boolean = if (hold) WorkspaceHold.hold(workspace, ::discardIn) else discardIn(workspace)

    private fun discardIn(workspace: Path): Boolean {
        if (linkedFolder(workspace)) return false
        val file = workspace.resolve(PATH)
        val attributes =
            try {
                Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (e: NoSuchFileException) {
                return false
            }
        if (attributes.isDirectory) return false
        return Files.deleteIfExists(file)
    }

    /** Whether the `.loop` folder of [workspace] is a link, never followed. */
    private fun linkedFolder(workspace: Path): Boolean = Files.isSymbolicLink(workspace.resolve(FOLDER))

    private fun readBounded(file: Path): String {
        val bytes =
            Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS).use { input ->
                input.readNBytes((MAX_BYTES + 1).toInt())
            }
        if (bytes.size > MAX_BYTES) throw SubmittedResult.Invalid("$PATH is larger than 1 MiB")
        return bytes.toString(Charsets.UTF_8)
    }
}
