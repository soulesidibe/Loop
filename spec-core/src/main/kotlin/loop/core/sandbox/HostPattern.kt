package loop.core.sandbox

/**
 * A host of the network allow list (m5-33): a DNS name of two labels or more whose last label starts with a letter, an
 * IPv4 address in four decimal parts or an IPv6 address in brackets, lower case, with an optional port. A name may start
 * with `*.`, a [wildcard] that covers every name under it, never the name itself: `*.gradle.org` covers
 * `plugins.gradle.org`, not `gradle.org`. Without a [port] it covers the ports of HTTPS and HTTP, 443 and 80, and no
 * other (review round 1 of #277). The proxy connects a host only to a public address, unless its pattern is [local]
 * (`local: true` in `sandbox.network.allow`), for a registry of the owner's own network.
 */
data class HostPattern(
    val host: String,
    val wildcard: Boolean = false,
    val port: Int? = null,
    val local: Boolean = false,
) {
    /** Whether a connection to [host] at [port], the host as [normalize] gives it, is one this pattern covers. */
    fun matches(
        host: String,
        port: Int,
    ): Boolean {
        if (port != (this.port ?: port.takeIf { it in DEFAULT_PORTS })) return false
        return if (wildcard) host.endsWith(".${this.host}") else host == this.host
    }

    /** The pattern as written in `WORKFLOW.md`: `*.gradle.org`, `registry.npmjs.org:443`. */
    override fun toString(): String = (if (wildcard) "*." else "") + host + (port?.let { ":$it" } ?: "")

    companion object {
        /** The ports a pattern written with no port covers: HTTPS's and HTTP's. */
        val DEFAULT_PORTS: Set<Int> = setOf(443, 80)

        private const val MAX_PORT = 65535
        private const val MAX_NAME = 253
        private const val WILDCARD = "*."

        /** Two labels or more of letters, digits and inner `-`, the last one starting with a letter. */
        private val NAME = Regex("""([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]([a-z0-9-]{0,61}[a-z0-9])?""")
        private val IPV4 = Regex("""(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])(\.(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])){3}""")
        private val IPV6 = Regex("""\[[0-9a-f:.]+]""")
        private val PORT = Regex("""[0-9]{1,5}""")

        /** The pattern [text] holds, its ends trimmed, or null when it is none of the forms above. */
        fun parse(text: String): HostPattern? {
            val trimmed = text.trim().lowercase()
            val wildcard = trimmed.startsWith(WILDCARD)
            val (host, port) = split(trimmed.removePrefix(WILDCARD)) ?: return null
            val valid =
                when {
                    wildcard -> NAME.matches(host)
                    else -> NAME.matches(host) || IPV4.matches(host) || IPV6.matches(host)
                }
            if (!valid || host.length > MAX_NAME) return null
            return HostPattern(host, wildcard, port)
        }

        /**
         * The host and the port of [authority], `host:port`, `[v6]:port` or a host alone, the host lower case and its
         * one final dot dropped, as the proxy compares it with a pattern; null for a shape neither takes or a port out
         * of range. The host is not checked further: a pattern only ever covers a valid one.
         */
        fun normalize(authority: String): Pair<String, Int?>? {
            val (host, port) = split(authority.lowercase()) ?: return null
            val name = host.removeSuffix(".")
            if (name.isEmpty() || !name.all { it.isLetterOrDigit() && it.code < ASCII || it in "-.[]:" }) return null
            return name to port
        }

        private const val ASCII = 0x80

        /** The host and the optional port of [text]; null when the port is not 1 to 65535 or the shape is unknown. */
        private fun split(text: String): Pair<String, Int?>? {
            val (host, port) =
                if (text.startsWith("[")) {
                    val end = text.indexOf(']')
                    if (end < 0) return null
                    val rest = text.substring(end + 1)
                    when {
                        rest.isEmpty() -> text to null
                        rest.startsWith(":") -> text.substring(0, end + 1) to rest.substring(1)
                        else -> return null
                    }
                } else {
                    when (text.count { it == ':' }) {
                        0 -> text to null
                        1 -> text.substringBefore(':') to text.substringAfter(':')
                        else -> return null
                    }
                }
            if (port == null) return host to null
            if (!PORT.matches(port) || port.toInt() !in 1..MAX_PORT) return null
            return host to port.toInt()
        }
    }
}
