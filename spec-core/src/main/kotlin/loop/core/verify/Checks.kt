package loop.core.verify

import loop.api.SandboxCommand
import loop.api.SandboxedCommand
import loop.core.events.SandboxDenied
import loop.core.process.SessionProcess
import loop.core.process.ShellResult
import loop.core.process.ShellRun
import loop.core.sandbox.CheckDenials
import loop.core.sandbox.CheckSandbox
import loop.core.sandbox.NetworkProxyEnv
import loop.core.workflow.CheckConfig
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/**
 * What one check run did (m2-03). [exitCode] is null when the check timed out, could not start or was not run.
 * [startError] is why it proves nothing, most often with no exit code. It passes only on exit 0 within its timeout and
 * with no [startError]: an `ios_ui_test` whose filters match no test exits 0 and has one. [output] is its whole stdout
 * and stderr, merged as written and not yet redacted, for its evidence (m2-05).
 */
data class CheckResult(
    val exitCode: Int?,
    val timedOut: Boolean,
    val durationMs: Long,
    val startError: String? = null,
    val output: String = "",
    /** True when [output] went past [ShellRun.FULL_OUTPUT_MAX] and its head was dropped. */
    val outputTruncated: Boolean = false,
    /**
     * The protected paths a `diff_policy` check compared and found touched, each as its change and the glob that protects
     * it, empty when it touched none; null for any other check and for one that could not compare (m5-27). The audit
     * reads it, so the check never runs twice.
     */
    val protectedPaths: List<String>? = null,
    /** What the sandbox denied the check's process (m5-23), null when it ran outside any sandbox or started none. */
    val sandbox: CheckDenials? = null,
) {
    val passed: Boolean get() = !timedOut && exitCode == 0 && startError == null

    /**
     * Why the check could not run, null when it ran (m2-08): it could not start, it timed out, it ended without
     * an exit code, or `sh` could not find (127) or execute (126) its command. A check that could not run proves
     * nothing either way, so it gives `unverified` and is never rerun.
     */
    val couldNotRun: String?
        get() =
            when {
                startError != null -> startError
                timedOut -> "timed out after ${seconds(durationMs)}"
                exitCode == null -> "it ended without an exit code"
                else -> notRun(exitCode)
            }

    /** A check that ran and failed: the only result that is rerun, and the only one that refutes (m2-08). */
    val refutes: Boolean get() = !passed && couldNotRun == null

    /**
     * All a holdout's records say of its run (m2-14): `passed`, `failed` or `could_not_run`. Its exit code,
     * duration and reason could each carry what the hidden check found, so none of them is recorded.
     */
    val hiddenOutcome: String
        get() =
            when {
                passed -> "passed"
                couldNotRun != null -> "could_not_run"
                else -> "failed"
            }

    companion object {
        /** The exit code POSIX `sh` gives when it cannot find a command. */
        const val COMMAND_NOT_FOUND = 127

        /** The exit code POSIX `sh` gives when it finds a command but cannot execute it. */
        const val COMMAND_NOT_EXECUTABLE = 126

        /** Why a check that exited with [exitCode] never ran its command, null when it ran: also for a recorded event. */
        fun notRun(exitCode: Int?): String? =
            when (exitCode) {
                COMMAND_NOT_FOUND -> "command not found, exit code $exitCode"
                COMMAND_NOT_EXECUTABLE -> "command cannot be executed, exit code $exitCode"
                else -> null
            }
    }
}

/** `42 s` for whole seconds, else `4.2 s`. */
internal fun seconds(ms: Long): String = if (ms % 1000 == 0L) "${ms / 1000} s" else String.format(Locale.ROOT, "%.1f s", ms / 1000.0)

/**
 * The kind of process a check runs as (m5-23): a visible [CHECK] or a [HOLDOUT] check, each in its own sandbox profile
 * when the workflow has a sandbox, and the process kind of the `sandbox_denied` events of its denials ([kind]).
 */
enum class CheckProcess(
    val kind: String,
) {
    CHECK(SandboxDenied.CHECK),
    HOLDOUT(SandboxDenied.HOLDOUT),
}

