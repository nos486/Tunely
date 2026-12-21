package app.tunely.data

import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * Tunely's IPv6 switch (Settings → Network). Off by default: servers are reached over IPv4,
 * the DNS server answers no IPv6 addresses, and IPv6 traffic in the VPN is turned away at once
 * so apps fall back to IPv4 without waiting.
 */
object Net {
    val ipv6: Boolean get() = Store.vault.value.ipv6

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
