package loop.runner.codex

import loop.api.SandboxNeeds
import loop.api.SandboxPath
import loop.api.SandboxProfile
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories

/**
 * Codex's agent home (m5-21, the owner's decision of 2026-12-04 in the M5 spec): a folder of Loop's,
 * `<LOOP_HOME>/codex-home`, outside every workspace, mode 0700 and excluded from Time Machine, that holds a separate agent
 * login, its own `auth.json`, which the owner signs in once with [SIGN_IN_COMMAND]. Codex runs there only for that sign
 * in, as its `CODEX_HOME`; each issue's Codex home, and each review's, links its `auth.json` to [login] (see
 * [CodexSandbox]), so every attempt runs on the agent login and none reaches the owner's own `~/.codex`, which no
 * profile reads or writes.
 *
 * Loop writes its `config.toml` ([CodexSandbox.CONFIG_TOML], [writeConfig]): the login kept in the file, never in the
 * keychain. Of the agent home a profile writes only what a sign in or a token refresh writes ([refreshFiles]):
 * `auth.json`, its lock `auth.json.lock` and Codex's temporary `.auth-XXXXXX`, renamed over the login. What Codex loads
 * at start there ([config]) is never writable. Loop checks that the login is there by its existence only ([hasLogin]),
 * never reads it, never copies it.
 */
