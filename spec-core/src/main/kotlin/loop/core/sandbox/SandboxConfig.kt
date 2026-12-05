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
 * [network] is the attempt's network proxy's part (m5-33): the hosts every process of an attempt may reach, and those an
 * agent may ask a human for.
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
    val network: NetworkConfig = NetworkConfig(),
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
        private const val NETWORK = "network"
        private val KEYS = listOf(KIND, WRITABLE, READ_ONLY, READ_HOME, DENY_READ, NETWORK)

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
            return SandboxConfig(
                kind,
                paths(WRITABLE),
                paths(READ_ONLY),
                paths(READ_HOME),
                paths(DENY_READ),
                NetworkConfig.parse(map[NETWORK], "$KEY.$NETWORK"),
            )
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
 * The `sandbox.network` key of `WORKFLOW.md` (m5-33, story 156). [allow] lists the hosts the attempt's network proxy lets
 * every process of the attempt reach, beside the runner's own model API hosts: the package registries of the build, for
 * example. [ask] lists the hosts an agent may ask a human to open with `request_approval`; when it holds any, a request
 * for another host is refused, and with none any public host may be asked for. A host of [allow] needs no request.
 *
 * Each host is a [HostPattern]: a name, `*.` and a name for every name under it, or an IP address, with an optional port;
 * with none it covers 443 and 80. An [ask] entry is a map with a `host` ([NetworkAsk]), so later keys can join it
 * (m5-36's `risk`); a plain string is taken as the host alone. An [allow] entry is a host, or a map with a `host` and
 * `local: true` for a host of the owner's own network: the proxy connects every other host only to a public address.
 */
data class NetworkConfig(
    val allow: List<HostPattern> = emptyList(),
    val ask: List<NetworkAsk> = emptyList(),
) {
    /** Whether an agent may ask a human for [host] at [port]: always with an empty [ask], else when an entry covers it. */
    fun askable(
        host: String,
        port: Int,
    ): Boolean = ask.isEmpty() || ask.any { it.host.matches(host, port) }

    companion object {
        private const val ALLOW = "allow"
        private const val ASK = "ask"
        private const val HOST = "host"
        private const val LOCAL = "local"
        private val KEYS = listOf(ALLOW, ASK)

        /**
         * The block of the `sandbox.network` value [network] as written, empty when absent. A value of another shape, an
         * unknown key and a host [HostPattern.parse] does not take fail with [WorkflowError.InvalidConfig] naming the
         * key, [key] the block's own (`sandbox.network`).
         */
        fun parse(
            network: Any?,
            key: String,
        ): NetworkConfig {
            val map =
                when (network) {
                    null -> return NetworkConfig()
                    is Map<*, *> -> network.entries.associate { (name, value) -> name.toString() to value }
                    else -> throw WorkflowError.InvalidConfig("$key must be a map with $ALLOW and $ASK lists of hosts")
                }
            map.keys.firstOrNull { it !in KEYS }?.let { unknown ->
                throw WorkflowError.InvalidConfig("$key.$unknown is not a key of $key, it takes ${KEYS.joinToString(", ")}")
            }

            fun list(name: String): List<Any?> =
                when (val value = map[name]) {
                    null -> emptyList()
                    is List<*> -> value
                    else -> throw WorkflowError.InvalidConfig("$key.$name must be a list of hosts")
                }

            fun host(
                name: String,
                item: Any?,
            ): HostPattern {
                val text = (item as? String)?.trim() ?: throw WorkflowError.InvalidConfig("$key.$name must be a list of hosts")
                return HostPattern.parse(text)
                    ?: throw WorkflowError.InvalidConfig(
                        "$key.$name holds $text, which is not a host: write a name of two labels or more, *. and a name, " +
                            "or an IP address, each with an optional port",
                    )
            }
            val allow =
                list(ALLOW).map { item ->
                    when (item) {
                        is Map<*, *> -> {
                            val entry = item.entries.associate { (name, value) -> name.toString() to value }
                            entry.keys.firstOrNull { it != HOST && it != LOCAL }?.let { unknown ->
                                throw WorkflowError.InvalidConfig(
                                    "$key.$ALLOW.$unknown is not a key of an entry, it takes $HOST and $LOCAL",
                                )
                            }
                            val local =
                                when (val value = entry[LOCAL]?.toString()?.trim()?.lowercase()) {
                                    null -> false
                                    "true" -> true
                                    "false" -> false
                                    else -> throw WorkflowError.InvalidConfig("$key.$ALLOW.$LOCAL must be true or false, got \"$value\"")
                                }
                            val host = host(ALLOW, entry[HOST] ?: throw WorkflowError.InvalidConfig("$key.$ALLOW entry needs a $HOST"))
                            host.copy(local = local)
                        }
                        else -> host(ALLOW, item)
                    }
                }
            val ask =
                list(ASK).map { item ->
                    when (item) {
                        is Map<*, *> -> {
                            val entry = item.entries.associate { (name, value) -> name.toString() to value }
                            entry.keys.firstOrNull { it != HOST }?.let { unknown ->
                                throw WorkflowError.InvalidConfig("$key.$ASK.$unknown is not a key of an entry, it takes $HOST")
                            }
                            NetworkAsk(host(ASK, entry[HOST] ?: throw WorkflowError.InvalidConfig("$key.$ASK entry needs a $HOST")))
                        }
                        else -> NetworkAsk(host(ASK, item))
                    }
                }
            return NetworkConfig(allow.distinct(), ask.distinct())
        }
    }
}

/** One host an agent may ask a human for (m5-33), an entry of `sandbox.network.ask`. */
data class NetworkAsk(
    val host: HostPattern,
)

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
