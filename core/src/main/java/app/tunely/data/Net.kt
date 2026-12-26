package app.tunely.data

import app.tunely.vpn.Socks5Client
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException

/**
 * Tunely's IPv6 switch (Settings → Network). Off by default: servers are reached over IPv4,
 * the DNS server answers no IPv6 addresses, and IPv6 traffic in the VPN is turned away at once
 * so apps fall back to IPv4 without waiting.
 */
object Net {
    val ipv6: Boolean get() = Store.vault.value.ipv6

    /**
     * A SOCKS5 proxy on 127.0.0.1 that leads out beside the VPN, or 0 where Tunely's own sockets
     * already do, as on Android. The Mac needs it: there, the VPN takes Tunely's traffic as well.
     */
    @Volatile var outside = 0

    /** The SOCKS5 proxy on 127.0.0.1 that leads out over one kind of network only, or -1 where that can't be had. */
    @Volatile var pinned: (NetPin) -> Int = { -1 }

    /** The kind of network that the device uses by itself now, as last seen. [NetPin.ANY] if it is neither. */
    @Volatile var current: NetPin = NetPin.ANY

    /** [outside], over [net] only: 0 for Tunely's own sockets, and -1 for no way out. */
    fun outside(net: NetPin): Int = if (net == NetPin.ANY) outside else pinned(net)

    /** The proxy for [p] to connect through when nothing else is below it, or 0 for none. */
    fun below(p: Profile): Int = if (p.net == NetPin.ANY) 0 else pinned(p.net).coerceAtLeast(0)

    /** A connection to [host] from the device itself, not through the VPN, and over [net] only. */
    fun connect(host: String, port: Int, timeoutMs: Int, net: NetPin = NetPin.ANY): Socket {
        val via = outside(net)
        if (via < 0) throw IOException("No way out over $net")
        val s = if (via > 0) {
            if (blocked(host)) throw UnknownHostException("$host is an IPv6 address, and IPv6 is off in Settings")
            Socks5Client.connect(via, host, port, timeoutMs).apply { soTimeout = 0 }
        } else {
            val to = InetSocketAddress(resolve(host), port)
            Socket().also { s ->
                try {
                    s.connect(to, timeoutMs)
                } catch (e: Exception) {
                    runCatching { s.close() }
                    throw e
                }
            }
        }
        s.tcpNoDelay = true
        return s
    }

    /** The address to dial for [host]: IPv4 only while IPv6 is off. */
    fun resolve(host: String): InetAddress {
        if (ipv6) return InetAddress.getByName(host)
        if (isIpv6Literal(host)) throw UnknownHostException("$host is an IPv6 address, and IPv6 is off in Settings")
        return InetAddress.getAllByName(host).firstOrNull { it is Inet4Address }
            ?: throw UnknownHostException("$host has no IPv4 address, and IPv6 is off in Settings")
    }

    fun isIpv6Literal(host: String): Boolean = host.contains(':')

    /** True when a connection to [host] (as a SOCKS request names it) should be refused because IPv6 is off. */
    fun blocked(host: String): Boolean = !ipv6 && isIpv6Literal(host)
}
