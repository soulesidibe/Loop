package loop.core.sandbox

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.StandardProtocolFamily
import java.nio.channels.SocketChannel

/**
 * Loop-319: an unconnected socket of the IPv4 family, for a test client of a server at 127.0.0.1. A plain
 * `java.net.Socket` is dual stack, so its connection to 127.0.0.1 goes to `::ffff:127.0.0.1`, which Seatbelt's
 * `localhost`, the loopback rule of the agent's and a check's profile, does not match on macOS 26: the connection is
 * refused with `Operation not permitted` and a `network-outbound` denial of `remote:*`. An AF_INET socket makes a plain
 * IPv4 connection, which the rule matches on every macOS. The adaptor of a blocking channel takes a connect timeout and
 * a read timeout as a `Socket` does.
 */
internal fun ipv4Socket(): Socket = SocketChannel.open(StandardProtocolFamily.INET).socket()

/** An [ipv4Socket] connected to [port] of [address]. */
internal fun ipv4Socket(
    address: InetAddress,
    port: Int,
): Socket = ipv4Socket().apply { connect(InetSocketAddress(address, port)) }
