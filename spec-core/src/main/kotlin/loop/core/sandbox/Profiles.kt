package loop.core.sandbox

import loop.api.SandboxNeeds
import loop.api.SandboxNetwork
import loop.api.SandboxPath
import loop.api.SandboxPath.Match
import loop.api.SandboxProfile
import loop.core.secrets.KeychainSecrets
import loop.core.verify.Holdouts
import loop.core.workflow.WorkflowError
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries

/**
 * The paths of the machine a profile reads (m5-18): the owner's [home], `DARWIN_USER_TEMP_DIR` ([userTemp], also the
 * `TMPDIR` of `loop run`) and `DARWIN_USER_CACHE_DIR` ([userCache]), both from `getconf` on macOS, Loop's own
 * [keychainFile] ([KeychainSecrets.file], #196), the `PATH` the agent gets ([agentPath]), the folders of git's helpers
 * ([gitExecPath], `git --exec-path`) and the Gradle user homes whose `daemon` folder every profile denies
 * ([gradleUserHomes]). The default holds `~/.gradle` only: a caller must pass every other Gradle user home a profile can
 * read, a `GRADLE_USER_HOME` set in the agent's or a check's environment, in the workflow or in the host's (m5-19, m5-23).
 */
data class HostPaths(
    val home: Path,
    val userTemp: Path,
    val userCache: Path,
    val keychainFile: Path,
    val agentPath: String,
    val gitExecPath: List<Path> = emptyList(),
    val gradleUserHomes: List<Path> = listOf(home.resolve(".gradle")),
) {
    companion object {
        private const val READ_SECONDS = 10L

        /**
         * The host paths of `loop run` from its environment [env] (m5-24): `HOME`, else the JVM's user home, the two
         * folders `getconf` names on macOS, Loop's keychain file ([KeychainSecrets.fileOf]), `PATH` as the `PATH` a
         * process gets, git's exec path when `git` answers, and `GRADLE_USER_HOME` beside `~/.gradle` when set. Fails
         * when `getconf` cannot name a folder, off macOS for example.
         */
        fun read(env: Map<String, String>): Result<HostPaths> =
            runCatching {
                val home = Path.of(env["HOME"]?.takeIf { it.isNotBlank() } ?: System.getProperty("user.home"))
                val path = env["PATH"].orEmpty()
                val gitExecPath =
                    output(listOf("git", "--exec-path"), env)?.takeIf { it.isNotEmpty() }?.let { listOf(Path.of(it)) }.orEmpty()
                val gradle = env["GRADLE_USER_HOME"]?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
                HostPaths(
                    home = home,
                    userTemp = Path.of(getconf("DARWIN_USER_TEMP_DIR", env)),
                    userCache = Path.of(getconf("DARWIN_USER_CACHE_DIR", env)),
                    keychainFile = KeychainSecrets.fileOf(env),
                    agentPath = path,
                    gitExecPath = gitExecPath,
                    gradleUserHomes = (listOf(home.resolve(".gradle")) + listOfNotNull(gradle)).distinct(),
                )
            }

        private fun getconf(
            name: String,
            env: Map<String, String>,
        ): String =
            output(listOf("getconf", name), env)?.takeIf { it.startsWith("/") }
                ?: throw IllegalStateException("getconf names no $name, which the sandbox needs on macOS")

        /** The trimmed output of [command] run with [env], null when it cannot start, fails or takes past [READ_SECONDS]. */
        private fun output(
            command: List<String>,
            env: Map<String, String>,
        ): String? =
            runCatching {
                val builder = ProcessBuilder(command).redirectErrorStream(false).redirectError(ProcessBuilder.Redirect.DISCARD)
                builder.environment().apply {
                    clear()
                    putAll(env.filterKeys { it == "PATH" || it == "HOME" })
                }
                val process = builder.start()
                val text = process.inputStream.bufferedReader().readText()
                if (!process.waitFor(READ_SECONDS, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    return null
                }
                text.trim().takeIf { process.exitValue() == 0 }
            }.getOrNull()
    }
}

/**
 * The paths of one attempt (m5-18): its [workspace] in [workspaceRoot], its temporary folder [temp], given as `TMPDIR`,
 * `LOOP_HOME` ([loopHome]) and what of it the attempt needs ([loopHomeNeeds]), the [holdouts] folder, the runtime
 * settings file the runner generated for it ([settingsFile], Claude Code's `--settings`), the broker's socket
 * ([brokerSocket]) and the objects a `clone --shared` workspace borrows from the project ([sharedObjects]).
 */
data class AttemptPaths(
    val workspace: Path,
    val workspaceRoot: Path,
    val temp: Path,
    val loopHome: Path,
    val loopHomeNeeds: List<Path> = emptyList(),
    val holdouts: Path = Holdouts.dir(loopHome),
    val settingsFile: Path? = null,
    val brokerSocket: Path? = null,
    val sharedObjects: List<Path> = emptyList(),
)

/**
 * The sandbox profiles, built in the core (m5-18, PLAN 11.2 layer 2, story 151): a provider only renders and applies
 * them, so a container plugin reuses the same profile. Every rule names a real path, since Seatbelt matches resolved
 * paths (`/private/var`, not `/var`; a Homebrew link resolved into `Cellar`). The reviewer, check, holdout and hook
 * profiles are built from the agent's in m5-19, m5-23 and m5-24; the hook profile is [hook].
 */
object Profiles {
    /** Denied in every profile: an Apple Event to Terminal, `open` and `launchctl submit` run a command outside it. */
    val DENIED_OPERATIONS: List<String> = listOf("appleevent-send", "lsopen", "job-creation")

    /** Where `gh` is installed when it is not on the agent's `PATH`: Homebrew on Apple silicon, then on Intel. */
    val GH_INSTALL_PATHS: List<String> = listOf("/opt/homebrew/bin/gh", "/usr/local/bin/gh")

    /** Runnable whatever the deny list says: Claude Code reads its own login with it (decided 2026-12-02, m5-05). */
    const val SECURITY = "/usr/bin/security"

    /** The prefix of every host side entry of Loop in a temporary folder: `loop/`, `loop-push-*`, `loop_workspaces`. */
    const val LOOP_ENTRY_PREFIX = "loop"

    /** The device files a process needs, writable in every profile; `/dev/fd` is a folder. */
    private val DEVICE_FILES = listOf("/dev/null", "/dev/zero", "/dev/dtracehelper")
    private const val DEVICE_FDS = "/dev/fd"

    /** The secret folders and files of the home folder, unreadable whatever allows them. */
    private val SECRET_FOLDERS = listOf(".ssh", ".config/gh", ".aws")
    private val SECRET_FILES = listOf(".git-credentials", ".netrc", ".docker/config.json")

    private const val KEYCHAINS = "Library/Keychains"
    private const val LOGIN_KEYCHAIN = "login.keychain-db"
    private const val GIT_CREDENTIAL = "git-credential-"
    private const val GRADLE_DAEMON = "daemon"
    private const val SCRATCH = ".scratch"
    private const val GRADLE_OPTS = "GRADLE_OPTS"
    private const val REGISTRY_BASE = "org.gradle.daemon.registry.base"
    private const val CLANG_MODULE_CACHE = "CLANG_MODULE_CACHE_PATH"
    private const val DOT_GIT = ".git"
    private const val GITDIR = "gitdir:"
    private const val COMMONDIR = "commondir"
    private const val GIT_GLOBAL_CONFIG = ".gitconfig"
    private const val GIT_CONFIG_FOLDER = ".config/git"

    /** The characters `xargs` leaves alone in a word, besides letters and digits. */
    private const val GRADLE_SAFE = "-_./:=@+,%"

    /**
     * The agent's profile under [sandbox], with the executables of [deny], what the runner [needs], and the paths of the
     * [attempt] and the [host]. Fails with [WorkflowError.InvalidConfig] when Loop's keychain file sits inside a folder
     * the profile would make readable or writable.
     */
    fun agent(
        sandbox: SandboxConfig,
        deny: DenyList,
        needs: SandboxNeeds,
        attempt: AttemptPaths,
        host: HostPaths,
    ): Result<SandboxProfile> = build(sandbox, deny, needs, attempt, host, Extra())

    /**
     * The hook profile (m5-24, story 153), built from the agent's with no runner needs, for the workspace hooks
     * (`after_create`, `before_run`, `after_run`, `before_remove`) run in the [attempt]'s workspace of the [project], the
     * folder of `WORKFLOW.md`. On top of the agent's rules: the project's git folder ([gitFolder]) writable, for the refs,
     * worktree records and lock Loop's hook scripts write there, and readable with the rest of the project, which holds
     * the scripts Loop's own workflow runs; git's global config (`~/.gitconfig`, `~/.config/git`) readable and never
     * writable, since git stops on a global config it cannot read. Every other path of the project stays unwritable, the
     * other workspaces in it denied, and `~/.profile`, which `sh -l` reads and may export what the hook environment strips,
     * unreadable. Fails like [agent], and when Loop's keychain file sits inside the project.
     */
    fun hook(
        sandbox: SandboxConfig,
        deny: DenyList,
        attempt: AttemptPaths,
        host: HostPaths,
        project: Path,
    ): Result<SandboxProfile> {
        val git = gitFolder(project)
        val extra =
            Extra(
                opened = listOf("the project folder" to listOf(project)),
                writable = listOfNotNull(git).map(::subpath),
                readable =
                    listOf(subpath(project)) + listOfNotNull(git).map(::subpath) +
                        literal(host.home.resolve(GIT_GLOBAL_CONFIG)) + subpath(host.home.resolve(GIT_CONFIG_FOLDER)),
                process = "a hook",
            )
        return build(sandbox, deny, SandboxNeeds.NONE, attempt, host, extra)
    }

    /**
     * The git folder of the [project], the one its refs live in: `.git` when it is a folder, else, for a `.git` file
     * (a linked worktree), the common folder its `gitdir:` names, through that folder's `commondir` when it has one. Null
     * when the project has no `.git` or a file that names no folder.
     */
    fun gitFolder(project: Path): Path? {
        val dotGit = project.resolve(DOT_GIT)
        if (dotGit.isDirectory()) return dotGit
        if (!Files.isRegularFile(dotGit)) return null
        val named =
            runCatching { Files.readAllLines(dotGit) }
                .getOrNull()
                ?.firstOrNull { it.startsWith(GITDIR) }
                ?.removePrefix(GITDIR)
                ?.trim()
                ?.takeIf { it.isNotEmpty() } ?: return null
        val own = project.resolve(named).normalize()
        if (!own.isDirectory()) return null
        val common =
            runCatching { Files.readAllLines(own.resolve(COMMONDIR)) }
                .getOrNull()
                ?.firstOrNull()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        return common?.let { own.resolve(it).normalize() }?.takeIf { it.isDirectory() } ?: own
    }

    /** What a profile built from the agent's adds: paths it [opened] by name, [writable] and [readable] rules, the [process] named in a refusal. */
    private data class Extra(
        val opened: List<Pair<String, List<Path>>> = emptyList(),
        val writable: List<SandboxPath> = emptyList(),
        val readable: List<SandboxPath> = emptyList(),
        val process: String = "the agent",
    )

    private fun build(
        sandbox: SandboxConfig,
        deny: DenyList,
        needs: SandboxNeeds,
        attempt: AttemptPaths,
        host: HostPaths,
        extra: Extra,
    ): Result<SandboxProfile> {
        val opened =
            listOf(
                "sandbox.writable" to sandbox.writable,
                "sandbox.read_only" to sandbox.readOnly,
                "sandbox.read_home" to sandbox.readHome,
            ) +
                listOf("the workspace" to listOf(attempt.workspace), "the runner's state folders" to needs.stateFolders) + extra.opened
        keychainRefusal(host.keychainFile, opened, extra.process)?.let { return Result.failure(WorkflowError.InvalidConfig(it)) }
        widening(attempt, host)?.let { return Result.failure(IllegalArgumentException(it)) }

        val home = host.home
        val loginKeychain = home.resolve(KEYCHAINS).resolve(LOGIN_KEYCHAIN).takeIf { needs.loginKeychain }
        val writable =
            (listOf(attempt.workspace, attempt.workspace.resolve(SCRATCH), attempt.temp) + needs.stateFolders + sandbox.writable)
                .map(::subpath) + extra.writable +
                listOf(subpath(host.userTemp), subpath(host.userCache)) +
                DEVICE_FILES.map { SandboxPath(it, Match.Literal) } + SandboxPath(DEVICE_FDS, Match.Subpath)
        val readable =
            (listOf(attempt.workspace) + needs.stateFolders + sandbox.writable + sandbox.readHome + attempt.sharedObjects).map(::subpath) +
                needs.login.map(::fileOrFolder) + listOfNotNull(loginKeychain).map(::literal) + extra.readable
        // The settings file carries the attempt's deny list: readable again as an exception, never writable, though the
        // user temporary folder it sits in is.
        val readOnly = sandbox.readOnly.map(::subpath) + listOfNotNull(loginKeychain, attempt.settingsFile).map(::literal)
        val denied = deniedFolders(attempt, host).map { (folder, match) -> SandboxPath(folder.toString(), match) }
        val exceptions =
            listOf(subpath(attempt.workspace), subpath(attempt.temp)) +
                listOfNotNull(attempt.settingsFile).map(::literal) +
                attempt.loopHomeNeeds.map(::subpath) +
                listOfNotNull(loginKeychain).map(::literal)
        val secrets =
            SECRET_FOLDERS.map { subpath(home.resolve(it)) } +
                SECRET_FILES.map { literal(home.resolve(it)) } +
                withRealPath(host.keychainFile).map { SandboxPath(it.toString(), Match.Literal) } +
                subpath(attempt.holdouts) +
                sandbox.denyRead.map(::subpath)
        val sockets = listOfNotNull(attempt.brokerSocket).map { real(it).toString() }
        val allowed = writable + readable + readOnly + exceptions
        return Result.success(
            SandboxProfile(
                writable = writable.distinct(),
                readable = readable.distinct(),
                readOnly = readOnly.distinct(),
                closed = listOf(subpath(home)),
                denied = denied.distinct(),
                exceptions = exceptions.distinct(),
                secrets = secrets.distinct(),
                metadata = ancestors(allowed.filter { it.match != Match.Prefix }.map { it.path } + sockets),
                deniedExecutables = deniedExecutables(deny, host),
                deniedOperations = DENIED_OPERATIONS,
                machServices = needs.machServices,
                unixSockets = sockets,
                network = SandboxNetwork.BEFORE_PROXY,
                pseudoTerminal = needs.pseudoTerminal,
            ),
        )
    }

    /**
     * The real folders every profile denies, with how each matches: a prefix rule on `loop` in the user temporary folder
     * and in `/tmp`, the broker's fallback, then `LOOP_HOME`, the workspace root, `~/Library/Keychains` and the `daemon`
     * folder of every Gradle user home.
     */
    private fun deniedFolders(
        attempt: AttemptPaths,
        host: HostPaths,
    ): List<Pair<Path, Match>> =
        listOf(
            real(host.userTemp).resolve(LOOP_ENTRY_PREFIX) to Match.Prefix,
            real(Path.of("/tmp")).resolve(LOOP_ENTRY_PREFIX) to Match.Prefix,
            real(attempt.loopHome) to Match.Subpath,
            real(attempt.workspaceRoot) to Match.Subpath,
            real(host.home.resolve(KEYCHAINS)) to Match.Subpath,
        ) + host.gradleUserHomes.map { real(it.resolve(GRADLE_DAEMON)) to Match.Subpath }

    /**
     * Why the [attempt]'s own paths cannot be the profile's exceptions: one of them, its workspace, its temporary folder
     * or what it needs of `LOOP_HOME`, is a denied folder or holds one, so excepting it would reopen Loop's entries, the
     * other workspaces or `LOOP_HOME` whole. A temporary folder equal to the user temporary folder is one. Null when each
     * sits strictly inside, or outside, every denied folder.
     */
    private fun widening(
        attempt: AttemptPaths,
        host: HostPaths,
    ): String? {
        val exceptions =
            listOf("the workspace" to attempt.workspace, "the attempt's temporary folder" to attempt.temp) +
                attempt.loopHomeNeeds.map { "what the attempt needs of LOOP_HOME" to it }
        for ((name, path) in exceptions) {
            val excepted = real(path)
            for ((folder, match) in deniedFolders(attempt, host)) {
                // A prefix rule covers entries of its parent folder: excepting that folder reopens every one.
                val covered = if (match == Match.Prefix) folder.parent else folder
                if (covered.startsWith(excepted)) {
                    return "$name $path is or holds the denied folder $covered, so excepting it would reopen it; " +
                        "give the attempt its own folder inside it"
                }
            }
        }
        return null
    }

    /**
     * Why a profile cannot make the [folders] of each key readable or writable to the [process] it confines: Loop's
     * [keychain] file, by its path or its real path, sits inside one of them. Null when it sits in none. Preflight refuses such a workflow, since the
     * deny on the file is all that keeps an agent from Loop's tokens.
     */
    fun keychainRefusal(
        keychain: Path,
        folders: List<Pair<String, List<Path>>>,
        process: String = "the agent",
    ): String? {
        val files = withRealPath(keychain)
        for ((key, paths) in folders) {
            for (folder in paths) {
                val bounds = listOf(folder.toAbsolutePath().normalize(), real(folder)).distinct()
                if (files.any { file -> bounds.any { file.startsWith(it) } }) {
                    return "Loop's keychain file $keychain is inside $folder, which $key makes readable to $process; " +
                        "move the file with ${KeychainSecrets.FILE_ENV} or narrow $key"
                }
            }
        }
        return null
    }

    /**
     * [keychainRefusal] for what preflight knows: the paths of the `sandbox:` block [sandbox] and the [workspaceRoot],
     * which holds every workspace a profile makes writable.
     */
    fun keychainRefusal(
        keychain: Path,
        sandbox: SandboxConfig,
        workspaceRoot: Path? = null,
    ): String? =
        keychainRefusal(
            keychain,
            listOf(
                "sandbox.writable" to sandbox.writable,
                "sandbox.read_only" to sandbox.readOnly,
                "sandbox.read_home" to sandbox.readHome,
            ) + listOfNotNull(workspaceRoot?.let { "workspace.root" to listOf(it) }),
        )

    /**
     * The environment of a process under [sandbox], from the [env] it would get: `TMPDIR` the attempt's temporary folder
     * [temp], Loop's own Gradle daemon registry under the [workspace]'s `.scratch/` added at the end of `GRADLE_OPTS`, so
     * it wins over one the workflow sets while the rest of its options stay, quoted when its path needs it, and clang's module cache under the same
     * folder unless the workflow names one. Unchanged without a sandbox or under `kind: none`. The agent's environment
     * gets it in the first runner slice in the sandbox (m5-19), every check's in m5-23.
     */
    fun environment(
        sandbox: SandboxConfig?,
        env: Map<String, String>,
        workspace: Path,
        temp: Path,
    ): Map<String, String> {
        if (sandbox == null || sandbox.none) return env
        val scratch = workspace.resolve(SCRATCH)
        val registry = gradleOption("-D$REGISTRY_BASE=${scratch.resolve("gradle-daemon")}")
        val gradleOpts = env[GRADLE_OPTS]?.trim()?.takeIf { it.isNotEmpty() }?.let { "$it $registry" } ?: registry
        return env + mapOf("TMPDIR" to temp.toString(), GRADLE_OPTS to gradleOpts) +
            (CLANG_MODULE_CACHE to (env[CLANG_MODULE_CACHE] ?: scratch.resolve("clang-module-cache").toString()))
    }

    /**
     * [option] as one word of `GRADLE_OPTS`: `gradlew` and the `gradle` launcher split it with `xargs -n1`, so an option
     * with a space or a quote, a workspace path with a space for example, is put in single quotes, each single quote in it
     * closed, written in double quotes, and opened again.
     */
    private fun gradleOption(option: String): String =
        if (option.all { it.isLetterOrDigit() || it in GRADLE_SAFE }) option else "'" + option.replace("'", "'\"'\"'") + "'"

    /**
     * The deny list's executables but [SECURITY], `gh` in every folder of the agent's `PATH`, installed yet or not, and at
     * [GH_INSTALL_PATHS], and the `git-credential-*` helpers of each `PATH` folder, of git's exec path and of the exec path
     * of each `git` on the `PATH` ([pathGitExecPaths]), by a prefix rule that also covers a helper installed later. Each by its path, and by its real path when that keeps the tool's name
     * ([sameTool]): on a standard Mac `git-credential-store` links to `git` itself, and a `gh` shim to its launcher, both
     * of which must stay runnable.
     */
    private fun deniedExecutables(
        deny: DenyList,
        host: HostPaths,
    ): List<SandboxPath> {
        val pathFolders =
            host.agentPath
                .split(":")
                .filter { it.isNotBlank() }
                .map { Path.of(it) }
        val listed = deny.entries.flatMap { it.executables }.map { Path.of(it) }
        val gh = pathFolders.map { it.resolve("gh") } + GH_INSTALL_PATHS.map { Path.of(it) }
        val helperFolders = (pathFolders + host.gitExecPath + pathGitExecPaths(pathFolders)).filter { it.isDirectory() }
        val helpers =
            helperFolders.flatMap { folder ->
                runCatching { folder.listDirectoryEntries("$GIT_CREDENTIAL*") }.getOrDefault(emptyList())
            }
        val security = withRealPath(Path.of(SECURITY)).map { it.toString() }.toSet()
        val literals =
            (listed + gh + helpers)
                .flatMap { path -> withRealPath(path).filter { sameTool(path, it) } }
                .map { it.toString() }
                .filter { it !in security }
                .map { SandboxPath(it, Match.Literal) }
        val prefixes =
            helperFolders.flatMap { listOf(it.toAbsolutePath().normalize(), real(it)) }.distinct().map {
                SandboxPath("$it/$GIT_CREDENTIAL", Match.Prefix)
            }
        return (literals + prefixes).distinct()
    }

    /**
     * The exec path of each `git` in [pathFolders], `libexec/git-core` beside the `bin` folder of its real path: git's
     * default layout, the one of a Homebrew keg (`/usr/local/bin/git` links into `Cellar`). So the profile denies the
     * helpers of whichever git the agent runs, even when the exec path the caller passed is another git's, or the folder
     * of a link, which git built with `RUNTIME_PREFIX` reports.
     */
    private fun pathGitExecPaths(pathFolders: List<Path>): List<Path> =
        pathFolders
            .map { it.resolve("git") }
            .filter { Files.isRegularFile(it) }
            .mapNotNull { real(it).parent?.parent?.resolve("libexec/git-core") }

    /**
     * Whether [real], the real path of the executable [path], is still that tool: the same file name, or both a
     * `git-credential-*` helper. A link to a multi call binary, `git` or a version manager's shim launcher, is not.
     */
    private fun sameTool(
        path: Path,
        real: Path,
    ): Boolean {
        val name = path.fileName?.toString() ?: return false
        val realName = real.fileName?.toString() ?: return false
        return name == realName || (name.startsWith(GIT_CREDENTIAL) && realName.startsWith(GIT_CREDENTIAL))
    }

    /** [path] as written, normalized, then its real path when it differs: the file a tool opens may be a link. */
    private fun withRealPath(path: Path): List<Path> = listOf(path.toAbsolutePath().normalize(), real(path)).distinct()

    /** Every ancestor of [paths], the root included, sorted: each gets `file-read-metadata` so `getcwd` works. */
    private fun ancestors(paths: List<String>): List<String> =
        paths
            .flatMap { generateSequence(Path.of(it).parent) { parent -> parent.parent }.map(Path::toString).toList() }
            .distinct()
            .sorted()

    private fun subpath(path: Path) = SandboxPath(real(path).toString(), Match.Subpath)

    private fun literal(path: Path) = SandboxPath(real(path).toString(), Match.Literal)

    /** A folder as a subpath, anything else, a file or a path not made yet, as a literal. */
    private fun fileOrFolder(path: Path) = if (path.isDirectory()) subpath(path) else literal(path)

    /**
     * The real path of [path]: its deepest existing ancestor resolved, links included, then the rest as written, so a
     * path made later still gets the real path of its folder.
     */
    internal fun real(path: Path): Path {
        val absolute = path.toAbsolutePath().normalize()
        var existing: Path? = absolute
        while (existing != null && !Files.exists(existing)) existing = existing.parent
        if (existing == null) return absolute
        return runCatching { existing.toRealPath().resolve(existing.relativize(absolute)) }.getOrDefault(absolute)
    }
}
