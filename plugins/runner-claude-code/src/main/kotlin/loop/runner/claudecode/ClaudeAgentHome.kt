package loop.runner.claudecode

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import loop.api.SandboxNeeds
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.text.Normalizer
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Claude Code's agent home (m5-19, the spec's open question 12, decided 2026-12-03): a folder of Loop's,
 * `<LOOP_HOME>/claude-code-home`, outside every workspace, that Claude Code runs with as its `HOME` under
 * `sandbox.kind: seatbelt`, its config folder `.claude` as `CLAUDE_CONFIG_DIR`. Claude Code 2.1.330 then keeps its
 * user settings in `.claude/settings.json`, its global config in `.claude/.claude.json` (beside the settings, not in
 * `HOME`, once `CLAUDE_CONFIG_DIR` is set) and its login in the default keychain of that `HOME`, the agent keychain
 * `Library/Keychains/agent.keychain-db`, as the item [service] of the account `$USER`.
 *
 * The home is shared by every attempt and the merge risk reviewer, so what Claude Code loads as config, instructions or
 * code there ([config]) is written by Loop only ([writeConfig]) and unwritable in every profile: a planted
 * `apiKeyHelper`, `SessionStart` hook or `otelHeadersHelper` would run in the next session. Writable in the agent's
 * profile ([agentNeeds]): the keychain folder, `.claude.json` and the session state no later session loads as config or
 * code ([SESSION_STATE]); in the reviewer's ([reviewerNeeds]), the keychain folder and `.claude.json` only.
 *
 * The keychain holds only Claude Code's login, which the agent may read anyway, so its password is empty. Loop makes it
 * the default and only user keychain of that `HOME` ([createKeychain]) with `HOME` set to the agent home, through a
 * [SecurityCommand] the caller runs inside a profile that writes only the agent home, so a mistake never changes the
 * owner's search list or default keychain. Loop unlocks it before each start ([unlock]), since a restart locks it, and
 * checks the login by the item's attributes ([hasLogin]), never its value.
 */
