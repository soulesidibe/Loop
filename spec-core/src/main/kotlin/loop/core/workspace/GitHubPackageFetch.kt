package loop.core.workspace

import loop.api.HostGit
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * Fetches a pinned commit from `https://github.com/<owner>/<repo>.git` into a bare repository on the host.
 *
 * The commit comes with its whole history, never `--depth=1`: SwiftPM keeps a mirror clone of its own between builds, and
 * git refuses to update that clone from a shallow repository (`shallow roots are not allowed to be updated`). SwiftPM then
 * builds the old version of a bumped pin and reports a success. GitHub serves any commit by its SHA, so no ref is needed.
 *
 * Every git process runs with minimal host variables, no user or system git config, no interactive prompt, no hooks,
 * no fsmonitor, no credential helper, and only `https` allowed as a transport protocol. No code from the package is
 * ever checked out or executed. These flags do not make a repository whose `config` an agent wrote safe to fetch into:
 * [SwiftPackageCopies.prepare] refuses a folder the sandbox may write.
 */
class GitHubPackageFetch(
    env: Map<String, String> = System.getenv(),
    private val git: String = HostGit.command(env),
    private val timeout: Duration = DEFAULT_TIMEOUT,
) : SwiftPackageCopies.GitFetch {
    private val env: Map<String, String> = minimalEnv(env)

    override fun fetch(
        pin: SwiftPackageCopies.Pin,
        bareRepo: Path,
    ) {
        val url = "${pin.canonicalUrl}.git"
        val args = listOf("--git-dir", bareRepo.toString(), "fetch", "--no-tags", "-q", url, pin.revision)
        val result = runBounded(command(args), bareRepo, env, timeout)
        if (result.code != 0) throw IOException("git fetch failed for $url (${pin.revision.take(12)}): ${result.firstLine()}")
    }

    internal fun command(args: List<String>): List<String> = listOf(git) + SAFE_GIT_FLAGS + args

    internal data class Result(
        val code: Int,
        val stdout: String,
        val stderr: String,
    ) {
        fun firstLine(): String =
            (stderr.lineSequence() + stdout.lineSequence())
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("hint:") }
                ?: "exit code $code"
    }

    companion object {
        /** The longest one fetch may take. */
        val DEFAULT_TIMEOUT: Duration = Duration.ofMinutes(10)
        private const val JOIN_MS = 2_000L

        /** Fixed git config flags so no package hook, fsmonitor or background job runs. */
        internal val LOCAL_GIT_FLAGS: List<String> =
            listOf("core.hooksPath=/dev/null", "core.fsmonitor=false", "gc.auto=0", "maintenance.auto=false").flatMap { listOf("-c", it) }

        /**
         * [LOCAL_GIT_FLAGS], with no credential helper and no transport but https. A transfer under 1000 bytes a second for
         * a minute is a stalled one, and git gives up on it. `fetch.unpackLimit=1` keeps every pack whole: git unpacks a
         * small one into loose objects one by one, so a fetch killed midway would leave a commit without its files.
         */
        val SAFE_GIT_FLAGS: List<String> =
            LOCAL_GIT_FLAGS +
                listOf(
                    "credential.helper=",
                    "protocol.allow=never",
                    "protocol.https.allow=always",
                    "http.lowSpeedLimit=1000",
                    "http.lowSpeedTime=60",
                    "fetch.unpackLimit=1",
                ).flatMap { listOf("-c", it) }

        private val KEPT_ENV = setOf("PATH", "HOME", "LANG", "LC_ALL", "LC_CTYPE")

        internal fun minimalEnv(env: Map<String, String>): Map<String, String> =
            env.filterKeys { it in KEPT_ENV } +
                mapOf(
                    "GIT_TERMINAL_PROMPT" to "0",
                    "GIT_CONFIG_NOSYSTEM" to "1",
                    "GIT_CONFIG_SYSTEM" to "/dev/null",
                    "GIT_CONFIG_GLOBAL" to "/dev/null",
                )

        /** Runs [command] in [workingDir] with [env] only, killed with its children after [timeout] or on an interrupt. */
        internal fun runBounded(
            command: List<String>,
            workingDir: Path,
            env: Map<String, String>,
            timeout: Duration,
        ): Result {
            val builder = ProcessBuilder(command).directory(workingDir.toFile())
            builder.environment().apply {
                clear()
                putAll(env)
            }
            val process = builder.start()
            val out = ByteArrayOutputStream()
            val err = ByteArrayOutputStream()
            val readers =
                listOf(process.inputStream to out, process.errorStream to err).map { (from, to) ->
                    Thread { runCatching { from.use { it.copyTo(to) } } }.apply {
                        isDaemon = true
                        start()
                    }
                }
            try {
                if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                    stop(process)
                    throw IOException("git timed out after $timeout")
                }
                readers.forEach { it.join(JOIN_MS) }
                return Result(process.exitValue(), out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
            } catch (e: InterruptedException) {
                stop(process)
                throw e
            }
        }

        private fun stop(process: Process) {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
        }
    }
}
