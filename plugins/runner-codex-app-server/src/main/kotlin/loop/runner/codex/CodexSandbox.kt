package loop.runner.codex

import loop.api.AttemptContext
import loop.api.IncompleteDenialsException
import loop.api.RunnerEvent
import loop.api.RunnerProcess
import loop.api.RunnerSandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxNeeds
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import loop.api.SessionId
import loop.api.TurnId
import loop.runner.process.ProcessEvent
import loop.runner.process.SandboxLaunch
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

/**
 * How Codex runs in the sandbox (m5-21): every app server of a session, and the `loop tool mcp` child of each client tool
 * call, starts wrapped by the host's [runnerSandbox] in the agent profile; the merge risk reviewer's app server in the
 * read only reviewer profile.
 *
 * Each issue runs Codex with a home of its own, `CODEX_HOME`, in the issue's [Folder] (the review's for the reviewer),
 * like Claude Code's config folder per issue (m5-19, the review of PR #218): Codex writes its rollouts, their locks, its
 * sqlite state and its installation id there, so no attempt reads or plants the state of another issue's. The folder
 * sits under the `loop` prefix of the temporary folder, which every profile denies but the attempt's own temporary
 * folder. Before each start Loop writes its `config.toml` there ([CONFIG_TOML], [prepare]) and deletes whatever else of
 * [CONFIG] an agent left: none of the owner's MCP servers, hooks or settings, and the login kept in the file. What Codex
 * loads at start there ([CONFIG]) is never writable.
 *
 * The login is the agent login of [agentHome] (the owner's decision of 2026-12-04): the issue's `auth.json` is a link to
 * it, never a copy. Codex 0.167 follows the link when it refreshes its token and writes the agent home through a lock
 * (`auth.json.lock`), a temporary file (`.auth-XXXXXX`) and a rename beside it, so the profile reads the agent home and
 * writes only those ([CodexAgentHome.refreshFiles]). No profile reads or writes the owner's own `~/.codex`.
 *
 * The folders themselves, the issue's folder, its Codex home, its temporary folder and Loop's own folder there, cannot be
 * renamed, deleted or replaced by any profile ([Folder.nodes]), though the agent writes what the first three hold: so no
 * process left running by an earlier attempt can put a link where one was while Loop works there, and Loop keeps its
 * own files, the workspace record and the temporary files of its writes, in a folder no profile writes ([Folder.loop]).
 * Nothing Loop does host side follows a link ([HostFolders]), and once a profile is built Loop checks that it names
 * this folder and no other ([checkFolder]).
 */
