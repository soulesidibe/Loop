package loop.core.sandbox

import loop.api.HostGit
import loop.api.ResourceSandboxNeeds
import loop.api.SandboxNeeds
import loop.api.SandboxNetwork
import loop.api.SandboxPath
import loop.api.SandboxPath.Match
import loop.api.SandboxProfile
import loop.core.secrets.KeychainSecrets
import loop.core.verify.Holdouts
import loop.core.workflow.WorkflowError
import loop.core.workspace.LinkedWorkspace
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.text.Normalizer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries

/**
 * The paths of the machine a profile reads (m5-18): the owner's [home], `DARWIN_USER_TEMP_DIR` ([userTemp], also the
 * `TMPDIR` of `loop run`) and `DARWIN_USER_CACHE_DIR` ([userCache]), both from `getconf` on macOS, Loop's own
 * [keychainFile] ([KeychainSecrets.file], #196), the `PATH` the agent gets ([agentPath]), the folders of git's helpers
 * ([gitExecPath], `git --exec-path`) and the Gradle user homes whose `daemon` folder every profile denies
 * ([gradleUserHomes]). The default holds `~/.gradle` only: a caller must pass every other Gradle user home a profile can
 * read, a `GRADLE_USER_HOME` set in the agent's or a check's environment, in the workflow or in the host's (m5-19, m5-23),
 * and the one of `sandbox.env` ([withSandbox], m5-39).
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
    /**
     * These paths with the `GRADLE_USER_HOME` of the `sandbox.env` of [sandbox] among the [gradleUserHomes] (m5-39), so
     * every profile denies its `daemon` folder as it denies `~/.gradle/daemon`. Unchanged without a block, under
     * `kind: none`, or when the key names none or a relative one, which each process would resolve against its own
     * working folder, inside the workspace.
     */
    fun withSandbox(sandbox: SandboxConfig?): HostPaths {
        if (sandbox == null || sandbox.none) return this
        val gradle =
            sandbox.env[GRADLE_USER_HOME]
                ?.let { Path.of(it) }
                ?.takeIf { it.isAbsolute }
                ?.normalize() ?: return this
        return if (gradle in gradleUserHomes) this else copy(gradleUserHomes = gradleUserHomes + listOf(gradle))
    }

    companion object {
        private const val READ_SECONDS = 10L
        private const val GRADLE_USER_HOME = "GRADLE_USER_HOME"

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
                val execPath = output(listOf(HostGit.command(env), "--exec-path"), env)
                val gitExecPath = execPath?.takeIf { it.isNotEmpty() }?.let { listOf(Path.of(it)) }.orEmpty()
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

        /**
         * The trimmed output of [command] run with [env], null when it cannot start, fails, or has not exited and closed
         * its output within [seconds]. The output is read on a thread of its own, so a hung command, or a child of it
         * that holds the output open, costs the bound and no more; the command and its children are then killed.
         */
        internal fun output(
            command: List<String>,
            env: Map<String, String>,
            seconds: Long = READ_SECONDS,
        ): String? {
            val builder = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD)
            builder.environment().apply {
                clear()
                putAll(env.filterKeys { it == "PATH" || it == "HOME" })
            }
            val process = runCatching { builder.start() }.getOrNull() ?: return null
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
            val text = CompletableFuture<String>()
            thread(isDaemon = true, name = "loop-host-paths") {
                text.complete(runCatching { process.inputStream.bufferedReader().readText() }.getOrDefault(""))
            }
            return try {
                if (!process.waitFor(seconds, TimeUnit.SECONDS)) return null
                val read = text.get((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
                read.trim().takeIf { process.exitValue() == 0 }
            } catch (_: TimeoutException) {
                null
            } catch (_: ExecutionException) {
                null
            } finally {
                process.descendants().forEach { it.destroyForcibly() }
                process.destroyForcibly()
            }
        }
    }
}

/**
 * The paths of one attempt (m5-18): its [workspace] in [workspaceRoot], its temporary folder [temp], given as `TMPDIR`,
 * `LOOP_HOME` ([loopHome]) and what of it the attempt needs ([loopHomeNeeds]), the [holdouts] folder, the runtime
 * settings file the runner generated for it ([settingsFile], Claude Code's `--settings`), the broker's socket
 * ([brokerSocket]) and the objects a `clone --shared` workspace borrows from the project ([sharedObjects]). The other
 * files the runner generated for the process ([runnerFiles], Claude Code's `--mcp-config`, m5-19) are readable and never
 * writable, like the settings file. [networkProxy] is true when the attempt's network proxy runs (m5-33): the profile
 * then reaches only the loopback interface, where the proxy listens. False, the agent's, a check's and a hook's profile
 * reach only the loopback interface all the same, with no proxy there to go out through (review round 1 of #277).
 * [tools] are the folders the agent reads to start Loop's own launcher, its install and its Java, by their real paths:
 * readable and never writable, whatever `sandbox.writable` says, and only in the agent's profile. One in `LOOP_HOME` is
 * in [loopHomeNeeds] too, since the profile denies the rest of that folder.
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
    val runnerFiles: List<Path> = emptyList(),
    val networkProxy: Boolean = false,
    val tools: List<Path> = emptyList(),
)

/**
 * The sandbox profiles, built in the core (m5-18, PLAN 11.2 layer 2, story 151): a provider only renders and applies
 * them, so a container plugin reuses the same profile. Every rule names a real path, since Seatbelt matches resolved
 * paths (`/private/var`, not `/var`; a Homebrew link resolved into `Cellar`). The reviewer, check, holdout and hook
 * profiles are built from the agent's in m5-19, m5-23 and m5-24; the hook profile is [hook]. Every profile of an attempt
 * pins its workspace ([SandboxProfile.pinned], m5-23), the hook profile included: no process deletes, renames or makes the
 * workspace's own entry, so none moves it away and leaves a link in its place for a host side step that acts on it by
 * path.
 */
object Profiles {
    /** Denied in every profile: an Apple Event to Terminal, `open` and `launchctl submit` run a command outside it. */
    val DENIED_OPERATIONS: List<String> = listOf("appleevent-send", "lsopen", "job-creation")

    /** Where `gh` is installed when it is not on the agent's `PATH`: Homebrew on Apple silicon, then on Intel. */
    val GH_INSTALL_PATHS: List<String> = listOf("/opt/homebrew/bin/gh", "/usr/local/bin/gh")

    /** Runnable whatever the deny list says: Claude Code reads its own login with it (decided 2026-12-02, m5-05). */
    const val SECURITY = "/usr/bin/security"

    /**
     * The mach services a check or a holdout check looks up (m5-23): the user and group lookups, the per user folders,
     * notifications, the log, the certificate trust and file events, what a build tool needs. Not the keychain server,
     * `com.apple.SecurityServer`, nor anything of CoreSimulator: every other lookup is denied.
     */
    val CHECK_MACH_SERVICES: List<String> =
        listOf(
            "com.apple.system.opendirectoryd.libinfo",
            "com.apple.system.opendirectoryd.membership",
            "com.apple.bsd.dirhelper",
            "com.apple.system.notification_center",
            "com.apple.logd",
            "com.apple.trustd",
            "com.apple.trustd.agent",
            "com.apple.FSEvents",
        )

    /** The prefix of every host side entry of Loop in a temporary folder: `loop/`, `loop-push-*`, `loop_workspaces`. */
    const val LOOP_ENTRY_PREFIX = "loop"

    /**
     * The name of the tool lookup cache of `xcrun` in the user temporary folder, see [toolCaches], and of the variable that
     * names another file for it, see [environment]. Apple does not document the variable: `man xcrun` does not list it. If
     * it stops working, Loop loses only speed: each `xcrun` in the sandbox looks its tool up again.
     */
    private const val LOOKUP_CACHE = "xcrun_db"

    /** The folders of the user cache folder that clang and Xcode's tools keep their caches in, see [toolCaches]. */
    private val TOOL_CACHE_FOLDERS = listOf("clang", "com.apple.DeveloperTools")

    /** The device files a process needs, writable in every profile; `/dev/fd` is a folder. */
    private val DEVICE_FILES = listOf("/dev/null", "/dev/zero", "/dev/dtracehelper")

    /** The controlling terminal of the process, opened only by a check's profile (m5-23). */
    private const val DEVICE_TTY = "/dev/tty"

