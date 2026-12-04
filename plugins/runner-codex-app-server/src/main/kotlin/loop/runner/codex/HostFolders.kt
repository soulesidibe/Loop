package loop.runner.codex

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteIfExists
import kotlin.io.path.deleteRecursively
import kotlin.io.path.writeText

/**
 * What Loop does host side, outside any profile, in the folders Codex runs with (m5-21): an issue's folder, its Codex
 * home and its temporary folder, which the agent's profile writes, and the agent home. Nothing here follows a link: an
 * agent can rename a folder it writes and put a link in its place, and Loop, unsandboxed, would then chmod, write or
 * delete the link's target, the owner's `~/.codex` for example. A folder that is a link, or not a folder, is refused
 * before each use with an [IllegalStateException], which fails the start as `sandbox_failed`.
 */
internal object HostFolders {
    private const val FOLDER_MODE = "rwx------"

    /** Makes [folder] when missing, mode 0700. Throws when it is a link or anything but a folder. */
    fun own(folder: Path) {
        if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) {
            runCatching { Files.createDirectory(folder) }.onFailure { if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) throw it }
        }
        check(folder)
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString(FOLDER_MODE))
    }

    /** Throws when [folder] is a link or anything but a folder, missing included. */
    fun check(folder: Path) {
        check(!Files.isSymbolicLink(folder)) { "the Codex folder $folder is a link, which Loop never follows" }
        check(Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) { "the Codex folder $folder is not a folder" }
    }

    /**
     * Writes [text] to [file] through a temporary file beside it and a rename, which replaces a link at [file], never
     * follows it. Its folder is [check]ed first.
     */
    fun replace(
        file: Path,
        text: String,
    ) {
        check(file.parent)
        val temp = Files.createTempFile(file.parent, "${file.fileName}.loop.", ".tmp")
        try {
            temp.writeText(text)
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            temp.deleteIfExists()
        }
    }

    /** Deletes [path] and what it holds, a link itself and never its target, nothing when it is missing. */
    @OptIn(ExperimentalPathApi::class)
    fun delete(path: Path) {
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) path.deleteRecursively()
    }
}