class ClaudeAgentHome(
    root: Path,
) {
    /** The agent home, absolute: the `HOME` Claude Code runs with. */
    val root: Path = root.toAbsolutePath().normalize()

    /** Claude Code's config folder, `CLAUDE_CONFIG_DIR`. */
    val configDir: Path = this.root.resolve(CONFIG_DIR)

    /** Claude Code's global config, `.claude.json`, which it keeps in [configDir] once `CLAUDE_CONFIG_DIR` is set. */
    val globalConfig: Path = configDir.resolve(GLOBAL_CONFIG)

    /** The user settings Loop writes, `settings.json`. */
    val settings: Path = configDir.resolve(SETTINGS)

    /** The keychain folder, writable where the login is: `security` makes a lock file there. */
    val keychains: Path = this.root.resolve(KEYCHAINS)

    /** The agent keychain, the default and only user keychain of the agent home. */
    val keychain: Path = keychains.resolve(KEYCHAIN)

    /** Where `security` keeps the agent home's search list and default keychain. */
    val preferences: Path = this.root.resolve(PREFERENCES)

    /**
     * The service of Claude Code's login item: `Claude Code-credentials-` and the first 8 hex digits of the SHA-256 of
     * [configDir], NFC normalized, as Claude Code 2.1.330 names it when `CLAUDE_CONFIG_DIR` is set. The path of the
     * agent home must never change after the sign in, or Claude Code looks for another item.
     */
    val service: String = SERVICE_PREFIX + sha256(Normalizer.normalize(configDir.toString(), Normalizer.Form.NFC)).take(HASH_DIGITS)

    /** What Claude Code loads as config, instructions or code in the agent home: written by Loop, never writable. */
    val config: List<Path> = listOf(preferences) + CONFIG.map(configDir::resolve)

    /** The environment Claude Code runs with in its agent home: `HOME` and `CLAUDE_CONFIG_DIR`. */
    fun environment(): Map<String, String> = mapOf(HOME to root.toString(), CONFIG_DIR_ENV to configDir.toString())

    /**
     * What Claude Code needs in the agent's profile: its agent home readable, writable at the keychain folder, the
     * session state folders ([SESSION_STATE]), `.claude.json` and `history.jsonl` (each by prefix, since Claude Code
     * writes them through a temporary file beside them), its [config] never writable, and the mach services of
     * [MACH_SERVICES].
     */
    fun agentNeeds(): SandboxNeeds =
        SandboxNeeds(
            home = root,
            stateFolders = listOf(keychains) + SESSION_STATE.map(configDir::resolve),
            stateFiles = listOf(globalConfig, configDir.resolve(HISTORY)),
            config = config,
            machServices = MACH_SERVICES,
            hosts = HOSTS,
        )

    /** What the reviewer needs: the agent home readable, writable only at the keychain folder and `.claude.json`. */
    fun reviewerNeeds(): SandboxNeeds =
        SandboxNeeds(
            home = root,
            stateFolders = listOf(keychains),
            stateFiles = listOf(globalConfig),
            config = config,
            machServices = MACH_SERVICES,
            hosts = HOSTS,
        )

    /**
     * What the setup of the keychain needs ([createKeychain]): the agent home readable and writable whole, its
     * preferences included, where `security` keeps the search list and the default keychain of that `HOME`, and the
     * mach services of [MACH_SERVICES], `com.apple.SecurityServer` among them.
     */
    fun setupNeeds(): SandboxNeeds = SandboxNeeds(home = root, stateFolders = listOf(root), machServices = MACH_SERVICES)

    /**
     * Makes the agent home's folders, mode 0700, and rewrites what Claude Code loads as config: `settings.json` is Loop's
     * ([SETTINGS_JSON]), `CLAUDE.md` is removed, `agents/`, `skills/`, `commands/` and `plugins/` are emptied, and the
     * config keys of `.claude.json` ([resetGlobalConfig]) are reset. Run before each start of Claude Code in the agent
     * home and before the sign in.
     */
    fun writeConfig() {
        listOf(root, configDir, keychains, preferences).forEach(::ownFolder)
        replace(settings, SETTINGS_JSON)
        configDir.resolve(CLAUDE_MD).deleteIfExists()
        EMPTIED.map(configDir::resolve).forEach { folder ->
            folder.toFile().deleteRecursively()
            ownFolder(folder)
        }
        resetGlobalConfig()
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
        val read = runCatching { Json.parseToJsonElement(globalConfig.readText()) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())
        val kept = JsonObject(read.filterKeys { it !in RESET_KEYS })
        if (kept != read) replace(globalConfig, kept.toString())
    }

    /**
     * Makes the agent keychain with its empty password, unless it exists, the default and only user keychain of the
     * agent home with no lock timeout, mode 0600, through [security], which runs `/usr/bin/security` with `HOME` set to
     * the agent home inside a profile that writes only there. Fails naming the command that failed.
     */
    fun createKeychain(security: SecurityCommand): Result<Unit> =
        runCatching {
            listOf(root, keychains, preferences).forEach(::ownFolder)
            if (!keychain.exists()) security.require(listOf("create-keychain", "-p", "", keychain.toString()))
            security.require(listOf("list-keychains", "-d", "user", "-s", keychain.toString()))
            security.require(listOf("default-keychain", "-d", "user", "-s", keychain.toString()))
            security.require(listOf("set-keychain-settings", keychain.toString()))
            Files.setPosixFilePermissions(keychain, PosixFilePermissions.fromString(FILE_MODE))
        }

    /**
     * Excludes the agent home from Time Machine backups with `tmutil addexclusion`, a sticky exclusion kept by the folder
     * itself, so the agent keychain and the session state never land in a backup. Fails naming why.
     */
    fun excludeFromBackup(): Result<Unit> =
        runCatching {
            val process =
                ProcessBuilder(TMUTIL, "addexclusion", root.toString())
                    .redirectErrorStream(true)
                    .redirectInput(ProcessBuilder.Redirect.from(java.io.File("/dev/null")))
                    .start()
            val output = process.inputStream.readAllBytes().decodeToString()
            if (!process.waitFor(TMUTIL_SECONDS, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly()
                throw IllegalStateException("tmutil addexclusion did not end within $TMUTIL_SECONDS seconds")
            }
            check(process.exitValue() == 0) { "tmutil addexclusion failed, exit ${process.exitValue()}: ${output.trim().take(LINE_MAX)}" }
        }

    /** Unlocks the agent keychain with its empty password, since a restart locks it. Fails naming why. */
    fun unlock(security: SecurityCommand): Result<Unit> =
        runCatching {
            if (!keychain.exists()) throw IllegalStateException("the agent keychain $keychain does not exist")
            security.require(listOf("unlock-keychain", "-p", "", keychain.toString()))
        }

    /**
     * Whether the agent keychain holds Claude Code's login item, the item [service], read by its attributes with
     * `security find-generic-password` without `-g` or `-w`, so its value is never read. Fails when the keychain is
     * missing or `security` fails otherwise than finding no item.
     */
    fun hasLogin(security: SecurityCommand): Result<Boolean> =
        runCatching {
            if (!keychain.exists()) throw IllegalStateException("the agent keychain $keychain does not exist")
            val result = security.run(listOf("find-generic-password", "-s", service, keychain.toString()))
            when (result.exitCode) {
                0 -> true
                NOT_FOUND -> false
                else -> throw IllegalStateException("security find-generic-password failed, exit ${result.exitCode}: ${result.firstLine()}")
            }
        }

    /** A folder of the agent home, made when missing, mode 0700. */
    private fun ownFolder(folder: Path) {
        folder.createDirectories()
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString(FOLDER_MODE))
    }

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

    /** Runs `/usr/bin/security` with arguments and gives its exit code and output, for [ClaudeAgentHome]'s keychain steps. */
    fun interface SecurityCommand {
        fun run(args: List<String>): Outcome

        /** Runs [args] and fails naming the subcommand when it exits non zero. */
        fun require(args: List<String>) {
            val result = run(args)
            if (result.exitCode !=
                0
            ) {
                throw IllegalStateException("security ${args.first()} failed, exit ${result.exitCode}: ${result.firstLine()}")
            }
        }
    }

    /** What a `security` run gave: its [exitCode] and its [output], stdout and stderr together. */
    data class Outcome(
        val exitCode: Int,
        val output: String,
    ) {
        fun firstLine(): String =
            output
                .lineSequence()
                .firstOrNull { it.isNotBlank() }
                .orEmpty()
                .trim()
                .take(LINE_MAX)
    }

    companion object {
        /**
         * The hosts Claude Code 2.1.330 reaches, declared for the proxy (m5-33): its model API, and the token endpoint of
         * its login, which a token refresh calls (`https://platform.claude.com/v1/oauth/token`).
         */
        val HOSTS: List<String> = listOf("api.anthropic.com", "platform.claude.com")

        /** The folder of the agent home in `LOOP_HOME`. */
        const val FOLDER = "claude-code-home"

        /** The command that makes the agent home and its keychain and signs Claude Code in there. */
        const val SIGN_IN_COMMAND = "loop sign-in claude-code"

        const val HOME = "HOME"
        const val CONFIG_DIR_ENV = "CLAUDE_CONFIG_DIR"
        const val SERVICE_PREFIX = "Claude Code-credentials-"

        /**
         * The session state Claude Code 2.1.330 writes in its config folder that no later session loads as config or
         * code, writable in the agent's profile, checked one by one in m5-19: the transcripts of `projects/` (auto memory
         * turned off, since `projects/<project>/memory` is loaded as instructions), `sessions/`, the `.claude.json` `backups/`,
         * the Bash tool's `shell-snapshots/` and `session-env/`, `file-history/`, `todos/`, `tasks/`, `plans/`,
         * `debug/`, `statsig/`, `telemetry/`, `usage-data/` and `paste-cache/`.
         */
        val SESSION_STATE: List<String> =
            listOf(
                "projects",
                "sessions",
                "backups",
                "shell-snapshots",
                "session-env",
                "file-history",
                "todos",
                "tasks",
                "plans",
                "debug",
                "statsig",
                "telemetry",
                "usage-data",
                "paste-cache",
            )

        /**
         * The mach services Claude Code and its tool calls look up: the keychain (`security` reads the login through
         * `com.apple.SecurityServer`), the user and group lookups, the per user folders, notifications, the log, the
         * certificate trust and file events. Every other lookup is denied.
         */
        val MACH_SERVICES: List<String> =
            listOf(
                "com.apple.SecurityServer",
                "com.apple.system.opendirectoryd.libinfo",
                "com.apple.system.opendirectoryd.membership",
                "com.apple.bsd.dirhelper",
                "com.apple.system.notification_center",
                "com.apple.logd",
                "com.apple.trustd",
                "com.apple.trustd.agent",
                "com.apple.FSEvents",
            )

        /** The agent home of `LOOP_HOME` [loopHome]. */
        fun of(loopHome: Path): ClaudeAgentHome = ClaudeAgentHome(loopHome.resolve(FOLDER))

        private const val CONFIG_DIR = ".claude"
        private const val GLOBAL_CONFIG = ".claude.json"
        private const val SETTINGS = "settings.json"
        private const val HISTORY = "history.jsonl"
        private const val CLAUDE_MD = "CLAUDE.md"
        private const val KEYCHAINS = "Library/Keychains"
        private const val KEYCHAIN = "agent.keychain-db"
        private const val PREFERENCES = "Library/Preferences"
        private const val FOLDER_MODE = "rwx------"
        private const val FILE_MODE = "rw-------"
        private const val HASH_DIGITS = 8
        private const val NOT_FOUND = 44
        private const val LINE_MAX = 300
        private const val TMUTIL = "/usr/bin/tmutil"
        private const val TMUTIL_SECONDS = 30L

        /** Loop's user settings: none, the attempt's own come with `--settings`. */
        private const val SETTINGS_JSON = "{}\n"

        /** The keys of `.claude.json` that configure a session: its MCP servers and the per project entries. */
        private val RESET_KEYS = setOf("mcpServers", "projects")

        /** The folders of the config folder Claude Code loads, emptied by [writeConfig]. */
        private val EMPTIED = listOf("agents", "skills", "commands", "plugins")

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
