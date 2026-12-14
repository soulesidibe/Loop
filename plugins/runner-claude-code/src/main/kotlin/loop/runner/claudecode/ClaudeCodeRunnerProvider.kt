package loop.runner.claudecode

import loop.api.AgentEnvPolicy
import loop.api.AgentRunner
import loop.api.DenyEntry
import loop.api.PluginProfile
import loop.api.RunnerDoctorCheck
import loop.api.RunnerProvider
import loop.api.RunnerSandbox
import loop.runner.process.DeniedCommands
import loop.runner.process.RunnerDoctor
import java.nio.file.Path

/**
 * The `claude-code` runner plugin (m3-04), registered in `META-INF/services/loop.api.RunnerProvider`. Its section,
 * `runners.claude-code`, is read by [ClaudeCodeSettings.of], its profile is [ClaudeCodeSettings.PROFILE]. See
 * `docs/plugins/runner-claude-code.md`.
 */
class ClaudeCodeRunnerProvider : RunnerProvider {
    override val kind: String = ClaudeCodeSettings.KIND

    override val profile: PluginProfile = ClaudeCodeSettings.PROFILE

    override fun validate(config: Map<String, Any?>) {
        ClaudeCodeSettings.of(config)
    }

    /** The runner with the shared [DeniedCommands] list, for a host that does not hand over the deny list. */
    override fun create(
        config: Map<String, Any?>,
        env: AgentEnvPolicy,
        holdoutDir: Path?,
    ): AgentRunner = create(config, env, holdoutDir, DeniedCommands.ENTRIES)

    /** The runner whose generated settings and `policy_denied` events come from [denyList] (m5-08). */
    override fun create(
        config: Map<String, Any?>,
        env: AgentEnvPolicy,
        holdoutDir: Path?,
        denyList: List<DenyEntry>,
    ): AgentRunner = create(config, env, holdoutDir, denyList, null)

    /** The runner whose every process starts wrapped by [sandbox], in Claude Code's agent home (m5-19). */
    override fun create(
        config: Map<String, Any?>,
        env: AgentEnvPolicy,
        holdoutDir: Path?,
        denyList: List<DenyEntry>,
        sandbox: RunnerSandbox?,
    ): AgentRunner =
        ClaudeCodeRunner(
            ClaudeCodeSettings.of(config, holdoutDir, denyList),
            hostEnv = env.hostEnv,
            allowedEnvNames = env.allowedEnvNames,
            addedEnv = env.addedEnv,
            runnerSandbox = sandbox,
        )

    /** The CLI, version and sign in checks of `loop doctor` (r1-10), see [ClaudeCodeDoctor]. */
    override fun doctor(
        config: Map<String, Any?>,
        env: AgentEnvPolicy,
        sandbox: RunnerSandbox?,
    ): List<RunnerDoctorCheck> =
        ClaudeCodeDoctor(
            ClaudeCodeSettings.of(config),
            RunnerDoctor.env(env, ClaudeCodeSettings.RUNTIME_ENV_NAMES),
            sandbox,
            env.hostEnv,
        ).checks()
}
