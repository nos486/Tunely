package app.tunely.vpn

/** Addresses used inside the VPN, and the hev-socks5-tunnel config that matches them. */
object VpnConfig {
    const val MTU = 8500
    const val ADDRESS_V4 = "198.18.0.1"
    const val ADDRESS_V6 = "fc00::1"
    /**
     * DNS server inside the tunnel. hev answers it locally with stand-in addresses from [MAPPED_NETWORK]
     * and sends the real name in each SOCKS request, so names are resolved by the SSH server and
     * DNS works even though SSH carries only TCP.
     */
    const val DNS_V4 = "198.18.0.2"
    const val MAPPED_NETWORK = "100.64.0.0"
    const val MAPPED_NETMASK = "255.192.0.0"

    /**
     * [mapDns] false: hev leaves DNS alone and sends it to the SOCKS proxy like any other packet,
     * where [DnsFront] answers it with the global DNS server.
     */
    fun yaml(socksPort: Int, mapDns: Boolean = true): String = buildString {
        append(
            """
            |tunnel:
            |  mtu: $MTU
            |  ipv4: $ADDRESS_V4
            |  ipv6: '$ADDRESS_V6'
            |socks5:
            |  port: $socksPort
            |  address: 127.0.0.1
            |  udp: 'udp'
            |""".trimMargin(),
        )
        if (mapDns) append(
            """
            |mapdns:
            |  address: $DNS_V4
            |  port: 53
            |  network: $MAPPED_NETWORK
            |  netmask: $MAPPED_NETMASK
            |  cache-size: 10000
            |""".trimMargin(),
        )
        append(
            """
            |misc:
            |  log-level: warn
            |""".trimMargin(),
        )
    }
}
