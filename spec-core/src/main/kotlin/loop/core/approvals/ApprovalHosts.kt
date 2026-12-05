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
 * with a letter, at most [HOST_MAX] characters, or an IP literal, an IPv4 address in four decimal parts or an IPv6
 * address in brackets, each with an optional port of 1 to 5 ASCII digits from 1 to 65535, recorded without its leading
 * zeros (Loop-179), so one host and port is always asked in one form. A single word (`deploy`, `main`), a bare number
 * (`443`, `2130706433`), a hex or short IPv4 form (`0x7f000001`, `127.1`), a port with a sign or other digits
 * (`+80`, fullwidth or Arabic-Indic ones), a port out of range and a character outside ASCII are not hosts.
 *
 * Refused as askable, whatever a human would answer: `localhost` and the names under `.localhost`, `.local`,
 * `.localdomain`, `.internal`, `.home.arpa` and the private use suffixes `.lan`, `.home`, `.corp` and `.svc`, which name
 * this machine, its network, a cluster or a cloud's metadata service (`metadata.google.internal`), and the addresses
 * that are not public: unspecified, loopback (127.0.0.0/8, ::1), link local (169.254.0.0/16, the metadata address
 * 169.254.169.254 included, fe80::/10), private (10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16, fc00::/7, fec0::/10), shared
 * (100.64.0.0/10), the 0.0.0.0/8 block, multicast, and since Loop-179 the IETF protocol block 192.0.0.0/24, the
 * benchmarking block 198.18.0.0/15 and the reserved block 240.0.0.0/4 with the broadcast address 255.255.255.255. An
 * IPv4 address written as IPv6 is checked as the IPv4 address it is, and an IPv6 address that carries an IPv4 one to a
 * gateway, NAT64 (64:ff9b::/96, 64:ff9b:1::/48), 6to4 (2002::/16), Teredo (2001::/32) or IPv4 translated
 * (::ffff:0:0:0/96), is refused whatever it carries. A public name that resolves to such an address is the proxy's to
 * refuse when it connects (m5-33, [notPublic]): no name is resolved here.
 */
object ApprovalHosts {
    /** The longest host name, as DNS allows. */
    const val HOST_MAX = 253

    /** The longest action taken as a host: a name of [HOST_MAX] characters with a port of 5 digits. */
    const val MAX = HOST_MAX + 6