    private const val DEVICE_FDS = "/dev/fd"

    /** The secret folders and files of the home folder, unreadable whatever allows them; the audit reads them too (m5-27). */
    val SECRET_FOLDERS = listOf(".ssh", ".config/gh", ".aws")
    val SECRET_FILES = listOf(".git-credentials", ".config/git/credentials", ".netrc", ".docker/config.json")

    private const val KEYCHAINS = "Library/Keychains"

    /**
     * The fixed system noise every profile denies silently (gh:334): blocked as before, never reported, so it no longer
     * fills the denial cap of a process. The counts are those measured on 2026-12-10, a real agent run's window and a
     * `CheckBuildSeatbeltTest` run: only high volume entries, at least 100 in the run's window or in the test. The low
     * count lookups every process makes about once, `analyticsd`, `notification_center` and `opendirectoryd.libinfo`,
     * stay reported, as the issue asked. Nothing under `Library/Keychains`, a secret, the holdout folder, Loop's keychain
     * file or `sandbox.deny_read`: those stay reported (the profiles' test checks it), and a later rule of the profile wins
     * over a silent one anyway.
     */
    internal val SILENT: Silent =
        Silent(
            read =
                listOf(
                    // git (96,205), java (312), security (86): the text encoding every CoreFoundation process reads.
                    ".CFUserTextEncoding" to Match.Literal,
                    // xcodebuild (2,077), java (755), simctl (228), git-remote-http (102): the global preferences.
                    "Library/Preferences/.GlobalPreferences.plist" to Match.Literal,
                    // The same processes, the managed global preferences.
                    "Library/Preferences/.GlobalPreferences_m.plist" to Match.Literal,
                    // The same processes, the global preferences of this host, `.GlobalPreferences.<uuid>.plist`.
                    "Library/Preferences/ByHost/.GlobalPreferences." to Match.Prefix,
                    // xcodebuild (2,077): Xcode's preferences.
                    "Library/Preferences/com.apple.dt.Xcode.plist" to Match.Literal,
                    // xcodebuild (2,077): xcodebuild's preferences.
                    "Library/Preferences/com.apple.dt.xcodebuild.plist" to Match.Literal,
                    // java (140, its metadata): the JVM looks for the browser plug-ins folder.
                    "Library/Internet Plug-Ins" to Match.Literal,
                ),
            write =
                listOf(
                    // bash (844), zsh (54): a shell opens the terminal device as it starts, with no controlling terminal.
                    SandboxPath(DEVICE_TTY, Match.Literal),
                ),
            machServices =
                listOf(
                    // java (616), git-remote-http (102): the network configuration.
                    "com.apple.SystemConfiguration.configd",
                    // simctl (684), java (280), java_home (34): the disk arbitration.
                    "com.apple.DiskArbitration.diskarbitrationd",
                    // simctl (228), java (140): the core services, LaunchServices among them.
                    "com.apple.CoreServices.coreservicesd",
                ),
        )

    /**
     * The silent lists of [SILENT]: the [read] paths relative to the home folder with how each matches, the [write] paths
     * as real paths, the [machServices] by name.
     */
    internal data class Silent(
        val read: List<Pair<String, Match>>,
        val write: List<SandboxPath>,
        val machServices: List<String>,
    )

    /**
     * The silent reads of [SILENT] under the [home] folder, each by its real path like the profiles' other home paths. A
     * silent literal follows a link like every other home literal, so an entry whose link leads out of the real home, a
     * `.CFUserTextEncoding` linked elsewhere for example, is dropped (review of #338): a silent rule never denies a path
     * outside the closed home, which `(allow default)` leaves readable. The render bounds it by the closed folders too.
     */
    private fun silentRead(home: Path): List<SandboxPath> {
        val realHome = real(home)
        return SILENT.read
            .map { (relative, match) ->
                val path = home.resolve(relative)
                when (match) {
                    Match.Literal -> literal(path)
                    Match.Subpath -> subpath(path)
                    Match.Prefix -> prefix(path)
                }
            }.filter { Path.of(it.path).startsWith(realHome) && Path.of(it.path) != realHome }
    }

    private const val GIT_CREDENTIAL = "git-credential-"
    private const val GRADLE_DAEMON = "daemon"
    private const val SCRATCH = ".scratch"
    private const val GRADLE_OPTS = "GRADLE_OPTS"
    private const val REGISTRY_BASE = "org.gradle.daemon.registry.base"
    private const val CLANG_MODULE_CACHE = "CLANG_MODULE_CACHE_PATH"

    /** The module cache SwiftPM passes to the compiler of a package manifest, `ManifestLoader.swift` of SwiftPM. */
    private const val SWIFTPM_MODULE_CACHE = "SWIFTPM_MODULECACHE_OVERRIDE"
    private const val GRADLE_BIND_ADDRESS = "GRADLE_DAEMON_BIND_ADDRESS"
    private const val IPV6_LOOPBACK = "::1"
    private const val ZSH_TEMP_PREFIX = "TMPPREFIX"
    private const val DOT_GIT = ".git"
    private const val GITDIR = "gitdir:"
    private const val COMMONDIR = "commondir"

    /** The files of git's global config under the home folder, which git reads; `.config/git/credentials` is a secret. */
    private val GIT_GLOBAL_CONFIG = listOf(".gitconfig", ".config/git/config", ".config/git/ignore", ".config/git/attributes")

    /**
     * The only entry a hook may write in the project's git folder (m5-24, narrowed in rounds 2 and 4 of the review of
     * #220): the lock of `scripts/hooks/worktree-lock.sh`, whose prefix covers its `.takeover` guard and a stale lock moved
     * aside (`.stale.<pid>`). The clone mode hooks need nothing else there, and the worktree mode, which writes branches,
     * is refused under a sandbox (m5-20). No ref, not even the issue branches: Loop's own git writes `refs/heads/loop/` and
     * its reflogs host side between hooks, so a link a hook planted there would send that write anywhere.
     */
    private const val HOOK_LOCK = "loop-worktree-hooks.lock"

    /**
     * The bounds of the walk for a planted link before each hook: the paths of the hook lock's entries, and how deep below
     * an entry. The scripts make a lock folder with a pid file or two, a takeover guard and a stale lock moved aside.
     */
    private const val LOCK_MAX_ENTRIES = 100
    private const val LOCK_MAX_DEPTH = 4

