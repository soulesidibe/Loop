package loop.core.sandbox

import loop.api.IncompleteDenialsException
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxedCommand
import loop.core.audit.ForbiddenFirstSandbox
import loop.core.verify.GitSandbox
import loop.core.verify.GitSandboxes
import loop.core.verify.GitWrap
import loop.core.verify.WorkspaceGit
import loop.core.workspace.HookSandbox
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.Duration

/**
 * A folder that holds workspaces whose git Loop runs in the git profile (Loop-302): the workspace root of `loop run`, or
 * the folder of a `loop replay` site. A git whose root is [root] itself stays host side; one in a folder inside it runs
 * with that folder, the first level below [root], as its workspace. A replay site also needs [writable] and [readable]
 * beside it: the folder its worktree is checked out in, and the git folder of the repository it is a worktree of.
 * [writableFor] and [readableFor] add what one workspace of it needs written and read, read at each call: the worktree
 * record of a replay site, and the git folder of the repository it is a worktree of.
 */
data class GitPlace(
    val root: Path,
    val writable: List<Path> = emptyList(),
    val readable: List<Path> = emptyList(),
    val writableFor: (workspace: Path) -> List<Path> = { emptyList() },
    val readableFor: (workspace: Path) -> List<Path> = { emptyList() },
)

/** What the sandbox denied one git process Loop ran in [workspace], and the [gap] it knows of, null when none. */
data class GitDenials(
    val workspace: Path,
    val denials: List<SandboxDenial>,
    val gap: DenialsGap?,
)

/**
 * The sandbox of Loop's own git in a workspace (Loop-302): the provider's [sandbox] and the git profile ([Profiles.git])
 * built from the workflow's `sandbox:` block [config], its [deny] list, `LOOP_HOME` ([loopHome]) and the [host] paths,
 * read once when first needed. A git whose root is, or is inside, a workspace of one of [places], read at each call, is
 * wrapped; any other,
 * in the [project] or in a temporary repository of Loop's, stays host side. Each git process gets a temporary folder of
 * its own in the host's user temporary folder ([HostPaths.userTemp], unless a test names another [tempRoot]), a Loop
 * entry every other profile denies, removed once it ended ([HookSandbox.remove]). The workspace reads the objects it
 * borrows from the project only when they are the project's object folder [projectObjects].
 *
 * The denials are read when [GitWrap.ended] asks, at most [CheckSandbox.MAX_DENIALS] of them, waited for at most
 * [denialsTimeout], and handed to [record]: a gap, never an error.
 */