    fun parse(action: String): HostCheck {
        if (action.isEmpty() || action.length > MAX || action.any { it.code > ASCII_MAX }) return HostCheck.NotHost
        val (host, port) = split(action) ?: return HostCheck.NotHost
        if (port != null && (!PORT.matches(port) || port.toInt() !in 1..MAX_PORT)) return HostCheck.NotHost
        val suffix = port?.let { ":${it.toInt()}" }.orEmpty()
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
        if (name.length > HOST_MAX) return HostCheck.NotHost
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

    /**
     * Why [address] is not public, null when it is: what a request may not ask for, and what the network proxy refuses
     * to connect an approved host to when its name resolves there (m5-33).
     */
    fun notPublic(address: InetAddress): String? = local(address)

    /** Why [address] is not public, null when it is. */
    private fun local(address: InetAddress): String? {
        val why =
            when {
                address.isAnyLocalAddress -> "unspecified"
                address.isLoopbackAddress -> "a loopback address"
                address.isLinkLocalAddress -> "a link local address, where metadata services answer"
                address.isSiteLocalAddress -> "a private address"
                address.isMulticastAddress -> "a multicast address"
                address is Inet4Address -> reserved(address.address)
                address is Inet6Address -> carrier(address)
                else -> null
            }
        return why?.let { "${address.hostAddress} is $it" }
    }

    /** Why the IPv4 address of [bytes] is in a block that is not public, beyond the ones [InetAddress] names. */
    private fun reserved(bytes: ByteArray): String? {
        val first = bytes[0].toInt() and BYTE
        val second = bytes[1].toInt() and BYTE
        val third = bytes[2].toInt() and BYTE
        return when {
            first == 0 -> "in 0.0.0.0/8"
            first == SHARED_FIRST && (second and SHARED_MASK) == SHARED_SECOND -> "a shared address, 100.64.0.0/10"
            first == IETF_FIRST && second == 0 && third == 0 -> "in the IETF protocol block 192.0.0.0/24"
            first == BENCHMARK_FIRST && (second and BENCHMARK_MASK) == BENCHMARK_SECOND -> "in the benchmarking block 198.18.0.0/15"
            first >= RESERVED_FIRST -> "in the reserved block 240.0.0.0/4, the broadcast address included"
            else -> null
        }
    }

    /** Why the IPv6 [address] is not public: a private one, or one that carries an IPv4 address to a gateway. */
    private fun carrier(address: Inet6Address): String? {
        val bytes = address.address
        val words = (0 until WORDS).map { ((bytes[2 * it].toInt() and BYTE) shl BYTE_BITS) or (bytes[2 * it + 1].toInt() and BYTE) }
        val nat64 = words[0] == NAT64_HIGH && words[1] == NAT64_LOW
        return when {
            (bytes[0].toInt() and UNIQUE_LOCAL_MASK) == UNIQUE_LOCAL -> "a private address, fc00::/7"
            address.isIPv4CompatibleAddress -> "an IPv4 address written as IPv6"
            nat64 && words.subList(2, 6).all { it == 0 } -> "a NAT64 address, 64:ff9b::/96, which carries an IPv4 address"
            nat64 && words[2] == 1 -> "a NAT64 address, 64:ff9b:1::/48, which carries an IPv4 address"
            words[0] == SIX_TO_FOUR -> "a 6to4 address, 2002::/16, which carries an IPv4 address"
            words[0] == TEREDO && words[1] == 0 -> "a Teredo address, 2001::/32, which carries an IPv4 address"
            words.subList(0, 4).all { it == 0 } && words[4] == TRANSLATED && words[5] == 0 ->
                "an IPv4 translated address, ::ffff:0:0:0/96, which carries an IPv4 address"
            else -> null
        }
    }

    private const val MAX_PORT = 65535
    private const val MAX_OCTET = 255
    private const val ASCII_MAX = 0x7F
    private const val BYTE = 0xFF
    private const val BYTE_BITS = 8
    private const val WORDS = 8
    private const val SHARED_FIRST = 100
    private const val SHARED_SECOND = 64
    private const val SHARED_MASK = 0xC0
    private const val IETF_FIRST = 192
    private const val BENCHMARK_FIRST = 198
    private const val BENCHMARK_SECOND = 18
    private const val BENCHMARK_MASK = 0xFE
    private const val RESERVED_FIRST = 240
    private const val UNIQUE_LOCAL = 0xFC
    private const val UNIQUE_LOCAL_MASK = 0xFE
    private const val NAT64_HIGH = 0x0064
    private const val NAT64_LOW = 0xFF9B
    private const val SIX_TO_FOUR = 0x2002
    private const val TEREDO = 0x2001
    private const val TRANSLATED = 0xFFFF
    private const val LOCALHOST = "localhost"
    private val LOCAL_SUFFIXES =
        listOf(".localhost", ".local", ".localdomain", ".internal", ".home.arpa", ".lan", ".home", ".corp", ".svc")

    /** A port as written: 1 to 5 ASCII digits, no sign. */
    private val PORT = Regex("""[0-9]{1,5}""")

    private val IPV4 = Regex("""[0-9]{1,3}(\.[0-9]{1,3}){3}""")
    private val IPV6_CHARS = Regex("""[0-9A-Fa-f:.]+""")

    /** Two labels or more of letters, digits and inner `-`, the last one starting with a letter. */
    private val NAME =
        Regex("""([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]([a-z0-9-]{0,61}[a-z0-9])?""")
}