    /**
     * What git runs, or takes its orders from, in a git folder: never writable by a hook, whatever allows it, so a hook
     * cannot plant a git hook, a `core.hooksPath`, a `core.fsmonitor` or an include that the operator's own git runs later
     * outside any sandbox. `worktrees` is whole: a record's `config.worktree` is read by git in the work tree its
     * `gitdir` names, and `git worktree repair` points a folder of the operator at a planted record, so no path in it is
     * writable, a stale record or the workspace's own included. Folders, then files.
     */
    private val GIT_ORDER_FOLDERS = listOf("hooks", "info", "modules", "worktrees")
    private val GIT_ORDER_FILES = listOf("config", "config.worktree")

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
    ): Result<SandboxProfile> = build(Process.AGENT, sandbox, deny, needs, attempt, host)

    /**
     * The hook profile (m5-24, story 153), built from the agent's with no runner needs, for the workspace hooks
     * (`after_create`, `before_run`, `after_run`, `before_remove`) run in the [attempt]'s workspace of the [project], the
     * folder of `WORKFLOW.md`. On top of the agent's rules, in the project's git folder ([gitFolder]) only what Loop's hook
     * scripts need is writable ([HOOK_LOCK]), and never what git runs or takes its orders from
     * ([GIT_ORDER_FOLDERS], [GIT_ORDER_FILES]), the worktree records included. The project is readable, `.loop/issues/` and
     * `.git/config` included, since it holds the scripts Loop's own workflow runs, and so are git's global config files,
     * never writable, since git stops on a global config it cannot read. Every other path of the project stays unwritable,
     * the other workspaces in it denied, and `~/.profile`, which may export what the hook environment strips, unreadable.
     * Fails like [agent], when Loop's keychain file sits inside the project, and when an entry of the hook lock, or a path
     * inside one, is a symbolic link or cannot be listed ([plantedLink]).
     */
    fun hook(
        sandbox: SandboxConfig,
        deny: DenyList,
        attempt: AttemptPaths,
        host: HostPaths,
        project: Path,
    ): Result<SandboxProfile> {
        // The git folder is resolved once, then the lock is named by text from it, never resolved: a hook can make it a
        // link, which a profile built through it would open to the next hook (review round 3 of #220). A link there, or
        // inside the lock folder, is refused as well, so no hook runs beside one.
        val git = gitFolder(project)?.let(::real)
        git?.let(::plantedLink)?.let { return Result.failure(IllegalArgumentException(it)) }
        val extra =
            Extra(
                opened = listOf("the project folder" to listOf(project)),
                // A hook runs in a session of its own (SessionProcess), with no controlling terminal, so its sh opens the
                // terminal device to no terminal: allowed, as for a check, never a denial of each hook (review round 5).
                writable =
                    listOfNotNull(git).map { SandboxPath(it.resolve(HOOK_LOCK).toString(), Match.Prefix) } +
                        SandboxPath(DEVICE_TTY, Match.Literal),
                readable =
                    listOf(subpath(project)) + listOfNotNull(git).map(::subpath) + GIT_GLOBAL_CONFIG.map { literal(host.home.resolve(it)) },
                readOnly =
                    git
                        ?.let { folder ->
                            GIT_ORDER_FOLDERS.map { subpath(folder.resolve(it)) } + GIT_ORDER_FILES.map { literal(folder.resolve(it)) }
                        }.orEmpty(),
                process = "a hook",
            )
        return build(Process.AGENT, sandbox, deny, SandboxNeeds.NONE, attempt, host, extra = extra)
    }

    /**
     * The git profile (Loop-302): the profile of every git Loop runs for itself in the [attempt]'s workspace, so a filter,
     * a `process` filter or a merge driver the clone's config names runs here, never as the operator. Not the check
     * profile, which grants more than git needs and keeps the global git config closed. Writable: the workspace, the
     * attempt's temporary folder (one per git call), the device files git opens, and [writable], the folders a `loop
     * replay` site needs written beside it. Readable: the workspace, the four files of git's global config, which git
     * stops without, the objects the clone borrows from the project ([AttemptPaths.sharedObjects]), never writable, and
     * [readable]. No network but the loopback interface, with nothing listening for it. `LOOP_HOME`, the workspace root,
     * Loop's keychain file, the holdout folder, the home folder's secrets and `sandbox.deny_read` are denied as in every
     * profile; so is the rest of the home folder. Fails like [agent], when Loop's keychain file sits inside a folder it
     * opens, and when the workspace is a link or sits in one.
     */
    fun git(
        sandbox: SandboxConfig,
        deny: DenyList,
        attempt: AttemptPaths,
        host: HostPaths,
        writable: List<Path> = emptyList(),
        readable: List<Path> = emptyList(),
    ): Result<SandboxProfile> {
        val workspace =
            LinkedWorkspace
                .resolve(attempt.workspace, attempt.workspaceRoot)
                .getOrElse { return Result.failure(IllegalArgumentException(it.message, it)) }
        val opened = listOf("the workspace" to listOf(workspace), "a replay site" to writable + readable)
        keychainRefusal(host.keychainFile, opened, "Loop's git")?.let { return Result.failure(WorkflowError.InvalidConfig(it)) }
        widening(attempt, workspace, host)?.let { return Result.failure(IllegalArgumentException(it)) }
        val everyWritten = listOf(attempt.temp, workspace, host.userTemp, host.userCache)
        val (denyReadPaths) =
            resolvedPaths(listOf("sandbox.deny_read" to sandbox.denyRead), everyWritten).getOrElse { return Result.failure(it) }
        val home = host.home
        val ownWorkspace = SandboxPath(workspace.toString(), Match.Subpath)
        val extraWritable = writable.map(::subpath)
        val extraReadable = readable.map(::subpath)
        val writes =
            listOf(ownWorkspace, subpath(attempt.temp)) + extraWritable +
                DEVICE_FILES.map { SandboxPath(it, Match.Literal) } + SandboxPath(DEVICE_FDS, Match.Subpath)
        val reads =
            listOf(ownWorkspace) + extraReadable + attempt.sharedObjects.map(::subpath) +
                GIT_GLOBAL_CONFIG.map { literal(home.resolve(it)) }
        val readOnly = attempt.sharedObjects.map(::subpath) + sharedNodes(host)
        val exceptions = listOf(ownWorkspace, subpath(attempt.temp)) + extraWritable + extraReadable
        val secrets =
            SECRET_FOLDERS.map { subpath(home.resolve(it)) } +
                SECRET_FILES.map { literal(home.resolve(it)) } +
                withRealPath(host.keychainFile).map { SandboxPath(it.toString(), Match.Literal) } +
                subpath(attempt.holdouts) + denyReadPaths.map(::resolved)
        val allowed = writes + reads + readOnly + exceptions
        return Result.success(
            SandboxProfile(
                writable = writes.distinct(),
                readable = reads.distinct(),
                readOnly = readOnly.distinct(),
                unwritable = toolCaches(host),
                closed = listOf(subpath(home)),
                denied = deniedFolders(attempt, host).map { (folder, match) -> SandboxPath(folder.toString(), match) }.distinct(),
                exceptions = exceptions.distinct(),
                secrets = secrets.distinct(),
                metadata = ancestors(allowed.filter { it.match != Match.Prefix }.map { it.path }),
                deniedExecutables = deniedExecutables(deny, host),
                deniedOperations = DENIED_OPERATIONS,
                machServices = GIT_MACH_SERVICES,
                network = SandboxNetwork.CLOSED,
                pinned = listOf(SandboxPath(workspace.toString(), Match.Literal)),
                // gh:334: the fixed system noise, denied silently as in every profile.
                silentRead = silentRead(home),
                silentWrite = SILENT.write,
                silentMachServices = SILENT.machServices,
            ),
        )
    }

    /** The mach services git looks up: the user and group lookups, the per user folders, notifications and the log. */
    private val GIT_MACH_SERVICES: List<String> =
        listOf(
            "com.apple.system.opendirectoryd.libinfo",
            "com.apple.system.opendirectoryd.membership",
            "com.apple.bsd.dirhelper",
            "com.apple.system.notification_center",
            "com.apple.logd",
        )

    /**
     * Why no hook may run with the real git folder [git]: an entry of the hook lock's prefix, the only entries the hook
     * profile makes writable there, or a path inside one, is a symbolic link, or cannot be listed and could hide one.
     * Loop's hook scripts never make a link there, so one was planted by an earlier hook. The walk is bounded (review
     * round 5 of #220): more than [LOCK_MAX_ENTRIES] entries, or a path deeper than [LOCK_MAX_DEPTH] below a lock entry,
     * is more than the scripts ever make, and is refused too. Null when none is.
     */
    private fun plantedLink(git: Path): String? {
        val refusal = "the hook profile refuses to start a hook"
        val locks =
            runCatching { Files.newDirectoryStream(git, "$HOOK_LOCK*").use { stream -> stream.take(LOCK_MAX_ENTRIES + 1) } }
                .getOrElse { return "cannot list $git to look for a planted link, so $refusal: ${it.message ?: it}" }
        var seen = locks.size
        for (lock in locks.sorted()) {
            if (seen > LOCK_MAX_ENTRIES) break
            // A walk that never follows a link, so it sees each one as itself, one level deeper than the bound so a deeper
            // path shows. A lock another hook releases meanwhile vanishes under it, which is no link: the rules, named by
            // text, stay the guard either way.
            val entries =
                runCatching {
                    Files.walk(lock, LOCK_MAX_DEPTH + 1).use { all -> all.skip(1).limit((LOCK_MAX_ENTRIES + 1 - seen).toLong()).toList() }
                }.getOrElse {
                    if (it is NoSuchFileException || it.cause is NoSuchFileException) return@getOrElse emptyList()
                    return "cannot list $lock to look for a planted link, so $refusal: ${it.message ?: it}"
                }
            seen += entries.size
            val link = (listOf(lock) + entries).firstOrNull(Files::isSymbolicLink)
            if (link != null) {
                return "$link is a symbolic link, which Loop's hook scripts never make, so an earlier hook planted it; " +
                    "$refusal beside it: remove the link"
            }
            entries.firstOrNull { lock.relativize(it).nameCount > LOCK_MAX_DEPTH }?.let {
                return "$it is deeper than $LOCK_MAX_DEPTH levels below $lock, which Loop's hook scripts never make, so " +
                    "$refusal beside it: remove $lock"
            }
        }
        if (seen > LOCK_MAX_ENTRIES) {
            return "the hook lock entries of $git hold more than $LOCK_MAX_ENTRIES paths, which Loop's hook scripts never " +
                "make, so $refusal: remove the entries named $HOOK_LOCK*"
        }
        return null
    }

    /**
     * The git folder of the [project], the one its refs live in: `.git` when it is a folder, else, for a `.git` file
     * (a linked worktree), the common folder its `gitdir:` names, through that folder's `commondir` when it has one. Null
     * when the project has no `.git` or a file that names no folder.
     */
    fun gitFolder(project: Path): Path? = gitDir(project)?.let(::commonDir)

    /** The git folder of the [project] itself: `.git` when a folder, else the folder its `.git` file names; null for none. */
    private fun gitDir(project: Path): Path? {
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
        return project.resolve(named).normalize().takeIf { it.isDirectory() }
    }

    /** The common folder of the git folder [own]: the folder its `commondir` names, else [own] itself. */
    private fun commonDir(own: Path): Path {
        val common =
            runCatching { Files.readAllLines(own.resolve(COMMONDIR)) }
                .getOrNull()
                ?.firstOrNull()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        return common?.let { own.resolve(it).normalize() }?.takeIf { it.isDirectory() } ?: own
    }

    /**
     * What a profile built from the agent's adds: paths it [opened] by name, [writable], [readable] and [readOnly] rules,
     * the last never writable whatever allows them, and the [process] named in a refusal.
     */
    private data class Extra(
        val opened: List<Pair<String, List<Path>>> = emptyList(),
        val writable: List<SandboxPath> = emptyList(),
        val readable: List<SandboxPath> = emptyList(),
        val readOnly: List<SandboxPath> = emptyList(),
        val process: String = "the agent",
    )

    /**
     * The read only profile of a merge risk reviewer (m5-19): the agent's rules, but no writable path except the
     * [attempt]'s temporary folder and the state its runtime declares in [needs] (Claude Code's keychain folder and the
     * locks of its secure storage, Loop-300), the workspace readable only, `sandbox.writable` readable only, no broker
     * socket and nothing of `LOOP_HOME`. The system's sockets [needs] declares stay reachable (m5-21, Codex's DNS).
     * Fails like [agent].
     */
    fun reviewer(
        sandbox: SandboxConfig,
        deny: DenyList,
        needs: SandboxNeeds,
        attempt: AttemptPaths,
        host: HostPaths,
    ): Result<SandboxProfile> =
        build(
            Process.REVIEWER,
            sandbox,
            deny,
            needs,
            attempt.copy(brokerSocket = null, loopHomeNeeds = emptyList(), networkProxy = false),
            host,
        )

    /**
     * The profile of a process Loop starts in a runner's agent home outside any attempt (m5-19): the setup of its
     * keychain, whose [needs] write the agent home whole, and the owner's sign in, whose [needs] are the runtime's agent
     * needs. Never more reach than an agent: the home folder closed but the agent home ([SandboxNeeds.home]), what the
     * [sandbox] block opens to reading and the process's own temporary folder [temp]; writable only the state of
     * [needs] and [temp]; `~/Library/Keychains`, `LOOP_HOME` ([loopHome]) but the agent home, Loop's entries in the
     * temporary folders and the Gradle daemons denied, the secrets unreadable, the executables of [deny] and the
     * [DENIED_OPERATIONS] refused. The owner's `~/Library/Preferences` is never writable, so a mistake of `security` cannot
     * change the owner's search list or default keychain. The system's sockets [needs] declares are reachable (m5-21,
     * Codex's sign in resolves its login's host), never a broker's. Fails when [needs] has no agent home or the agent home is or
     * holds a denied folder or the home folder.
     */
    fun agentHome(
        sandbox: SandboxConfig,
        deny: DenyList,
        needs: SandboxNeeds,
        loopHome: Path,
        temp: Path?,
        host: HostPaths,
    ): Result<SandboxProfile> {
        val agentHome = needs.home ?: return Result.failure(IllegalArgumentException("the runtime declares no agent home"))
        val denied =
            listOf(
                real(host.userTemp).resolve(LOOP_ENTRY_PREFIX) to Match.Prefix,
                real(Path.of("/tmp")).resolve(LOOP_ENTRY_PREFIX) to Match.Prefix,
                real(loopHome) to Match.Subpath,
                real(host.home.resolve(KEYCHAINS)) to Match.Subpath,
            ) + host.gradleUserHomes.map { real(it.resolve(GRADLE_DAEMON)) to Match.Subpath }
        val real = real(agentHome)
        (denied.map { (folder, match) -> if (match == Match.Prefix) folder.parent else folder } + listOf(real(host.home)))
            .firstOrNull { it.startsWith(real) }
            ?.let { held ->
                return Result.failure(IllegalArgumentException("the agent home $agentHome is or holds $held; give it a folder of its own"))
            }
        val home = host.home
        // Review round 7 of #220: read only and deny read paths pass the same link test as in the agent's profile.
        val (readOnlyPaths, denyReadPaths) =
            resolvedPaths(
                listOf("sandbox.read_only" to sandbox.readOnly, "sandbox.deny_read" to sandbox.denyRead),
                listOfNotNull(temp) + listOf(host.userTemp, host.userCache) + needs.stateFolders,
            ).getOrElse { return Result.failure(it) }
        val writable =
            needs.stateFolders.map(::nodeSubpath) + listOfNotNull(temp).map(::subpath) + needs.stateFiles.map(::prefix) +
                needs.stateLocks.map(::node) + DEVICE_FILES.map { SandboxPath(it, Match.Literal) } + SandboxPath(DEVICE_FDS, Match.Subpath)
        val readable =
            (listOf(agentHome) + listOfNotNull(temp) + sandbox.readHome).map(::subpath) + readOnlyPaths.map(::resolved) +
                needs.login.map(::fileOrFolder)
        val readOnly = sharedNodes(host)
        val unwritable = needs.config.map(::nodeSubpath) + toolCaches(host)
        val exceptions = (listOf(agentHome) + listOfNotNull(temp)).map(::subpath)
        val secrets =
            SECRET_FOLDERS.map { subpath(home.resolve(it)) } +
                SECRET_FILES.map { literal(home.resolve(it)) } +
                withRealPath(host.keychainFile).map { SandboxPath(it.toString(), Match.Literal) } +
                denyReadPaths.map(::resolved)
        val allowed = writable + readable + readOnly + exceptions
        return Result.success(
            SandboxProfile(
                writable = writable.distinct(),
                readable = readable.distinct(),
                readOnly = readOnly.distinct(),
                unwritable = unwritable.distinct(),
                locks = needs.stateLocks.map(::node).distinct(),
                closed = listOf(subpath(home)),
                denied = denied.map { (folder, match) -> SandboxPath(folder.toString(), match) }.distinct(),
                exceptions = exceptions.distinct(),
                secrets = secrets.distinct(),
                metadata = ancestors(allowed.filter { it.match != Match.Prefix }.map { it.path }),
                deniedExecutables = deniedExecutables(deny, host),
                deniedOperations = DENIED_OPERATIONS,
                machServices = needs.machServices,
                // Outside any attempt, so no network proxy: the owner's sign in reaches the runtime's login hosts.
                network = SandboxNetwork.BEFORE_PROXY,
                pseudoTerminal = needs.pseudoTerminal,
                // m5-21: the system sockets the runtime declares, the DNS resolver's for Codex's sign in; never a broker.
                unixSockets = needs.unixSockets.map { real(it).toString() }.distinct(),
                // Loop-252: no process renames, deletes or replaces a state folder it writes.
                pinned = needs.stateFolders.map(::node).distinct(),
                // gh:334: the fixed system noise, denied silently as in every profile.
                silentRead = silentRead(home),
                silentWrite = SILENT.write,
                silentMachServices = SILENT.machServices,
            ),
        )
    }

    /**
     * The profile of a visible check (m5-23, story 153): the agent's writable paths, its workspace (a real `.scratch/` in
     * it included, never the target of a `.scratch` link), `sandbox.writable`, the check's own temporary folder
     * ([AttemptPaths.temp]) and the user temporary and cache folders, writable. Nothing of a runner: no state folder, no
     * login, no agent home, no generated file and no broker socket. The rest is the agent's: `gh` and the git credential
     * helpers denied, `~/Library/Keychains` denied, the login keychain included, the [DENIED_OPERATIONS] refused, Loop's
     * entries in the temporary folders, `LOOP_HOME` and the other workspaces denied, the holdout folder unreadable, the
     * same network rule. Of the mach services only [CHECK_MACH_SERVICES].
     *
     * m5-26: a check that holds a resource gets what its provider declares for it, [resource]: its mach services, the
     * CoreSimulator ones of an iOS simulator for example, its Unix sockets, the test runner's of a booted simulator, a
     * pseudo terminal when it opens one, the other processes of the machine when it watches one, and its folders
     * writable, each pinned like the workspace, so no check swaps one for a link that the next profile would follow. A
     * folder inside one the check already writes, by its path or its real path, gets no rule of its own
     * ([grantedFolders]). Fails like [agent], also when Loop's keychain file sits inside a granted folder or a granted
     * path is relative.
     *
     * m5-40: the check's own temporary folder is pinned like the workspace, so no check moves it away and puts another
     * folder at its name. A check connects to no Unix socket but the literal ones a resource grants, none in its own
     * folder either: Seatbelt matches a socket by its path at connect time, and a check could move a socket of an outside
     * listener, or a folder holding one, from any folder it writes to an allowed path.
     */
    fun check(
        sandbox: SandboxConfig,
        deny: DenyList,
        attempt: AttemptPaths,
        host: HostPaths,
        resource: ResourceSandboxNeeds = ResourceSandboxNeeds.NONE,
    ): Result<SandboxProfile> = checkProfile(Process.CHECK, sandbox, deny, attempt, host, resource)

    /**
     * The profile of a holdout check (m5-23): the [check] profile, but the holdout folder ([AttemptPaths.holdouts]) is
     * readable, and never writable. The only profile that reads it. A holdout that holds a resource gets its [resource]
     * needs as a check does, and with an iOS simulator the cost of the iOS check profile (m5-26). Its temporary folder is
     * pinned as a check's is (m5-40). Fails like [check].
     */
    fun holdout(
        sandbox: SandboxConfig,
        deny: DenyList,
        attempt: AttemptPaths,
        host: HostPaths,
        resource: ResourceSandboxNeeds = ResourceSandboxNeeds.NONE,
    ): Result<SandboxProfile> = checkProfile(Process.HOLDOUT, sandbox, deny, attempt, host, resource)

    /**
     * The folders of [granted], what a resource grants a check, that get rules of their own in the check profile under
     * [sandbox] for the [attempt] (m5-26): those outside every folder the check already writes, its workspace, its
     * temporary folder, the user temporary and cache folders and `sandbox.writable`, by their path and their real path.
     * One inside is writable already, and a rule of its own would follow a link a process made there to its target, a
     * folder of the home for example. The profile's build makes each missing one, never through a link, so it can be
     * pinned (review round 6 of #220).
     */
    fun grantedFolders(
        sandbox: SandboxConfig,
        attempt: AttemptPaths,
        host: HostPaths,
        granted: List<Path>,
    ): List<Path> {
        val written =
            (listOf(attempt.workspace, attempt.temp, host.userTemp, host.userCache) + sandbox.writable).flatMap(::withRealPath)
        return granted.filter { path -> withRealPath(path).none { form -> written.any { form.startsWith(it) } } }.distinct()
    }

    private fun checkProfile(
        process: Process,
        sandbox: SandboxConfig,
        deny: DenyList,
        attempt: AttemptPaths,
        host: HostPaths,
        resource: ResourceSandboxNeeds,
    ): Result<SandboxProfile> {
        (resource.writable + resource.unixSockets).firstOrNull { !it.isAbsolute }?.let {
            return Result.failure(IllegalArgumentException("a resource grants the relative path $it, which names no folder or socket"))
        }
        val needs =
            CHECK_NEEDS.copy(
                machServices = (CHECK_MACH_SERVICES + resource.machServices).distinct(),
                unixSockets = resource.unixSockets.distinct(),
                pseudoTerminal = resource.pseudoTerminal,
            )
        val paths = checkPaths(attempt)
        return build(process, sandbox, deny, needs, paths, host, grantedFolders(sandbox, paths, host, resource.writable))
            .map { it.copy(otherProcesses = resource.otherProcesses) }
    }

    /** What a check needs beyond the attempt's paths: the mach services of a build tool, nothing else. */
    private val CHECK_NEEDS = SandboxNeeds(machServices = CHECK_MACH_SERVICES)

    /** The [attempt]'s paths a check gets: none of a runner's, no generated file, no broker socket, nothing of `LOOP_HOME`. */
    private fun checkPaths(attempt: AttemptPaths): AttemptPaths =
        attempt.copy(
            loopHomeNeeds = emptyList(),
            settingsFile = null,
            brokerSocket = null,
            runnerFiles = emptyList(),
            tools = emptyList(),
        )

    /**
     * Which process a profile is for: the agent, a check and a holdout check write the workspace, the reviewer only reads
     * it, and only a holdout check reads the holdout folder.
     */
    private enum class Process { AGENT, REVIEWER, CHECK, HOLDOUT }

    /**
     * The file name of the system DNS resolver's socket, `/private/var/run/mDNSResponder`, which Codex, Claude Code and
     * agy declare (m5-21, Loop-296, Loop-311).
     */
    private const val DNS_SOCKET = "mDNSResponder"

    private fun build(
        process: Process,
        sandbox: SandboxConfig,
        deny: DenyList,
        needs: SandboxNeeds,
        attempt: AttemptPaths,
        host: HostPaths,
        granted: List<Path> = emptyList(),
        extra: Extra = Extra(),
    ): Result<SandboxProfile> {
        val writes = process != Process.REVIEWER
        val loopTools = if (process == Process.AGENT) attempt.tools else emptyList()
        val holdout = process == Process.HOLDOUT
        val holdouts = if (holdout) listOf(attempt.holdouts) else emptyList()
        // The workspace is resolved once, and every rule of it is built from this value, never from its path again: a
        // process that swaps it for a link after the check would move a later rule to the link's target.
        val workspace =
            LinkedWorkspace
                .resolve(attempt.workspace, attempt.workspaceRoot)
                .getOrElse { return Result.failure(IllegalArgumentException(it.message, it)) }
        val opened =
            listOf(
                "sandbox.writable" to sandbox.writable,
                "sandbox.read_only" to sandbox.readOnly,
                "sandbox.read_home" to sandbox.readHome,
            ) +
                listOf(
                    "the workspace" to listOf(workspace),
                    "the runner's state folders" to needs.stateFolders + needs.stateFiles + needs.stateLocks,
                    "the runner's agent home" to listOfNotNull(needs.home),
                    "the paths a resource grants" to granted,
                    "the holdout folder" to holdouts,
                    LOOP_TOOLS to loopTools,
                ) + extra.opened
        keychainRefusal(host.keychainFile, opened, extra.process)?.let { return Result.failure(WorkflowError.InvalidConfig(it)) }
        widening(attempt, workspace, host, holdouts)?.let { return Result.failure(IllegalArgumentException(it)) }
        homeRefusal(needs, attempt, host)?.let { return Result.failure(IllegalArgumentException(it)) }

        // Review rounds 5 and 6 of #220: each folder written by a rule of its own is resolved once, here, like the
        // workspace, one link at a time, and every rule of it is built from that value. A process could otherwise move it,
        // or a folder above it, away, leave a link in its place, and the next profile would make the link's target
        // writable. The reviewer writes only its temporary folder, but reads through the same links, so a link is judged
        // against every folder some process of the attempt writes.
        val everyWritten = listOf(attempt.temp, workspace, host.userTemp, host.userCache)
        val written = if (writes) everyWritten else listOf(attempt.temp)
        val (ownWritable, ownGranted, ownState) =
            ownFolders(
                listOf("sandbox.writable" to sandbox.writable, "a resource" to granted, "the runner" to needs.stateFolders),
                written,
                everyWritten,
                attempt.workspaceRoot,
            ).getOrElse { return Result.failure(it) }
        // Review round 7 of #220: a read only or deny read path through a link a process swapped would read, or leave
        // readable, the folder the process picked.
        val (readOnlyPaths, denyReadPaths) =
            resolvedPaths(listOf("sandbox.read_only" to sandbox.readOnly, "sandbox.deny_read" to sandbox.denyRead), everyWritten)
                .getOrElse { return Result.failure(it) }
        // The same for the folders of Loop's own tools, real paths when Loop read them: one that became a link is refused.
        val toolPaths =
            resolvedPaths(listOf(LOOP_TOOLS to loopTools), everyWritten)
                .getOrElse { return Result.failure(it) }
                .flatten()
        // Review round 6 of #220: the pin keeps a process from making its own folder, so Loop makes a missing one first.
        if (writes) {
            (ownWritable + ownGranted).firstNotNullOfOrNull(::makeFolder)?.let { return Result.failure(IllegalArgumentException(it)) }
        }
        // m5-40: a check's own temporary folder too, by the real path its rule names, so no check moves it away and puts
        // another folder at its name.
        val ownTemp = if (process == Process.CHECK || process == Process.HOLDOUT) listOf(real(attempt.temp)) else emptyList()
        val pinned = listOf(workspace) + ownWritable + ownGranted + ownState + ownTemp

        val home = host.home
        // The workspace's subpath covers a real `.scratch/` in it. Never a rule of its own: a `.scratch` the agent or a
        // check made a link would get its target's real path, the home folder for example, writable in the next profile.
        val ownWorkspace = SandboxPath(workspace.toString(), Match.Subpath)
        val owned = if (writes) listOf(ownWorkspace) + (ownWritable + ownGranted).map(::resolved) else emptyList()
        val shared = if (writes) listOf(subpath(host.userTemp), subpath(host.userCache)) else emptyList()
        // A check's `sh` opens the terminal device as it starts, bash and zsh both. The check runs in a session of its own
        // (SessionProcess), with no controlling terminal, so the open reaches none: allowed, never a denial of each check.
        val checks = process == Process.CHECK || process == Process.HOLDOUT
        val terminal = if (checks) listOf(SandboxPath(DEVICE_TTY, Match.Literal)) else emptyList()
        val writable =
            owned + subpath(attempt.temp) + ownState.map(::resolved) + needs.stateFiles.map(::prefix) +
                needs.stateLocks.map(::node) + extra.writable +
                shared + DEVICE_FILES.map { SandboxPath(it, Match.Literal) } + SandboxPath(DEVICE_FDS, Match.Subpath) + terminal
        val generated = listOfNotNull(attempt.settingsFile) + attempt.runnerFiles
        val generatedRules = generated.flatMap { listOf(node(it), literal(it)) }.distinct()
        val readable =
            listOf(ownWorkspace) +
                (ownState + ownWritable).map(::resolved) + (sandbox.readHome + attempt.sharedObjects).map(::subpath) +
                needs.stateFiles.map(::prefix) + needs.login.map(::fileOrFolder) +
                listOfNotNull(needs.home).map(::subpath) + extra.readable
        // The generated files carry the attempt's deny list and its broker token: readable again as an exception, never
        // writable, though the user temporary folder they sit in is. Including each node alongside its real literal
        // allows a symlinked runner binary inside the closed home folder to be traversed and read without opening its
        // containing directory (Loop-316).
        // The holdout folder of a holdout check is readable again as an exception, never writable.
        val readOnly =
            (readOnlyPaths + toolPaths).map(::resolved) + generatedRules +
                (if (writes) emptyList() else listOf(ownWorkspace)) + holdouts.map(::subpath) + sharedNodes(host) + extra.readOnly
        // Loop-252: the runner's config, the agent home's and its session's, is never writable and opens no read: the
        // folders that hold it are readable already, and a rule that also read would open a link's target.
        val unwritable = needs.config.map(::nodeSubpath) + toolCaches(host)
        val denied = deniedFolders(attempt, host).map { (folder, match) -> SandboxPath(folder.toString(), match) }
        // The agent home sits in LOOP_HOME, which every profile denies: readable again, and writable again where it is
        // also writable, its state.
        val exceptions =
            listOf(ownWorkspace, subpath(attempt.temp)) +
                generatedRules +
                attempt.loopHomeNeeds.map(::subpath) +
                listOfNotNull(needs.home).map(::subpath) +
                holdouts.map(::subpath)
        val secrets =
            SECRET_FOLDERS.map { subpath(home.resolve(it)) } +
                SECRET_FILES.map { literal(home.resolve(it)) } +
                withRealPath(host.keychainFile).map { SandboxPath(it.toString(), Match.Literal) } +
                (if (holdout) emptyList() else listOf(subpath(attempt.holdouts))) +
                denyReadPaths.map(::resolved)
        // m5-33 and review round 1 of #277: a process of an attempt reaches only loopback, behind the attempt's network
        // proxy or, with none running, with no way out at all; never open. Only the merge risk reviewer, outside the
        // attempt, keeps open outbound for its model API.
        val network =
            when {
                attempt.networkProxy -> SandboxNetwork.PROXY
                process == Process.REVIEWER -> SandboxNetwork.BEFORE_PROXY
                else -> SandboxNetwork.CLOSED
            }
        // m5-21: the broker's socket, the only one of Loop's, then the system's sockets the runtime declares (Codex's DNS).
        // Only to loopback, the DNS resolver's socket is left out: the proxy resolves the names, and a lookup of a name made
        // of data would carry it out past the proxy.
        val declared =
            needs.unixSockets.filterNot { network.outbound == SandboxNetwork.Outbound.Loopback && it.fileName?.toString() == DNS_SOCKET }
        val sockets = (listOfNotNull(attempt.brokerSocket) + declared).map { real(it).toString() }.distinct()
        val allowed = writable + readable + readOnly + exceptions
        return Result.success(
            SandboxProfile(
                writable = writable.distinct(),
                readable = readable.distinct(),
                readOnly = readOnly.distinct(),
                unwritable = unwritable.distinct(),
                locks = needs.stateLocks.map(::node).distinct(),
                closed = listOf(subpath(home)),
                denied = denied.distinct(),
                exceptions = exceptions.distinct(),
                secrets = secrets.distinct(),
                metadata = ancestors(allowed.filter { it.match != Match.Prefix }.map { it.path } + sockets),
                deniedExecutables = deniedExecutables(deny, host),
                deniedOperations = DENIED_OPERATIONS,
                machServices = needs.machServices,
                unixSockets = sockets,
                network = network,
                pseudoTerminal = needs.pseudoTerminal,
                // m5-26, review round 5 of #220 and Loop-252: the workspace and each folder written by a rule of its own, a
                // sandbox.writable or granted folder and the runner's state folders, are pinned by the real path their rules
                // name, so no process moves one away and leaves a link for the next profile; a check's own temporary folder
                // too (m5-40).
                pinned = pinned.map { SandboxPath(it.toString(), Match.Literal) }.distinct(),
                // gh:334: the fixed system noise, denied silently; a check's or a hook's /dev/tty allow above still wins.
                silentRead = silentRead(home),
                silentWrite = SILENT.write,
                silentMachServices = SILENT.machServices,
            ),
        )
    }

    /**
     * The folders of each list of [named], a source and its folders, that get rules of their own, each resolved once to
     * its real path one link at a time ([resolvedPaths]), or a failure naming the link when one of them cannot be trusted
     * (review rounds 5, 6 and 7 of #220). It is itself a symbolic link: a process that writes a folder by a rule of its own
     * can move it away and leave a link in its place, and a profile built through the link would make its target
     * writable. Or a link on its way fails [resolvedPaths].
     *
     * A folder inside another folder some process of the run writes, one of [base], the workspace root ([workspaceRoot],
     * every issue's workspace) or a folder of [named], gets no rule of its own: it is writable already through that
     * folder, or it is another issue's and stays out of reach.
     */
    private fun ownFolders(
        named: List<Pair<String, List<Path>>>,
        base: List<Path>,
        everyWritten: List<Path>,
        workspaceRoot: Path,
    ): Result<List<List<Path>>> {
        for ((source, folders) in named) {
            val link = folders.map { it.toAbsolutePath().normalize() }.firstOrNull(Files::isSymbolicLink) ?: continue
            return Result.failure(
                IllegalArgumentException(
                    "the symbolic link $link, to ${linkTarget(link)}, stands where $source names a folder to write: a " +
                        "profile never follows a link a process may have left in place of such a folder; name its real " +
                        "path, or remove the link",
                ),
            )
        }
        val walked = resolvedPaths(named, everyWritten).getOrElse { return Result.failure(it) }
        val written = (base.map(::real) + listOf(real(workspaceRoot)) + walked.flatten()).distinct()
        return Result.success(walked.map { paths -> paths.filter { path -> written.none { inside(path, it) } }.distinct() })
    }

    /**
     * The paths of each list of [named], a source and its paths, each resolved once to its real path one link at a time
     * ([walk]), or a failure naming the link when a link on the way cannot be trusted (review rounds 6 and 7 of #220):
     * - root does not own it: a process of the run, which runs as the owner, may have made it, or may write the folder it
     *   sits in and leave another in its place, and Loop cannot know every folder each process of the run writes, another
     *   issue's workspace, a folder a resource grants to checks or another runner's state folder among them. The system's
     *   own links, `/tmp` and `/var`, are root's;
     * - it sits in, or leads into, a folder some process of the attempt writes, one of [everyWritten] or of [named];
     * - it leads to nothing, since a process could make what it names, and Loop never makes a folder through a link
     *   ([makeFolder]).
     *
     * Every path is compared by its real path, whose case is the one on disk, so a folder written in another case on a
     * case blind volume is the same folder.
     */
    private fun resolvedPaths(
        named: List<Pair<String, List<Path>>>,
        everyWritten: List<Path>,
    ): Result<List<List<Path>>> {
        val walked = named.map { (_, paths) -> paths.map { path -> walk(path).getOrElse { return Result.failure(it) } } }
        val anyWritten = (everyWritten.map(::real) + walked.flatten().map { it.path }).distinct()
        named.zip(walked).forEach { (pair, walks) ->
            for ((path, walk) in pair.second.zip(walks)) {
                for ((link, target) in walk.links) {
                    val why =
                        when {
                            !ownedByRoot(link) ->
                                "which root does not own: a process of the run may have made it, or may change it, and the " +
                                    "next profile would follow it"
                            !Files.exists(target, LinkOption.NOFOLLOW_LINKS) ->
                                "which does not exist: a process could make what it names, and Loop never makes a folder " +
                                    "through a link"
                            else ->
                                anyWritten.firstOrNull { inside(link, it) || inside(target, it) }?.let {
                                    "which sits in or leads into $it, a folder a process writes: that process could change " +
                                        "where the link leads, and the next profile would follow it"
                                }
                        } ?: continue
                    return Result.failure(
                        IllegalArgumentException(
                            "$path, which ${pair.first} names, is reached through the symbolic link $link, to $target, " +
                                "$why; name a path with no such link",
                        ),
                    )
                }
            }
        }
        return Result.success(walked.map { walks -> walks.map { it.path } })
    }

    /** Whether root owns [link] itself, never what it leads to. False when Loop cannot tell. */
    private fun ownedByRoot(link: Path): Boolean =
        runCatching { Files.getAttribute(link, "unix:uid", LinkOption.NOFOLLOW_LINKS) == 0 }.getOrDefault(false)

    /** Whether [path] is strictly inside [folder]. */
    private fun inside(
        path: Path,
        folder: Path,
    ) = path != folder && path.startsWith(folder)

    /** What [link] names, or a sentence when it cannot be read. */
    private fun linkTarget(link: Path): Any = runCatching { Files.readSymbolicLink(link) }.getOrNull() ?: "a path Loop cannot read"

    /** A folder resolved one link at a time: its real [path], a missing end kept as written, and each link on its way with where that link leads, by its real path. */
    private class Walk(
        val path: Path,
        val links: List<Pair<Path, Path>>,
    )

    /** What a refusal calls the folders of [AttemptPaths.tools]. */
    private const val LOOP_TOOLS = "Loop's own install or Java"

    /** At most this many links on the way to one folder, as the system's own bound for a path. */
    private const val MAX_LINKS = 32

    /**
     * [folder] resolved one name at a time from the root, each link read and its target walked in turn, so every link on
     * the way is seen, those inside a link's target included (review round 6 of #220). An existing name is taken with its
     * case on disk. A failure when there are more than [MAX_LINKS] links, or a name changes while Loop reads it.
     */
    private fun walk(folder: Path): Result<Walk> {
        val absolute = folder.toAbsolutePath().normalize()
        val pending = ArrayDeque(absolute.map { it.toString() })
        var current: Path = absolute.root
        val links = mutableListOf<Pair<Path, Path>>()
        while (pending.isNotEmpty()) {
            val name = pending.removeFirst()
            if (name == "" || name == ".") continue
            if (name == "..") {
                current = current.parent ?: current
                continue
            }
            val next = current.resolve(name)
            if (!Files.exists(next, LinkOption.NOFOLLOW_LINKS)) {
                return Result.success(Walk(pending.fold(next) { path, rest -> path.resolve(rest) }.normalize(), links))
            }
            if (Files.isSymbolicLink(next)) {
                if (links.size >= MAX_LINKS) {
                    return Result.failure(IllegalArgumentException("$folder is reached through more than $MAX_LINKS symbolic links"))
                }
                val target =
                    runCatching { Files.readSymbolicLink(next) }
                        .getOrElse { return Result.failure(IllegalArgumentException("Loop could not read the symbolic link $next", it)) }
                links += next to real(current.resolve(target))
                if (target.isAbsolute) current = target.root
                target.reversed().forEach { pending.addFirst(it.toString()) }
                continue
            }
            val onDisk = runCatching { next.toRealPath() }.getOrNull()
            // Review round 7 of #220: the volume may keep a name in another Unicode form than the one written, the same name.
            if (onDisk == null || !nfc(onDisk).equals(nfc(next), ignoreCase = true)) {
                return Result.failure(IllegalArgumentException("$next changed while Loop resolved $folder"))
            }
            current = onDisk
        }
        return Result.success(Walk(current, links))
    }

    /** [path] in Unicode's composed form, to compare a name as the volume does whatever form it keeps. */
    private fun nfc(path: Path): String = Normalizer.normalize(path.toString(), Normalizer.Form.NFC)

    /**
     * Makes [folder], a real path from [walk] with a missing end, one name at a time, each readable and writable by its
     * owner only. Never through a link: a name that became one fails. Null when it is made or already there, else why not.
     */
    private fun makeFolder(folder: Path): String? {
        if (Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) return null
        var existing = folder
        while (!Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) existing = existing.parent ?: return "Loop could not make $folder"
        if (!Files.isDirectory(existing, LinkOption.NOFOLLOW_LINKS)) return "Loop could not make $folder: $existing is not a folder"
        val owner = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
        for (name in existing.relativize(folder)) {
            existing = existing.resolve(name)
            try {
                Files.createDirectory(existing, owner)
            } catch (e: java.nio.file.FileAlreadyExistsException) {
                // Review round 7 of #220: another profile built at once made it. A real folder is what Loop would have made.
                if (!Files.isDirectory(existing, LinkOption.NOFOLLOW_LINKS)) {
                    return "Loop could not make $folder, a folder a process writes, before the process starts: $existing " +
                        "exists and is not a folder, ${e.message}"
                }
            } catch (e: java.io.IOException) {
                return "Loop could not make $folder, a folder a process writes, before the process starts: $existing, ${e.message}"
            }
        }
        return null
    }

    /** A folder already resolved to its real path, as a subpath, never resolved again. */
    private fun resolved(path: Path) = SandboxPath(path.toString(), Match.Subpath)

    /**
     * The user temporary and cache folders themselves, by a literal rule each, never writable in any profile (m5-21): the
     * agent writes what they hold, which a literal rule leaves alone, but no process can rename, delete or replace either
     * folder. Were the user temporary folder movable, a process could move it into its workspace and put a link back, and
     * reach every folder Loop keeps there by the workspace path, its own `loop` entries and another issue's
     * `loop-codex-issue-` or `loop-claude-issue-` folder among them. macOS's `sunlnk` flag on `/var/folders/<x>/<y>/T`
     * stops that rename too, but Loop neither sets nor checks it.
     */
    private fun sharedNodes(host: HostPaths): List<SandboxPath> = listOf(literal(host.userTemp), literal(host.userCache))

    /**
     * The caches of the developer tools in the user temporary and cache folders, read only in every profile: the tool
     * lookup cache of `xcrun`, `xcrun_db` and each entry beside it whose name starts the same, the name of the file it
     * writes before a rename included, then the `clang` and `com.apple.DeveloperTools` folders of the user cache folder.
     * The tools of the owner outside the sandbox read the same files, so only a process outside the sandbox writes them.
     * The two folders stay writable for every other entry, which builds need. A sandboxed process still reads these
     * caches, but [environment] points `xcrun`, clang and SwiftPM at places of the attempt's own. Each rule is the real
     * path of its folder, then the entry's own name as written, never followed, like a runner's config ([nodeSubpath]).
     */
    private fun toolCaches(host: HostPaths): List<SandboxPath> =
        listOf(prefix(host.userTemp.resolve(LOOKUP_CACHE))) + TOOL_CACHE_FOLDERS.map { nodeSubpath(host.userCache.resolve(it)) }

    /**
     * Why the runner's agent home cannot be an exception: it is or holds a denied folder, `LOOP_HOME` or the workspace
     * root for example, or the owner's `~/Library/Keychains`, or it is the owner's home folder. Null when it sits
     * strictly inside or outside each.
     */
    private fun homeRefusal(
        needs: SandboxNeeds,
        attempt: AttemptPaths,
        host: HostPaths,
    ): String? {
        val agentHome = real(needs.home ?: return null)
        val folders = deniedFolders(attempt, host).map { (folder, match) -> if (match == Match.Prefix) folder.parent else folder }
        val held = (folders + listOf(real(host.home))).firstOrNull { it.startsWith(agentHome) } ?: return null
        return "the runner's agent home ${needs.home} is or holds $held, so excepting it would reopen it; give it a folder of its own"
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
     * other workspaces or `LOOP_HOME` whole. A temporary folder equal to the user temporary folder is one, and so is a
     * holdout folder, among the [holdouts] a holdout check excepts, that holds `LOOP_HOME`. Null when each sits strictly
     * inside, or outside, every denied folder. The [workspace] is its real path, already resolved by the caller.
     */
    private fun widening(
        attempt: AttemptPaths,
        workspace: Path,
        host: HostPaths,
        holdouts: List<Path> = emptyList(),
    ): String? {
        val exceptions =
            listOf(Triple("the workspace", attempt.workspace, workspace)) +
                (
                    listOf("the attempt's temporary folder" to attempt.temp) +
                        attempt.loopHomeNeeds.map { "what the attempt needs of LOOP_HOME" to it } +
                        holdouts.map { "the holdout folder" to it }
                ).map { (name, path) -> Triple(name, path, real(path)) }
        for ((name, path, excepted) in exceptions) {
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
     * it wins over one the workflow sets while the rest of its options stay, quoted when its path needs it, and clang's
     * module cache under the same folder unless the workflow names one, and `GRADLE_DAEMON_BIND_ADDRESS` the IPv6
     * loopback address `::1` unless the workflow names one (review round 4 of #277): Gradle's daemon and workers listen
     * there and its client connects there. Its default, `127.0.0.1` on the JVM's dual stack socket, is the IPv4 mapped
     * `::ffff:127.0.0.1`, which Seatbelt's `localhost`, the loopback rule of a profile, does not match on every macOS: an
     * offline Gradle build under the loopback only rule failed on the macOS 26 CI runner and passed on macOS 27. When [env]
     * names the attempt's network proxy ([NetworkProxyEnv.PROXY], m5-33), Gradle's proxy system properties
     * ([NetworkProxyEnv.jvmOptions]) go into
     * `GRADLE_OPTS` before the registry: the JVM reads no proxy variable, and Loop never sets `JAVA_TOOL_OPTIONS`.
     * The variables of `sandbox.env` (m5-39) go over [env] first, so the workflow's copy of a folder wins over one the
     * process would inherit, and Loop's own apply on top of them as on top of [env]: a `GRADLE_OPTS` of `sandbox.env`
     * keeps the registry and the proxy options appended, a `GRADLE_DAEMON_BIND_ADDRESS` of it wins over `::1`.
     * A workflow that names Maven's variables there gets those of [MavenEnv] too, and with a proxy a settings file in [temp].
     * `TMPPREFIX`, where zsh writes the text of a heredoc, a here string and a `=(...)`, is `zsh` in [temp] unless
     * `sandbox.env` names one: zsh does not read `TMPDIR`, and its default, `/tmp/zsh`, is closed by every profile, so a
     * command with a heredoc wrote an empty file. One of [env] is replaced, since it names a folder the profiles close too.
     * Unchanged without a sandbox or under `kind: none`. The agent's environment gets it in the first runner slice in the
     * sandbox (m5-19), every check's in m5-23, every sandboxed hook's in m5-24.
     * Two more variables name a place of the attempt for a cache that is read only in every profile ([toolCaches]), each
     * unless `sandbox.env` names one: [SWIFTPM_MODULE_CACHE] is Loop's module cache of clang, since the manifest compile
     * of `xcodebuild` does not read `CLANG_MODULE_CACHE_PATH`, and [LOOKUP_CACHE] is a file in [temp]. One of [env] is
     * replaced, so a Loop that runs inside a check of another gives its processes places of their own. Only a sandboxed
     * process gets them: host side tools never read a lookup cache that a sandboxed process writes.
     */
    fun environment(
        sandbox: SandboxConfig?,
        env: Map<String, String>,
        workspace: Path,
        temp: Path,
    ): Map<String, String> {
        if (sandbox == null || sandbox.none) return env
        val given = env + sandbox.env
        val scratch = workspace.resolve(SCRATCH)
        val proxy = NetworkProxyEnv.port(given)?.let { NetworkProxyEnv.jvmOptions(it, NetworkProxyEnv.secret(given)) }.orEmpty()
        val loops = (proxy + "-D$REGISTRY_BASE=${scratch.resolve("gradle-daemon")}").joinToString(" ", transform = ::gradleOption)
        val gradleOpts = given[GRADLE_OPTS]?.trim()?.takeIf { it.isNotEmpty() }?.let { "$it $loops" } ?: loops
        val modules = scratch.resolve("clang-module-cache").toString()
        return given + mapOf("TMPDIR" to temp.toString(), GRADLE_OPTS to gradleOpts) +
            (CLANG_MODULE_CACHE to (given[CLANG_MODULE_CACHE] ?: modules)) +
            (SWIFTPM_MODULE_CACHE to (sandbox.env[SWIFTPM_MODULE_CACHE] ?: modules)) +
            (LOOKUP_CACHE to (sandbox.env[LOOKUP_CACHE] ?: temp.resolve(LOOKUP_CACHE).toString())) +
            (GRADLE_BIND_ADDRESS to (given[GRADLE_BIND_ADDRESS] ?: IPV6_LOOPBACK)) +
            (ZSH_TEMP_PREFIX to (sandbox.env[ZSH_TEMP_PREFIX] ?: temp.resolve("zsh").toString())) +
            MavenEnv.of(sandbox.env.keys, given, temp)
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

    /**
     * A runner's state folder or config path (Loop-252): the real path of its folder, then its own name as written, so a
     * link a process made at that name is named itself, never followed to its target. A process can replace a state
     * folder it writes, and Loop builds the next profile from the same path: had the rule followed the link, it would
     * open the target, the owner's files for example.
     */
    private fun nodePath(path: Path): Path {
        val absolute = path.toAbsolutePath().normalize()
        val name = absolute.fileName ?: return real(absolute)
        return real(absolute.parent).resolve(name)
    }

    private fun nodeSubpath(path: Path) = SandboxPath(nodePath(path).toString(), Match.Subpath)

    private fun node(path: Path) = SandboxPath(nodePath(path).toString(), Match.Literal)

    private fun literal(path: Path) = SandboxPath(real(path).toString(), Match.Literal)

    /**
     * A prefix rule of [path]: its folder's real path, then its name as text, never resolved, so a state file a process
     * replaced with a link opens nothing of the link's target (review round 5 of #220).
     */
    private fun prefix(path: Path): SandboxPath {
        val absolute = path.toAbsolutePath().normalize()
        val parent = absolute.parent ?: return SandboxPath(absolute.toString(), Match.Prefix)
        return SandboxPath(real(parent).resolve(absolute.fileName.toString()).toString(), Match.Prefix)
    }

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