class CodexAgentHome(
    root: Path,
) {
    /** The agent home, absolute: the `CODEX_HOME` of the sign in. */
    val root: Path = root.toAbsolutePath().normalize()

    /** The agent login, which each issue's `auth.json` links to. */
    val login: Path = this.root.resolve(AUTH)

    /** Loop's config of the sign in. */
    val configFile: Path = this.root.resolve(CONFIG_FILE)

    /** What Codex loads as config, instructions or code at start in the agent home: written by Loop, never writable. */
    val config: List<Path> = CodexSandbox.CONFIG.map(this.root::resolve)

    /**
     * What a token refresh writes in the agent home, each a prefix: the login itself and its lock `auth.json.lock`, and
     * the temporary `.auth-XXXXXX` Codex 0.167 renames over it. Nothing else of the agent home is writable.
     */
    val refreshFiles: List<Path> = listOf(login, this.root.resolve(REFRESH_TEMP_PREFIX))

    /**
     * Makes the agent home, mode 0700, and writes Loop's `config.toml`, through a temporary file and a rename: before the
     * sign in and before each start of Codex in the sandbox. Throws when the agent home is a link or not a folder, which
     * Loop never follows.
     */
    fun writeConfig() {
        root.parent.createDirectories()
        HostFolders.own(root)
        HostFolders.replace(configFile, CodexSandbox.CONFIG_TOML)
    }

    /** Throws when the agent home is a link, missing, or not a folder. */
    fun check() = HostFolders.check(root)

    /** Whether the agent login is there, by its existence only: Loop never reads it. A link counts, and fails the start. */
    fun hasLogin(): Boolean = Files.exists(login, LinkOption.NOFOLLOW_LINKS)

    /** Whether the agent login is a regular file, never followed through a link: what a sign in must leave. */
    fun hasLoginFile(): Boolean = Files.isRegularFile(login, LinkOption.NOFOLLOW_LINKS)

    /**
     * The entries of the agent home a profile writes ([refreshFiles], the sign in's lock among them: names that start
     * with `auth.json`, `auth.lock` or `.auth-`) that are links, sorted. A process can put a link there, and the core,
     * which resolves each path to its real one, would then open the link's target; so a start refuses, naming them, and
     * the sign in removes them ([removeLinks]). Empty when the agent home is missing.
     */
    fun links(): List<Path> {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        return Files.newDirectoryStream(root).use { entries ->
            entries
                .filter { entry -> WRITTEN_PREFIXES.any { entry.fileName.toString().startsWith(it) } && Files.isSymbolicLink(entry) }
                .sorted()
        }
    }

    /** Deletes the [links] of the agent home, each link itself and never its target, and gives them. */
    fun removeLinks(): List<Path> = links().onEach { Files.deleteIfExists(it) }

    /**
     * What `codex login` needs ([SIGN_IN_COMMAND]), with the agent home as its `CODEX_HOME`: the agent home readable, of it
     * writable only [refreshFiles] and the sign in's lock `auth.lock`, its [config] never; the mach services, the DNS
     * socket and the hosts of a Codex process ([CodexSandbox.needs]).
     */
    fun signInNeeds(): SandboxNeeds =
        SandboxNeeds(
            home = root,
            stateFiles = refreshFiles + listOf(root.resolve(SIGN_IN_LOCK)),
            config = config,
            machServices = CodexSandbox.MACH_SERVICES,
            hosts = CodexSandbox.HOSTS,
            unixSockets = CodexSandbox.UNIX_SOCKETS.map { Path.of(it) },
        )

    /**
     * Throws when a prefix rule of [profile], built from [needs], reads or writes anything but the files [needs] declares
     * in the agent home: the core resolves each path to its real one, so a login an agent replaced with a link would make
     * its target readable and writable. Checked on the profile itself, after it is built, so a link put back in place meanwhile is caught.
     */
    fun checkProfile(
        profile: SandboxProfile,
        needs: SandboxNeeds,
    ) {
        val real = root.toRealPath()
        val declared =
            needs.stateFiles
                .filter { it.startsWith(root) }
                .map { real.resolve(root.relativize(it)).toString() }
                .toSet()
        val stray =
            (profile.writable + profile.readable).filter { it.match == SandboxPath.Match.Prefix }.map { it.path }.filterNot {
                it in
                    declared
            }
        check(stray.isEmpty()) {
            val links = runCatching { links() }.getOrDefault(emptyList())
            val linked = if (links.isEmpty()) "an entry of the agent home ${this.root}" else links.joinToString(", ")
            "$linked is a link, which Loop never follows: ${stray.distinct().joinToString(", ")} would be open; " +
                "run `$SIGN_IN_COMMAND`, which removes it, and sign in"
        }
    }

    /**
     * Excludes the agent home from Time Machine backups with `tmutil addexclusion`, a sticky exclusion kept by the folder
     * itself, so the agent login never lands in a backup. Fails naming why.
     */
    fun excludeFromBackup(): Result<Unit> =
        runCatching {
            val process =
                ProcessBuilder(TMUTIL, "addexclusion", root.toString())
                    .redirectErrorStream(true)
                    .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                    .start()
            val output = process.inputStream.readAllBytes().decodeToString()
            if (!process.waitFor(TMUTIL_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                throw IllegalStateException("tmutil addexclusion did not end within $TMUTIL_SECONDS seconds")
            }
            check(process.exitValue() == 0) { "tmutil addexclusion failed, exit ${process.exitValue()}: ${output.trim().take(LINE_MAX)}" }
        }

    override fun toString(): String = "CodexAgentHome($root)"

    companion object {
        /** The folder of the agent home in `LOOP_HOME`. */
        const val FOLDER = "codex-home"

        /** The command that signs Codex in in its agent home. */
        const val SIGN_IN_COMMAND = "loop sign-in codex"

        /** The agent home of `LOOP_HOME` [loopHome]. */
        fun of(loopHome: Path): CodexAgentHome = CodexAgentHome(loopHome.resolve(FOLDER))

        private const val AUTH = "auth.json"
        private const val CONFIG_FILE = "config.toml"

        /** The temporary file Codex 0.167 writes beside the login before it renames it over `auth.json`. */
        private const val REFRESH_TEMP_PREFIX = ".auth-"

        /** The lock `codex login` 0.167 takes in its `CODEX_HOME`. */
        private const val SIGN_IN_LOCK = "auth.lock"

        /** The names a profile writes in the agent home start with one of these ([refreshFiles] and [SIGN_IN_LOCK]). */
        private val WRITTEN_PREFIXES = listOf(AUTH, SIGN_IN_LOCK, REFRESH_TEMP_PREFIX)
        private const val TMUTIL = "/usr/bin/tmutil"
        private const val TMUTIL_SECONDS = 30L
        private const val LINE_MAX = 300
    }
}
