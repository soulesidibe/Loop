package loop.core.verify

import loop.api.SandboxCommand
import java.io.IOException
import java.nio.file.Path

/**
 * The sandbox of the git Loop runs for itself in a workspace (Loop-302): the workflow's sandbox provider, with the git
 * profile ([loop.core.sandbox.Profiles.git]). A filter, a `process` filter or a merge driver the clone's config names
 * then runs in that profile, never as the operator with open network.
 */
interface GitSandbox {
    /** The kind of the provider, `seatbelt` for example. */
    val kind: String

    /**
     * The workspace [root] is, or is inside, a workspace of the workspace root or a `loop replay` site, given as the
     * enclosing workspace, the folder the profile makes writable. Null when git in [root] stays host side: the project,
     * Loop's temporary repositories, any folder outside a workspace.
     */
    fun enclosing(root: Path): Path?

    /**
     * What to start in place of [command] so that it runs in the git profile of [workspace]. Throws when the profile
     * cannot be built or the provider refuses the wrap: the caller then runs no git.
     */
    fun wrap(
        command: SandboxCommand,
        workspace: Path,
    ): GitWrap
}

/** A git command a [GitSandbox] wrapped, for one process. */
interface GitWrap {
    /** The argv to start. */
    val argv: List<String>

    /** The environment to start it with, nothing inherited. */
    val environment: Map<String, String>

    /**
     * The process ended. With [readDenials], what the sandbox denied it is read and recorded: after a non zero exit, and
     * after a command that writes the work tree, a restore or a merge. A read command that exits 0 reads none (Loop-302).
     * Never throws.
     */
    fun ended(readDenials: Boolean)

    /** Frees what the wrap holds, its temporary folder and the provider's reader. Called once, whatever happened. Never throws. */
    fun close()
}

/**
 * The sandbox of Loop's git in effect, read at each git call (Loop-302), as [CloneRoots] is: a reload of the workflow from
 * `kind: none` to a sandbox kind, and back, changes how the next git starts. Null under `kind: none` or with no
 * `sandbox:` block, where every git starts as before. A failure is a sandbox that cannot be had: every git in a
 * workspace then fails, never runs host side.
 */
fun interface GitSandboxes {
    fun current(): Result<GitSandbox>?

    companion object {
        /** No sandbox: every git starts host side. */
        val NONE: GitSandboxes = GitSandboxes { null }

        /** Always [sandbox]. */
        fun of(sandbox: GitSandbox?): GitSandboxes = GitSandboxes { sandbox?.let { Result.success(it) } }
    }
}

/**
 * The one start of every git process Loop runs for itself in a workspace (Loop-302): [WorkspaceGit] and the git of the
 * in process checks ([CoreChecks]) both go through it. Under [sandboxes], a git whose root is, or is inside, a workspace
 * is wrapped in the git profile; any other git starts as before.
 *
 * A sandbox failure is never read as git's answer: a sandbox that cannot be had, a profile that cannot be built, a wrap
 * the provider refuses ([wrap]) and an exit of 65 or 71 with a `sandbox-exec:` line on stderr ([check]) each fail the
 * call with an [IOException]. Nothing then runs host side.
 */
class GitStart(
    private val sandboxes: GitSandboxes = GitSandboxes.NONE,
) {
    /**
     * Wraps [builder], the start of git with `-C` [root], in place: its command and its environment become the wrap's.
     * Its folder becomes [root], the folder the sandbox was told. Returns the wrap, or null when git in [root] stays host
     * side and [builder] is left as it is.
     */
    fun wrap(
        builder: ProcessBuilder,
        root: Path,
    ): GitWrap? {
        val current = sandboxes.current() ?: return null
        val sandbox = current.getOrElse { throw IOException("the sandbox of Loop's git cannot be had: ${it.message ?: it}", it) }
        val workspace =
            try {
                sandbox.enclosing(root)
            } catch (e: Exception) {
                throw IOException("cannot tell whether $root is in a workspace: ${e.message ?: e}", e)
            } ?: return null
        val command = SandboxCommand(builder.command().toList(), root, builder.environment().toMap())
        val wrapped =
            try {
                sandbox.wrap(command, workspace)
            } catch (e: Exception) {
                throw IOException("the ${sandbox.kind} sandbox cannot wrap Loop's git in $workspace: ${e.message ?: e}", e)
            }
        builder.command(wrapped.argv)
        builder.directory(root.toFile())
        builder.environment().clear()
        builder.environment().putAll(wrapped.environment)
        return wrapped
    }

    companion object {
        /** The exits of `sandbox-exec` when it cannot read or parse the profile, 65, or cannot exec the command, 71. */
        val SANDBOX_EXITS: Set<Int> = setOf(65, 71)

        /** The start of the line `sandbox-exec` prints on stderr when it fails. */
        const val SANDBOX_LINE = "sandbox-exec:"

        /** The git commands that write the work tree, after which the denials are read whatever the exit. */
        private val WRITES = setOf("merge", "restore", "reset", "checkout", "worktree", "clone", "read-tree")

        private const val SPARSE_CHECKOUT = "sparse-checkout"
        private const val SPARSE_LIST = "list"

        /**
         * Fails with an [IOException] when git, wrapped, exited [code] with [stderr] the way the wrapper fails, not git:
         * 65 or 71 with a `sandbox-exec:` line. Git uses neither code.
         */
        fun check(
            code: Int,
            stderr: String,
        ) {
            if (code !in SANDBOX_EXITS) return
            val line = stderr.lineSequence().map { it.trim() }.firstOrNull { it.startsWith(SANDBOX_LINE) } ?: return
            throw IOException("the sandbox could not run Loop's git, exit $code: ${line.take(LINE_MAX)}")
        }

        /**
         * Whether the denials of a git that ran [args] and exited [code] are read: a non zero exit, or a write.
         * Loop-304: `sparse-checkout` counts as a write for every subcommand except `list`, so a denial on
         * `sparse-checkout set` that exits 0 is recorded without paying a denial read on every read only `list`.
         */
        fun readsDenials(
            args: List<String>,
            code: Int,
        ): Boolean = code != 0 || args.any { it in WRITES } || isSparseCheckoutWrite(args)

        private fun isSparseCheckoutWrite(args: List<String>): Boolean {
            val index = args.indexOf(SPARSE_CHECKOUT)
            if (index < 0) return false
            val subcommand = args.drop(index + 1).firstOrNull { !it.startsWith("-") }
            return subcommand != SPARSE_LIST
        }

        private const val LINE_MAX = 300
    }
}
