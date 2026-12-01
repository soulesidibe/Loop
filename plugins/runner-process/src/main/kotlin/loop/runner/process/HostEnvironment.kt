package loop.runner.process

import java.nio.file.Path

/**
 * Names never passed to an agent child: the agent runs on the user's own login, never on API
 * billing (no opt in in M1).
 */
val ALWAYS_REMOVED_ENV_NAMES: Set<String> = setOf("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN")

/** The placeholder an `agent.env` value can hold, replaced by the attempt's workspace path (bl-01). */
const val WORKSPACE_PLACEHOLDER: String = "{workspace}"

/**
 * The basic host names every agent, check and reviewer keeps (m5-11): what a login, the Keychain, temp files and the
 * locale need. Paths, not secrets. Every `LC_*` name too, see [isBasicEnvName].
 */
val BASIC_ENV_NAMES: Set<String> = setOf("HOME", "PATH", "USER", "LOGNAME", "SHELL", "TMPDIR", "LANG", "TERM")

/** The prefix of the locale names (`LC_ALL`, `LC_CTYPE` and so on), basic names too. */
const val BASIC_ENV_PREFIX: String = "LC_"

/** True when [name] is one of the [BASIC_ENV_NAMES] or a locale name. */
fun isBasicEnvName(name: String): Boolean = name in BASIC_ENV_NAMES || name.startsWith(BASIC_ENV_PREFIX)

/**
 * The agent environment shared by every runner, check and merge risk reviewer, allow based since m5-11: of the [host]
 * environment only the basic names ([isBasicEnvName]) and the [allowed] names (`agent.env_allow` and the names the
 * runner's profile declares), then the [added] names of `agent.env` (bl-01, already resolved with [resolveAddedEnv]),
 * then Loop's own [overrides] (LOOP_* and PATH with the launcher first), which win over [added], then minus
 * [ALWAYS_REMOVED_ENV_NAMES], which wins over everything. Every other host variable, a token or `SSH_AUTH_SOCK`, is gone.
 */
fun agentEnvironment(
    overrides: Map<String, String> = emptyMap(),
    allowed: Set<String> = emptySet(),
    host: Map<String, String> = System.getenv(),
    added: Map<String, String> = emptyMap(),
): Map<String, String> = (host.filterKeys { isBasicEnvName(it) || it in allowed } + added + overrides) - ALWAYS_REMOVED_ENV_NAMES

/** The `agent.env` values [added] with every [WORKSPACE_PLACEHOLDER] replaced by [workspace]; nothing else is expanded. */
fun resolveAddedEnv(
    added: Map<String, String>,
    workspace: Path,
): Map<String, String> = added.mapValues { (_, value) -> value.replace(WORKSPACE_PLACEHOLDER, workspace.toString()) }
