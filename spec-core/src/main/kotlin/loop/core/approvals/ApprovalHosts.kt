package loop.core.approvals

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException

/** What [ApprovalHosts.parse] made of an action (m5-30). */
sealed interface HostCheck {
    /** A host that may be asked for, [host] as recorded: lower case, its port kept, an IPv6 literal in brackets. */
    data class Askable(
        val host: String,
    ) : HostCheck

    /** A host no approval opens: [why] says it is local, loopback, link local, private or a metadata address. */
    data class Local(
        val why: String,
    ) : HostCheck

    /** Not a host at all, such as a single word, a bare number or a port out of range. */
    data object NotHost : HostCheck
}

/**
 * The network hosts a `request_approval` may ask for (m5-30): a DNS name of at least two labels whose last label starts
 * with a letter, or an IP literal, an IPv4 address in four decimal parts or an IPv6 address in brackets, each with an
 * optional port from 1 to 65535. A single word (`deploy`, `main`), a bare number (`443`, `2130706433`), a hex or short
 * IPv4 form (`0x7f000001`, `127.1`) and a port out of range are not hosts.
 *
 * Refused as askable, whatever a human would answer: `localhost` and the names under `.localhost`, `.local`,
 * `.localdomain`, `.internal` and `.home.arpa`, which name this machine, its network or a cloud's metadata service
 * (`metadata.google.internal`), and the addresses that are not public: unspecified, loopback (127.0.0.0/8, ::1), link
 * local (169.254.0.0/16, the metadata address 169.254.169.254 included, fe80::/10), private (10.0.0.0/8, 172.16.0.0/12,
 * 192.168.0.0/16, fc00::/7, fec0::/10), shared (100.64.0.0/10), the 0.0.0.0/8 block and multicast. An IPv4 address
 * written as IPv6 is checked as the IPv4 address it is. A public name that resolves to such an address is the proxy's to
 * refuse when it connects (m5-33): no name is resolved here.
 */
object ApprovalHosts {
    /** The longest host with its port. */
    const val MAX = 260

    fun parse(action: String): HostCheck {
        if (action.isEmpty() || action.length > MAX) return HostCheck.NotHost
        val (host, port) = split(action) ?: return HostCheck.NotHost
        if (port != null && port.toIntOrNull()?.let { it in 1..MAX_PORT } != true) return HostCheck.NotHost
        val suffix = port?.let { ":$it" }.orEmpty()
        if (host.startsWith("[")) {
            val address = ipv6(host.removePrefix("[").removeSuffix("]")) ?: return HostCheck.NotHost
            return local(address)?.let(HostCheck::Local) ?: HostCheck.Askable(host.lowercase() + suffix)
        }
        if (IPV4.matches(host)) {
            val parts = host.split(".")
            if (parts.any { (it.length > 1 && it.startsWith("0")) || it.toInt() > MAX_OCTET }) return HostCheck.NotHost
            val address = InetAddress.getByAddress(parts.map { it.toInt().toByte() }.toByteArray())
            return local(address)?.let(HostCheck::Local) ?: HostCheck.Askable(host + suffix)
        }
        val name = host.lowercase()
        if (name == LOCALHOST || (NAME.matches(name) && LOCAL_SUFFIXES.any { name.endsWith(it) })) {
            return HostCheck.Local("$name names this machine, its network or a metadata service")
        }
        if (!NAME.matches(name)) return HostCheck.NotHost
        return HostCheck.Askable(name + suffix)
    }

    /** The host and its port of [action], `[v6]:port` or `name:port`, null for a shape neither takes. */
    private fun split(action: String): Pair<String, String?>? {
        if (action.startsWith("[")) {
            val end = action.indexOf(']')
            if (end < 0) return null
            val rest = action.substring(end + 1)
            return when {
                rest.isEmpty() -> action to null
                rest.startsWith(":") -> action.substring(0, end + 1) to rest.substring(1)
                else -> null
            }
        }
        return when (action.count { it == ':' }) {
            0 -> action to null
            1 -> action.substringBefore(':') to action.substringAfter(':')
            else -> null
        }
    }

    /** The IPv6 address [text] holds, null when it is none. Parsed in brackets, so nothing is resolved. */
    private fun ipv6(text: String): InetAddress? {
        if (text.isEmpty() || !IPV6_CHARS.matches(text)) return null
        return try {
            InetAddress.getByName("[$text]")
        } catch (e: UnknownHostException) {
            null
        }
    }

    /** Why [address] is not public, null when it is. */
    private fun local(address: InetAddress): String? {
        val bytes = address.address
        val why =
            when {
                address.isAnyLocalAddress -> "unspecified"
                address.isLoopbackAddress -> "a loopback address"
                address.isLinkLocalAddress -> "a link local address, where metadata services answer"
                address.isSiteLocalAddress -> "a private address"
                address.isMulticastAddress -> "a multicast address"
                address is Inet4Address && bytes[0].toInt() == 0 -> "in 0.0.0.0/8"
                address is Inet4Address && bytes[0].toInt() == SHARED_FIRST && (bytes[1].toInt() and SHARED_MASK) == SHARED_SECOND ->
                    "a shared address, 100.64.0.0/10"
                address is Inet6Address && (bytes[0].toInt() and UNIQUE_LOCAL_MASK) == UNIQUE_LOCAL -> "a private address, fc00::/7"
                address is Inet6Address && address.isIPv4CompatibleAddress -> "an IPv4 address written as IPv6"
                else -> null
            }
        return why?.let { "${address.hostAddress} is $it" }
    }

    private const val MAX_PORT = 65535
    private const val MAX_OCTET = 255
    private const val SHARED_FIRST = 100
    private const val SHARED_SECOND = 64
    private const val SHARED_MASK = 0xC0
    private const val UNIQUE_LOCAL = 0xFC
    private const val UNIQUE_LOCAL_MASK = 0xFE
    private const val LOCALHOST = "localhost"
    private val LOCAL_SUFFIXES = listOf(".localhost", ".local", ".localdomain", ".internal", ".home.arpa")

    private val IPV4 = Regex("""[0-9]{1,3}(\.[0-9]{1,3}){3}""")
    private val IPV6_CHARS = Regex("""[0-9A-Fa-f:.]+""")

    /** Two labels or more of letters, digits and inner `-`, the last one starting with a letter. */
    private val NAME =
        Regex("""([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]([a-z0-9-]{0,61}[a-z0-9])?""")
}
