package loop.runner.process

import loop.api.AgentEnvPolicy
import loop.api.RunnerDoctorCheck
import loop.api.RunnerDoctorCheck.Status
import loop.api.RunnerSandbox
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * What the runner plugins share for their `loop doctor` checks (r1-10, [loop.api.RunnerProvider.doctor]): the agent env
 * a runner starts its CLI with, the lookup of the CLI on its `PATH`, a short probe of the CLI, and the login check of an
 * agent home under a sandbox, the one `loop run` refuses to start on.
 */
object RunnerDoctor {
    /** The name of the line of the CLI the runner starts. */
    const val CLI = "cli"

    /** The name of the line of the CLI's version. */
    const val VERSION = "version"

    /** The name of the line of the CLI's sign in. */
    const val SIGN_IN = "sign in"

    /** How long a probe may run before it is killed and counts as not run. */
    const val PROBE_SECONDS = 15L

    /** At most this much of a probe's output is read. */
    private const val OUTPUT_LIMIT = 64 * 1024

    /**
     * The agent env of [policy] as the runner starts its CLI with it ([agentEnvironment]), the runner's own [runtimeNames]
     * allowed, before Loop's own variables, so the `PATH` is the one Loop gives agents, short of the launcher folder Loop
     * puts first, which holds only `loop`.
     */
    fun env(
        policy: AgentEnvPolicy,
        runtimeNames: Set<String> = emptySet(),
    ): Map<String, String> =
        agentEnvironment(allowed = policy.allowedEnvNames + runtimeNames, host = policy.hostEnv, added = policy.addedEnv)

    /**
     * The [program] the runner starts, found as the runner finds it ([resolveExecutable]) on the `PATH` of [env]: the
     * `ok` line and its path, or a `fail` line with [install] as the fix and a null path.
     */
    fun cli(
        program: String,
        env: Map<String, String>,
        install: String,
    ): Pair<RunnerDoctorCheck, Path?> {
        val found =
            resolveExecutable(program, env, Path.of("").toAbsolutePath()).firstOrNull()
                ?: return RunnerDoctorCheck(Status.FAIL, CLI, "$program is not found on the PATH Loop gives agents", install) to null
        return RunnerDoctorCheck(Status.OK, CLI, found.toString()) to found
    }

    /** What a probe gave: its exit code, its stdout and its stderr. */
    data class Probe(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
    ) {
        /** Both outputs, stdout first. */
        val output: String get() = stdout + "\n" + stderr
    }

    /**
     * Runs [argv] with exactly [env], its stdin empty, and gives what it printed, or null when it could not start or ran
     * past [PROBE_SECONDS], in which case it is killed.
     */
    fun probe(
        argv: List<String>,
        env: Map<String, String>,
    ): Probe? {
        val process =
            try {
                ProcessBuilder(argv)
                    .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                    .apply {
                        environment().clear()
                        environment().putAll(env)
                    }.start()
            } catch (e: IOException) {
                return null
            }
        try {
            val stdout = CompletableFuture.supplyAsync { process.inputStream.use { it.readNBytes(OUTPUT_LIMIT) }.decodeToString() }
            val stderr = CompletableFuture.supplyAsync { process.errorStream.use { it.readNBytes(OUTPUT_LIMIT) }.decodeToString() }
            if (!process.waitFor(PROBE_SECONDS, TimeUnit.SECONDS)) return null
            val read = { output: CompletableFuture<String> -> runCatching { output.get(1, TimeUnit.SECONDS) }.getOrDefault("") }
            return Probe(process.exitValue(), read(stdout), read(stderr))
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        } finally {
            process.destroyForcibly()
        }
    }

    /**
     * The sign in line of a runtime that keeps its login in the keychain of its agent [home] under [sandbox]: the check
     * `loop run` refuses to start on ([agentLoginRefusal]), `loop sign-in <runtime>` the fix.
     */
    fun agentHomeSignIn(
        home: AgentHome,
        sandbox: RunnerSandbox,
        hostEnv: Map<String, String>,
        security: ((AgentHome) -> SecurityCommand)? = null,
    ): RunnerDoctorCheck =
        agentLoginRefusal(
            home,
            sandbox,
            hostEnv,
            security,
        )?.let { RunnerDoctorCheck(Status.FAIL, SIGN_IN, it, "run ${home.signInCommand}") }
            ?: RunnerDoctorCheck(Status.OK, SIGN_IN, "signed in in the agent home ${home.root}")
}

/**
 * Why the runtime of the agent [home] cannot start in the sandbox (m5-19, shared with agy since m5-22b): the agent home
 * has no keychain, or its keychain cannot be unlocked or holds no login item. The keychain is unlocked with its empty
 * password first, then the item is looked up by its attributes ([AgentHome.hasLogin]), never its value. [runnerSandbox]
 * is the workflow's: `security` runs with the agent home's `HOME` inside its agent home profile
 * ([AgentHomeSecurity.sandboxed]), since an agent can write the keychain folder, unless [security] is given. The sentence
 * names the sign in command; null when the runtime can start. `loop run` and `loop doctor` (r1-10) share it.
 */
fun agentLoginRefusal(
    home: AgentHome,
    runnerSandbox: RunnerSandbox,
    hostEnv: Map<String, String>,
    security: ((AgentHome) -> SecurityCommand)? = null,
): String? {
    val keychain = home.agentKeychain.keychain
    val signIn = "run `${home.signInCommand}` and sign in"
    if (!Files.exists(keychain, LinkOption.NOFOLLOW_LINKS)) {
        return "${home.runtime} has no agent keychain at $keychain to run in the sandbox: $signIn"
    }
    val command =
        runCatching { security?.invoke(home) ?: AgentHomeSecurity.sandboxed(home, hostEnv, runnerSandbox) }
            .getOrElse { return "cannot build the profile that reads the agent keychain $keychain (${it.sentence()}): $signIn" }
    home.unlock(command).exceptionOrNull()?.let { return "the agent keychain $keychain cannot be unlocked (${it.sentence()}): $signIn" }
    return home.hasLogin(command).fold(
        onSuccess = { found -> if (found) null else "${home.runtime} is not signed in in its agent keychain $keychain: $signIn" },
        onFailure = { "cannot read the agent keychain $keychain (${it.sentence()}): $signIn" },
    )
}

private fun Throwable.sentence(): String = (message ?: this::class.simpleName ?: "unknown error").trimEnd('.')
