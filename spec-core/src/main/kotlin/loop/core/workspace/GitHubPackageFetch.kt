package loop.core.workspace

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists

/**
 * Fetches a pinned commit from `https://github.com/<owner>/<repo>.git` into a bare repository on the host.
 *
 * Every git process runs with minimal host variables, no user or system git config, no interactive prompt, no hooks,
 * no fsmonitor, no credential helper, and only `https` allowed as a transport protocol. No code from the package is
 * ever checked out or executed.
 */
class GitHubPackageFetch(
    env: Map<String, String> = System.getenv(),
    private val git: String = "git",
    private val timeout: Duration = DEFAULT_TIMEOUT,
) : SwiftPackageCopies.GitFetch {
    private val env: Map<String, String> = minimalEnv(env)

    override fun fetch(
        pin: SwiftPackageCopies.Pin,
        bareRepo: Path,
    ) {
        val url = "${pin.canonicalUrl}.git"
        if (!bareRepo.resolve("HEAD").exists()) {
            val init = runGit(bareRepo.parent ?: bareRepo, listOf("init", "--bare", "-q", bareRepo.toString()))
            if (init.code != 0) {
                throw IOException("git init --bare failed for ${pin.canonicalUrl}: ${init.firstLine()}")
            }
        }
        // Fast path: GitHub supports fetching an exact reachable commit SHA with depth 1.
        val direct = runGit(bareRepo, listOf("--git-dir", bareRepo.toString(), "fetch", "--depth=1", "--no-tags", "-q", url, pin.revision))
        if (direct.code == 0 && hasCommit(bareRepo, pin.revision)) return

        // Fallback 1: fetch the pinned tag or branch ref with depth 1.
        val refSpecs =
            buildList {
                pin.version?.let { version ->
                    add("refs/tags/$version:refs/tags/$version")
                    if (!version.startsWith("v")) add("refs/tags/v$version:refs/tags/v$version")
                }
                pin.branch?.let { branch ->
                    add("refs/heads/$branch:refs/heads/$branch")
                }
            }
        for (spec in refSpecs) {
            val byRef = runGit(bareRepo, listOf("--git-dir", bareRepo.toString(), "fetch", "--depth=1", "--no-tags", "-q", url, spec))
            if (byRef.code == 0 && hasCommit(bareRepo, pin.revision)) return
        }

        // Fallback 2: fetch heads and tags with depth 1, then full fetch if the pin is an older commit.
        val refs =
            runGit(
                bareRepo,
                listOf(
                    "--git-dir",
                    bareRepo.toString(),
                    "fetch",
                    "--depth=1",
                    "-q",
                    url,
                    "+refs/heads/*:refs/heads/*",
                    "+refs/tags/*:refs/tags/*",
                ),
            )
        if (refs.code == 0 && hasCommit(bareRepo, pin.revision)) return

        val full =
            runGit(
                bareRepo,
                listOf(
                    "--git-dir",
                    bareRepo.toString(),
                    "fetch",
                    "-q",
                    url,
                    "+refs/heads/*:refs/heads/*",
                    "+refs/tags/*:refs/tags/*",
                ),
            )
        if (full.code != 0) {
            throw IOException("git fetch failed for $url (${pin.revision.take(12)}): ${full.firstLine()}")
        }
        if (!hasCommit(bareRepo, pin.revision)) {
            throw IOException("commit ${pin.revision} was not found in $url")
        }
    }

    private fun hasCommit(
        bareRepo: Path,
        revision: String,
    ): Boolean = runGit(bareRepo, listOf("--git-dir", bareRepo.toString(), "cat-file", "-e", "$revision^{commit}")).code == 0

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

    private fun runGit(
        workingDir: Path,
        args: List<String>,
    ): Result {
        val builder = ProcessBuilder(command(args)).directory(workingDir.toFile())
        builder.environment().apply {
            clear()
            putAll(env)
        }
        val process = builder.start()
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val outThread = Thread { runCatching { process.inputStream.use { it.copyTo(out) } } }.apply { isDaemon = true }
        val errThread = Thread { runCatching { process.errorStream.use { it.copyTo(err) } } }.apply { isDaemon = true }
        outThread.start()
        errThread.start()
        try {
            val finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)
            if (!finished) {
                stopProcess(process)
                throw IOException("git timed out after $timeout")
            }
            outThread.join(JOIN_MS)
            errThread.join(JOIN_MS)
            return Result(process.exitValue(), out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
        } catch (e: InterruptedException) {
            stopProcess(process)
            throw e
        }
    }

    private fun stopProcess(process: Process) {
        process.descendants().forEach { it.destroyForcibly() }
        process.destroyForcibly()
    }

    companion object {
        val DEFAULT_TIMEOUT: Duration = Duration.ofMinutes(5)
        private const val JOIN_MS = 2_000L

        /** Fixed git config flags so no package hook, fsmonitor, credential helper, or non-https transport can run. */
        val SAFE_GIT_FLAGS: List<String> =
            listOf(
                "-c",
                "core.hooksPath=/dev/null",
                "-c",
                "core.fsmonitor=false",
                "-c",
                "credential.helper=",
                "-c",
                "protocol.allow=never",
                "-c",
                "protocol.https.allow=always",
                "-c",
                "gc.auto=0",
                "-c",
                "maintenance.auto=false",
            )

        private val KEPT_ENV = setOf("PATH", "HOME", "LANG", "LC_ALL", "LC_CTYPE")

        internal fun minimalEnv(env: Map<String, String>): Map<String, String> =
            env.filterKeys { it in KEPT_ENV } +
                mapOf(
                    "GIT_TERMINAL_PROMPT" to "0",
                    "GIT_CONFIG_NOSYSTEM" to "1",
                    "GIT_CONFIG_SYSTEM" to "/dev/null",
                    "GIT_CONFIG_GLOBAL" to "/dev/null",
                )
    }
}
