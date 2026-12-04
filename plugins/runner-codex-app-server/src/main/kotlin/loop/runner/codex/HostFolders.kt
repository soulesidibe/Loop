package loop.runner.codex

import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteIfExists
import kotlin.io.path.deleteRecursively

/**
 * What Loop does host side, outside any profile, in the folders Codex runs with (m5-21): an issue's folder, its Codex
 * home and its temporary folder, whose content the agent's profile writes, Loop's own folder there, and the agent home.
 * Nothing here follows a link: were a folder replaced by a link, Loop, unsandboxed, would chmod, write or delete the
 * link's target, the owner's `~/.codex` for example. No profile can rename, delete or replace those folders themselves
 * ([CodexSandbox.Folder.nodes]), so a check holds for the rest of the start; a folder that is a link anyway, or not a
 * folder, is refused before each use with an [IllegalStateException], which fails the start as `sandbox_failed`.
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
     * Writes [text] to [file] through a new temporary file in [staging] and a rename, which replaces a link at [file],
     * never follows it. [staging] is a folder no profile writes, Loop's own ([CodexSandbox.Folder.loop]), so no process
     * can put a link in place of the temporary file between its write and its rename; the temporary file is made new,
     * never through a link. Both folders are [check]ed first.
     */
    fun replace(
        file: Path,
        text: String,
        staging: Path = file.parent,
    ) {
        check(file.parent)
        check(staging)
        val temp = staging.resolve("${file.fileName}.loop.${UUID.randomUUID()}.tmp")
        try {
            Files
                .newByteChannel(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
                .use { it.write(ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8))) }
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            temp.deleteIfExists()
        }
    }

    /**
     * Deletes [path] and what it holds, a link itself and never its target, nothing when it is missing: through a
     * directory stream opened without following links, which the JDK has on macOS and Linux.
     */
    @OptIn(ExperimentalPathApi::class)
    fun delete(path: Path) {
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) path.deleteRecursively()
    }
}
