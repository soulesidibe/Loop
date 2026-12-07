package loop.runner.claudecode

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import loop.api.SandboxNeeds
import loop.runner.process.AgentHome
import loop.runner.process.AgentKeychain
import loop.runner.process.SafeTree
import loop.runner.process.SecurityCommand
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.text.Normalizer
import java.time.Instant
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Claude Code's agent home (m5-19, the spec's open question 12, decided 2026-12-03): a folder of Loop's,
 * `<LOOP_HOME>/claude-code-home`, outside every workspace, that Claude Code runs with as its `HOME` under
 * `sandbox.kind: seatbelt`. Its config folder `.claude` is the `CLAUDE_CONFIG_DIR` of the sign in, so the login lands in
 * the default keychain of that `HOME`, the agent keychain `Library/Keychains/agent.keychain-db`, as the item [service] of
 * the account `$USER`, and the sign in's `.claude/.claude.json` keeps the account's metadata.
 *
 * The home is shared by every attempt and the merge risk reviewer, so nothing a session writes lives there. Each issue's
 * sessions, and each review, run with a config folder of their own as `CLAUDE_CONFIG_DIR` (see [ClaudeSandbox]), outside
 * the agent home, and `CLAUDE_SECURESTORAGE_CONFIG_DIR` set to [configDir], which alone names the login item in Claude
 * Code 2.1.330, so they all use the login of the sign in. Before each start Loop rewrites what Claude Code loads there as
 * config, instructions or code and empties what its Bash tool sources ([prepareSession]): a planted `apiKeyHelper`,
 * `SessionStart` hook or shell snapshot would otherwise run in a later session. Of the agent home, every profile writes
 * only the keychain folder and the locks of Claude Code's secure storage ([needs]); its config, written by Loop
 * ([writeConfig]), and its `Library/Preferences` never.
 *
 * The locks (Loop-300): Claude Code 2.1.330 saves every change of its secure storage, the login of the sign in and the
 * token of a refresh, under a lock it takes with `mkdir` of [storageLock] in [configDir], its
 * `CLAUDE_SECURESTORAGE_CONFIG_DIR`, and gives the save up, saying nothing, when the `mkdir` fails; a token refresh
 * takes [refreshLock] there first. Each is writable by its literal path only, never [configDir] whole, and anything an
 * agent put at either name but an empty folder is removed before each start and before the sign in ([removePlantedLocks]).
 *
 * The keychain holds only Claude Code's login, which the agent may read anyway, so its password is empty. Loop makes it
 * the default and only user keychain of that `HOME` ([AgentKeychain.create]) with `HOME` set to the agent home, through a
 * [SecurityCommand] the caller runs inside a profile that writes only the agent home, so a mistake never changes the
 * owner's search list or default keychain. Loop unlocks it before each start ([unlock]), since a restart locks it, and
 * checks the login by the item's attributes ([hasLogin]), never its value.
 */
