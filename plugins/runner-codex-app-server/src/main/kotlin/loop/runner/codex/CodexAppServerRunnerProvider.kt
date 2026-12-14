package loop.runner.codex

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
 * The `codex-app-server` runner plugin (m3-17), registered in `META-INF/services/loop.api.RunnerProvider`, so plugin
 * loading finds it with no change to the CLI host. Its section is `runners.codex`, read by [CodexAppServerSettings.of],
 * its profile is [CodexAppServerSettings.PROFILE]. See `docs/plugins/runner-codex-app-server.md`.
 */
class CodexAppServerRunnerProvider : RunnerProvider {
    override val kind: String = CodexAppServerSettings.KIND

    override val section: String = CodexAppServerSettings.SECTION

    override val profile: PluginProfile = CodexAppServerSettings.PROFILE

    override fun validate(config: Map<String, Any?>) {
        CodexAppServerSettings.of(config)
    }

    /** The runner with the shared [DeniedCommands] list, for a host that does not hand over the deny list. */
    override fun create(
        config: Map<String, Any?>,
        env: AgentEnvPolicy,
        holdoutDir: Path?,
    ): AgentRunner = create(config, env, holdoutDir, DeniedCommands.ENTRIES)

    /**
     * Builds the runner with [holdoutDir], the host's holdout folder (`loop run` always gives one), whose reads and
     * edits the runner's approval rules refuse (m3-20), and [denyList], the deny list the core hands over, whose
     * commands they refuse and whose ids the `policy_denied` events name (m5-09). Until m3-20 it refused to build a
     * runner for Loop's runs, since nothing guarded them.
     */
    override fun create(
        config: Map<String, Any?>,
        env: AgentEnvPolicy,
        holdoutDir: Path?,
        denyList: List<DenyEntry>,
    ): AgentRunner = create(config, env, holdoutDir, denyList, null)

    /** The runner whose every app server and `loop tool mcp` child starts wrapped by [sandbox] (m5-21). */
    override fun create(
        config: Map<String, Any?>,
        env: AgentEnvPolicy,
        holdoutDir: Path?,
        denyList: List<DenyEntry>,
        sandbox: RunnerSandbox?,
    ): AgentRunner =
        CodexAppServerRunner(
            CodexAppServerSettings.of(config, holdoutDir, denyList),
            hostEnv = env.hostEnv,
            allowedEnvNames = env.allowedEnvNames,
            addedEnv = env.addedEnv,
            runnerSandbox = sandbox,
        )

    /** The CLI, version and sign in checks of `loop doctor` (r1-10), see [CodexDoctor]. */
    override fun doctor(
        config: Map<String, Any?>,
        env: AgentEnvPolicy,
        sandbox: RunnerSandbox?,
    ): List<RunnerDoctorCheck> =
        CodexDoctor(CodexAppServerSettings.of(config), RunnerDoctor.env(env, CodexAppServerSettings.RUNTIME_ENV_NAMES), sandbox).checks()
}
