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
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import kotlin.io.path.createDirectories

/**
 * How Codex runs in the sandbox (m5-21): every app server of a session, and the `loop tool mcp` child of each client tool
 * call, starts wrapped by the host's [runnerSandbox] in the agent profile; the merge risk reviewer's app server in the
 * read only reviewer profile. Codex keeps the owner's [home], `~/.codex` or `CODEX_HOME`, where it reads its login
 * `auth.json` in place: Loop never copies it (the spec's rules, no per attempt `CODEX_HOME`).
 *
 * The home is shared by every attempt, the reviewer and the owner's own Codex, so what Codex loads at start, its config,
 * instructions, rules, prompts, skills, plugins and shell snapshots ([CONFIG]), is never writable. Only the state it must
 * write is: its rollouts and their locks ([AGENT_STATE], the agent only) and its installation id ([STATE_FILES], without
 * which the app server does not start). Its sqlite state, which holds the threads a later attempt resumes, goes to the
 * issue's own [Folder] (`CODEX_SQLITE_HOME`), like Claude Code's per issue config folder (the review of PR #218): under the
 * `loop` prefix of the temporary folder, which every profile denies but the attempt's own temporary folder.
 */
internal class CodexSandbox(
    private val runnerSandbox: RunnerSandbox,
    hostEnv: Map<String, String>,
    /** Where the issues' folders go, the host's temporary folder. */
    private val tempRoot: Path = Path.of(System.getProperty("java.io.tmpdir")),
) {
    /** Codex's home: `CODEX_HOME` when the host sets it, else `~/.codex`. */
    val home: Path =
        (hostEnv[CODEX_HOME]?.takeIf { it.isNotBlank() }?.let { Path.of(it) } ?: Path.of(hostEnv[HOME].orEmpty(), DEFAULT_HOME))
            .toAbsolutePath()
            .normalize()

    /**
     * The folder of one session's issue or of one review, the process's temporary folder in its profile, writable: Codex's
     * sqlite state [sqlite], `CODEX_SQLITE_HOME`, and its temporary folder [temp], `TMPDIR`.
     */
    class Folder(
        val root: Path,
    ) {
        val sqlite: Path = root.resolve(SQLITE)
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
        root.createDirectories()
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString(FOLDER_MODE))
        return Folder(root).also {
            it.sqlite.createDirectories()
            it.temp.createDirectories()
        }
    }

    /**
     * What Codex needs in the agent profile ([agent] true) or the reviewer's: its [home] readable, `auth.json` read in
     * place, writable only at its installation id and, for the agent, its rollouts and their locks; its config never.
     * The mach services and the DNS socket its model API's connection needs, and the hosts it reaches.
     */
    fun needs(agent: Boolean): SandboxNeeds =
        SandboxNeeds(
            home = home,
            login = listOf(home.resolve(AUTH)),
            stateFolders = if (agent) AGENT_STATE.map(home::resolve) else emptyList(),
            stateFiles = STATE_FILES.map(home::resolve),
            config = CONFIG.map(home::resolve),
            machServices = MACH_SERVICES,
            hosts = HOSTS,
            unixSockets = UNIX_SOCKETS.map { Path.of(it) },
        )

    /**
     * The environment of a Codex process from [base]: the [folder]'s sqlite folder as `CODEX_SQLITE_HOME` and its
     * temporary folder as `TMPDIR`, then, for an agent of [ctx], what the host's sandbox adds ([RunnerSandbox.environment]).
     * [ctx] is null for the reviewer.
     */
    fun environment(
        ctx: AttemptContext?,
        base: Map<String, String>,
        folder: Folder,
    ): Map<String, String> {
        val env = base + mapOf(SQLITE_HOME to folder.sqlite.toString(), TMPDIR to folder.temp.toString())
        return ctx?.let { runnerSandbox.environment(it, env, folder.temp) } ?: env
    }

    /** The agent's launch of a process of [ctx] in its issue's [folder]. Throws when the profile cannot be built. */
    fun agent(
        ctx: AttemptContext,
        folder: Folder,
    ): SandboxLaunch = SandboxLaunch(runnerSandbox.sandbox, runnerSandbox.agent(ctx, RunnerProcess(folder.root, needs(agent = true))))

    /** The reviewer's launch of its app server in [workspace] and its [folder]. Throws when the profile cannot be built. */
    fun reviewer(
        workspace: Path,
        folder: Folder,
    ): SandboxLaunch =
        SandboxLaunch(runnerSandbox.sandbox, runnerSandbox.reviewer(workspace, RunnerProcess(folder.root, needs(agent = false))))

    companion object {
        const val CODEX_HOME = "CODEX_HOME"
        const val SQLITE_HOME = "CODEX_SQLITE_HOME"
        private const val HOME = "HOME"
        private const val TMPDIR = "TMPDIR"
        private const val DEFAULT_HOME = ".codex"
        private const val AUTH = "auth.json"
        private const val SQLITE = "sqlite"
        private const val TEMP = "tmp"
        private const val FOLDER_MODE = "rwx------"
        private const val ISSUE_DIGITS = 16

        /** Under the `loop` prefix that every profile denies, but the attempt's own temporary folder. */
        const val ISSUE_PREFIX = "loop-codex-issue-"
        const val REVIEW_PREFIX = "loop-codex-review-"

        /**
         * The state of the agent's Codex in its home, writable: its rollouts, `sessions/`, which Codex 0.167 has no
         * setting to move, and their writer locks. Shared by the attempts of every issue, the gap of #199.
         */
        val AGENT_STATE: List<String> = listOf("sessions", "thread-writer-locks")

        /** The files Codex writes at every start, the agent's and the reviewer's: without its installation id it exits. */
        val STATE_FILES: List<String> = listOf("installation_id")

        /**
         * What Codex loads as config, instructions or code at start, never writable in any profile: its config (where the
         * sandbox, the approval policy, hooks, MCP servers and model providers are set), its global instructions, rules,
         * prompts, skills, plugins and shell snapshots, which its shell sources before a command.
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
