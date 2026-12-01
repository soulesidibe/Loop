package loop.core.secrets

import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.io.path.Path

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
 * m5-13: reads the value of a [KeychainReference] by running [security] `find-generic-password -s <service> -w`, host
 * side. The value stays in memory: it is never put in Loop's environment, a file, an argument or a child's environment.
 * [security] runs with the few basic names of [env] only ([SECURITY_ENV]), never the host's other variables, which can
 * hold `$NAME` secrets. A value read is kept for the life of this object, so a preflight on every tick runs `security`
 * once per item; a failure is not kept, so the next read tries again.
 */
class KeychainSecrets(
    private val security: Path = DEFAULT_SECURITY,
    private val env: Map<String, String> = System.getenv(),
    private val timeoutSeconds: Long = DEFAULT_TIMEOUT_SECONDS,
) {
    private val read = ConcurrentHashMap<String, String>()

    /** The value of the item of [service], or a [KeychainError] that names the service and never a value. */
    fun read(service: String): Result<String> {
        read[service]?.let { return Result.success(it) }
        return fetch(service).onSuccess { read[service] = it }
    }

    private fun fetch(service: String): Result<String> {
        val process =
            try {
                ProcessBuilder(security.toString(), "find-generic-password", "-s", service, "-w")
                    .apply {
                        environment().clear()
                        environment().putAll(env.filterKeys { it in SECURITY_ENV })
                    }.start()
            } catch (e: IOException) {
                return failure(service, "could not be read, $security cannot start: ${e.message.orEmpty()}")
            }
        return try {
            process.outputStream.close()
            val stdout = process.inputStream.readBytes()
            val stderr = process.errorStream.readBytes()
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return failure(service, "could not be read, security did not answer within $timeoutSeconds seconds")
            }
            val exit = process.exitValue()
            when {
                exit == ITEM_NOT_FOUND -> failure(service, "is not in the Keychain")
                exit != 0 -> failure(service, "could not be read, security exited with $exit" + said(stderr))
                else -> {
                    val value = String(stdout, Charsets.UTF_8).removeSuffix("\n")
                    if (value.isBlank()) failure(service, "is empty") else Result.success(value)
                }
            }
        } finally {
            process.destroy()
        }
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

    private fun failure(
        service: String,
        reason: String,
    ): Result<String> = Result.failure(KeychainError(service, reason))

    companion object {
        /** The `security` of macOS, by absolute path, so no folder of `PATH` can stand in for it. */
        val DEFAULT_SECURITY: Path = Path("/usr/bin/security")

        /** The names of the host env `security` keeps: what it needs to find the user's Keychain. */
        val SECURITY_ENV: Set<String> = setOf("HOME", "USER", "LOGNAME", "TMPDIR", "LANG")

        /** `errSecItemNotFound`, the exit code of `security` for an item that is not in the Keychain. */
        private const val ITEM_NOT_FOUND = 44
        private const val DEFAULT_TIMEOUT_SECONDS = 30L
        private const val MAX_SAID = 200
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