class CodexSandbox(
    private val runnerSandbox: RunnerSandbox,
    /**
     * Where the issues' folders go, the host's user temporary folder ([RunnerSandbox.userTemp]), which no profile can
     * rename or replace; refused when it is a link.
     */
    private val tempRoot: Path = runnerSandbox.userTemp,
) {
    /** The agent home of the host's `LOOP_HOME`, whose login every issue's Codex home links to. */
    val agentHome: CodexAgentHome = CodexAgentHome.of(runnerSandbox.loopHome)

    private val swept = AtomicBoolean(false)

    /**
     * The folder of one session's issue or of one review, the process's temporary folder in its profile, writable: its
     * Codex [home], `CODEX_HOME` and `CODEX_SQLITE_HOME`, and its temporary folder [temp], `TMPDIR`. Loop's own folder
     * [loop] there is never writable.
     */
    class Folder(
        val root: Path,
    ) {
        val home: Path = root.resolve(CODEX)
        val temp: Path = root.resolve(TEMP)

        /**
         * Loop's own folder, readable and never writable in any profile: the workspace record and the temporary files of
         * Loop's writes in the Codex home, which no process can then replace with a link between a write and its rename.
         */
        val loop: Path = root.resolve(LOOP)

        /** Where Loop records the issue's workspace, so the folder goes once the workspace does ([CodexSandbox.issueFolder]). */
        internal val workspace: Path = loop.resolve(WORKSPACE)

        /**
         * The folders whose node no profile writes, given as the files of the process ([RunnerProcess.files], a literal
         * read only rule each): none can be renamed, deleted, replaced by a link or have its mode changed, while what
         * they hold keeps its own rules.
         */
        val nodes: List<Path> = listOf(root, home, temp, loop)
    }

    /**
     * The folder of the issue of [ctx]: `loop-codex-issue-` and a hash of `LOOP_HOME`, its project and issue in the host's temporary
     * folder, mode 0700, made when missing and kept across the attempts of the issue, which never run at once, so a later
     * attempt resumes its thread. The first call also sweeps the issue folders whose workspace is gone ([sweep]). Throws
     * when the temporary root, the folder, its Codex home or its temporary folder is a link or not a folder.
     */
    fun issueFolder(ctx: AttemptContext): Folder {
        HostFolders.check(tempRoot)
        // LOOP_HOME too: two places running the same workflow each link the folder's login to their own agent login.
        val key = "${runnerSandbox.loopHome.toAbsolutePath().normalize()}\n${ctx.projectId.value}\n${ctx.issue.id}"
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        val root = tempRoot.resolve(ISSUE_PREFIX + digest.take(ISSUE_DIGITS))
        if (swept.compareAndSet(false, true)) sweep(keep = root)
        return folder(root)
    }

    /**
     * A folder of its own for one review, under the `loop` prefix too; the reviewer [discard]s it once the review ended.
     * Throws when the temporary root is a link.
     */
    fun reviewFolder(): Folder {
        HostFolders.check(tempRoot)
        return folder(Files.createTempDirectory(tempRoot, REVIEW_PREFIX))
    }

    /** Deletes [folder], moved out of every profile's reach first, never through a link ([HostFolders.delete]). */
    fun discard(folder: Folder) {
        HostFolders.check(tempRoot)
        HostFolders.delete(folder.root, staging = tempRoot)
    }

    private fun folder(root: Path): Folder =
        Folder(root).also {
            HostFolders.own(it.root)
            HostFolders.own(it.home)
            HostFolders.own(it.temp)
            HostFolders.own(it.loop)
        }

    /**
     * Deletes the issue folders of the temporary folder whose recorded workspace is gone, but [keep]: Loop removes an
     * issue's workspace once the issue is closed (its terminal cleanup), so its Codex home goes too. The record sits in
     * Loop's own folder ([Folder.loop]), which no profile writes, so no agent points it elsewhere; a folder with no record,
     * or whose workspace is there, stays. A folder with no Loop's own folder was made by an earlier build, its record at
     * its root: it goes when that record is missing or names a workspace that is gone, once it is [SWEEP_GRACE] old, so a
     * folder another Loop is making right now, its own folder not made yet, stays. A record is read without following a
     * link, a link is never followed, and a folder is moved out of every profile's reach before it is deleted
     * ([HostFolders.delete]). Never throws: a folder another run deletes at the same time, or one that cannot be read, is
     * left for a later sweep.
     */
    fun sweep(keep: Path? = null): List<Path> {
        val entries =
            runCatching { Files.newDirectoryStream(tempRoot, "$ISSUE_PREFIX*").use { it.toList() } }.getOrDefault(emptyList())
        val now = Instant.now()
        return entries.filter { root ->
            runCatching {
                if (root == keep || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return@runCatching false
                val folder = Folder(root)
                val gone =
                    if (Files.isDirectory(folder.loop, LinkOption.NOFOLLOW_LINKS)) {
                        record(folder.workspace)?.let { !Files.exists(it, LinkOption.NOFOLLOW_LINKS) } ?: false
                    } else {
                        val modified = Files.getLastModifiedTime(root, LinkOption.NOFOLLOW_LINKS).toInstant()
                        Duration.between(modified, now) >= SWEEP_GRACE &&
                            (record(root.resolve(WORKSPACE))?.let { !Files.exists(it, LinkOption.NOFOLLOW_LINKS) } ?: true)
                    }
                if (gone) HostFolders.delete(root, staging = tempRoot)
                gone
            }.getOrDefault(false)
        }
    }

    /** The workspace [file] records, null when it is missing, a link, empty or unreadable. */
    private fun record(file: Path): Path? =
        runCatching {
            Files.newByteChannel(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
                val buffer = ByteBuffer.allocate(RECORD_BYTES)
                var read = 0
                while (read >= 0 && buffer.hasRemaining()) read = channel.read(buffer)
                String(buffer.array(), 0, buffer.position(), Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }?.let { Path.of(it) }
            }
        }.getOrNull()

    /**
     * Prepares the Codex home of [folder] before each start, after checking that the folder, its Codex home and its
     * temporary folder are folders and not links, and rewriting the agent home's config ([CodexAgentHome.writeConfig]):
     * Loop's `config.toml` ([CONFIG_TOML]), written through
     * a temporary file and a rename, with, for a review of the workspace [reviewed], that workspace untrusted by its path
     * and its real path, so Codex loads no `.codex/config.toml` or `AGENTS.md` an agent planted there (the probe of
     * 2026-12-04); the rest of [CONFIG] deleted, which an agent could plant by putting a folder of its own in place of the
     * Codex home, moved into Loop's own folder before it is deleted; `auth.json` a link to the agent login, remade when it
     * is anything else by a rename over it, so a process that recreates it meanwhile fails nothing ([HostFolders.link]). For an issue, [workspace] is
     * recorded for the [sweep]. With [strictMcp] the config also turns Codex's plugins off at process start
     * ([STRICT_FEATURES_TOML], Loop-384). Throws when it cannot, or when a folder is a link.
     */
    fun prepare(
        folder: Folder,
        reviewed: Path?,
        workspace: Path? = null,
        strictMcp: Boolean = false,
    ) {
        folder.nodes.forEach(HostFolders::check)
        agentHome.writeConfig()
        val untrusted =
            reviewed
                ?.let { listOf(it.toAbsolutePath().normalize(), runCatching { it.toRealPath() }.getOrNull()) }
                .orEmpty()
                .filterNotNull()
                .distinct()
        val features = if (strictMcp) STRICT_FEATURES_TOML else ""
        val projects = untrusted.joinToString("") { "\n[projects.${tomlString(it.toString())}]\ntrust_level = \"untrusted\"\n" }
        val config = CONFIG_TOML + features + projects
        HostFolders.replace(folder.home.resolve(CONFIG_FILE), config, staging = folder.loop)
        CONFIG.filter { it != CONFIG_FILE }.forEach { HostFolders.delete(folder.home.resolve(it), staging = folder.loop) }
        val link = folder.home.resolve(AUTH)
        if (!Files.isSymbolicLink(link) || Files.readSymbolicLink(link) != agentHome.login) {
            HostFolders.link(link, agentHome.login, staging = folder.loop)
        }
        workspace?.let { HostFolders.replace(folder.workspace, it.toAbsolutePath().normalize().toString() + "\n", staging = folder.loop) }
    }

    /**
     * What Codex in [folder] needs in the agent's or the reviewer's profile, which also writes [folder] as its temporary
     * folder: the agent home readable, the agent login among it, and of it writable only what a token refresh writes
     * ([CodexAgentHome.refreshFiles]); what Codex loads at start in the issue's home and in the agent home ([CONFIG])
     * never writable, nor Loop's own folder [Folder.loop]; the mach services and the DNS socket its model API's connection
     * needs, and the hosts it reaches.
     * The issue's link to the login is not declared: the core resolves every path to its real one; [prepare] remakes it
     * before each start.
     */
    fun needs(folder: Folder): SandboxNeeds =
        SandboxNeeds(
            home = agentHome.root,
            stateFiles = agentHome.refreshFiles,
            config = CONFIG.map(folder.home::resolve) + listOf(folder.loop) + agentHome.config,
            machServices = MACH_SERVICES,
            hosts = HOSTS,
            unixSockets = UNIX_SOCKETS.map { Path.of(it) },
        )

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

    /**
     * The agent's launch of a process of [ctx] in its issue's [folder], whose [Folder.nodes] no profile writes. Throws
     * when the profile cannot be built, or names another folder ([checkFolder]) or more of the agent home than it needs.
     */
    fun agent(
        ctx: AttemptContext,
        folder: Folder,
    ): SandboxLaunch {
        folder.nodes.forEach(HostFolders::check)
        val needs = needs(folder)
        return SandboxLaunch(
            runnerSandbox.sandbox,
            runnerSandbox.agent(ctx, RunnerProcess(folder.root, needs, folder.nodes)).also {
                agentHome.checkProfile(it, needs)
                checkFolder(it, folder)
            },
        )
    }

    /** The reviewer's launch of its app server in [workspace] and its [folder]. Throws like [agent]. */
    fun reviewer(
        workspace: Path,
        folder: Folder,
    ): SandboxLaunch {
        folder.nodes.forEach(HostFolders::check)
        val needs = needs(folder)
        return SandboxLaunch(
            runnerSandbox.sandbox,
            runnerSandbox.reviewer(workspace, RunnerProcess(folder.root, needs, folder.nodes)).also {
                agentHome.checkProfile(it, needs)
                checkFolder(it, folder)
            },
        )
    }

    /**
     * Throws when [profile], built for [folder], may have opened another folder: the core builds each rule from a real
     * path, so had the folder been a link to another, another issue's or the owner's `~/.codex`, the profile would open
     * that one. After the build each of [Folder.nodes] must still be a folder and no link, the folder's real path its own
     * name in the real temporary folder, and no rule of the profile may name another issue's or review's folder. With the
     * nodes unwritable in every profile, no process can swap the folder back between the build and these checks.
     */
    internal fun checkFolder(
        profile: SandboxProfile,
        folder: Folder,
    ) {
        folder.nodes.forEach(HostFolders::check)
        val realTemp = tempRoot.toRealPath()
        val expected = realTemp.resolve(folder.root.fileName)
        val real = folder.root.toRealPath()
        check(real == expected) { "the Codex folder ${folder.root} is $real, not $expected, which Loop never follows" }
        val others =
            listOf(ISSUE_PREFIX, REVIEW_PREFIX).map { realTemp.resolve(it).toString() }.let { prefixes ->
                profile.rules().filter { rule -> prefixes.any { rule.startsWith(it) } && !Path.of(rule).startsWith(expected) }
            }
        check(others.isEmpty()) { "the profile of ${folder.root} opens another Codex folder: ${others.distinct().joinToString(", ")}" }
    }

    private fun SandboxProfile.rules(): List<String> = (writable + readable + readOnly + exceptions + denied).map { it.path }

    companion object {
        const val CODEX_HOME = "CODEX_HOME"
        const val SQLITE_HOME = "CODEX_SQLITE_HOME"
        private const val TMPDIR = "TMPDIR"
        private const val AUTH = "auth.json"
        private const val CONFIG_FILE = "config.toml"
        private const val CODEX = "codex"
        private const val TEMP = "tmp"
        private const val WORKSPACE = "workspace"
        private const val LOOP = "loop"
        private const val ISSUE_DIGITS = 16

        /** The most a workspace record holds: a path. */
        private const val RECORD_BYTES = 64 * 1024

        /**
         * How old a folder with no Loop's own folder must be before the [sweep] deletes it: a Loop making an issue's folder
         * makes its own folder within milliseconds, so an hour old folder without one is an earlier build's.
         */
        val SWEEP_GRACE: Duration = Duration.ofHours(1)

        /** Under the `loop` prefix that every profile denies, but the attempt's own temporary folder. */
        const val ISSUE_PREFIX = "loop-codex-issue-"
        const val REVIEW_PREFIX = "loop-codex-review-"

        /**
         * Loop's `config.toml` of an issue's Codex home and of the agent home: the login kept in its file, `auth.json`,
         * never in the keychain, where Codex would name it by the home's path, so the link to the agent login is the login. Nothing else: no MCP
         * server, hook, model provider or sandbox setting. Loop sets the sandbox and the approval policy on every thread.
         */
        const val CONFIG_TOML: String =
            "# Written by Loop before each start of Codex in the sandbox (m5-21). Never writable by Codex or its commands.\n" +
                "cli_auth_credentials_store = \"file\"\n"

        /**
         * The features table of an issue's or a review's Codex home under `strict_mcp` (Loop-384): `plugins` off when the
         * app server process starts. Codex 0.167 syncs its curated plugins at start, an archive from
         * `chatgpt.com/backend-api/plugins/export/curated` served from `sdmntpr*.oaiusercontent.com`, with `api.github.com`
         * and `files.openai.com` as fallbacks, hosts the proxy refuses, so the audit parked the attempt. The strict thread
         * config turns `plugins` off too, but only on `thread/start`, after the sync ran. No host is added to [HOSTS].
         */
        const val STRICT_FEATURES_TOML: String = "\n[features]\nplugins = false\n"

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

        /**
         * [text] as a TOML basic string: its backslashes and quotes escaped, and every control character, which a basic
         * string cannot hold as it is, as a `\\uXXXX` escape, so a path with a new line cannot add a key to the config.
         */
        internal fun tomlString(text: String): String =
            buildString {
                append('"')
                text.forEach { c ->
                    when {
                        c == '\\' -> append("\\\\")
                        c == '"' -> append("\\\"")
                        c.code < SPACE || c.code == DELETE -> append("\\u%04X".format(c.code))
                        else -> append(c)
                    }
                }
                append('"')
            }

        private const val SPACE = 0x20
        private const val DELETE = 0x7F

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

        /**
         * The DNS resolver's socket, through which Codex resolves its model API's name outside a proxy: the sign in of its
         * agent home and the merge risk reviewer. A profile that reaches only loopback leaves it out (m5-33, review round 1
         * of #277): the proxy resolves the names, and a lookup of a name made of data would carry it out past the proxy.
         */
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