/**
 * Runs one check of a kind's verify contract with exactly [env], nothing inherited; the seam
 * between the orchestrator, which records the check events, and processes. Like [loop.core.workspace.HookRunner].
 */
fun interface CheckRunner {
    suspend fun run(
        check: CheckConfig,
        cwd: Path,
        env: Map<String, String>,
    ): CheckResult

    /**
     * Runs [check] as a process of the kind [process] (m5-23), which picks its sandbox profile: what the verification
     * calls. A runner with no sandbox runs every kind alike, so by default it is [run].
     */
    suspend fun run(
        check: CheckConfig,
        cwd: Path,
        env: Map<String, String>,
        process: CheckProcess,
    ): CheckResult = run(check, cwd, env)

    companion object {
        /** Refuses every check, so an orchestrator without a check runner never lets an unchecked move through. */
        val NONE: CheckRunner = CheckRunner { _, _, _ -> CheckResult(null, false, 0, startError = "no check runner") }

        /**
         * A runner that hands the kind of process of each check on to [block] (m5-23), for a wrapper around a sandboxed
         * runner: a check it is asked to run with no kind is a visible [CheckProcess.CHECK].
         */
        fun byProcess(
            block: suspend (check: CheckConfig, cwd: Path, env: Map<String, String>, process: CheckProcess) -> CheckResult,
        ): CheckRunner =
            object : CheckRunner {
                override suspend fun run(
                    check: CheckConfig,
                    cwd: Path,
                    env: Map<String, String>,
                ): CheckResult = block(check, cwd, env, CheckProcess.CHECK)

                override suspend fun run(
                    check: CheckConfig,
                    cwd: Path,
                    env: Map<String, String>,
                    process: CheckProcess,
                ): CheckResult = block(check, cwd, env, process)
            }
    }
}

/**
 * Puts the folders of `$1` before the `PATH` of the login shell, then becomes the shell that runs the command `$2`. That
 * shell is `/bin/sh`, not the first `sh` of the `PATH`, and is named `sh` in its messages, as the login shell is.
 */
private const val PATH_FIRST = "PATH=\"\${1:+\$1\${PATH:+:}}\$PATH\"; export PATH; exec /bin/sh -c \"\$2\" sh"

/**
 * The argv of a sandboxed command check: a login shell, then [run] with the folders of [path], the `PATH` of the check, in
 * front again. The login shell of macOS puts `/usr/local/bin`, `/usr/bin` and `/bin` before all others, so its own `ruby`
 * or `python3` would win over the user's. Its `PATH` stays behind, for a Loop that started with a short one.
 *
 * Only the absolute folders of [path] go in front: an empty or a relative one is the workspace, where an agent could
 * leave a program with the name of a tool.
 */
internal fun sandboxedCheckCommand(
    run: String,
    path: String?,
): List<String> {
    val folders = path.orEmpty().split(':').filter { it.startsWith("/") }
    return listOf("sh", "-lc", PATH_FIRST, "sh", folders.joinToString(":"), run)
}

/**
 * Runs every core check type (m2-03, m2-12): a `command` with `sh -lc <run>` in the workspace through [ShellRun],
 * with only the env it is given, and `file_exists`, `file_matches`, `diff_policy` and `changed_line_coverage` (bl-117)
 * in process, see [CoreChecks]. [clones] are the clone workspaces of the workflow (bl-254): there the git of
 * `diff_policy` and `changed_line_coverage` passes the clone layout check and is pinned to the clone, as [WorkspaceGit].
 *
 * m5-23: with a [sandbox], the workflow's when its kind is not `none`, a `command` check starts wrapped by it, in the
 * check profile or, for a holdout, the holdout profile, with a temporary folder of its own as `TMPDIR`, and its result
 * carries the denials the sandbox handed back once it ended ([CheckResult.sandbox]). A sandbox that could not be built,
 * a profile that cannot be built or a wrap the sandbox refuses is a check that could not run: it never runs outside the
 * sandbox. It finds its tools in the order of the `PATH` it is given ([sandboxedCheckCommand]). The in process checks stay in Loop's process, their git pinned as above.
 *
 * Loop-302: their git does run what the workspace's config names, a filter or a `process` filter, so under
 * [gitSandboxes], the sandbox of the workflow in effect, it starts in the git profile through [GitStart], as every git
 * [WorkspaceGit] runs in a workspace. A sandbox failure there is a check that could not run, never a host side git.
 */
