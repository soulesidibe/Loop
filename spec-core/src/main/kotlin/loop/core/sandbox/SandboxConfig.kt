package loop.core.sandbox

import loop.core.workflow.WorkflowError
import java.nio.file.Path

/**
 * The `sandbox:` key of `WORKFLOW.md` (m5-18, story 149). [kind] selects the sandbox provider registered under that kind,
 * `seatbelt` once m5-38 registers it, and [NONE] is the explicit way out, which needs no provider. The paths feed the
 * agent's profile ([Profiles]): [writable] caches and toolchains, [readOnly] paths inside a writable one that stay
 * unwritable (`~/.gradle/init.d`), [readHome] folders of the home folder the profile may read (`~/.m2`), and [denyRead]
 * paths unreadable even inside an allowed folder. Each is absolute, `~/` resolved against the home folder and a relative
 * path against the workflow's folder; a variable (`$HOME`) or another user's home folder (`~alice`) is refused.
 *
 * A workflow without the block has none, null in `WorkflowConfig.sandbox`; m5-20 refuses it once the first runner runs
 * in the sandbox.
 */
data class SandboxConfig(
    val kind: String,
    val writable: List<Path> = emptyList(),
    val readOnly: List<Path> = emptyList(),
    val readHome: List<Path> = emptyList(),
    val denyRead: List<Path> = emptyList(),
) {
    /** True for `kind: none`: no process is wrapped. */
    val none: Boolean get() = kind == NONE

    companion object {
        /** The kind that turns the sandbox off, on purpose. */
        const val NONE = "none"

        private const val KEY = "sandbox"
        private const val KIND = "kind"
        private const val WRITABLE = "writable"
        private const val READ_ONLY = "read_only"
        private const val READ_HOME = "read_home"
        private const val DENY_READ = "deny_read"
        private val KEYS = listOf(KIND, WRITABLE, READ_ONLY, READ_HOME, DENY_READ)

        /**
         * The block of the `sandbox:` value [sandbox] as written (strings, lists, maps or null), null when absent. A path
         * is turned absolute by [resolve]. [check] tells whether a provider serves the kind: a kind none serves, a missing
         * kind, an unknown key and a malformed path list fail with [WorkflowError.InvalidConfig] naming the key.
         */
        fun parse(
            sandbox: Any?,
            check: SandboxCheck,
            resolve: (String) -> Path,
        ): SandboxConfig? {
            val map =
                when (sandbox) {
                    null -> return null
                    is Map<*, *> -> sandbox.entries.associate { (key, value) -> key.toString() to value }
                    else -> throw WorkflowError.InvalidConfig("$KEY must be a map with a $KIND")
                }
            map.keys.firstOrNull { it !in KEYS }?.let { unknown ->
                throw WorkflowError.InvalidConfig("$KEY.$unknown is not a key of $KEY, it takes ${KEYS.joinToString(", ")}")
            }
            val kind =
                (map[KIND] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw WorkflowError.InvalidConfig("$KEY.$KIND is required, $NONE turns the sandbox off")
            if (kind != NONE) {
                val served =
                    check.serves(kind).getOrElse {
                        throw WorkflowError.InvalidConfig(it.message ?: "cannot find the sandbox plugins")
                    }
                if (!served) {
                    throw WorkflowError.InvalidConfig(
                        "$KEY.$KIND is $kind, and no sandbox plugin serves it; $NONE turns the sandbox off",
                    )
                }
            }

            fun paths(key: String): List<Path> =
                when (val value = map[key]) {
                    null -> emptyList()
                    is List<*> ->
                        value.map { item ->
                            val text =
                                (item as? String)?.trim()?.takeIf { it.isNotEmpty() }
                                    ?: throw WorkflowError.InvalidConfig("$KEY.$key must be a list of paths")
                            unexpanded(text)?.let { throw WorkflowError.InvalidConfig("$KEY.$key holds $text, $it") }
                            resolve(text)
                        }
                    else -> throw WorkflowError.InvalidConfig("$KEY.$key must be a list of paths")
                }
            return SandboxConfig(kind, paths(WRITABLE), paths(READ_ONLY), paths(READ_HOME), paths(DENY_READ))
        }

        /**
         * Why the path [text] cannot be read as written: a `$` names a variable and a `~` not followed by `/` another
         * user's home folder, neither expanded here, so `$HOME/.gradle` would silently become a path under the workflow's
         * folder. Null when the path is plain.
         */
        private fun unexpanded(text: String): String? =
            when {
                '$' in text -> "and sandbox paths expand no variable; write ~/ or an absolute path"
                text.startsWith("~") && text != "~" && !text.startsWith("~/") ->
                    "and sandbox paths expand only ~/, the owner's home folder; write an absolute path"
                else -> null
            }
    }
}

/**
 * The sandbox plugins the host found (m5-18), which the loader asks whether a provider serves the `sandbox.kind` of a
 * workflow. spec-core never depends on a sandbox plugin: the host hands it this seam, as it hands it the resource plugins.
 */
fun interface SandboxCheck {
    /**
     * Whether a provider serves [kind], or a failure whose message, without a final period, says why the providers could
     * not be found. The load then fails with `invalid_config`.
     */
    fun serves(kind: String): Result<Boolean>

    companion object {
        /** No sandbox plugin: only `kind: none` loads. */
        val NONE: SandboxCheck = SandboxCheck { Result.success(false) }
    }
}
