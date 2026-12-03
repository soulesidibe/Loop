package loop.core.secrets

import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.io.path.Path
import kotlin.io.path.exists

/**
 * m5-13: a secret value of `WORKFLOW.md` written `keychain:<service>`, beside `$NAME`. Loop reads the generic password
 * of that service from the Keychain itself, host side, see [KeychainSecrets].
 */
object KeychainReference {
    const val PREFIX: String = "keychain:"

    /** The service [value] references when it is exactly `keychain:<service>` once trimmed, null otherwise. */
    fun serviceOf(value: String): String? {
        val written = value.trim()
        if (!written.startsWith(PREFIX)) return null
        return written.removePrefix(PREFIX).takeIf { SERVICE.matches(it) }
    }

    /** A service name: no whitespace and no control character, so it is one argument of `security` as written. */
    private val SERVICE = Regex("""[^\s\p{Cntrl}]+""")
}

/**
 * m5-13: reads the value of a [KeychainReference] by running [security] `find-generic-password -s <service> -w <file>`,
 * host side. #196: the item is read from [file], Loop's own keychain file, by its path, never from the keychain search
 * list, which that file is never on; a missing [file] fails each read naming its path, before `security` runs. The value
 * stays in memory: it is never put in Loop's environment, a file, an argument or a child's environment.
 * [security] runs with the few basic names of [env] only ([SECURITY_ENV]), never the host's other variables, which can
 * hold `$NAME` secrets. A value read is kept for the life of this object, so a preflight on every tick runs `security`
 * once per item, and an item changed in the Keychain is read again only by a new process. A failure is not kept, so the
 * next read tries again, but for a `security` that did not answer within [timeoutSeconds], at the prompt of a locked
 * file for example: that failure is kept for [TIMED_OUT_KEPT] (Loop-161), so a hung Keychain costs the timeout once in
 * that time, not on every tick. [security] must be an absolute path, never a name looked up on `PATH`.
 */
