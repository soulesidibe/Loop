package loop.core.workspace

import loop.api.Sandbox
import loop.api.SandboxProfile
import loop.api.SandboxProvider
import loop.core.audit.ForbiddenFirstSandbox
import loop.core.sandbox.AttemptPaths
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.Profiles
import loop.core.sandbox.SandboxConfig
import loop.core.workflow.WorkflowFile
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/**
 * The sandbox of a workflow's workspace hooks (m5-24, story 153): the [sandbox] its `sandbox.kind` selects, and what
 * builds the hook profile of each run ([Profiles.hook]) from the workflow's `sandbox:` block [config], its [deny] list,
 * the [project] (the folder of `WORKFLOW.md`), its [workspaceRoot], [loopHome] and the [host] paths, read once when first
 * needed. Each hook run gets a temporary folder of its own ([newTemp]), given as `TMPDIR`, in the host's user temporary
 * folder ([HostPaths.userTemp], unless a test names another [tempRoot]): a Loop entry (`loop-hook-p<pid>-*`) every other
 * profile denies, whatever `TMPDIR` Loop itself was given. [ShellHookRunner] wraps only the hooks of [HOOKS] with it.
 */
class HookSandbox(
    sandbox: Sandbox,
    private val config: SandboxConfig,
    private val deny: DenyList,
    private val project: Path,
    private val workspaceRoot: Path,
    private val loopHome: Path,
    private val host: () -> Result<HostPaths>,
    private val tempRoot: Path? = null,
) {
    /** The provider's sandbox, a hook's forbidden denials first ([ForbiddenFirstSandbox]), so the cap never cuts them off. */
    val sandbox: Sandbox = ForbiddenFirstSandbox.of(sandbox, config, deny, loopHome) { host().getOrThrow() }

    private val swept = AtomicBoolean(false)
    private val warnedMissingGit = AtomicBoolean(false)

    /**
     * A new temporary folder for one hook run, mode 0700, named for this Loop's process. The first one swept the folders
     * a Loop that is gone left behind ([sweep]), what it could not delete said on one `loop:` line through [warn]. Throws
     * when the host paths cannot be read or the folder cannot be made.
     */
    fun newTemp(warn: (String) -> Unit = {}): Path {
        val root = tempRoot ?: host().getOrThrow().userTemp
        if (swept.compareAndSet(false, true)) sweep(root, warn)
        return Files.createTempDirectory(root, "$TEMP_PREFIX$PID_MARK${ProcessHandle.current().pid()}-", OWNER_ONLY)
    }

    /** The hook profile of a hook run in [workspace] with the temporary folder [temp], or why it cannot be built. */
    fun profile(
        workspace: Path,
        temp: Path,
    ): Result<SandboxProfile> =
        host().mapCatching { paths ->
            Profiles.hook(config, deny, AttemptPaths(workspace, workspaceRoot, temp, loopHome), paths, project).getOrThrow()
        }

    /**
     * The environment of a hook run in [workspace], [env] with `TMPDIR` [temp] and the rest of [Profiles.environment].
     * On macOS, when `/usr/bin/git` would be selected (Apple's `xcrun` stub, which floods the hook profile with Xcode
     * and LaunchServices `mach-lookup` denials), inserts the real git's `bin` folder (`gitExecPath/../../bin`) just
     * before `/usr/bin` so earlier entries such as Homebrew stay ahead of it (Loop-316). Leaves `PATH` unchanged with
     * no error when [host] fails or [HostPaths.gitExecPath] is empty, logging one `loop:` line through [warn].
     */
    fun environment(
        env: Map<String, String>,
        workspace: Path,
        temp: Path,
        warn: (String) -> Unit = {},
    ): Map<String, String> {
        val base = Profiles.environment(config, env, workspace, temp)
        val currentPath = base[PATH_ENV] ?: return base
        val entries = currentPath.split(File.pathSeparatorChar)
        val usrBinIndex = entries.indexOfFirst { it.trimEnd('/') == USR_BIN }
        if (usrBinIndex < 0 || hasEarlierGit(entries, usrBinIndex)) return base
        val paths =
            host().getOrElse { error ->
                if (warnedMissingGit.compareAndSet(false, true)) {
                    warn("loop: cannot read host git exec path for hook PATH, keeping PATH as is: ${error.message ?: error}")
                }
                return base
            }
        if (paths.gitExecPath.isEmpty()) {
            if (warnedMissingGit.compareAndSet(false, true)) {
                warn("loop: host git exec path is empty, keeping hook PATH as is")
            }
            return base
        }
        val updatedPath = withRealGitBeforeUsrBin(currentPath, paths.gitExecPath) ?: return base
        return base + (PATH_ENV to updatedPath)
    }

    companion object {
        /** The prefix of a hook run's temporary folder. */
        const val TEMP_PREFIX = "loop-hook-"

        /** What follows [TEMP_PREFIX] in a temporary folder's name, before the PID of the Loop that made it. */
        private const val PID_MARK = "p"

        /** What follows [TEMP_PREFIX] in the name of a temporary folder moved out of reach. */
        private const val GONE_MARK = "gone-"

        private const val PATH_ENV = "PATH"
        private const val USR_BIN = "/usr/bin"
        private val USR_BIN_PATH: Path = Path.of(USR_BIN)

        /**
         * Inserts the real git `bin` folder derived from [gitExecPaths] (`<execPath>/../../bin`) just before `/usr/bin`
         * in [path], or returns null when `PATH` needs no change (no `/usr/bin`, an earlier `PATH` entry already holds
         * an executable `git`, or no distinct real git `bin` exists).
         */
        internal fun withRealGitBeforeUsrBin(
            path: String,
            gitExecPaths: List<Path>,
        ): String? {
            val entries = path.split(File.pathSeparatorChar)
            val usrBinIndex = entries.indexOfFirst { it.trimEnd('/') == USR_BIN }
            if (usrBinIndex < 0 || hasEarlierGit(entries, usrBinIndex)) return null
            val realGitBin =
                gitExecPaths.firstNotNullOfOrNull { execPath ->
                    val bin =
                        execPath.parent
                            ?.parent
                            ?.resolve("bin")
                            ?.toAbsolutePath()
                            ?.normalize() ?: return@firstNotNullOfOrNull null
                    bin.takeIf { it != USR_BIN_PATH && isExecutableGit(it.resolve("git")) }
                } ?: return null
            val binText = realGitBin.toString()
            val updated =
                buildList {
                    entries.forEachIndexed { index, entry ->
                        if (index == usrBinIndex) add(binText)
                        if (entry.trimEnd('/') != binText) add(entry)
                    }
                }
            return updated.joinToString(File.pathSeparator).takeIf { it != path }
        }

        private fun hasEarlierGit(
            entries: List<String>,
            usrBinIndex: Int,
        ): Boolean =
            entries.take(usrBinIndex).any { dir ->
                dir.isNotEmpty() && isExecutableGit(runCatching { Path.of(dir, "git") }.getOrNull())
            }

        private fun isExecutableGit(candidate: Path?): Boolean =
            candidate != null && Files.isRegularFile(candidate) && Files.isExecutable(candidate)

        private val OWNER_ONLY = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))

        /**
         * Removes the hook's temporary folder [temp] host side without following a link (Loop-244). A process the hook
         * left running keeps the hook profile, which may write [temp], so a folder first moves out of its reach
         * (Loop-246): a rename to a fresh Loop entry beside it, `loop-hook-gone-*`, which no profile excepts, then a delete
         * that removes a link itself and never what it points to. A link is unlinked. Throws when it cannot.
         */
        fun remove(temp: Path) {
            if (!Files.exists(temp, LinkOption.NOFOLLOW_LINKS)) return
            if (!Files.isDirectory(temp, LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(temp)
                return
            }
            val gone = temp.resolveSibling("$TEMP_PREFIX$GONE_MARK${UUID.randomUUID()}")
            Files.move(temp, gone, StandardCopyOption.ATOMIC_MOVE)
            deleteOutOfReach(gone)
        }

        @OptIn(ExperimentalPathApi::class)
        private fun deleteOutOfReach(gone: Path) {
            if (Files.isDirectory(gone, LinkOption.NOFOLLOW_LINKS)) gone.deleteRecursively() else Files.deleteIfExists(gone)
        }

        /**
         * Deletes what hook runs left in [root] after a crash or a failed removal, and returns it: every folder moved out
         * of reach (`loop-hook-gone-*`), and every temporary folder (`loop-hook-p<pid>-*`) whose Loop, the process of its
         * PID, is gone, through [remove]. A folder of a Loop still running, another run beside this one included, stays,
         * and so does an entry of another name. A PID reused by another process only keeps a folder longer. Never throws:
         * an entry another Loop deletes at the same time is left to it, and what cannot be listed or deleted is left for a
         * later sweep and said on one `loop:` line through [warn].
         */
        fun sweep(
            root: Path,
            warn: (String) -> Unit = {},
        ): List<Path> {
            val entries =
                runCatching { Files.newDirectoryStream(root, "$TEMP_PREFIX*").use { it.toList() } }.getOrElse {
                    warn("loop: cannot list $root to sweep the temporary folders of hooks: ${it.message ?: it}")
                    return emptyList()
                }
            val failed = mutableListOf<String>()
            val deleted =
                entries.filter { entry ->
                    val name = entry.fileName.toString().removePrefix(TEMP_PREFIX)
                    try {
                        when {
                            name.startsWith(GONE_MARK) -> deleteOutOfReach(entry)
                            ownerGone(name) -> remove(entry)
                            else -> return@filter false
                        }
                        true
                    } catch (e: NoSuchFileException) {
                        false
                    } catch (e: Exception) {
                        failed += "${entry.fileName} (${e.message ?: e})"
                        false
                    }
                }
            if (failed.isNotEmpty()) {
                val what = failed.joinToString("; ")
                warn("loop: cannot sweep ${failed.size} temporary folders of hooks in $root, a later run tries again: $what")
            }
            return deleted
        }

        /** Whether [name], a temporary folder's name less [TEMP_PREFIX], is `p<pid>-*` with no process of that PID. */
        private fun ownerGone(name: String): Boolean {
            if (!name.startsWith(PID_MARK)) return false
            val pid = name.removePrefix(PID_MARK).substringBefore("-", "").toLongOrNull() ?: return false
            return ProcessHandle.of(pid).map { !it.isAlive }.orElse(true)
        }

        /**
         * The hooks that run in the hook profile, the four workspace hooks of spec 9.4. The notice hooks,
         * `on_human_needed` (which runs `terminal-notifier`), `on_token_threshold` and `on_budget_warning`, stay host side.
         */
        val HOOKS: Set<HookName> = setOf(HookName.AFTER_CREATE, HookName.BEFORE_RUN, HookName.AFTER_RUN, HookName.BEFORE_REMOVE)

        /**
         * The hook sandbox of [workflow], null without a `sandbox:` block or with `kind: none`, so nothing changes then.
         * [provider] finds the provider of a kind, which preflight checked; a kind none serves fails with an
         * [IllegalStateException] naming it.
         */
        fun of(
            workflow: WorkflowFile,
            provider: (String) -> SandboxProvider?,
            loopHome: Path,
            host: () -> Result<HostPaths>,
        ): HookSandbox? {
            val config = workflow.config.sandbox?.takeIf { !it.none } ?: return null
            val sandbox =
                provider(config.kind)?.create()
                    ?: throw IllegalStateException("no sandbox plugin serves the sandbox kind ${config.kind} of the workspace hooks")
            return HookSandbox(
                sandbox = sandbox,
                config = config,
                deny = workflow.config.deny,
                project = workflow.path.toAbsolutePath().parent,
                workspaceRoot = workflow.workspaceRoot,
                loopHome = loopHome,
                // m5-39: the Gradle user home of sandbox.env is denied its daemon folder in the hook profile too.
                host = { host().map { it.withSandbox(config) } },
            )
        }
    }
}
