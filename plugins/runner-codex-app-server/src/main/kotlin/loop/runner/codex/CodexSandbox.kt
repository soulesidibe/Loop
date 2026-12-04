package loop.runner.codex

import loop.api.AttemptContext
import loop.api.IncompleteDenialsException
import loop.api.RunnerEvent
import loop.api.RunnerProcess
import loop.api.RunnerSandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxNeeds
import loop.api.SandboxedCommand
import loop.api.SessionId
import loop.api.TurnId
import loop.runner.process.ProcessEvent
import loop.runner.process.SandboxLaunch
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.writeText

/**
 * How Codex runs in the sandbox (m5-21): every app server of a session, and the `loop tool mcp` child of each client tool
 * call, starts wrapped by the host's [runnerSandbox] in the agent profile; the merge risk reviewer's app server in the
 * read only reviewer profile.
 *
 * Each issue runs Codex with a home of its own, `CODEX_HOME`, in the issue's [Folder] (the review's for the reviewer),
 * like Claude Code's config folder per issue (m5-19, the review of PR #218): Codex writes its rollouts, their locks, its
 * sqlite state and its installation id there, so no attempt reads or plants the state of another issue's, or the
 * owner's own `codex resume` history. The folder sits under the `loop` prefix of the temporary folder, which every
 * profile denies but the attempt's own temporary folder. Before each start Loop writes its `config.toml` there
 * ([CONFIG_TOML], [prepare]): none of the owner's MCP servers, hooks or settings, and the login kept in the file. What
 * Codex loads at start there ([CONFIG]) is never writable.
 *
 * The login stays where Codex keeps it, in the owner's [ownerHome]: the issue's `auth.json` is a link to the owner's,
 * never a copy. Codex 0.167 follows the link when it refreshes its token and writes the owner's file through a lock
 * (`auth.json.lock`), a temporary file (`.auth-XXXXXX`) and a rename beside it, so the profile reads the owner's login and
 * writes only those, and the owner keeps one login. A login left read only would make a refresh use the owner's refresh
 * token and keep the old one in the file, with no clear error (the probe of 2026-12-04). Nothing else of the owner's
 * `~/.codex` is readable or writable.
 */
