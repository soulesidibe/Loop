package loop.cli

import loop.api.AttemptId
import loop.core.sandbox.NetworkProxyEnv
import loop.runner.process.agentEnvironment

/**
 * The environment of a check `loop run` starts (m2-03, m5-11): the agent env policy of its workflow, the [host] env's
 * basic names and the [allowed] ones, under the [env] the orchestrator gives, its Loop variables and a held resource's.
 * m5-33: when the attempt that [env] names (`LOOP_ATTEMPT_ID`) has a network proxy running, [proxyOf] its env, the check
 * gets the proxy's variables too ([NetworkProxyEnv.of]), as the agent does: `HTTPS_PROXY`, `HTTP_PROXY`, the lower case
 * `http_proxy` curl reads and Loop's own name, each the proxy's URL with the attempt's secret, which turns the check's
 * profile to the proxy rule and gives Gradle the proxy in `GRADLE_OPTS` ([loop.core.sandbox.Profiles.environment]).
 * Loop never adds `JAVA_TOOL_OPTIONS`. A check with no proxy running, one of a merge check after the attempt for
 * example, gets none and reaches only loopback (review round 1 of #277).
 */
internal fun checkEnvironment(
    env: Map<String, String>,
    allowed: Set<String>,
    host: Map<String, String>,
    proxyOf: (AttemptId) -> Map<String, String>?,
): Map<String, String> {
    val proxy =
        env[ATTEMPT_ID]
            ?.takeIf { it.isNotBlank() }
            ?.let { proxyOf(AttemptId(it)) }
            .orEmpty()
    return agentEnvironment(overrides = env + proxy, allowed = allowed, host = host)
}

private const val ATTEMPT_ID = "LOOP_ATTEMPT_ID"
