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
    /**
     * Not 100.64.0.0/10: browsers take that for a local network (Chrome's "Local Network Access"), and a page
     * they have kept from the internet may not ask for anything there. An installed web app then starts
     * from its cache, but its login and data fail. Proxy apps commonly use this range for the same purpose.
     */
    const val MAPPED_NETWORK = "198.19.0.0"
    const val MAPPED_NETMASK = "255.255.0.0"

    /** Local networks kept out of the VPN when "Local network direct" is on: private, link-local, and multicast plus reserved and broadcast (224/3). 127/8 never enters it anyway. */
    val PRIVATE_V4 = listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")
    val LOCAL_V4 = PRIVATE_V4 + listOf("169.254.0.0/16", "224.0.0.0/3")
    val LOCAL_V6 = listOf("fe80::/10", "fd00::/8", "ff00::/8")

    /** Is this IPv4 address in [PRIVATE_V4]? */
    fun isPrivate(ip: ByteArray): Boolean {
        if (ip.size != 4) return false
        val a = ip[0].toInt() and 0xFF
        val b = ip[1].toInt() and 0xFF
        return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
    }

    /**
     * IPv4 routes that cover everything except [excluded] (CIDRs), as (address, prefix). Android
     * before 13 can't exclude a route, so the VPN gets the rest of the address space instead.
     */
    fun routesExcluding(excluded: List<String>): List<Pair<String, Int>> {
        val ex = excluded.map { c ->
            val p = c.substringAfter('/').toInt()
            ipv4(c.substringBefore('/')) to p
        }
        val out = ArrayList<Pair<String, Int>>()
        fun walk(base: Long, prefix: Int) {
            val size = 1L shl (32 - prefix)
            val end = base + size - 1
            // Inside an excluded block: drop it.
            if (ex.any { (e, ep) -> ep <= prefix && (base ushr (32 - ep)) == (e ushr (32 - ep)) }) return
            // No excluded block overlaps: keep the whole block.
            if (ex.none { (e, _) -> e in base..end }) {
                out += text(base) to prefix
                return
            }
            walk(base, prefix + 1)
            walk(base + size / 2, prefix + 1)
        }
        walk(0, 0)
        return out
    }

    /** IPv6 routes covering ::/0 except [excluded], split at the first 16 bits (all of [LOCAL_V6] sits in one /8 to /10). */
    fun routesExcludingV6(excluded: List<String>): List<Pair<String, Int>> {
        val ex = excluded.map { c ->
            val first = c.substringBefore(':').ifEmpty { "0" }.toInt(16)
            first to c.substringAfter('/').toInt()
        }
        val out = ArrayList<Pair<String, Int>>()
        fun walk(base: Int, prefix: Int) {
            val size = 1 shl (16 - prefix)
            val end = base + size - 1
            if (ex.any { (e, ep) -> ep <= prefix && (base ushr (16 - ep)) == (e ushr (16 - ep)) }) return
            if (ex.none { (e, _) -> e in base..end }) {
                out += "${Integer.toHexString(base)}::" to prefix
                return
            }
            walk(base, prefix + 1)
            walk(base + size / 2, prefix + 1)
        }
        walk(0, 0)
        return out
    }

    private fun ipv4(s: String): Long = s.split('.').fold(0L) { acc, x -> (acc shl 8) or x.toLong() }

    private fun text(v: Long): String = listOf(24, 16, 8, 0).joinToString(".") { ((v ushr it) and 0xFF).toString() }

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
