package loop.core.workspace

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import loop.api.IncompleteDenialsException
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxedCommand
import loop.api.isBasicEnvName
import loop.core.process.SessionProcess
import loop.core.process.ShellResult
import loop.core.process.ShellRun
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Runs a hook with `sh -lc <script>` in the workspace (spec 9.4, spec-decisions row 180, plan R9), through [ShellRun]:
 * its own process group, stopped whole when the shell exits, times out or is cancelled. Since m5-12 the hook never
 * inherits the host environment: it gets [hookEnvironment], of [host] only the basic names and [envAllow]
 * (`hooks.env_allow` less the names the workflow references, [loop.core.workflow.WorkflowConfig.hookEnvAllowed]), then
 * the caller's variables, the `LOOP_*` ones of [hookEnv], then the [HOOK_GIT_PINS].
 *
 * m5-24: with a [sandbox], the workspace hooks ([HookSandbox.HOOKS]) run wrapped by it in the hook profile with `sh -c`,
 * since the profile denies the `~/.profile` a login shell reads, each with a temporary folder of its own as `TMPDIR`,
 * removed once it ended. Once the shell exited and its group was stopped, the
 * sandbox's denials come back on [HookResult.denials], at most [maxDenials] of them, waited for at most
 * [denialsTimeout]; past the cap, or when the sandbox fails or does not answer in time, [HookResult.denialsIncomplete]
 * says so. A stopped hook asks for none. A profile that cannot be built or applied fails the start, naming why. The notice
 * hooks run unwrapped, the sandbox on or not.
 */
