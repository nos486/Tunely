package app.tunely.mac

import java.net.NetworkInterface

/**
 * A VPN that has this Mac's traffic and is not Tunely's. [id] is its place in macOS's own list, by which
 * it can be turned off; null for one that is not there, such as OpenVPN run by hand. [sure] is false
 * when it is only the one VPN in the list that is on.
 */
data class OtherVpn(val name: String? = null, val id: String? = null, val sure: Boolean = false) {
    companion object {
        /** Tunely's own tunnel never is the main way out for macOS, so it is not found here. */
        fun read(scutil: (List<String>, String) -> String = ::scutil): OtherVpn? {
            val main = scutil(emptyList(), "show State:/Network/Global/IPv4\n")
            val card = MacNetwork.value(main, "PrimaryInterface") ?: return null
            if (tunnels.none { card.startsWith(it) }) return null
            val on = connected(scutil(listOf("--nc", "list"), ""))
            val service = MacNetwork.value(main, "PrimaryService")
            on.firstOrNull { it.first.equals(service, ignoreCase = true) }?.let { (id, name) -> return OtherVpn(name, id, sure = true) }
            return on.singleOrNull()?.let { (id, name) -> OtherVpn(name, id) } ?: OtherVpn()
        }

        /** The ids and names of those that are on: `* (Connected)  <id> VPN (com.app) "Name"  [VPN:com.app]` */
        fun connected(list: String): List<Pair<String, String>> = list.lineSequence().mapNotNull { line.find(it) }.map { it.groupValues[1] to it.groupValues[2] }.toList()

        private val line = Regex("""^\*?\s*\(Connected\)\s+([0-9A-Fa-f-]{36})\s.*?"(.*)"""")
        private val tunnels = listOf("utun", "ppp", "ipsec", "tun", "tap")

        /** Asks macOS to turn [vpn] off, and waits until it is. False if it stays. */
        fun turnOff(vpn: OtherVpn, scutil: (List<String>, String) -> String = ::scutil): Boolean {
            val id = vpn.id ?: return false
            scutil(listOf("--nc", "stop", id), "")
            repeat(20) {
                if (read(scutil) == null) return true
                Thread.sleep(250)
            }
            return false
        }

        /** Changes when a VPN comes or goes. Takes no other program, so it can be looked at often. */
        fun trace(): Set<String> = runCatching {
            NetworkInterface.networkInterfaces().filter { it.isPointToPoint && it.isUp }
                .map { card -> card.name + card.interfaceAddresses.map { it.address.hostAddress } }.toList().toSet()
        }.getOrDefault(emptySet())

        private fun scutil(args: List<String>, input: String): String = runCatching { run("/usr/sbin/scutil", *args.toTypedArray(), input = input).output }.getOrDefault("")
    }
}
