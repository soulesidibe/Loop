package loop.runner.process

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Excludes an agent home folder from macOS Time Machine backups with a sticky exclusion kept on the folder itself.
 *
 * Writing the `com.apple.metadata:com_apple_backup_excludeItem` extended attribute with `xattr` and confirming it
 * through `tmutil isexcluded` completes in around 100 ms, avoiding the ~11 second stall of `tmutil addexclusion` on
 * macOS when no backup destination is configured. Falls back to `tmutil addexclusion` if `xattr` fails or
 * `tmutil isexcluded` does not confirm `[Excluded]`.
 */
object BackupExclusion {
    internal data class CommandResult(
        val exitCode: Int,
        val output: String,
    )

    internal fun interface CommandRunner {
        fun run(
            argv: List<String>,
            timeoutSeconds: Long,
        ): CommandResult
    }

    /** Excludes [path] from Time Machine backups, failing if it is a symbolic link or cannot be excluded. */
    fun exclude(path: Path): Result<Unit> = exclude(path, ::runProcess)

    internal fun exclude(
        path: Path,
        runner: CommandRunner,
    ): Result<Unit> =
        runCatching {
            check(!Files.isSymbolicLink(path)) { "cannot exclude $path from Time Machine: it is a link" }
            check(Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) { "cannot exclude $path from Time Machine: it is not a folder" }
            val target = path.toString()
            val xattrOk =
                runCatching {
                    runner.run(listOf(XATTR, "-s", "-wx", EXCLUDE_XATTR, EXCLUDE_VALUE_HEX, target), FAST_TIMEOUT_SECONDS).exitCode == 0
                }.getOrDefault(false)
            if (xattrOk && isExcluded(target, runner)) return@runCatching
            val fallback = runner.run(listOf(TMUTIL, "addexclusion", target), TMUTIL_SECONDS)
            check(fallback.exitCode == 0) {
                "tmutil addexclusion failed, exit ${fallback.exitCode}: ${fallback.output.trim().take(LINE_MAX)}"
            }
        }

    private fun isExcluded(
        target: String,
        runner: CommandRunner,
    ): Boolean =
        runCatching {
            val result = runner.run(listOf(TMUTIL, "isexcluded", target), FAST_TIMEOUT_SECONDS)
            result.exitCode == 0 && result.output.trimStart().startsWith(EXCLUDED_MARKER)
        }.getOrDefault(false)

    private fun runProcess(
        argv: List<String>,
        timeoutSeconds: Long,
    ): CommandResult {
        val process =
            ProcessBuilder(argv)
                .redirectErrorStream(true)
                .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                .start()
        val output = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().decodeToString() }
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            throw IllegalStateException("${argv.first()} did not end within $timeoutSeconds seconds")
        }
        return CommandResult(process.exitValue(), output.get(timeoutSeconds, TimeUnit.SECONDS))
    }

    private const val XATTR = "/usr/bin/xattr"
    private const val TMUTIL = "/usr/bin/tmutil"
    private const val EXCLUDE_XATTR = "com.apple.metadata:com_apple_backup_excludeItem"

    /** Binary plist encoding the string `"com.apple.backupd"`, identical to what `tmutil addexclusion` writes. */
    private const val EXCLUDE_VALUE_HEX =
        "62706c69737430305f1011636f6d2e6170706c652e6261636b75706408000000000000010100000000000000010000000000000000000000000000001c"
    private const val EXCLUDED_MARKER = "[Excluded]"
    private const val FAST_TIMEOUT_SECONDS = 10L
    private const val TMUTIL_SECONDS = 30L
    private const val LINE_MAX = 300
}
