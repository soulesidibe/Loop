package loop.core.workspace

import java.nio.file.Files
import java.nio.file.Path

/**
 * A workspace swapped for a symbolic link (m5-23). A sandboxed agent or check can write its workspace's own entry, so it
 * can move the folder away and leave a link to another folder in its place, the operator's project checkout or another
 * workspace. Every host side step that acts on a workspace after a sandboxed process ran asks [reason] first: a profile
 * built for it, the fingerprint, the tree restore and the uncommitted files read, the git of a core check, the end of a
 * verification and the next attempt's workspace. None of them follows the link to its target.
 */
object LinkedWorkspace {
    /**
     * Why [workspace] cannot be used as it is, null when it can. It is refused when it is a symbolic link, or when its
     * real path is not the one resolved through the real [root], or through its real parent when it is not strictly
     * inside [root] or no root is given: it sits in a link. A workspace that does not exist is no link, null.
     */
    fun reason(
        workspace: Path,
        root: Path? = null,
    ): String? = resolve(workspace, root).exceptionOrNull()?.message

    /**
     * The real path of [workspace], resolved once, or a failure with the [reason] it cannot be used. A caller builds what
     * it does from this value and never resolves the workspace again: a process that swaps the workspace for a link
     * after the check would otherwise move every later read to the link's target.
     */
    fun resolve(
        workspace: Path,
        root: Path? = null,
    ): Result<Path> {
        val absolute = workspace.toAbsolutePath().normalize()
        if (Files.isSymbolicLink(absolute)) {
            return Result.failure(IllegalArgumentException(refusal(absolute, runCatching { Files.readSymbolicLink(absolute) }.getOrNull())))
        }
        val inside = root?.toAbsolutePath()?.normalize()?.takeIf { absolute.startsWith(it) && absolute != it }
        val base = inside ?: absolute.parent ?: return Result.success(real(absolute))
        val expected = real(base).resolve(base.relativize(absolute))
        val actual = real(absolute)
        return if (actual == expected) Result.success(actual) else Result.failure(IllegalArgumentException(refusal(absolute, actual)))
    }

    private fun refusal(
        workspace: Path,
        target: Path?,
    ): String {
        val to = target ?: "a path Loop cannot read"
        return "the workspace $workspace is a link, or sits in one, to $to; remove it so Loop makes the workspace again"
    }

    /** The real path of [path], through its deepest folder that exists, the rest as written. */
    private fun real(path: Path): Path {
        var existing: Path? = path
        while (existing != null && !Files.exists(existing)) existing = existing.parent
        if (existing == null) return path
        return runCatching { existing.toRealPath().resolve(existing.relativize(path)) }.getOrDefault(path)
    }
}