class CoreCheckRunner(
    private val shell: ShellRun = ShellRun(start = { command, cwd, env -> SessionProcess.start(command, cwd, env, inheritEnv = false) }),
    private val clones: CloneRoots = CloneRoots.NONE,
    private val sandbox: Result<CheckSandbox>? = null,
    private val gitSandboxes: GitSandboxes = GitSandboxes.NONE,
    private val iosUiTestRunner: IosUiTestRunner? = null,
) : CheckRunner {
    override suspend fun run(
        check: CheckConfig,
        cwd: Path,
        env: Map<String, String>,
    ): CheckResult = run(check, cwd, env, CheckProcess.CHECK)

    override suspend fun run(
        check: CheckConfig,
        cwd: Path,
        env: Map<String, String>,
        process: CheckProcess,
    ): CheckResult =
        when (check) {
            is CheckConfig.Command ->
                if (sandbox == null) {
                    commandResult(shell.run(check.run, cwd, env, check.timeoutMs, keepAll = true))
                } else {
                    sandboxed(sandbox, check, cwd, env, process)
                }
            is CheckConfig.FileExists -> CoreChecks.fileExists(check, cwd)
            is CheckConfig.FileMatches -> CoreChecks.fileMatches(check, cwd)
            is CheckConfig.DiffPolicy -> CoreChecks.diffPolicy(check, cwd, env, clones, sandboxes = gitSandboxes)
            is CheckConfig.ChangedLineCoverage -> CoreChecks.changedLineCoverage(check, cwd, env, clones, sandboxes = gitSandboxes)
            is CheckConfig.AcceptanceCommands -> CheckResult(null, false, 0, startError = "acceptance commands run as command checks")
            is CheckConfig.IosUiTest ->
                iosUiTestRunner?.run(check, cwd, env) { argv, buildCwd, buildEnv, timeoutMs ->
                    runClosedArgv(argv, buildCwd, buildEnv, timeoutMs, process)
                }
                    ?: couldNotStart("ios_ui_test requires the iOS test runner on macOS")
        }

    /**
     * Runs the command [check] wrapped by the [built] sandbox under the profile of [process], then reads its denials. The
     * temporary folder is removed and the wrapped command released whatever happens, a cancellation included.
     */
    @OptIn(ExperimentalPathApi::class)
    private suspend fun sandboxed(
        built: Result<CheckSandbox>,
        check: CheckConfig.Command,
        cwd: Path,
        env: Map<String, String>,
        process: CheckProcess,
    ): CheckResult {
        val checks = built.getOrElse { return couldNotStart("the sandbox of the checks cannot be built: ${it.message ?: it}") }
        val kind = checks.sandbox.kind
        val temp =
            runCatching { checks.newTemp() }
                .getOrElse { return couldNotStart("cannot make the temporary folder of the check: ${it.message ?: it}") }
        try {
            val wrapped: SandboxedCommand =
                try {
                    // m5-33: a check whose env names its attempt's network proxy reaches the network only through it.
                    val proxied = NetworkProxyEnv.port(env) != null
                    val profile = checks.profile(process, cwd, temp, check.resource, networkProxy = proxied)
                    val environment = checks.environment(env, cwd, temp)
                    checks.sandbox.wrap(SandboxCommand(sandboxedCheckCommand(check.run, environment["PATH"]), cwd, environment), profile)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return couldNotStart("the $kind sandbox cannot wrap the check: ${e.message ?: e}")
                }
            try {
                val run =
                    ShellRun(start = { _, dir, _ -> SessionProcess.start(wrapped.argv, dir, wrapped.environment, inheritEnv = false) })
                val result = run.run(check.run, cwd, env, check.timeoutMs, keepAll = true)
                // A check that never started has no denials to read.
                val denials = if (result.startError != null) null else checks.denials(wrapped)
                return commandResult(result).copy(sandbox = denials)
            } finally {
                runCatching { wrapped.release() }
            }
        } finally {
            // A link the check left is deleted, never followed (Loop-244): a check that linked a folder of the home from
            // its TMPDIR would otherwise make Loop, outside the sandbox, delete the folder's files.
            runCatching { if (Files.exists(temp, LinkOption.NOFOLLOW_LINKS)) temp.deleteRecursively() }
        }
    }

    /**
     * Runs an explicit [argv] inside Loop's closed check sandbox with `resource = null` (used by `ios_ui_test` Step 1
     * so `xcodebuild build-for-testing` never sees `CoreSimulatorService` or `simctl`).
     */
    @OptIn(ExperimentalPathApi::class)
    private suspend fun runClosedArgv(
        argv: List<String>,
        cwd: Path,
        env: Map<String, String>,
        timeoutMs: Long,
        process: CheckProcess,
    ): CheckResult {
        val built = sandbox
        if (built == null) {
            val run = ShellRun(start = { _, dir, _ -> SessionProcess.start(argv, dir, env, inheritEnv = false) })
            return commandResult(run.run(argv.joinToString(" "), cwd, env, timeoutMs, keepAll = true))
        }
        val checks = built.getOrElse { return couldNotStart("the sandbox of the checks cannot be built: ${it.message ?: it}") }
        val kind = checks.sandbox.kind
        val temp =
            runCatching { checks.newTemp() }
                .getOrElse { return couldNotStart("cannot make the temporary folder of the check: ${it.message ?: it}") }
        try {
            val wrapped: SandboxedCommand =
                try {
                    val proxied = NetworkProxyEnv.port(env) != null
                    val profile = checks.profile(process, cwd, temp, resource = null, networkProxy = proxied)
                    val environment = withOwnUserHome(checks.environment(env, cwd, temp), temp)
                    checks.sandbox.wrap(SandboxCommand(argv, cwd, environment), profile)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return couldNotStart("the $kind sandbox cannot wrap ios_ui_test build: ${e.message ?: e}")
                }
            try {
                val run =
                    ShellRun(start = { _, dir, _ -> SessionProcess.start(wrapped.argv, dir, wrapped.environment, inheritEnv = false) })
                val result = run.run(argv.joinToString(" "), cwd, env, timeoutMs, keepAll = true)
                val denials = if (result.startError != null) null else checks.denials(wrapped)
                return commandResult(result).copy(sandbox = denials)
            } finally {
                runCatching { wrapped.release() }
            }
        } finally {
            runCatching { if (Files.exists(temp, LinkOption.NOFOLLOW_LINKS)) temp.deleteRecursively() }
        }
    }

    /**
     * [environment] with a home of the build's own under its [temp], for what macOS frameworks keep per user. `xcodebuild`
     * must write SwiftPM's manifest cache to read a package, no flag of it moves that cache, and the profile closes the one
     * in the owner's home. Opening it would let agent code change what the owner's builds read. `HOME` stays as it is, and
     * a home that the workflow names in `sandbox.env` wins. An empty one names none: CoreFoundation then takes `HOME`.
     */
    private fun withOwnUserHome(
        environment: Map<String, String>,
        temp: Path,
    ): Map<String, String> {
        if (!environment[USER_HOME].isNullOrBlank()) return environment
        return environment + (USER_HOME to Files.createDirectories(temp.resolve("user-home")).toString())
    }

    private fun couldNotStart(reason: String) = CheckResult(null, timedOut = false, durationMs = 0, startError = reason)

    private fun commandResult(result: ShellResult) =
        CheckResult(
            exitCode = result.exitCode,
            timedOut = result.timedOut,
            durationMs = result.durationMs,
            startError = result.startError?.let { "requires perl on PATH: $it" },
            output = result.fullOutput.orEmpty(),
            outputTruncated = result.fullOutputTruncated,
        )

    private companion object {
        /** The variable by which CoreFoundation, so `xcodebuild` and SwiftPM, finds the user's `Library` folder in place of `HOME`. */
        const val USER_HOME = "CFFIXED_USER_HOME"
    }
}
