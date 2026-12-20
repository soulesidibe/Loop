package loop.runner.claudecode

import loop.api.AttemptContext
import loop.api.RunnerEvent
import loop.api.RunnerProcess
import loop.api.RunnerSandbox
import loop.api.SessionId
import loop.api.TurnId
import loop.runner.process.AgentHomeSecurity
import loop.runner.process.ProcessEvent
import loop.runner.process.SandboxLaunch
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * How Claude Code runs in the sandbox (m5-19): every process of a session or of the merge risk reviewer starts wrapped by
 * the host's [runnerSandbox], with `HOME` set to its agent [home] in `LOOP_HOME` and a [Session] folder of its own: the
 * issue's for a session ([issueSession]), the review's for the reviewer ([reviewSession]). Before each start Loop
 * rewrites the agent home's config ([ClaudeAgentHome.writeConfig]) and the session's ([ClaudeAgentHome.prepareSession]),
 * and unlocks the agent keychain ([prepareHome]).
 *
 * Why a folder per issue (the merge risk review of PR #218): Claude Code writes its session state in its config folder,
 * and its Bash tool sources some of it (the shell snapshot, the env files of `session-env/`) before each command. In a
 * config folder shared by every attempt, an agent could plant a command that runs in another attempt's Bash tool, with
 * that attempt's workspace and broker token. The issue's folder sits in the temporary folder under the `loop` prefix,
 * which every profile denies but the attempt's own temporary folder, so no other attempt reads or writes it. It is kept
 * across the processes of the issue, since a later turn or attempt resumes its session (`--resume`, m4-46) from the
 * transcripts there; the attempts of one issue never run at once.
 *
 * Why it moves at each start (Loop-246): a process the agent left running keeps the profile of its start, which writes
 * the session's folder, and could swap a folder there for a link while Loop prepares it host side. So the session's
 * folder lives in a holder that no profile names, and each start moves it to a fresh name there ([SessionHolder.claim])
 * before Loop checks or writes anything in it, and builds the profile on that name.
 *
 * Why its folders are pinned (Loop-252): the profile is built from real paths, and a process that renamed `config` away,
 * planted links in it and put it back would have the next start's profile follow them. So the session folder, its
 * `config` and its `tmp` are given as the files of the process ([Session.nodes], a literal rule each that no profile
 * writes, as Codex's since m5-21), the session folder is resolved once, after the claim, and every rule below it is that
 * path plus the names as written; after the build Loop checks that none of them, nor the agent home's keychain folder,
 * became a link ([agent], [reviewer]).
 *
 * The tool homes (the question left open by the spec): Claude Code's Bash tool inherits its `HOME`, the agent home, so a
 * tool call's `~` is the agent home. Gradle still uses the owner's: `GRADLE_USER_HOME` is the owner's `~/.gradle` unless
 * the agent's environment sets it, and whether the profile reads it is the workflow's `sandbox:` block's call, like any
 * path of the home folder. Git gets a config of the agent's own (Loop-534): `GIT_CONFIG_GLOBAL` is the agent home's
 * `.gitconfig`, which holds only the owner's `user.name` and `user.email` ([AgentGitConfig]), unless the agent's
 * environment sets it or `sandbox.read_home` opens the owner's `~/.gitconfig`, which git then reads as before. Git stops
 * on a global config it cannot read, so without this every git command of the agent failed in a closed home folder.
 */
class ClaudeSandbox(
    private val runnerSandbox: RunnerSandbox,
    private val hostEnv: Map<String, String>,
    /** Unlocks the agent keychain before each start; by default `security` inside the agent home's profile ([unlockHome]). */
    prepareHome: ((ClaudeAgentHome) -> Result<Unit>)? = null,
    /** Where the issues' folders go, the host's temporary folder. */
    private val tempRoot: Path = Path.of(System.getProperty("java.io.tmpdir")),
    /** The owner's git name and email, read host side before each process; by default from the owner's global config. */
    ownerGit: (() -> AgentGitConfig)? = null,
) {
    private val ownerGit: () -> AgentGitConfig = ownerGit ?: { AgentGitConfig.owner(hostEnv) }

    val home: ClaudeAgentHome = ClaudeAgentHome.of(runnerSandbox.loopHome)

    private val prepareHome: (ClaudeAgentHome) -> Result<Unit> = prepareHome ?: { unlockHome(it, runnerSandbox, hostEnv) }

    /** Whether the issue holders of closed issues were swept ([sweep]), once per instance, at its first issue start. */
    private val swept = AtomicBoolean(false)

    /**
     * The folder of one session or review for one start, writable in its profile as its temporary folder: its config
     * folder [config], `CLAUDE_CONFIG_DIR`, and its temporary folder [temp], `TMPDIR` and `CLAUDE_CODE_TMPDIR`. [root] is
     * the real path the claim gave, and the others that path plus their name as written.
     */
    class Session(
        val root: Path,
    ) {
        val config: Path = root.resolve(CONFIG)
        val temp: Path = root.resolve(TEMP)

        /** The folders whose node no profile writes (Loop-252): never renamed, deleted or replaced by a link. */
        val nodes: List<Path> = listOf(root, config, temp)
    }

    /**
     * The folder of the issue of [ctx] for one start, moved to a fresh name ([SessionHolder.claim]) in its holder,
     * `loop-claude-issue-` and a hash of its project and issue in the host's temporary folder, mode 0700, made when
     * missing, and the issue's workspace recorded there ([SessionHolder.record]). The first call also sweeps the holders
     * whose recorded workspace is gone ([sweep]). Throws when the holder is not a folder of its own, a link for example.
     */
    fun issueSession(ctx: AttemptContext): Session {
        val key = "${ctx.projectId.value}\n${ctx.issue.id}"
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        val holder = tempRoot.resolve(ISSUE_PREFIX + digest.take(ISSUE_DIGITS))
        if (swept.compareAndSet(false, true)) sweep(keep = holder)
        return session(holder).also { SessionHolder(holder).record(ctx.workspace) }
    }

    /**
     * Deletes the issue holders of the temporary folder whose recorded workspace is gone, but [keep] (Loop-252): Loop
     * removes an issue's workspace once the issue ends, so its sessions go too, as Codex's issue folders do. The record
     * is Loop's, in the holder, which no profile writes; a holder with no record, or whose workspace is there, stays. A
     * holder is renamed to a name of its own in the temporary folder first, out of every profile's reach, then deleted,
     * a link never followed. Never throws: a holder another run deletes at the same time, or one that cannot be read, is
     * left for a later sweep. Gives the holders it deleted.
     */
    fun sweep(keep: Path? = null): List<Path> {
        val entries =
            runCatching { Files.newDirectoryStream(tempRoot, "$ISSUE_PREFIX*").use { it.toList() } }.getOrDefault(emptyList())
        return entries.filter { holder ->
            runCatching {
                if (holder == keep || !Files.isDirectory(holder, LinkOption.NOFOLLOW_LINKS)) return@runCatching false
                val workspace = SessionHolder(holder).recorded() ?: return@runCatching false
                if (Files.exists(workspace, LinkOption.NOFOLLOW_LINKS)) return@runCatching false
                val gone = tempRoot.resolve("$GONE_PREFIX${UUID.randomUUID()}")
                Files.move(holder, gone, StandardCopyOption.ATOMIC_MOVE)
                AgentFolders.deleteTree(gone)
                true
            }.getOrDefault(false)
        }
    }

    /** The folder of a review, held in its settings folder [settingsDir], gone with it. */
    fun reviewSession(settingsDir: Path): Session = session(settingsDir.resolve(REVIEW))

    /**
     * The session of [holder], out of every running process's reach, with its config and temporary folders, a link there
     * replaced. Its root is resolved once, right after the claim, as the holder's real path plus the claimed name: the
     * holder is no profile's, so no process can swap it, and every path below the root is built from this value.
     */
    private fun session(holder: Path): Session {
        val claimed = SessionHolder(holder).claim()
        return Session(claimed.parent.toRealPath().resolve(claimed.fileName)).also {
            AgentFolders.own(it.config)
            AgentFolders.own(it.temp)
        }
    }

    /** Deletes the sessions a review held in its settings folder [settingsDir], each moved out of reach first ([SessionHolder.discardAll]). */
    fun discardReview(settingsDir: Path) {
        SessionHolder(settingsDir.resolve(REVIEW)).discardAll()
    }

    /**
     * Rewrites the agent home's config and the config of [session], and unlocks the agent keychain; null when done, else
     * why it could not, naming the sign in command when the keychain is missing.
     */
    fun prepare(session: Session): String? {
        runCatching {
            home.writeConfig()
            home.prepareSession(session.config)
        }.onFailure { return "could not rewrite the config of the agent home ${home.root}: ${it.message}" }
        return prepareHome(home).exceptionOrNull()?.let {
            "the agent keychain of ${home.root} cannot be unlocked, run `$SIGN_IN_COMMAND`: ${it.message}"
        }
    }

    /**
     * The environment of a Claude Code process of [ctx], from the agent environment [base]: the agent home's `HOME`, the
     * [session]'s config folder as `CLAUDE_CONFIG_DIR` and the login of the sign in ([ClaudeAgentHome.environment]), its
     * temporary folder as `CLAUDE_CODE_TMPDIR` (without it the Bash tool fails before it starts), auto memory off, since
     * `projects/<project>/memory` would be loaded as instructions by the next session, the owner's Gradle home and the
     * git config of [gitConfig], then what the host's sandbox adds ([RunnerSandbox.environment]), `TMPDIR` among it. [ctx] is null for the
     * reviewer, whose environment the sandbox does not change further.
     */
    fun environment(
        ctx: AttemptContext?,
        base: Map<String, String>,
        session: Session,
    ): Map<String, String> {
        val owner = hostEnv[HOME_ENV]?.let { Path.of(it) }
        val tools =
            listOfNotNull(
                owner?.let { GRADLE_USER_HOME to (base[GRADLE_USER_HOME] ?: it.resolve(".gradle").toString()) },
                GIT_CONFIG_GLOBAL to gitConfig(base, owner),
            ).toMap()
        val temp = session.temp.toString()
        val env =
            base + tools + home.environment(session.config) +
                mapOf(TMPDIR to temp, CLAUDE_CODE_TMPDIR to temp, AUTO_MEMORY_OFF to "1")
        return ctx?.let { runnerSandbox.environment(it, env, session.temp) } ?: env
    }

    /**
     * The `GIT_CONFIG_GLOBAL` of a process with the agent env [base] (Loop-534): the one of [base] when it sets one, the
     * owner's `~/.gitconfig` under [owner] when `sandbox.read_home` opens it, else the agent's own git config
     * ([ClaudeAgentHome.gitConfig]), rewritten first with the owner's name and email ([ownerGit]) and nothing else.
     */
    private fun gitConfig(
        base: Map<String, String>,
        owner: Path?,
    ): String {
        base[GIT_CONFIG_GLOBAL]?.let { return it }
        owner?.resolve(GIT_CONFIG_FILE)?.takeIf(runnerSandbox::readsHome)?.let { return it.toString() }
        home.writeGitConfig(ownerGit())
        return home.gitConfig.toString()
    }

    /**
     * The agent's launch of one process of [ctx] in its [session], reading the generated [files] and its [executables]
     * binary paths (the path found on the process `PATH` and its real path, literal read only), with the session's
     * [Session.nodes] pinned. Throws when the profile cannot be built, or when a node became a link ([checkNodes]).
     */
    fun agent(
        ctx: AttemptContext,
        session: Session,
        files: List<Path>,
        executables: List<Path> = emptyList(),
    ): SandboxLaunch {
        checkNodes(session)
        val profile =
            runnerSandbox.agent(
                ctx,
                RunnerProcess(session.root, home.needs(session.config), (files + session.nodes + executables).distinct()),
            )
        checkNodes(session)
        return SandboxLaunch(runnerSandbox.sandbox, profile)
    }

    /** The reviewer's launch of one process in [workspace] and its [session]. Throws like [agent]. */
    fun reviewer(
        workspace: Path,
        session: Session,
        files: List<Path>,
        executables: List<Path> = emptyList(),
    ): SandboxLaunch {
        checkNodes(session)
        val profile =
            runnerSandbox.reviewer(
                workspace,
                RunnerProcess(session.root, home.needs(session.config), (files + session.nodes + executables).distinct()),
            )
        checkNodes(session)
        return SandboxLaunch(runnerSandbox.sandbox, profile)
    }

    /**
     * Throws when a folder a profile of [session] is built from may have moved (Loop-252): each of [Session.nodes] must be
     * a folder and no link, the agent home's keychain folder too ([loop.runner.process.AgentHome.checkStateFolders], shared
     * with agy's agent home since m5-22b), and the session's root its own real path. Run before and after the build: the
     * core builds a rule from a real path, so a node that was a link during the build may have opened its target. With the
     * nodes pinned in every profile, no process can swap one back between the build and this check.
     */
    private fun checkNodes(session: Session) {
        session.nodes.forEach { folder ->
            check(!Files.isSymbolicLink(folder)) { "the folder $folder is a link, which Loop never follows" }
            check(Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) { "the folder $folder is not a folder" }
        }
        home.checkStateFolders(home.needs(session.config))
        val real = session.root.toRealPath()
        check(real == session.root) { "the session folder ${session.root} is $real, which Loop never follows" }
    }

    companion object {
        /** The command that makes the agent home and its keychain and signs Claude Code in there (m5-19). */
        const val SIGN_IN_COMMAND = ClaudeAgentHome.SIGN_IN_COMMAND

        const val CLAUDE_CODE_TMPDIR = "CLAUDE_CODE_TMPDIR"
        const val AUTO_MEMORY_OFF = "CLAUDE_CODE_DISABLE_AUTO_MEMORY"
        const val GRADLE_USER_HOME = "GRADLE_USER_HOME"
        const val GIT_CONFIG_GLOBAL = "GIT_CONFIG_GLOBAL"
        private const val HOME_ENV = "HOME"
        private const val GIT_CONFIG_FILE = ".gitconfig"
        private const val TMPDIR = "TMPDIR"
        private const val TEMP = "tmp"
        private const val CONFIG = "config"
        private const val REVIEW = "session"
        private const val ISSUE_DIGITS = 16

        /** Under the `loop` prefix that every profile denies, but the attempt's own temporary folder. */
        const val ISSUE_PREFIX = "loop-claude-issue-"

        /** What a swept holder is renamed to before it is deleted, under the `loop` prefix too. */
        private const val GONE_PREFIX = "loop-gone-"

        /**
         * Unlocks the agent keychain of [home] with `security` and its empty password, wrapped by the sandbox of
         * [runnerSandbox] inside the agent home's profile ([ClaudeAgentHome.keychainNeeds]), since an agent can write the
         * keychain folder. [hostEnv] gives `USER`.
         */
        fun unlockHome(
            home: ClaudeAgentHome,
            runnerSandbox: RunnerSandbox,
            hostEnv: Map<String, String>,
        ): Result<Unit> =
            runCatching { AgentHomeSecurity.sandboxed(home, hostEnv, runnerSandbox) }.mapCatching { home.unlock(it).getOrThrow() }

        /**
         * The events of what the sandbox denied a Claude Code process that [exited]: one [RunnerEvent.SandboxDenied] per
         * denial, then a [RunnerEvent.SandboxDenialsIncomplete] when the denials are not all known, all of the turn
         * [sessionId] and [turnId].
         */
        fun denials(
            exited: ProcessEvent.Exited,
            sessionId: SessionId,
            turnId: TurnId,
        ): List<RunnerEvent> =
            exited.denials.map { RunnerEvent.SandboxDenied(sessionId, turnId, it.operation, it.target) } +
                listOfNotNull(exited.incomplete?.let { RunnerEvent.SandboxDenialsIncomplete(sessionId, turnId, it.dropped, it.reason) })
    }
}