class GitProfileSandbox(
    sandbox: Sandbox,
    private val config: SandboxConfig,
    private val deny: DenyList,
    private val loopHome: Path,
    private val places: () -> List<GitPlace>,
    private val host: () -> Result<HostPaths>,
    private val project: Path? = null,
    private val projectObjects: Path? = null,
    private val record: (GitDenials) -> Unit = {},
    private val tempRoot: Path? = null,
    private val denialsTimeout: Duration = CheckSandbox.DENIALS_TIMEOUT,
) : GitSandbox {
    /** The provider's sandbox, a git's forbidden denials first ([ForbiddenFirstSandbox]), so the cap never cuts them off. */
    val sandbox: Sandbox = ForbiddenFirstSandbox.of(sandbox, config, deny, loopHome) { host().getOrThrow() }

    override val kind: String get() = sandbox.kind

    override fun enclosing(root: Path): Path? = locate(root)?.first

    /**
     * The canary of preflight (Loop-302): why `git version` cannot run in the git profile, in a folder of its own made
     * for it in the first place's root and removed after, or null when it ran and exited 0. [git] is the git it runs, its
     * [env] kept as [WorkspaceGit] keeps it.
     */
    fun canary(
        env: Map<String, String> = System.getenv(),
        git: String = "git",
    ): String? {
        val root = places().firstOrNull()?.root ?: return "no workspace folder to run git in"
        val dir =
            try {
                Files.createDirectories(root)
                Files.createTempDirectory(root, CANARY_PREFIX)
            } catch (e: Exception) {
                return "cannot make a folder in $root to run git in: ${e.message ?: e}"
            }
        return try {
            val outcome = WorkspaceGit(env, git = git).withSandbox(GitSandboxes.of(this)).run(dir, "version")
            if (outcome.code == 0) null else "git version exited with code ${outcome.code}: ${outcome.firstLine()}"
        } catch (e: Exception) {
            e.message ?: e.toString()
        } finally {
            runCatching { Files.deleteIfExists(dir) }
        }
    }

    /** The workspace [root] is, or is inside, with its place; null when none holds it or it is the project. */
    private fun locate(root: Path): Pair<Path, GitPlace>? {
        val forms = listOf(root.toAbsolutePath().normalize(), Profiles.real(root)).distinct()
        val excluded = project?.let { listOf(it.toAbsolutePath().normalize(), Profiles.real(it)) }.orEmpty()
        for (place in places()) {
            val bases = listOf(place.root.toAbsolutePath().normalize(), Profiles.real(place.root)).distinct()
            for (base in bases) {
                val form = forms.firstOrNull { it.startsWith(base) && it != base } ?: continue
                val workspace = base.resolve(form.getName(base.nameCount).toString())
                if (excluded.any { it == workspace || Profiles.real(workspace) == it }) return null
                return workspace to place
            }
        }
        return null
    }

    override fun wrap(
        command: SandboxCommand,
        workspace: Path,
    ): GitWrap {
        val place = locate(workspace)?.second ?: throw IOException("$workspace is in no workspace of Loop's git")
        val paths = host().getOrElse { throw IOException("cannot read the host paths of the git profile: ${it.message ?: it}", it) }
        val temp = newTemp(paths)
        try {
            val attempt =
                AttemptPaths(
                    workspace = workspace,
                    workspaceRoot = place.root,
                    temp = temp,
                    loopHome = loopHome,
                    sharedObjects = CheckSandbox.sharedObjects(workspace, projectObjects),
                )
            val profile =
                Profiles
                    .git(
                        config,
                        deny,
                        attempt,
                        paths,
                        place.writable + place.writableFor(workspace),
                        place.readable + place.readableFor(workspace),
                    ).getOrElse { throw IOException("the git profile cannot be built: ${it.message ?: it}", it) }
            val argv = listOf(gitBinary(command.argv.first(), paths)) + command.argv.drop(1)
            // Git writes its own temporary files under TMPDIR, which the profile makes writable; nothing else is added.
            val environment = command.environment + (TMPDIR to temp.toString())
            val wrapped = sandbox.wrap(SandboxCommand(argv, command.cwd, environment), profile, recordDenials = true)
            return Wrapped(wrapped, workspace, temp)
        } catch (e: Throwable) {
            runCatching { HookSandbox.remove(temp) }
            throw e
        }
    }

    /**
     * The real git for [named] when it is the bare `git` and git's exec path holds one, so neither Apple's `xcrun` stub at
     * `/usr/bin/git` nor a `git` of the `PATH` the workspace could reach runs in its place (Loop-316); else [named].
     */
    private fun gitBinary(
        named: String,
        paths: HostPaths,
    ): String {
        if (named != GIT) return named
        return paths.gitExecPath
            .map { it.resolve(GIT) }
            .firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }
            ?.toString() ?: named
    }

    private fun newTemp(paths: HostPaths): Path {
        val root = tempRoot ?: paths.userTemp
        return Files.createTempDirectory(root, "$TEMP_PREFIX${ProcessHandle.current().pid()}-", OWNER_ONLY)
    }

    private inner class Wrapped(
        private val wrapped: SandboxedCommand,
        private val workspace: Path,
        private val temp: Path,
    ) : GitWrap {
        override val argv: List<String> get() = wrapped.argv
        override val environment: Map<String, String> get() = wrapped.environment

        override fun ended(readDenials: Boolean) {
            if (!readDenials) return
            val (denials, gap) = read()
            runCatching { record(GitDenials(workspace, denials, gap)) }
        }

        /** The denials of the ended process, as [CheckSandbox.denials] reads a check's. */
        private fun read(): Pair<List<SandboxDenial>, DenialsGap?> {
            val asked = CompletableFuture.supplyAsync { runCatching { wrapped.denials() } }
            return try {
                val read = asked.get(denialsTimeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
                read.fold(
                    onSuccess = { denials ->
                        if (denials.size <= CheckSandbox.MAX_DENIALS) {
                            denials to null
                        } else {
                            val reason = "the sandbox handed back ${denials.size} denials, more than the ${CheckSandbox.MAX_DENIALS} kept"
                            denials.take(CheckSandbox.MAX_DENIALS) to DenialsGap(denials.size - CheckSandbox.MAX_DENIALS, reason)
                        }
                    },
                    onFailure = { e ->
                        if (e is IncompleteDenialsException) {
                            e.denials.take(CheckSandbox.MAX_DENIALS) to
                                DenialsGap(null, "the $kind sandbox read only some of its denials: ${e.message}")
                        } else {
                            emptyList<SandboxDenial>() to
                                DenialsGap(null, "the $kind sandbox could not hand back its denials: ${e.message ?: e}")
                        }
                    },
                )
            } catch (e: TimeoutException) {
                asked.cancel(true)
                emptyList<SandboxDenial>() to DenialsGap(null, "the $kind sandbox did not hand back its denials within $denialsTimeout")
            }
        }

        override fun close() {
            runCatching { wrapped.release() }
            runCatching { HookSandbox.remove(temp) }
        }
    }

    companion object {
        /** The prefix of a git process's temporary folder, a Loop entry every other profile denies. */
        const val TEMP_PREFIX = Profiles.LOOP_ENTRY_PREFIX + "-git-p"

        /** The prefix of the folder the canary runs git in, inside the workspace root. */
        const val CANARY_PREFIX = ".loop-git-canary-"

        private const val GIT = "git"
        private const val TMPDIR = "TMPDIR"
        private val OWNER_ONLY = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
    }
}
