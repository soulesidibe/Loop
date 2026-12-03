package loop.core.workflow

import loop.core.secrets.KeychainError
import loop.core.secrets.KeychainReference
import loop.core.secrets.KeychainSecrets
import loop.core.secrets.KeychainValues

/**
 * m5-13: the `keychain:<service>` references one load of `WORKFLOW.md` meets, read through [keychain]. A load that
 * requires secrets reads each one and fails on the first it cannot read, with [WorkflowError.KeychainSecret]. A load
 * with deferred secrets (bl-70) never runs `security`: it names each reference in [deferred], so a command that only
 * reads the store needs no secret and opens no Keychain prompt.
 */
internal class KeychainRefs(
    private val keychain: KeychainSecrets,
    private val deferSecrets: Boolean,
    private val deferred: MutableList<DeferredSecret>,
) {
    private val read = linkedMapOf<String, String>()

    /** The values read so far, by service. */
    fun values(): KeychainValues = if (read.isEmpty()) KeychainValues.NONE else KeychainValues(read.toMap())

    /** The value of the item [service] the key [keyPath] references, or null when the load defers secrets. */
    fun resolve(
        keyPath: String,
        service: String,
    ): String? {
        if (deferSecrets) {
            deferred += DeferredSecret(keyPath, KeychainReference.PREFIX + service, empty = false, keychainService = service)
            return null
        }
        val value =
            keychain.read(service).getOrElse { error ->
                throw WorkflowError.KeychainSecret(keyPath, error as? KeychainError ?: KeychainError(service, "could not be read"))
            }
        // Loop-161: a plugin reads a `$NAME` value, trimmed, as a variable to look up, so it would use another variable
        // as the token, or fail naming one. The value stays in the host's reader, so the redactor still learns it.
        if (value.trimStart().startsWith("$")) {
            throw WorkflowError.KeychainSecret(keyPath, KeychainError(service, "starts with \$, which Loop does not read as a variable"))
        }
        read[service] = value
        return value
    }

    /**
     * [provider], the `provider` map at [section] as written, with the value of each key of [secretKeys], the secrets
     * the tracker plugin declares, that is a reference replaced by its value, for the plugin's check and parse only. A
     * reference under any other key is never read and stays as written, so a plugin that echoes a key it cannot use,
     * such as `repo`, never shows a Keychain value. A reference the load deferred reads as [standIn], and
     * [Resolved.deferred] is true, so the settings parsed from it are dropped.
     */
    fun provider(
        section: String,
        provider: Map<String, Any?>,
        secretKeys: Set<String>,
        standIn: String,
    ): Resolved {
        var anyDeferred = false
        val resolved =
            provider.mapValues { (key, value) ->
                val service = (value as? String)?.takeIf { key in secretKeys }?.let(KeychainReference::serviceOf) ?: return@mapValues value
                resolve("$section.$key", service) ?: standIn.also { anyDeferred = true }
            }
        return Resolved(resolved, anyDeferred)
    }

    /** A `provider` map [provider] resolved, and whether a reference in it was [deferred]. */
    class Resolved(
        val provider: Map<String, Any?>,
        val deferred: Boolean,
    )
}
