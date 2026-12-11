package loop.core.verify

import loop.api.SandboxCommand
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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
     *
     * Loop-303: the wrapped command starts as the leader of a process group of its own ([groupLauncher]), and that whole
     * group is killed as soon as git exits ([Started.started]), or at [Started.close] whether git is still alive or not.
     * A filter's child that git left running is then stopped before the caller acts on the workspace, though git, its
     * parent, ended long before, and lets go of any pipe of git's it held.
     */
    fun wrap(
        builder: ProcessBuilder,
        root: Path,
    ): Started? {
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
        val launcher = groupLauncher
        if (launcher == null) warnOnce(noPerlWarned, "loop: $PERL is missing, a wrapped git and what it starts share Loop's process group")
        // The locale of the wrapped environment may be one macOS lacks: perl then stays quiet, so stderr stays git's.
        val quiet = BADLANG !in wrapped.environment
        val prefix = launcher?.let { it + (if (quiet) "1" else "0") }.orEmpty()
        builder.command(prefix + wrapped.argv)
        builder.directory(root.toFile())
        builder.environment().clear()
        builder.environment().putAll(wrapped.environment)
        if (launcher != null && quiet) builder.environment()[BADLANG] = "0"
        return Started(wrapped, launcher != null)
    }

    /**
     * A git [wrap] started (Loop-303): the sandbox's [GitWrap], and, once [started] is told the process, the process
     * group it leads when [grouped]. [close] stops that group, then frees the wrap.
     */
    class Started internal constructor(
        private val wrap: GitWrap,
        private val grouped: Boolean,
    ) {
        @Volatile
        private var leader: Long? = null

        private val stopping = AtomicBoolean(false)
        private val stopped = CompletableFuture<Unit>()

        /**
         * The wrapped command started as [process], the leader of its group when [grouped]. The group is killed as soon
         * as the leader exits, by a dedicated daemon thread waiting on [Process.waitFor] (independent of the common
         * `ForkJoinPool`): a child that holds git's stdout or stderr then lets go of it, so no caller's read to the end
         * of a pipe waits for it even when the common pool is busy.
         */
        fun started(process: Process) {
            leader = process.pid()
            if (grouped) {
                Thread(
                    {
                        runCatching { process.waitFor() }
                        stopGroup()
                    },
                    "loop-git-group-${process.pid()}",
                ).apply { isDaemon = true }.start()
            }
        }

        /** The process ended: what is left in its group is killed first, then [GitWrap.ended]. */
        fun ended(readDenials: Boolean) {
            stopGroup()
            wrap.ended(readDenials)
        }

        /**
         * Kills every process left in the group of the wrapped command, git or what it started, alive or not, then frees
         * the wrap ([GitWrap.close]). Called once the process ended or was stopped, whatever happened. Never throws.
         */
        fun close() {
            try {
                stopGroup()
            } finally {
                wrap.close()
            }
        }

        /** Kills the group once; a later call, from the leader's exit or from the caller, waits for that kill to end. */
        private fun stopGroup() {
            val pid = leader ?: return
            if (!grouped) return
            if (stopping.compareAndSet(false, true)) {
                try {
                    killGroup(pid)
                } finally {
                    stopped.complete(Unit)
                }
            } else {
                runCatching { stopped.get(KILL_WAIT_SECONDS + 1, TimeUnit.SECONDS) }
            }
        }
    }

    companion object {
        /**
         * Loop-303: the program that starts a wrapped git as the leader of a new process group, then execs it, so every
         * process it starts, a filter and what the filter put in the background, stays in that group unless it leaves it
         * itself. Perl ships with macOS, the one host of a sandbox kind. A failure to make the group or to exec is
         * printed as a `sandbox-exec:` line with the exit 71, so [check] fails the call as a wrapper failure. Its first
         * argument after `--` is `1` when [wrap] set `PERL_BADLANG=0` for perl alone, which it removes before the exec.
         * Null, and no group, where `/usr/bin/perl` is missing.
         */
        private val groupLauncher: List<String>? =
            PERL.takeIf { Files.isExecutable(Path.of(it)) }?.let {
                listOf(
                    it,
                    "-e",
                    "delete \$ENV{$BADLANG} if shift(@ARGV);" +
                        " setpgrp(0, 0) or do { print STDERR \"$SANDBOX_LINE loop cannot make a process group: \$!\\n\"; exit 71 };" +
                        " exec { \$ARGV[0] } @ARGV;" +
                        " print STDERR \"$SANDBOX_LINE loop cannot exec \$ARGV[0]: \$!\\n\"; exit 71",
                    "--",
                )
            }

        private val noPerlWarned = AtomicBoolean(false)
        private val killStartWarned = AtomicBoolean(false)
        private val killWaitWarned = AtomicBoolean(false)

        /** Prints [line] on stderr the first time [flag] is seen unset, never again in this process. */
        private fun warnOnce(
            flag: AtomicBoolean,
            line: String,
        ) {
            if (flag.compareAndSet(false, true)) System.err.println(line)
        }

        /** Sends `SIGKILL` to the process group [leader] leads, through `kill`; a group already empty is nothing to do. */
        private fun killGroup(leader: Long) {
            val kill =
                try {
                    // The leader's pid stays the group's id while any process of the group lives, so no other process gets
                    // it; once the group is empty the kill finds no group, unless the pid went to a new group leader since.
                    ProcessBuilder(KILL, "-KILL", "--", "-$leader")
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start()
                } catch (e: Exception) {
                    warnOnce(killStartWarned, "loop: cannot start $KILL to stop what a wrapped git left: ${e.message ?: e}")
                    return
                }
            runCatching { kill.outputStream.close() }
            if (!kill.waitFor(KILL_WAIT_SECONDS, TimeUnit.SECONDS)) {
                kill.destroyForcibly()
                warnOnce(killWaitWarned, "loop: $KILL did not stop what a wrapped git left within $KILL_WAIT_SECONDS s")
            }
        }

        private const val PERL = "/usr/bin/perl"
        private const val BADLANG = "PERL_BADLANG"
        private const val KILL = "/bin/kill"
        private const val KILL_WAIT_SECONDS = 10L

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
