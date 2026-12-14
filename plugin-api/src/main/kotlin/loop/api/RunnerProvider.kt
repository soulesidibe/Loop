package loop.api

import java.nio.file.Path

/**
 * A runner plugin (m3-04, plan 12): `runner.kind` selects the provider whose [kind] matches. Providers are found
 * with Java's `ServiceLoader`, on the classpath and in each JAR of `<LOOP_HOME>/plugins/`, so a module registers
 * its runner with a `META-INF/services/loop.api.RunnerProvider` resource naming its provider class, which needs a
 * public no argument constructor. Two providers of one kind fail startup.
 */
public interface RunnerProvider {
    /** The `runner.kind` this provider answers to, for example `claude-code`. */
    public val kind: String

    /** The key of the provider's own section under `runners`: [kind] unless it says otherwise, `codex` for `codex-app-server`. */
    public val section: String get() = kind

    /**
     * The keys of the section `runners.<section>` (m3-05), checked on every load of `WORKFLOW.md` before [validate]
     * reads them: a missing required key, a wrong type, a value out of its limits or an unresolved secret fails
     * preflight, an unknown key gives a startup warning. Defaults to [PluginProfile.UNDECLARED] (bl-104), so a
     * runner built against m3-04, which had no profile, still loads.
     */
    public val profile: PluginProfile get() = PluginProfile.UNDECLARED

    /**
     * Reads [config], the provider's section `runners.<section>` as written (string, list, map or null values, an
     * empty map when the section is absent), and throws [RunnerConfigException] when it is invalid. Loop calls it on
     * every load of `WORKFLOW.md`, so a bad section fails preflight with `invalid_config` before any attempt.
     */
    public fun validate(config: Map<String, Any?>)

    /**
     * Builds the runner from [config], read like [validate], and the agent env policy of the host. [holdoutDir] is
     * the holdout folder an agent must never read (m2-14), null when the host has none.
     */
    public fun create(
        config: Map<String, Any?>,
        env: AgentEnvPolicy,
        holdoutDir: Path?,
    ): AgentRunner

    /**
     * Builds the runner like the three argument [create], with the deny list (m5-08): the built in entries and those
     * `deny:` adds, which the runner's generated policy states and its `policy_denied` events name. Loop calls this one.
     * By default it ignores [denyList] and calls the three argument [create], so a runner that does not take the list
     * yet keeps its own rules.
     */
    public fun create(
        config: Map<String, Any?>,
        env: AgentEnvPolicy,
        holdoutDir: Path?,
        denyList: List<DenyEntry>,
    ): AgentRunner = create(config, env, holdoutDir)

    /**
     * Builds the runner like the four argument [create], with the [sandbox] of its processes (m5-19), null when the
     * workflow's `sandbox.kind` is `none` or the workflow has no `sandbox:` block. Loop calls this one. By default it
     * ignores [sandbox] and calls the four argument [create]: such a runner declares the `sandbox` capability false, and
     * preflight refuses a sandbox for it.
     */
    public fun create(
        config: Map<String, Any?>,
        env: AgentEnvPolicy,
        holdoutDir: Path?,
        denyList: List<DenyEntry>,
        sandbox: RunnerSandbox?,
    ): AgentRunner = create(config, env, holdoutDir, denyList)

    /**
     * The checks `loop doctor` prints for this runner (r1-10), read only, each a [RunnerDoctorCheck]: the CLI the
     * runner would start, found as the runner finds it on the `PATH` of the agent env [env] gives, the `PATH` of
     * [AgentEnvPolicy.hostEnv], which `loop doctor` gives with the launcher folder first, as `loop run` gives its
     * agents (`agent.env` cannot set `PATH`); its version, checked against the runner's pinned major as its startup
     * checks do; and its sign in, by the cheapest probe the CLI offers that makes no model request, in the agent home
     * of [sandbox] when there is one (`loop sign-in <runtime>` is then the fix), else the user's own. A CLI with no
     * such probe gives a [RunnerDoctorCheck.Status.WARN] check. [config] is the section `runners.<section>`, read like
     * [validate]; [sandbox] is the one [create] would get, null under `sandbox.kind: none`. No check starts a model
     * turn, writes a file or prints a secret value; a sign in check of an agent home keychain unlocks it with its empty
     * password first, as `loop run` does before it starts.
     *
     * By default it reports nothing, so a runner built before r1-10 still loads, and `loop doctor` prints one warning
     * that the runner has no checks.
     */
    public fun doctor(
        config: Map<String, Any?>,
        env: AgentEnvPolicy,
        sandbox: RunnerSandbox?,
    ): List<RunnerDoctorCheck> = emptyList()
}

/** An invalid runner section; the message names the key, `runners.<section>.<key>`, never a secret value. */
public class RunnerConfigException(
    message: String,
) : IllegalArgumentException(message)

/**
 * The agent env policy the host builds (m1-23, bl-01, allow based since m5-11): of [hostEnv] the agent gets the basic
 * names (`HOME`, `PATH`, `USER`, `LOGNAME`, `SHELL`, `TMPDIR`, `LANG`, `TERM`, every `LC_*`), the [allowedEnvNames]
 * (`agent.env_allow` minus every name `WORKFLOW.md` references) and the names the runner's profile declares, then
 * [addedEnv] (`agent.env`, `{workspace}` still in its values) and Loop's own variables. Nothing else of the host.
 */
public data class AgentEnvPolicy(
    public val hostEnv: Map<String, String>,
    public val allowedEnvNames: Set<String>,
    public val addedEnv: Map<String, String>,
)
