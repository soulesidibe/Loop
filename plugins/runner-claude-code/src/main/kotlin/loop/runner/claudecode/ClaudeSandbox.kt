package loop.runner.claudecode

import loop.api.AttemptContext
import loop.api.RunnerEvent
import loop.api.RunnerProcess
import loop.api.RunnerSandbox
import loop.api.SessionId
import loop.api.TurnId
import loop.runner.process.ProcessEvent
import loop.runner.process.SandboxLaunch
import java.nio.file.Path
import kotlin.io.path.createDirectories

/**
 * How Claude Code runs in the sandbox (m5-19): every process of a session or of the merge risk reviewer starts wrapped by
 * the host's [runnerSandbox], with `HOME` and `CLAUDE_CONFIG_DIR` set to its agent [home] in `LOOP_HOME`. Before each
 * start Loop rewrites the agent home's config ([ClaudeAgentHome.writeConfig]) and unlocks its keychain ([prepareHome]).
 *
 * The tool homes (the question left open by the spec): Claude Code's Bash tool inherits its `HOME`, the agent home, so a
 * tool call's `~` is the agent home. Gradle and git still use the owner's: `GRADLE_USER_HOME` is the owner's `~/.gradle`
 * and `GIT_CONFIG_GLOBAL` the owner's `~/.gitconfig`, unless the agent's environment sets them. Whether the profile reads
 * them is the workflow's `sandbox:` block's call, like any path of the home folder.
 */
internal class ClaudeSandbox(
    private val runnerSandbox: RunnerSandbox,
    private val hostEnv: Map<String, String>,
    private val prepareHome: (ClaudeAgentHome) -> Result<Unit> = ::unlockHome,
) {
    val home: ClaudeAgentHome = ClaudeAgentHome.of(runnerSandbox.loopHome)

    /**
     * Rewrites the agent home's config and unlocks its keychain; null when done, else why it could not, naming the sign
     * in command when the keychain is missing.
     */
    fun prepare(): String? {
        runCatching { home.writeConfig() }.onFailure { return "could not rewrite the config of the agent home ${home.root}: ${it.message}" }
        return prepareHome(home).exceptionOrNull()?.let {
            "the agent keychain of ${home.root} cannot be unlocked, run `$SIGN_IN_COMMAND`: ${it.message}"
        }
    }

    /** The per process temporary folder in the settings folder [settingsDir], made here: `TMPDIR` and `CLAUDE_CODE_TMPDIR`. */
    fun temp(settingsDir: Path): Path = settingsDir.resolve(TEMP).createDirectories()

    /**
     * The environment of a Claude Code process of [ctx], from the agent environment [base]: the agent home's `HOME` and
     * `CLAUDE_CONFIG_DIR`, [temp] as `CLAUDE_CODE_TMPDIR` (without it the Bash tool fails before it starts), auto memory
     * off, since `projects/<project>/memory` would be loaded as instructions by the next session, and the owner's Gradle
     * and git homes, then what the host's sandbox adds ([RunnerSandbox.environment]), `TMPDIR` among it. [ctx] is null for
     * the reviewer, whose environment the sandbox does not change further.
     */
    fun environment(
        ctx: AttemptContext?,
        base: Map<String, String>,
        temp: Path,
    ): Map<String, String> {
        val owner = hostEnv[HOME_ENV]?.let { Path.of(it) }
        val tools =
            listOfNotNull(
                owner?.let { GRADLE_USER_HOME to (base[GRADLE_USER_HOME] ?: it.resolve(".gradle").toString()) },
                owner?.let { GIT_CONFIG_GLOBAL to (base[GIT_CONFIG_GLOBAL] ?: it.resolve(".gitconfig").toString()) },
            ).toMap()
        val env =
            base + tools + home.environment() +
                mapOf(TMPDIR to temp.toString(), CLAUDE_CODE_TMPDIR to temp.toString(), AUTO_MEMORY_OFF to "1")
        return ctx?.let { runnerSandbox.environment(it, env, temp) } ?: env
    }

    /** The agent's launch of one process of [ctx] in its [temp] folder, reading the generated [files]. Throws when the profile cannot be built. */
    fun agent(
        ctx: AttemptContext,
        temp: Path,
        files: List<Path>,
    ): SandboxLaunch = SandboxLaunch(runnerSandbox.sandbox, runnerSandbox.agent(ctx, RunnerProcess(temp, home.agentNeeds(), files)))

    /** The reviewer's launch of one process in [workspace]. Throws when the profile cannot be built. */
    fun reviewer(
        workspace: Path,
        temp: Path,
        files: List<Path>,
    ): SandboxLaunch =
        SandboxLaunch(runnerSandbox.sandbox, runnerSandbox.reviewer(workspace, RunnerProcess(temp, home.reviewerNeeds(), files)))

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

        /** Unlocks the agent keychain of [home] with `security` and its empty password. */
        fun unlockHome(home: ClaudeAgentHome): Result<Unit> = home.unlock(AgentHomeSecurity(home))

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
