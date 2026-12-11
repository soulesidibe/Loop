package loop.core.verify

import loop.api.CloneLayout
import loop.core.workflow.WorkflowFile
import loop.core.workflow.WorkspaceGitMode
import java.nio.file.Path

/**
 * bl-253: the clone workspaces of the workflow in effect, for [WorkspaceGit]: the folder that holds them
 * ([workspaceRoot]) and the project folder ([project]), which is never one of them.
 */
data class CloneScope(
    val workspaceRoot: Path,
    val project: Path,
) {
    /**
     * True when [root] is a clone workspace: a folder whose parent is [workspaceRoot], the parents compared as real
     * paths, and whose own path, unresolved, is not [project]. A subfolder of a workspace, such as a nested repository,
     * is not one. bl-254: the folder itself is never resolved here, so a workspace that is a symbolic link to the
     * project is still covered, and [refusal] and [CloneLayout] refuse it instead of letting its git run unpinned.
     */
    fun covers(root: Path): Boolean {
        val dir = root.toAbsolutePath().normalize()
        val parent = dir.parent ?: return false
        if (real(parent) != real(workspaceRoot)) return false
        return dir != project.toAbsolutePath().normalize()
    }

    /** bl-254: why the covered [root] is no clone workspace, it resolves to [project], null when it does not. */
    fun refusal(root: Path): String? {
        val dir = root.toAbsolutePath().normalize()
        return if (real(dir) == real(project)) "the workspace $dir resolves to the project folder ${real(project)}" else null
    }

    companion object {
        /** The scope of [workflow], null when it does not clone (`workspace.git: hooks`). */
        fun of(workflow: WorkflowFile): CloneScope? =
            if (workflow.workspaceGit == WorkspaceGitMode.Clone) {
                CloneScope(workflow.workspaceRoot, workflow.path.toAbsolutePath().parent)
            } else {
                null
            }

        private fun real(path: Path): Path = runCatching { path.toRealPath() }.getOrElse { path.toAbsolutePath().normalize() }
    }
}

/**
 * bl-253: tells [WorkspaceGit] which roots are clone workspaces now. The mode comes from the workflow, never from what
 * a `.git` looks like, so a clone whose `.git` became a file or went missing is still checked, and refused.
 */
fun interface CloneRoots {
    /** The scope in effect, null in `hooks` mode. */
    fun current(): CloneScope?

    companion object {
        /** `hooks` mode: no root is a clone workspace. */
        val NONE: CloneRoots = CloneRoots { null }

        /** Always [scope]. */
        fun of(scope: CloneScope?): CloneRoots = CloneRoots { scope }
    }
}
