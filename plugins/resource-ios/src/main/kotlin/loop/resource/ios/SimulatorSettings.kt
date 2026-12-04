package loop.resource.ios

import loop.api.ResourceDeclaration
import loop.api.ResourceException
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The `provider` map of an `ios-simulator` entry (m4-27), checked when the resource is prepared: a [deviceType], with
 * an optional [runtime], to create a simulator, or a [base] simulator, by name or UDID, to clone, and the
 * [prepareTimeout] of the create or clone, the boot and the wait together. Since m5-26 also `derived_data_path`, the
 * check's and never the simulator's, read by [derivedDataPath].
 */
internal data class SimulatorSettings(
    val deviceType: String?,
    val runtime: String?,
    val base: String?,
    val prepareTimeout: Duration,
) {
    companion object {
        const val DEVICE_TYPE = "device_type"
        const val RUNTIME = "runtime"
        const val BASE = "base"
        const val PREPARE_TIMEOUT = "prepare_timeout_seconds"
        const val DERIVED_DATA_PATH = "derived_data_path"
        val KEYS = listOf(DEVICE_TYPE, RUNTIME, BASE, PREPARE_TIMEOUT, DERIVED_DATA_PATH)
        val DEFAULT_PREPARE_TIMEOUT = 300.seconds
        val PREPARE_TIMEOUT_LIMITS = 1L..3600L

        /** The settings of [resource], or a [ResourceException] naming the resource and the key at fault. */
        fun of(resource: ResourceDeclaration): SimulatorSettings {
            val id = resource.id
            resource.provider.keys.firstOrNull { it !in KEYS }?.let {
                throw ResourceException("provider.$it of $id is not a key of the ios-simulator provider, use one of ${KEYS.joinToString()}")
            }

            fun value(key: String) = resource.provider[key]?.trim()?.takeIf { it.isNotEmpty() }
            val deviceType = value(DEVICE_TYPE)
            val runtime = value(RUNTIME)
            val base = value(BASE)
            when {
                deviceType != null && base != null ->
                    throw ResourceException("$id sets both provider.$DEVICE_TYPE and provider.$BASE, keep one")
                deviceType == null && base == null ->
                    throw ResourceException(
                        "$id needs provider.$DEVICE_TYPE, such as \"iPhone 16\", or provider.$BASE, a simulator to clone",
                    )
                runtime != null && base != null ->
                    throw ResourceException("$id sets provider.$RUNTIME with provider.$BASE, a clone keeps the runtime of its base")
            }
            val timeout =
                value(PREPARE_TIMEOUT)?.let { text ->
                    text.toLongOrNull()?.takeIf { it in PREPARE_TIMEOUT_LIMITS }?.seconds
                        ?: throw ResourceException(
                            "provider.$PREPARE_TIMEOUT of $id must be an integer from ${PREPARE_TIMEOUT_LIMITS.first} to " +
                                "${PREPARE_TIMEOUT_LIMITS.last}, not \"$text\"",
                        )
                } ?: DEFAULT_PREPARE_TIMEOUT
            return SimulatorSettings(deviceType, runtime, base, timeout)
        }

        /**
         * The DerivedData folder that [resource] names for the checks holding it (m5-26), absolute and normalized: a
         * path relative to the check's [workspace], `~/` for the owner's [home], or absolute. Null when the entry names
         * none. A [ResourceException] for a `..` segment, which could climb into another workspace, and for `~user`.
         */
        fun derivedDataPath(
            resource: ResourceDeclaration,
            home: Path,
            workspace: Path,
        ): Path? {
            val text = resource.provider[DERIVED_DATA_PATH]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val key = "provider.$DERIVED_DATA_PATH of ${resource.id}"
            if (text.split('/').any { it == ".." }) {
                throw ResourceException("$key holds a .. segment, name the folder without one, not \"$text\"")
            }
            val path =
                when {
                    text == "~" || text.startsWith("~/") -> home.resolve(text.removePrefix("~").removePrefix("/"))
                    text.startsWith("~") -> {
                        val hint = "name the owner's home as ~/ or the folder in full"
                        throw ResourceException("$key starts with ~ but not ~/, $hint, not \"$text\"")
                    }
                    else -> workspace.resolve(text)
                }
            return path.normalize()
        }
    }
}