class KeychainSecrets(
    private val security: Path = DEFAULT_SECURITY,
    private val env: Map<String, String> = System.getenv(),
    /** Loop's own keychain file, [fileOf] [env] by default: `LOOP_KEYCHAIN`, else `~/Library/Keychains/loop.keychain-db`. */
    val file: Path = fileOf(env),
    private val timeoutSeconds: Long = DEFAULT_TIMEOUT_SECONDS,
    /** The clock of [TIMED_OUT_KEPT], [System.nanoTime] but in tests. */
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private val read = ConcurrentHashMap<String, String>()

    /** A read that timed out, by service, with the [nanoTime] it was made at. */
    private val timedOut = ConcurrentHashMap<String, Pair<Long, Result<String>>>()

    /** The value of the item of [service], or a [KeychainError] that names the service and never a value. */
    fun read(service: String): Result<String> {
        read[service]?.let { return Result.success(it) }
        timedOut[service]?.let { (at, result) -> if (nanoTime() - at < TIMED_OUT_KEPT.toNanos()) return result }
        val started = nanoTime()
        val result = fetch(service)
        result.onSuccess { read[service] = it }
        if ((result.exceptionOrNull() as? KeychainError)?.reason == timeoutReason()) {
            timedOut[service] = started to result
        } else {
            timedOut.remove(service)
        }
        return result
    }

    /** The values read so far, by service, without running `security`: what a redactor learns after a failure. */
    fun values(): KeychainValues = KeychainValues(read.toMap())

    private fun fetch(service: String): Result<String> {
        // A bare name would be looked up on PATH, where any folder could stand in for security.
        if (!security.isAbsolute) return failure(service, "could not be read, security must be an absolute path, got \"$security\"")
        // security reads a missing file as an item it cannot find, so the file is checked first and named.
        if (!file.exists()) return failure(service, "could not be read, Loop's keychain file $file does not exist")
        val process =
            try {
                ProcessBuilder(security.toString(), "find-generic-password", "-s", service, "-w", file.toString())
                    .apply {
                        environment().clear()
                        environment().putAll(env.filterKeys { it in SECURITY_ENV })
                    }.start()
            } catch (e: IOException) {
                return failure(service, "could not be read, $security cannot start: ${e.message.orEmpty()}")
            }
        return try {
            process.outputStream.close()
            // Each stream is read on its own thread, so a security that hangs with its streams open never blocks the wait.
            val stdout = drain(process.inputStream)
            val stderr = drain(process.errorStream)
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                stop(process)
                return failure(service, timeoutReason())
            }
            val exit = process.exitValue()
            val out = collect(stdout) ?: return failure(service, "could not be read, the output of security did not close")
            when {
                exit == ITEM_NOT_FOUND -> failure(service, "is not in the Keychain")
                exit != 0 -> failure(service, "could not be read, security exited with $exit" + said(collect(stderr) ?: ByteArray(0)))
                else -> {
                    val value = withoutLineEnding(String(out, Charsets.UTF_8))
                    if (value.isBlank()) failure(service, "is empty") else Result.success(value)
                }
            }
        } catch (e: InterruptedException) {
            // The caller asked this thread to stop: keep its flag, and security is stopped below.
            Thread.currentThread().interrupt()
            failure(service, "could not be read, the read was interrupted")
        } finally {
            stop(process)
        }
    }

    /** All of [stream], read on a daemon thread, so a reader left behind never keeps Loop from exiting. */
    private fun drain(stream: InputStream): CompletableFuture<ByteArray> =
        CompletableFuture.supplyAsync({ stream.use { it.readBytes() } }) { task ->
            Thread(task, "loop-keychain-read").apply { isDaemon = true }.start()
        }

    /**
     * The bytes of [read] once `security` exited, or null when they could not be read. A child of `security` that
     * still holds the stream open is not waited for longer than [COLLECT_SECONDS].
     */
    private fun collect(read: CompletableFuture<ByteArray>): ByteArray? =
        try {
            read.get(COLLECT_SECONDS, TimeUnit.SECONDS)
        } catch (e: ExecutionException) {
            null
        } catch (e: TimeoutException) {
            null
        }

    private fun timeoutReason(): String = "could not be read, security did not answer within $timeoutSeconds seconds"

    /**
     * Kills [process] and every process it started, which closes the streams the readers wait on. Loop-161: a child
     * that left the tree, a detached grandchild whose parent already exited, is not among [Process.descendants], so a
     * grandchild that keeps the output open is not killed. Its reader then waits until it exits, on a daemon thread that
     * never keeps Loop from exiting, and the read fails after [COLLECT_SECONDS] with "the output of security did not
     * close". The JVM offers no kill of a process group, and `/usr/bin/security` starts no child, so this is left as is.
     */
    private fun stop(process: Process) {
        process.descendants().forEach { it.destroyForcibly() }
        process.destroyForcibly()
    }

    /** `: <first line of stderr>` without a final period, or nothing. `security` never prints the value there. */
    private fun said(stderr: ByteArray): String =
        String(stderr, Charsets.UTF_8)
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?.take(MAX_SAID)
            ?.removeSuffix(".")
            ?.let { ": $it" }
            .orEmpty()

    /** [text] without one trailing line ending, `\n` or `\r\n`: the one `security -w` ends its output with. */
    private fun withoutLineEnding(text: String): String =
        when {
            text.endsWith("\r\n") -> text.dropLast(2)
            text.endsWith("\n") -> text.dropLast(1)
            else -> text
        }

    private fun failure(
        service: String,
        reason: String,
    ): Result<String> = Result.failure(KeychainError(service, reason))

    companion object {
        /** The `security` of macOS, by absolute path, so no folder of `PATH` can stand in for it. */
        val DEFAULT_SECURITY: Path = Path("/usr/bin/security")

        /** The names of the host env `security` keeps: what it needs to find the user's Keychain. */
        val SECURITY_ENV: Set<String> = setOf("HOME", "USER", "LOGNAME", "TMPDIR", "LANG")

        /** #196: the host env variable that names Loop's own keychain file in place of [DEFAULT_FILE_NAME]. */
        const val FILE_ENV: String = "LOOP_KEYCHAIN"

        /** #196: the name of Loop's own keychain file in `~/Library/Keychains`, the folder of the login keychain. */
        const val DEFAULT_FILE_NAME: String = "loop.keychain-db"

        /**
         * #196: Loop's own keychain file for the host env [env]: [FILE_ENV] when set and not blank, else
         * [DEFAULT_FILE_NAME] in `Library/Keychains` of `HOME`, the JVM's user home when `HOME` is unset, as the host's
         * home. Absolute and normalized, like `LOOP_HOME`, so the path `security` gets is the one the docs name.
         */
        fun fileOf(env: Map<String, String>): Path {
            val named = env[FILE_ENV]?.takeIf { it.isNotBlank() }?.let(::Path)
            val home = env["HOME"]?.takeIf { it.isNotBlank() } ?: System.getProperty("user.home")
            return (named ?: Path(home, "Library", "Keychains", DEFAULT_FILE_NAME)).toAbsolutePath().normalize()
        }

        /**
         * Loop-161: how long a read that timed out is kept before `security` runs again, a few preflight ticks of 30
         * seconds, so a file unlocked meanwhile is read again within about 2 minutes.
         */
        val TIMED_OUT_KEPT: Duration = Duration.ofSeconds(120)

        /** `errSecItemNotFound`, the exit code of `security` for an item that is not in the Keychain. */
        private const val ITEM_NOT_FOUND = 44
        private const val DEFAULT_TIMEOUT_SECONDS = 30L
        private const val MAX_SAID = 200

        /** How long the output of a `security` that exited may take to close. */
        private const val COLLECT_SECONDS = 5L
    }
}

/** Why the Keychain item of [service] gave no value: its message names the service and never a value. */
class KeychainError(
    val service: String,
    val reason: String,
) : Exception("the Keychain item $service $reason")

/**
 * The values a load of `WORKFLOW.md` read from the Keychain, by service. Kept in memory only; [toString] names the
 * services and never shows a value.
 */
class KeychainValues(
    private val byService: Map<String, String> = emptyMap(),
) {
    /** The services read, in the order the load met them. */
    val services: Set<String> get() = byService.keys

    operator fun get(service: String): String? = byService[service]

    /** The values as the redactor learns them, by the reference as written, `keychain:<service>`. */
    fun asSecrets(): Map<String, String> = byService.mapKeys { (service, _) -> KeychainReference.PREFIX + service }

    override fun equals(other: Any?): Boolean = other is KeychainValues && other.byService == byService

    override fun hashCode(): Int = byService.hashCode()

    override fun toString(): String = "KeychainValues(${services.joinToString(", ")})"

    companion object {
        val NONE: KeychainValues = KeychainValues()
    }
}
