package loop.runner.codex

import java.nio.ByteBuffer
import java.nio.file.FileSystemException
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
     * Makes [link] a link to [target], race free: the link is made under a fresh name in [staging], a folder no profile
     * writes (Loop's own, [CodexSandbox.Folder.loop]), then renamed over [link], which replaces a file or a link there in
     * one step, so a process that recreates [link] between two steps of Loop's never fails the start. A folder at [link]
     * cannot be replaced by a rename: it is [delete]d, and the rename tried again, [LINK_TRIES] times at most. [beforeRename]
     * runs between the two steps, for a test only.
     */
    fun link(
        link: Path,
        target: Path,
        staging: Path,
        beforeRename: () -> Unit = {},
    ) {
        check(link.parent)
        check(staging)
        val staged = staging.resolve("${link.fileName}.loop.${UUID.randomUUID()}.link")
        try {
            Files.createSymbolicLink(staged, target)
            beforeRename()
            var tries = 0
            while (true) {
                try {
                    Files.move(staged, link, StandardCopyOption.ATOMIC_MOVE)
                    return
                } catch (e: FileSystemException) {
                    if (++tries >= LINK_TRIES || !Files.isDirectory(link, LinkOption.NOFOLLOW_LINKS)) throw e
                    delete(link, staging)
                }
            }
        } finally {
            staged.deleteIfExists()
        }
    }

    /**
     * Deletes [path] and what it holds, a link itself and never its target, nothing when it is missing. A file or a link
     * is unlinked. A folder is first renamed to a fresh `loop-gone-` name in [staging], a folder no profile writes and
     * no profile names: Loop's own folder, or the temporary root, whose `loop` entries every profile denies. A rename
     * moves a link itself, never what it points to, and a profile names a folder by its path, so once moved no process,
     * one left running by an earlier attempt included, can write the folder or swap a folder inside it for a link; Loop
     * then deletes it there. The JDK 21 of the toolchain has no `SecureDirectoryStream` on macOS (Loop-246), so the
     * delete itself walks by path, which holds only where nothing can write.
     */
    @OptIn(ExperimentalPathApi::class)
    fun delete(
        path: Path,
        staging: Path,
    ) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(path)
            return
        }
        check(staging)
        val away = staging.resolve("$GONE_PREFIX${UUID.randomUUID()}")
        Files.move(path, away, StandardCopyOption.ATOMIC_MOVE)
        away.deleteRecursively()
    }

    /** How many times [link] renames its link over a folder it deleted, which a process may make again. */
    private const val LINK_TRIES = 3

    /** The name of a folder Loop moved aside to delete it, under the `loop` prefix every profile denies. */
    private const val GONE_PREFIX = "loop-gone-"
}