class ShellHookRunner(
    private val grace: Duration = 2.seconds,
    private val drainTimeout: Duration = 500.milliseconds,
    private val start: (List<String>, Path, Map<String, String>) -> SessionProcess = { command, cwd, env ->
        SessionProcess.start(command, cwd, env, inheritEnv = false)
    },
    private val envAllow: Set<String> = emptySet(),
    private val host: Map<String, String> = System.getenv(),
    private val sandbox: HookSandbox? = null,
    private val denialsTimeout: Duration = DENIALS_TIMEOUT,
    private val maxDenials: Int = MAX_DENIALS,
) : HookRunner {
    private val shell = ShellRun(grace, drainTimeout, start = start)

    override suspend fun run(
        hook: HookName,
        script: String,
        cwd: Path,
        env: Map<String, String>,
        timeoutMs: Long,
        stopped: (HookResult) -> Unit,
    ): HookResult {
        val environment = hookEnvironment(env, envAllow, host)
        sandbox?.takeIf { hook in HookSandbox.HOOKS }?.let { return sandboxed(it, hook, script, cwd, environment, timeoutMs, stopped) }
        val result =
            shell.run(script, cwd, environment, timeoutMs) {
                stopped(hookResult(hook, timeoutMs, it).copy(stopped = true))
            }
        return hookResult(hook, timeoutMs, result)
    }

    /** Runs [script] wrapped by [sandbox] in the hook profile, then reads what the sandbox denied it. */
    private suspend fun sandboxed(
        sandbox: HookSandbox,
        hook: HookName,
        script: String,
        cwd: Path,
        environment: Map<String, String>,
        timeoutMs: Long,
        stopped: (HookResult) -> Unit,
    ): HookResult {
        val kind = sandbox.sandbox.kind
        val temp =
            try {
                withContext(Dispatchers.IO) { Files.createTempDirectory(sandbox.tempRoot, HookSandbox.TEMP_PREFIX, OWNER_ONLY) }
            } catch (e: IOException) {
                return notStarted(hook, timeoutMs, "loop: cannot make the temporary folder of the hook: ${e.message}")
            }
        var wrapped: SandboxedCommand? = null
        var wrapError: String? = null
        try {
            val profile =
                withContext(Dispatchers.IO) { sandbox.profile(cwd, temp) }.getOrElse {
                    return notStarted(hook, timeoutMs, "loop: cannot build the hook profile of the $kind sandbox: ${it.message}")
                }
            val wrapping =
                ShellRun(grace, drainTimeout, login = false) { argv, dir, env ->
                    val command =
                        try {
                            sandbox.sandbox.wrap(SandboxCommand(argv, dir, env), profile)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            wrapError = "loop: the $kind sandbox cannot wrap the hook: ${e.message}"
                            throw IOException(wrapError, e)
                        }
                    wrapped = command
                    start(command.argv, dir, command.environment)
                }
            val result =
                wrapping.run(script, cwd, sandbox.environment(environment, cwd, temp), timeoutMs) {
                    stopped(hookResult(hook, timeoutMs, it).copy(stopped = true))
                }
            wrapError?.let { return notStarted(hook, timeoutMs, it).copy(durationMs = result.durationMs) }
            val ran = hookResult(hook, timeoutMs, result)
            val command = wrapped ?: return ran
            if (result.startError != null) return ran
            val (denials, incomplete) = denialsOf(kind, command)
            return ran.copy(denials = denials, denialsIncomplete = incomplete)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                wrapped?.let { runCatching { it.release() } }
                removeTemp(temp)
            }
        }
    }

    /**
     * Removes the hook's temporary folder [temp] host side without following a link (Loop-244). A process the hook left
     * running keeps the hook profile, which may write [temp], so the folder first moves out of its reach (Loop-246): a
     * rename to a fresh Loop entry beside it, `loop-hook-gone-*`, which no profile excepts, then a delete that removes a
     * link itself and never what it points to. A failure is ignored, so it never hides the hook's result.
     */
    @OptIn(ExperimentalPathApi::class)
    private fun removeTemp(temp: Path) {
        runCatching {
            if (!Files.exists(temp, LinkOption.NOFOLLOW_LINKS)) return
            val gone = temp.resolveSibling("${HookSandbox.TEMP_PREFIX}$GONE_PREFIX${UUID.randomUUID()}")
            Files.move(temp, gone, StandardCopyOption.ATOMIC_MOVE)
            if (Files.exists(gone, LinkOption.NOFOLLOW_LINKS)) gone.deleteRecursively()
        }
    }

    /**
     * What the [kind] sandbox denied the ended hook [command], at most [maxDenials], asked for on a scope that outlives
     * the wait, so a sandbox that ignores the interrupt cannot hold the hook past [denialsTimeout].
     */
    private suspend fun denialsOf(
        kind: String,
        command: SandboxedCommand,
    ): Pair<List<SandboxDenial>, IncompleteHookDenials?> {
        val scope = CoroutineScope(Dispatchers.IO + Job())
        try {
            val asked = scope.async { runCatching { runInterruptible { command.denials() } } }
            val result =
                withTimeoutOrNull(denialsTimeout) { asked.await() }
                    ?: return emptyList<SandboxDenial>() to
                        IncompleteHookDenials(null, "the $kind sandbox did not hand back the hook's denials within $denialsTimeout")
            val denials =
                result.getOrElse { e ->
                    if (e is CancellationException) throw e
                    if (e is IncompleteDenialsException) {
                        return e.denials.take(maxDenials) to
                            IncompleteHookDenials(null, "the $kind sandbox read only some of the hook's denials: ${e.message}")
                    }
                    return emptyList<SandboxDenial>() to
                        IncompleteHookDenials(null, "the $kind sandbox could not hand back the hook's denials: ${e.message ?: e}")
                }
            if (denials.size <= maxDenials) return denials to null
            val reason = "the sandbox handed back ${denials.size} denials of the hook, more than the $maxDenials kept"
            return denials.take(maxDenials) to IncompleteHookDenials(denials.size - maxDenials, reason)
        } finally {
            scope.cancel()
        }
    }

    /** A hook that never started, with [output] as the reason. */
    private fun notStarted(
        hook: HookName,
        timeoutMs: Long,
        output: String,
    ): HookResult = HookResult(hook = hook, exitCode = null, timedOut = false, timeoutMs = timeoutMs, durationMs = 0, output = output)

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

        /** m5-24: the most denials one hook hands back; the rest are counted, not kept. */
        const val MAX_DENIALS: Int = 1000

        /**
         * m5-24: the longest wait for a sandbox's denials once a hook ended. The Seatbelt provider settles in about 1 to 2
         * seconds, up to about 10 more for a burst (m5-38), so this only bounds a sandbox that hangs.
         */
        val DENIALS_TIMEOUT: Duration = 1.minutes

        /** What follows [HookSandbox.TEMP_PREFIX] in the name of a hook's temporary folder moved out of reach. */
        private const val GONE_PREFIX = "gone-"

        private val OWNER_ONLY = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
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
