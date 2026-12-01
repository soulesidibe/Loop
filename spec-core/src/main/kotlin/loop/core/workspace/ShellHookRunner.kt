package loop.core.workspace

import loop.api.isBasicEnvName
import loop.core.process.SessionProcess
import loop.core.process.ShellResult
import loop.core.process.ShellRun
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Runs a hook with `sh -lc <script>` in the workspace (spec 9.4, spec-decisions row 180, plan R9), through [ShellRun]:
 * its own process group, stopped whole when the shell exits, times out or is cancelled. Since m5-12 the hook never
 * inherits the host environment: it gets [hookEnvironment], of [host] only the basic names and [envAllow]
 * (`hooks.env_allow` less the names the workflow references, [loop.core.workflow.WorkflowConfig.hookEnvAllowed]), then
 * the caller's variables, the `LOOP_*` ones of [hookEnv], then the [HOOK_GIT_PINS].
 */
class ShellHookRunner(
    grace: Duration = 2.seconds,
    drainTimeout: Duration = 500.milliseconds,
    start: (List<String>, Path, Map<String, String>) -> SessionProcess = { command, cwd, env ->
        SessionProcess.start(command, cwd, env, inheritEnv = false)
    },
    private val envAllow: Set<String> = emptySet(),
    private val host: Map<String, String> = System.getenv(),
) : HookRunner {
    private val shell = ShellRun(grace, drainTimeout, start)

    override suspend fun run(
        hook: HookName,
        script: String,
        cwd: Path,
        env: Map<String, String>,
        timeoutMs: Long,
        stopped: (HookResult) -> Unit,
    ): HookResult {
        val result =
            shell.run(script, cwd, hookEnvironment(env, envAllow, host), timeoutMs) {
                stopped(hookResult(hook, timeoutMs, it).copy(stopped = true))
            }
        return hookResult(hook, timeoutMs, result)
    }

    private fun hookResult(
        hook: HookName,
        timeoutMs: Long,
        result: ShellResult,
    ): HookResult =
        HookResult(
            hook = hook,
            exitCode = result.exitCode,
            timedOut = result.timedOut,
            timeoutMs = timeoutMs,
            durationMs = result.durationMs,
            output = result.startError?.let { "loop: Loop requires perl on PATH to run hooks: $it" } ?: result.output,
            stopFailed = result.stopFailed,
            outputTruncated = result.outputTruncated,
        )

    companion object {
        /** Bytes of output kept, the tail (plan R3). */
        const val OUTPUT_MAX = ShellRun.OUTPUT_MAX
    }
}

/**
 * What git run by a hook gets (m5-12), so it takes no orders from the config of the repository it runs in: through
 * `GIT_CONFIG_COUNT`, which wins over every config file, no hook (`core.hooksPath=/dev/null`) and no fsmonitor
 * (`core.fsmonitor=false`), and lazy fetch off (`GIT_NO_LAZY_FETCH=1`, git 2.45 and later), since git has no config key
 * for it.
 */
val HOOK_GIT_PINS: Map<String, String> =
    mapOf(
        "GIT_CONFIG_COUNT" to "2",
        "GIT_CONFIG_KEY_0" to "core.hooksPath",
        "GIT_CONFIG_VALUE_0" to "/dev/null",
        "GIT_CONFIG_KEY_1" to "core.fsmonitor",
        "GIT_CONFIG_VALUE_1" to "false",
        "GIT_NO_LAZY_FETCH" to "1",
    )

/**
 * The environment of a hook (m5-12): of [host] only the basic names ([isBasicEnvName]) and the [allowed] ones, then
 * [variables], the `LOOP_*` variables of the caller, then the [HOOK_GIT_PINS], which win over everything. Every other
 * host variable, a tracker token or `SSH_AUTH_SOCK`, is gone.
 */
fun hookEnvironment(
    variables: Map<String, String>,
    allowed: Set<String>,
    host: Map<String, String>,
): Map<String, String> = host.filterKeys { isBasicEnvName(it) || it in allowed } + variables + HOOK_GIT_PINS
