package loop.runner.acp

import loop.api.AgentEnvPolicy
import loop.api.AgentRunner
import loop.api.DenyEntry
import loop.api.PluginProfile
import loop.api.RunnerProvider
import loop.api.RunnerSandbox
import loop.runner.process.DeniedCommands
import java.nio.file.Path

/**
 * The `acp` runner plugin, registered in `META-INF/services/loop.api.RunnerProvider`. Its section
 * is `runners.acp`, read by [AcpSettings.of], and its profile is [AcpSettings.PROFILE].
 * See `docs/plugins/runner-acp.md`.
 */
class AcpRunnerProvider : RunnerProvider {
    override val kind: String = AcpSettings.KIND

    override val section: String = AcpSettings.SECTION

    override val profile: PluginProfile = AcpSettings.PROFILE

    override fun validate(config: Map<String, Any?>) {
        AcpSettings.of(config)
    }

    /** The runner with the shared [DeniedCommands] list, for a host that does not hand over the deny list. */
    override fun create(
        config: Map<String, Any?>,
        env: AgentEnvPolicy,
        holdoutDir: Path?,
    ): AgentRunner = create(config, env, holdoutDir, DeniedCommands.ENTRIES)

    /** The runner whose permission policy and `policy_denied` events come from [denyList] (m5-10). */
    override fun create(
        config: Map<String, Any?>,
        env: AgentEnvPolicy,
        holdoutDir: Path?,
        denyList: List<DenyEntry>,
    ): AgentRunner = create(config, env, holdoutDir, denyList, null)

    /**
     * The runner whose every process starts wrapped by [sandbox] (m5-22a), null without one. It still declares no
     * `sandbox` capability, so `loop run` refuses it under a sandbox until agy's agent home lands (m5-22b).
     */
    override fun create(
        config: Map<String, Any?>,
        env: AgentEnvPolicy,
        holdoutDir: Path?,
        denyList: List<DenyEntry>,
        sandbox: RunnerSandbox?,
    ): AgentRunner =
        AcpRunner(
            settings = AcpSettings.of(config, holdoutDir, denyList),
            hostEnv = env.hostEnv,
            allowedEnvNames = env.allowedEnvNames,
            addedEnv = env.addedEnv,
            runnerSandbox = sandbox,
        )
}
