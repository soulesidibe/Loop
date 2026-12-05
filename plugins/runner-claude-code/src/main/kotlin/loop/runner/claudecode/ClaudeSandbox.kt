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
import java.nio.file.Path
import java.security.MessageDigest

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
 * The tool homes (the question left open by the spec): Claude Code's Bash tool inherits its `HOME`, the agent home, so a
 * tool call's `~` is the agent home. Gradle and git still use the owner's: `GRADLE_USER_HOME` is the owner's `~/.gradle`
 * and `GIT_CONFIG_GLOBAL` the owner's `~/.gitconfig`, unless the agent's environment sets them. Whether the profile reads
 * them is the workflow's `sandbox:` block's call, like any path of the home folder.
 */
internal class ClaudeSandbox(
    private val runnerSandbox: RunnerSandbox,
    private val hostEnv: Map<String, String>,
    /** Unlocks the agent keychain before each start; by default `security` inside the agent home's profile ([unlockHome]). */
    prepareHome: ((ClaudeAgentHome) -> Result<Unit>)? = null,
    /** Where the issues' folders go, the host's temporary folder. */
    private val tempRoot: Path = Path.of(System.getProperty("java.io.tmpdir")),
) {
    val home: ClaudeAgentHome = ClaudeAgentHome.of(runnerSandbox.loopHome)

    private val prepareHome: (ClaudeAgentHome) -> Result<Unit> = prepareHome ?: { unlockHome(it, runnerSandbox, hostEnv) }

    /**
     * The folder of one session or review for one start, writable in its profile as its temporary folder: its config
     * folder [config], `CLAUDE_CONFIG_DIR`, and its temporary folder [temp], `TMPDIR` and `CLAUDE_CODE_TMPDIR`.
     */
    class Session(
        val root: Path,
    ) {
        val config: Path = root.resolve(CONFIG)
        val temp: Path = root.resolve(TEMP)
    }

    /**
     * The folder of the issue of [ctx] for one start, moved to a fresh name ([SessionHolder.claim]) in its holder,
     * `loop-claude-issue-` and a hash of its project and issue in the host's temporary folder, mode 0700, made when
     * missing. Throws when the holder is not a folder of its own, a link for example.
     */
    fun issueSession(ctx: AttemptContext): Session {
        val key = "${ctx.projectId.value}\n${ctx.issue.id}"
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        return session(tempRoot.resolve(ISSUE_PREFIX + digest.take(ISSUE_DIGITS)))
    }

    /** The folder of a review, held in its settings folder [settingsDir], gone with it. */
    fun reviewSession(settingsDir: Path): Session = session(settingsDir.resolve(REVIEW))

    /** The session of [holder], out of every running process's reach, with its temporary folder, a link there replaced. */
    private fun session(holder: Path): Session = Session(SessionHolder(holder).claim()).also { AgentFolders.own(it.temp) }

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
     * `projects/<project>/memory` would be loaded as instructions by the next session, and the owner's Gradle and git
     * homes, then what the host's sandbox adds ([RunnerSandbox.environment]), `TMPDIR` among it. [ctx] is null for the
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
                owner?.let { GIT_CONFIG_GLOBAL to (base[GIT_CONFIG_GLOBAL] ?: it.resolve(".gitconfig").toString()) },
            ).toMap()
        val temp = session.temp.toString()
        val env =
            base + tools + home.environment(session.config) +
                mapOf(TMPDIR to temp, CLAUDE_CODE_TMPDIR to temp, AUTO_MEMORY_OFF to "1")
        return ctx?.let { runnerSandbox.environment(it, env, session.temp) } ?: env
    }

    /**
     * The agent's launch of one process of [ctx] in its [session], reading the generated [files]. Throws when the profile
     * cannot be built, or when the agent home's keychain folder is not its own after the build
     * ([loop.runner.process.AgentHome.checkStateFolders]).
     */
    fun agent(
        ctx: AttemptContext,
        session: Session,
        files: List<Path>,
    ): SandboxLaunch {
        val needs = home.needs(session.config)
        val profile = runnerSandbox.agent(ctx, RunnerProcess(session.root, needs, files)).also { home.checkStateFolders(needs) }
        return SandboxLaunch(runnerSandbox.sandbox, profile)
    }

    /** The reviewer's launch of one process in [workspace] and its [session]. Throws like [agent]. */
    fun reviewer(
        workspace: Path,
        session: Session,
        files: List<Path>,
    ): SandboxLaunch {
        val needs = home.needs(session.config)
        val profile = runnerSandbox.reviewer(workspace, RunnerProcess(session.root, needs, files)).also { home.checkStateFolders(needs) }
        return SandboxLaunch(runnerSandbox.sandbox, profile)
    }

    companion object {
        /** The command that makes the agent home and its keychain and signs Claude Code in there (m5-19). */
        const val SIGN_IN_COMMAND = ClaudeAgentHome.SIGN_IN_COMMAND

        const val CLAUDE_CODE_TMPDIR = "CLAUDE_CODE_TMPDIR"
        const val AUTO_MEMORY_OFF = "CLAUDE_CODE_DISABLE_AUTO_MEMORY"
        const val GRADLE_USER_HOME = "GRADLE_USER_HOME"
        const val GIT_CONFIG_GLOBAL = "GIT_CONFIG_GLOBAL"
        private const val HOME_ENV = "HOME"
        private const val TMPDIR = "TMPDIR"
        private const val TEMP = "tmp"
        private const val CONFIG = "config"
        private const val REVIEW = "session"
        private const val ISSUE_DIGITS = 16

        /** Under the `loop` prefix that every profile denies, but the attempt's own temporary folder. */
        const val ISSUE_PREFIX = "loop-claude-issue-"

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
