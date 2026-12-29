package loop.api

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The git that Loop starts on the host, outside every sandbox. On macOS `/usr/bin/git` is a launcher of `xcode-select`:
 * it finds the git of the selected developer folder through the tool lookup cache of `xcrun`, a file in the user
 * temporary folder that other processes of the user share. Host side git does not read that shared cache: when the
 * first `git` of the `PATH` is the launcher, Loop starts the git inside the selected developer folder by its absolute
 * path, `<xcode-select --print-path>/usr/bin/git`, which `xcode-select` reads from the system's setting and not from
 * the cache. Any other git, a Homebrew one or the one of a Linux host, starts by its name as before.
 */
public object HostGit {
    /** The name git starts by when no launcher stands in for it. */
    public const val NAME: String = "git"

    private const val PATH = "PATH"
    private const val SELECT_SECONDS = 30L
    private const val NO_REAL_GIT = "host side git starts as the launcher /usr/bin/git, which reads the tool lookup cache"
    private val LAUNCHER: Path = Path.of("/usr/bin/git")
    private val SELECT: Path = Path.of("/usr/bin/xcode-select")

    @Volatile
    private var selected: Path? = null
    private val warned = AtomicBoolean()

    /**
     * What to start as host side git for a process that gets [env]: the absolute path of the real git when the first
     * `git` on the `PATH` of [env], else of Loop's own `PATH`, is the launcher of macOS, else [NAME].
     */
    public fun command(env: Map<String, String> = System.getenv()): String =
        command(env[PATH] ?: System.getenv(PATH).orEmpty(), LAUNCHER, ::selectedGit)

    /** [git], or the real git in its place when [git] is the launcher of macOS and the developer folder holds one. */
    public fun binary(git: Path): Path = binary(git, LAUNCHER, ::selectedGit)

    internal fun command(
        path: String,
        launcher: Path,
        real: () -> Path?,
    ): String {
        val first =
            path
                .split(File.pathSeparatorChar)
                .filter { it.isNotEmpty() }
                .mapNotNull { runCatching { Path.of(it, NAME) }.getOrNull() }
                .firstOrNull(::runnable) ?: return NAME
        val binary = binary(first, launcher, real)
        return if (binary == first) NAME else binary.toString()
    }

    internal fun binary(
        git: Path,
        launcher: Path,
        real: () -> Path?,
    ): Path {
        val same = runCatching { git.toRealPath() == launcher.toRealPath() }.getOrDefault(false)
        return if (same) real() ?: git else git
    }

    /** The git of the developer folder [developerDir] names, null when it names none or the folder holds no git. */
    internal fun gitIn(developerDir: String?): Path? {
        val dir = developerDir?.trim()?.takeIf { it.startsWith("/") } ?: return null
        return runCatching { Path.of(dir, "usr", "bin", NAME) }.getOrNull()?.takeIf(::runnable)
    }

    /** The git of the selected developer folder, asked once and kept while it stays a file that can run. */
    private fun selectedGit(): Path? {
        selected?.takeIf(::runnable)?.let { return it }
        return selectedGit(SELECT, ::selectedDeveloperDir, ::warnOnce)?.also { selected = it }
    }

    /**
     * The git of the developer folder that [developerDir] names, on a host that has [select]. Null with no word on a host
     * without [select], Linux for example, where no launcher stands in for git. Null with one line for [warn] when
     * [select] is there and names no folder with a git: host side git then starts as the launcher, as before.
     */
    internal fun selectedGit(
        select: Path,
        developerDir: () -> String?,
        warn: (String) -> Unit,
    ): Path? {
        if (!runnable(select)) return null
        val git = gitIn(developerDir())
        if (git == null) warn("loop: $select names no developer folder with a git, $NO_REAL_GIT")
        return git
    }

    /** Prints [line] on stderr the first time it is asked to, never again in this process. */
    private fun warnOnce(line: String) {
        if (warned.compareAndSet(false, true)) System.err.println(line)
    }

    /** What `xcode-select --print-path` prints with an empty environment, the system's setting; null when it fails. */
    private fun selectedDeveloperDir(): String? =
        runCatching {
            val builder = ProcessBuilder(SELECT.toString(), "--print-path").redirectError(ProcessBuilder.Redirect.DISCARD)
            builder.environment().clear()
            val process = builder.start()
            try {
                process.outputStream.close()
                // One short line, which fits the pipe: the wait is bounded, and the read follows the exit.
                val ended = process.waitFor(SELECT_SECONDS, TimeUnit.SECONDS) && process.exitValue() == 0
                if (ended) process.inputStream.bufferedReader().readText() else null
            } finally {
                process.destroyForcibly()
            }
        }.getOrNull()

    private fun runnable(path: Path): Boolean = Files.isRegularFile(path) && Files.isExecutable(path)
}