internal class CodexSandbox(
    private val runnerSandbox: RunnerSandbox,
    hostEnv: Map<String, String>,
    /** Where the issues' folders go, the host's temporary folder. */
    private val tempRoot: Path = Path.of(System.getProperty("java.io.tmpdir")),
) {
    /** The owner's Codex home, which holds the login: `CODEX_HOME` when the host sets it, else `~/.codex`. */
    val ownerHome: Path =
        (hostEnv[CODEX_HOME]?.takeIf { it.isNotBlank() }?.let { Path.of(it) } ?: Path.of(hostEnv[HOME].orEmpty(), DEFAULT_HOME))
            .toAbsolutePath()
            .normalize()

    /**
     * The folder of one session's issue or of one review, the process's temporary folder in its profile, writable: its
     * Codex [home], `CODEX_HOME` and `CODEX_SQLITE_HOME`, and its temporary folder [temp], `TMPDIR`.
     */
    class Folder(
        val root: Path,
    ) {
        val home: Path = root.resolve(CODEX)
        val temp: Path = root.resolve(TEMP)
    }

    /**
     * The folder of the issue of [ctx]: `loop-codex-issue-` and a hash of its project and issue in the host's temporary
     * folder, mode 0700, made when missing and kept across the attempts of the issue, which never run at once, so a later
     * attempt resumes its thread. Throws when it is not a folder of its own, a link for example.
     */
    fun issueFolder(ctx: AttemptContext): Folder {
        val key = "${ctx.projectId.value}\n${ctx.issue.id}"
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        return folder(tempRoot.resolve(ISSUE_PREFIX + digest.take(ISSUE_DIGITS)))
    }

    /** A folder of its own for one review, under the `loop` prefix too; the reviewer deletes it once the review ended. */
    fun reviewFolder(): Folder = folder(Files.createTempDirectory(tempRoot, REVIEW_PREFIX))

    private fun folder(root: Path): Folder {
        check(!Files.isSymbolicLink(root)) { "the Codex folder $root is a link" }
        return Folder(root).also {
            listOf(it.root, it.home).forEach(::ownFolder)
            it.temp.createDirectories()
        }
    }

    /**
     * Prepares the Codex home of [folder] before each start: Loop's `config.toml` ([CONFIG_TOML]), written through a
     * temporary file and a rename, with, for a review of the workspace [reviewed], that workspace untrusted by its path
     * and its real path, so Codex loads no `.codex/config.toml` or `AGENTS.md` an agent planted there (the probe of
     * 2026-12-04); and `auth.json` a link to the owner's login, remade when it is anything else. Throws when it cannot.
     */
    fun prepare(
        folder: Folder,
        reviewed: Path?,
    ) {
        ownFolder(folder.home)
        val untrusted =
            reviewed
                ?.let { listOf(it.toAbsolutePath().normalize(), runCatching { it.toRealPath() }.getOrNull()) }
                .orEmpty()
                .filterNotNull()
                .distinct()
        val config = CONFIG_TOML + untrusted.joinToString("") { "\n[projects.${tomlString(it.toString())}]\ntrust_level = \"untrusted\"\n" }
        replace(folder.home.resolve(CONFIG_FILE), config)
        val link = folder.home.resolve(AUTH)
        val target = ownerHome.resolve(AUTH)
        if (!Files.isSymbolicLink(link) || Files.readSymbolicLink(link) != target) {
            Files.deleteIfExists(link)
            Files.createSymbolicLink(link, target)
        }
    }

    /**
     * The owner's login by its real path, which Codex writes when it refreshes its token: `auth.json` of [ownerHome],
     * its folder and the file itself resolved when they exist, since Codex follows the links.
     */
    private fun ownerLogin(): Path {
        val file = ownerHome.resolve(AUTH)
        runCatching { return file.toRealPath() }
        return runCatching { ownerHome.toRealPath().resolve(AUTH) }.getOrDefault(file)
    }

    /**
     * What Codex in [folder] needs in the agent's or the reviewer's profile, which also writes [folder] as its temporary
     * folder: the owner's login readable in place, and of the owner's Codex home writable only what a token refresh writes
     * beside it (by prefix, `auth.json`, `auth.json.lock` and the temporary `.auth-XXXXXX`); what Codex loads at start in
     * the issue's home ([CONFIG]) never writable; the mach services and the DNS socket its model API's connection needs,
     * and the hosts it reaches. The link to the login is not declared: the core resolves every path to its real one, so
     * it would make the owner's login unwritable and fail a token refresh; [prepare] remakes it before each start.
     */
    fun needs(folder: Folder): SandboxNeeds {
        val login = ownerLogin()
        return SandboxNeeds(
            login = listOf(login),
            stateFiles = listOf(login, login.resolveSibling(REFRESH_TEMP_PREFIX)),
            config = CONFIG.map(folder.home::resolve),
            machServices = MACH_SERVICES,
            hosts = HOSTS,
            unixSockets = UNIX_SOCKETS.map { Path.of(it) },
        )
    }

    /**
     * The environment of a Codex process from [base]: the [folder]'s Codex home as `CODEX_HOME` and `CODEX_SQLITE_HOME`,
     * whatever the host set, and its temporary folder as `TMPDIR`, then, for an agent of [ctx], what the host's sandbox
     * adds ([RunnerSandbox.environment]). [ctx] is null for the reviewer.
     */
    fun environment(
        ctx: AttemptContext?,
        base: Map<String, String>,
        folder: Folder,
    ): Map<String, String> {
        val home = folder.home.toString()
        val env = base + mapOf(CODEX_HOME to home, SQLITE_HOME to home, TMPDIR to folder.temp.toString())
        return ctx?.let { runnerSandbox.environment(it, env, folder.temp) } ?: env
    }

    /** The agent's launch of a process of [ctx] in its issue's [folder]. Throws when the profile cannot be built. */
    fun agent(
        ctx: AttemptContext,
        folder: Folder,
    ): SandboxLaunch = SandboxLaunch(runnerSandbox.sandbox, runnerSandbox.agent(ctx, RunnerProcess(folder.root, needs(folder))))

    /** The reviewer's launch of its app server in [workspace] and its [folder]. Throws when the profile cannot be built. */
    fun reviewer(
        workspace: Path,
        folder: Folder,
    ): SandboxLaunch = SandboxLaunch(runnerSandbox.sandbox, runnerSandbox.reviewer(workspace, RunnerProcess(folder.root, needs(folder))))

    /** A folder of Loop's, made when missing, mode 0700. */
    private fun ownFolder(folder: Path) {
        folder.createDirectories()
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString(FOLDER_MODE))
    }

    /** Writes [text] to [file] through a temporary file beside it and a rename, which replaces a link, never follows it. */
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

    companion object {
        const val CODEX_HOME = "CODEX_HOME"
        const val SQLITE_HOME = "CODEX_SQLITE_HOME"
        private const val HOME = "HOME"
        private const val TMPDIR = "TMPDIR"
        private const val DEFAULT_HOME = ".codex"
        private const val AUTH = "auth.json"
        private const val CONFIG_FILE = "config.toml"
        private const val CODEX = "codex"
        private const val TEMP = "tmp"
        private const val FOLDER_MODE = "rwx------"
        private const val ISSUE_DIGITS = 16

        /** The temporary file Codex 0.167 writes beside the login before it renames it over `auth.json`. */
        private const val REFRESH_TEMP_PREFIX = ".auth-"

        /** Under the `loop` prefix that every profile denies, but the attempt's own temporary folder. */
        const val ISSUE_PREFIX = "loop-codex-issue-"
        const val REVIEW_PREFIX = "loop-codex-review-"

        /**
         * Loop's `config.toml` of an issue's Codex home: the login kept in its file, `auth.json`, never in the keychain,
         * where Codex would name it by the home's path, so the link to the owner's login is the login. Nothing else: no MCP
         * server, hook, model provider or sandbox setting. Loop sets the sandbox and the approval policy on every thread.
         */
        const val CONFIG_TOML: String =
            "# Written by Loop before each start of Codex in the sandbox (m5-21). Never writable by Codex or its commands.\n" +
                "cli_auth_credentials_store = \"file\"\n"

        /**
         * What Codex loads as config, instructions or code at start in its home, never writable in any profile: its config
         * (where the sandbox, the approval policy, hooks, MCP servers and model providers are set), its global
         * instructions, rules, prompts, skills, plugins and shell snapshots, which its shell sources before a command.
         */
        val CONFIG: List<String> =
            listOf(
                "config.toml",
                "managed_config.toml",
                "AGENTS.md",
                "AGENTS.override.md",
                "hooks.json",
                "rules",
                "prompts",
                "skills",
                "plugins",
                "shell_snapshots",
            )

        /** [text] as a TOML basic string, its backslashes and quotes escaped. */
        private fun tomlString(text: String): String = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

        /**
         * The hosts Codex 0.167 reaches, declared for the proxy (m5-33): its model API with a ChatGPT login and with an API
         * key, and the token endpoint of its login.
         */
        val HOSTS: List<String> = listOf("chatgpt.com", "api.openai.com", "auth.openai.com")

        /**
         * The mach services Codex and its commands look up: the user and group lookups, the per user folders,
         * notifications, the log, the certificate trust, file events, the keychain's server the trust evaluation asks,
         * and the network configuration its connection reads. Every other lookup is denied.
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
                "com.apple.SystemConfiguration.configd",
            )

        /** The DNS resolver's socket, through which Codex resolves its model API's name; denied, no turn reaches the API. */
        val UNIX_SOCKETS: List<String> = listOf("/private/var/run/mDNSResponder")

        /**
         * The events of what the sandbox denied an app server that [exited]: one [RunnerEvent.SandboxDenied] per denial,
         * then a [RunnerEvent.SandboxDenialsIncomplete] when the denials are not all known, of [sessionId] and [turnId].
         */
        fun denials(
            exited: ProcessEvent.Exited,
            sessionId: SessionId,
            turnId: TurnId,
        ): List<RunnerEvent> =
            exited.denials.map { RunnerEvent.SandboxDenied(sessionId, turnId, it.operation, it.target) } +
                listOfNotNull(exited.incomplete?.let { RunnerEvent.SandboxDenialsIncomplete(sessionId, turnId, it.dropped, it.reason) })

        /**
         * The events of what the sandbox denied the process of [wrapped], once it ended, of [sessionId] and [turnId]: its
         * denials, then a [RunnerEvent.SandboxDenialsIncomplete] when the read was incomplete or failed. Frees [wrapped].
         */
        fun denials(
            wrapped: SandboxedCommand,
            sessionId: SessionId,
            turnId: TurnId,
        ): List<RunnerEvent> =
            try {
                val read = runCatching { wrapped.denials() }
                val denials: List<SandboxDenial> = read.getOrElse { (it as? IncompleteDenialsException)?.denials.orEmpty() }
                denials.map { RunnerEvent.SandboxDenied(sessionId, turnId, it.operation, it.target) } +
                    listOfNotNull(
                        read.exceptionOrNull()?.let {
                            RunnerEvent.SandboxDenialsIncomplete(sessionId, turnId, null, it.message ?: it::class.simpleName.orEmpty())
                        },
                    )
            } finally {
                wrapped.release()
            }

        /** Wraps [command] by the sandbox of [launch] under its profile. Throws when the sandbox cannot apply it. */
        fun wrap(
            launch: SandboxLaunch,
            command: SandboxCommand,
        ): SandboxedCommand = launch.sandbox.wrap(command, launch.profile)
    }
}