class ClaudeAgentHome(
    root: Path,
) : AgentHome {
    /** The agent home, absolute: the `HOME` Claude Code runs with. */
    override val root: Path = root.toAbsolutePath().normalize()

    override val agentKeychain: AgentKeychain = AgentKeychain(this.root)

    override val runtime: String = "Claude Code"

    override val signInCommand: String = SIGN_IN_COMMAND

    override val loginItem: String get() = service

    /** Claude Code's config folder of the sign in, `CLAUDE_CONFIG_DIR` there and `CLAUDE_SECURESTORAGE_CONFIG_DIR` of every session. */
    val configDir: Path = this.root.resolve(CONFIG_DIR)

    /** The sign in's global config, `.claude.json`, which Claude Code keeps in [configDir] once `CLAUDE_CONFIG_DIR` is set. */
    val globalConfig: Path = configDir.resolve(GLOBAL_CONFIG)

    /**
     * The lock of Claude Code's secure storage, `.storage-write.lock` in [configDir], a folder it makes with `mkdir`
     * before each save of its login and removes after (Loop-300).
     */
    val storageLock: Path = configDir.resolve(STORAGE_LOCK)

    /** The lock of Claude Code's token refresh, `.oauth_refresh.lock` in [configDir], taken like [storageLock] (Loop-300). */
    val refreshLock: Path = configDir.resolve(REFRESH_LOCK)

    /** The user settings Loop writes, `settings.json`. */
    val settings: Path = configDir.resolve(SETTINGS)

    /** The keychain folder, writable where the login is: `security` makes a lock file there. */
    val keychains: Path = agentKeychain.keychains

    /** The agent keychain, the default and only user keychain of the agent home. */
    val keychain: Path = agentKeychain.keychain

    /** Where `security` keeps the agent home's search list and default keychain. */
    val preferences: Path = agentKeychain.preferences

    /**
     * The service of Claude Code's login item: `Claude Code-credentials-` and the first 8 hex digits of the SHA-256 of
     * [configDir], NFC normalized, as Claude Code 2.1.330 names it when `CLAUDE_CONFIG_DIR` is set. The path of the
     * agent home must never change after the sign in, or Claude Code looks for another item.
     */
    val service: String = SERVICE_PREFIX + sha256(Normalizer.normalize(configDir.toString(), Normalizer.Form.NFC)).take(HASH_DIGITS)

    /** What Claude Code loads as config, instructions or code in the agent home: written by Loop, never writable. */
    override val config: List<Path> = listOf(preferences) + CONFIG.map(configDir::resolve)

    /**
     * The environment of a session whose config folder is [sessionConfig]: `HOME` the agent home, `CLAUDE_CONFIG_DIR`
     * [sessionConfig], and `CLAUDE_SECURESTORAGE_CONFIG_DIR` [configDir], so its login is the item [service] of the sign in.
     */
    fun environment(sessionConfig: Path): Map<String, String> =
        mapOf(HOME to root.toString(), CONFIG_DIR_ENV to sessionConfig.toString(), SECURE_STORAGE_ENV to configDir.toString())

    /**
     * What a session whose config folder is [sessionConfig] needs in the agent's or the reviewer's profile, which also
     * writes the session's own folder, holding [sessionConfig], as its temporary folder: the agent home readable, of it
     * only the keychain folder writable (`security` makes a lock file there, and a token refresh stores the new token),
     * and, each by its literal path, the locks [storageLock] and [refreshLock] a token refresh takes (Loop-300),
     * what Claude Code loads as config of the agent home and of [sessionConfig] never writable, the mach services of
     * [MACH_SERVICES], and the DNS resolver's socket of [UNIX_SOCKETS], which only the reviewer's profile keeps.
     */
    fun needs(sessionConfig: Path): SandboxNeeds =
        SandboxNeeds(
            home = root,
            stateFolders = listOf(keychains),
            stateLocks = listOf(storageLock, refreshLock),
            config = config + CONFIG.map(sessionConfig::resolve),
            machServices = MACH_SERVICES,
            hosts = HOSTS,
            unixSockets = UNIX_SOCKETS.map { Path.of(it) },
        )

    /**
     * What the sign in needs, `claude auth login` with [configDir] as its `CLAUDE_CONFIG_DIR`: the agent home readable,
     * writable at the keychain folder, where the login lands, and at `.claude.json` (by prefix, since Claude Code writes it
     * through a temporary file beside it), where the account's metadata lands, and at the lock [storageLock] by its literal
     * path, which Claude Code takes before it saves the login (Loop-300), its config never writable, and the DNS resolver's
     * socket of [UNIX_SOCKETS].
     */
    override fun signInNeeds(): SandboxNeeds =
        SandboxNeeds(
            home = root,
            stateFolders = listOf(keychains),
            stateFiles = listOf(globalConfig),
            stateLocks = listOf(storageLock),
            config = config,
            machServices = MACH_SERVICES,
            hosts = HOSTS,
            unixSockets = UNIX_SOCKETS.map { Path.of(it) },
        )

    /**
     * Makes the agent home's folders, mode 0700, and rewrites what Claude Code loads as config: `settings.json` is Loop's
     * ([SETTINGS_JSON]), `CLAUDE.md` is removed, `agents/`, `skills/`, `commands/` and `plugins/` are emptied, and the
     * config keys of `.claude.json` ([resetGlobalConfig]) are reset, and what stands at a lock's name but an empty folder
     * removed ([removePlantedLocks]). Run before each start of Claude Code in the agent home and before the sign in.
     */
    override fun writeConfig() {
        ownFolders()
        removePlantedLocks()
        replace(settings, SETTINGS_JSON)
        configDir.resolve(CLAUDE_MD).deleteIfExists()
        EMPTIED.map(configDir::resolve).forEach { folder ->
            AgentFolders.deleteTree(folder)
            ownFolder(folder)
        }
        resetGlobalConfig()
    }

    /**
     * Prepares the config folder [sessionConfig] of a session before each start, mode 0700: Loop's `settings.json`, no
     * `CLAUDE.md` or other name of [CONFIG], `agents/`, `skills/`, `commands/` and `plugins/` emptied, what the Bash tool sources (`shell-snapshots/`
     * and `session-env/`) emptied, and `.claude.json` the sign in's ([globalConfig]) with its config keys reset, so the
     * account's metadata is there. The transcripts of `projects/` stay, so a `--resume` finds its session.
     *
     * The agent writes the session's folder, so a link, a file or a folder may stand in place of any entry. Loop-252:
     * every name of what Claude Code loads as config ([CONFIG]), what the Bash tool sources and `.claude.json` are
     * removed first, whatever stands there, a link deleted itself and never followed ([AgentFolders]), then Loop's
     * files and folders made again: so nothing an agent planted at those names outlives the start, and a folder renamed
     * in at a file name never fails a later start. Loop-246: call it only on a session folder no running process can
     * write, one [SessionHolder.claim] gave, since its steps check then act by path.
     */
    fun prepareSession(sessionConfig: Path) {
        AgentFolders.own(sessionConfig)
        (CONFIG + SOURCED + GLOBAL_CONFIG).map(sessionConfig::resolve).forEach(AgentFolders::deleteTree)
        replace(sessionConfig.resolve(SETTINGS), SETTINGS_JSON)
        (EMPTIED + SOURCED).map(sessionConfig::resolve).forEach(AgentFolders::own)
        replace(sessionConfig.resolve(GLOBAL_CONFIG), withoutConfigKeys(globalConfig).toString())
    }

    /**
     * Removes the config keys of `.claude.json`, `mcpServers` and the `projects` entries (which carry their own MCP
     * servers and trust), keeping the rest, the account's metadata among it. A file that is not a JSON object is
     * replaced by an empty one. Written through a temporary file and a rename, as Claude Code writes it, so a reader
     * never sees half a file; a write of a session that runs at the same time may be lost, never the login, which the
     * keychain holds.
     */
    fun resetGlobalConfig() {
        if (!globalConfig.exists()) return
        val kept = withoutConfigKeys(globalConfig)
        if (kept != read(globalConfig)) replace(globalConfig, kept.toString())
    }

    /** The JSON object of [file] without its config keys, empty when it is missing or not a JSON object. */
    private fun withoutConfigKeys(file: Path): JsonObject = JsonObject(read(file).filterKeys { it !in RESET_KEYS })

    private fun read(file: Path): JsonObject =
        runCatching { Json.parseToJsonElement(file.readText()) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())

    /**
     * Removes what stands at the name of [storageLock] or [refreshLock] unless it is an empty folder, the lock Claude Code
     * makes (Loop-300). Every agent and reviewer writes those names, the entry's flags and mode included: a link, a file,
     * or a folder that holds anything (a rename of a full folder onto the name passes the literal rule) would keep Claude
     * Code from ever taking the lock, since its stale lock clean up is an `rmdir`, and no profile can empty the folder;
     * so would an immutable entry (`chflags uchg`), which can be neither renamed nor removed. So the entry's flags are
     * cleared first, never following a link ([AgentFolders.clearFlags]). Then an entry that is no empty folder is moved,
     * in one rename that moves a link itself, to a fresh `.loop-gone-lock-` name in [configDir], which no profile writes,
     * its tree opened to its owner there ([AgentFolders.loosen]) and deleted, never following a link ([SafeTree.remove]).
     *
     * An empty folder there is a lock a running Claude Code may hold, so it stays. Claude Code removes it itself once it
     * is stale, older than its 15 or 60 seconds, so Loop does not remove an old one either: a held lock is touched every
     * few seconds, and only a process that keeps touching it, which Loop cannot stop, keeps it from going stale.
     *
     * What remains: the check of an empty folder and the rename are two steps, so a process an agent left running can
     * still swap a full folder in between, or put one back after, and the name stays taken until the next start or sign
     * in runs this again. Nothing planted there reaches any file outside the name: every profile names the lock itself,
     * never what a link there points to. Gives what it removed; throws when the name is still taken after a removal.
     */
    fun removePlantedLocks(): List<Path> =
        listOf(storageLock, refreshLock).filter { lock ->
            if (!Files.exists(lock, LinkOption.NOFOLLOW_LINKS)) return@filter false
            AgentFolders.clearFlags(lock)
            if (emptyFolder(lock)) return@filter false
            // A failure of the deletion after the move leaves the name free, and the tree out of every profile's reach.
            SafeTree.remove(lock, configDir, "could not remove $lock", LOCK_GONE_PREFIX, AgentFolders::loosen)
            check(!Files.exists(lock, LinkOption.NOFOLLOW_LINKS)) { "could not remove $lock, which keeps Claude Code from its lock" }
            true
        }

    /** Whether [path] is a folder, not a link, that holds nothing. */
    private fun emptyFolder(path: Path): Boolean =
        Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) &&
            runCatching { Files.newDirectoryStream(path).use { !it.iterator().hasNext() } }.getOrDefault(false)

    /**
     * Whether the agent keychain holds Claude Code's login item, the item [service], read by its attributes, never its
     * value, see [AgentKeychain.hasItem].
     */
    override fun hasLogin(security: SecurityCommand): Result<Boolean> = agentKeychain.hasItem(security, service)

    /** When Claude Code last saved its login item [service], from its attributes, see [AgentKeychain.itemSavedAt]. */
    override fun loginSavedAt(security: SecurityCommand): Result<Instant?> = agentKeychain.itemSavedAt(security, service)

    /** The lock Claude Code takes before it saves its login, [storageLock], and the one of a token refresh, [refreshLock]. */
    override val loginLocks: List<Path> get() = listOf(storageLock, refreshLock)

    /**
     * The agent home's folders, made when missing, mode 0700. Every agent writes the keychain folder, so it may be a
     * link to the owner's files: its chmod never follows a link, and a link there fails the step, naming it, for the
     * owner to look at (Loop-246).
     */
    private fun ownFolders() {
        listOf(root, configDir, preferences).forEach(::ownFolder)
        agentKeychain.ownKeychains()
    }

    /** A folder of the agent home, made when missing, mode 0700. */
    private fun ownFolder(folder: Path) = AgentKeychain.ownFolder(folder)

    /** Writes [text] to [file] through a temporary file beside it and a rename. */
    private fun replace(
        file: Path,
        text: String,
    ) {
        val temp = Files.createTempFile(file.parent, "${file.fileName}.loop.", ".tmp")
        try {
            temp.writeText(text)
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            temp.deleteIfExists()
        }
    }

    override fun toString(): String = "ClaudeAgentHome($root)"

    companion object {
        /**
         * The hosts Claude Code 2.1.330 reaches, declared for the proxy (m5-33): its model API, and the token endpoint of
         * its login, which a token refresh calls (`https://platform.claude.com/v1/oauth/token`).
         */
        val HOSTS: List<String> = listOf("api.anthropic.com", "platform.claude.com")

        /**
         * The DNS resolver's socket, through which Claude Code resolves its hosts' names outside a proxy: the sign in of its
         * agent home and the merge risk reviewer (Loop-296). A profile that reaches only loopback, the agent's, leaves it
         * out (m5-33, review round 1 of #277): the proxy resolves the names, and a lookup of a name made of data would
         * carry it out past the proxy.
         */
        val UNIX_SOCKETS: List<String> = listOf("/private/var/run/mDNSResponder")

        /** The folder of the agent home in `LOOP_HOME`. */
        const val FOLDER = "claude-code-home"

        /** The command that makes the agent home and its keychain and signs Claude Code in there. */
        const val SIGN_IN_COMMAND = "loop sign-in claude-code"

        const val HOME = "HOME"
        const val CONFIG_DIR_ENV = "CLAUDE_CONFIG_DIR"
        const val SERVICE_PREFIX = "Claude Code-credentials-"

        /** The environment variable that alone names the login item in Claude Code 2.1.330, see [environment]. */
        const val SECURE_STORAGE_ENV = "CLAUDE_SECURESTORAGE_CONFIG_DIR"

        /** The mach services Claude Code and its tool calls look up, see [AgentKeychain.MACH_SERVICES]. */
        val MACH_SERVICES: List<String> = AgentKeychain.MACH_SERVICES

        /** The agent home of `LOOP_HOME` [loopHome]. */
        fun of(loopHome: Path): ClaudeAgentHome = ClaudeAgentHome(loopHome.resolve(FOLDER))

        private const val CONFIG_DIR = ".claude"
        private const val GLOBAL_CONFIG = ".claude.json"
        private const val SETTINGS = "settings.json"
        private const val STORAGE_LOCK = ".storage-write.lock"
        private const val REFRESH_LOCK = ".oauth_refresh.lock"

        /** What a lock entry Loop removes is renamed to first, in the config folder, a name no profile writes. */
        private const val LOCK_GONE_PREFIX = ".loop-gone-lock-"
        private const val CLAUDE_MD = "CLAUDE.md"
        private const val HASH_DIGITS = 8

        /** Loop's user settings: none, the attempt's own come with `--settings`. */
        private const val SETTINGS_JSON = "{}\n"

        /** The keys of `.claude.json` that configure a session: its MCP servers and the per project entries. */
        private val RESET_KEYS = setOf("mcpServers", "projects")

        /** The folders of the config folder Claude Code loads, emptied by [writeConfig] and [prepareSession]. */
        private val EMPTIED = listOf("agents", "skills", "commands", "plugins")

        /**
         * What the Bash tool of Claude Code 2.1.330 sources before each command, in its config folder: the shell snapshot
         * it makes at the start and the env files of its hooks, emptied by [prepareSession].
         */
        private val SOURCED = listOf("shell-snapshots", "session-env")

        /** What Claude Code loads as config, instructions or code in its config folder. */
        private val CONFIG =
            listOf(SETTINGS, CLAUDE_MD) + EMPTIED +
                listOf(
                    "rules",
                    "memory",
                    "agent-memory",
                    "output-styles",
                    "themes",
                    "workflows",
                    "keybindings.json",
                    "remote-settings.json",
                )

        private fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
