package app.tunely.mac

import app.tunely.data.LogBus
import app.tunely.data.Net
import app.tunely.xray.freePort
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.io.IOException

/** The network that this Mac is on: its card, such as en0, and the DNS servers it gave. */
data class MacNetwork(val card: String, val dns: List<String>) {
    companion object {
        private val ipv4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")

        /** Null while there is none. Tunely's own tunnel does not count: macOS never makes it the main one. */
        fun read(show: (String) -> String = ::scutil): MacNetwork? {
            val main = show("State:/Network/Global/IPv4")
            val card = value(main, "PrimaryInterface") ?: return null
            val service = value(main, "PrimaryService") ?: return null
            // What the user typed in System Settings comes before what the network says.
            val dns = listOf("Setup", "State").map { addresses(show("$it:/Network/Service/$service/DNS")) }.firstOrNull { it.isNotEmpty() }
            return MacNetwork(card, dns ?: FALLBACK)
        }

        private val FALLBACK = listOf("1.1.1.1", "8.8.8.8")

        private fun scutil(key: String): String = run("/usr/sbin/scutil", input = "show $key\n").output

        internal fun value(text: String, name: String): String? =
            text.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("$name : ") }?.substringAfter(" : ")?.trim()

        private fun addresses(text: String): List<String> =
            text.substringAfter("ServerAddresses : <array> {", "").substringBefore('}').lineSequence()
                .map { it.substringAfter(" : ").trim() }.filter { ipv4.matches(it) }.toList()
    }
}

/**
 * The way out for Tunely's own connections. The VPN takes the traffic of every program on the Mac,
 * Tunely's too, and only a socket tied to the network card gets past it. Java can't tie one, Xray
 * can: this is an Xray that does nothing else, as a SOCKS5 proxy ([Net.outside]).
 */
class Outside(private val program: File, private val network: () -> MacNetwork? = { MacNetwork.read() }) {
    /** Stays the same, so what goes through it needs no change when the Mac moves to another network. */
    private val port = freePort()
    private var xray: XrayProcess? = null
    private var on: Pair<MacNetwork, Boolean>? = null

    /** Opens it, or moves it to the network that the Mac is on now. */
    @Synchronized
    fun open() {
        Net.outside = port
        val now = (network() ?: return) to Net.ipv6
        if (now == on && xray?.running == true) return
        xray?.stop()
        try {
            xray = XrayProcess(program) { LogBus.i(null, "Xray: $it") }.apply { start(config(now.first, port, now.second)) }
            on = now
        } catch (e: Exception) {
            xray = null
            throw IOException("The way out beside the VPN did not start: ${e.message}")
        }
    }

    /** The network card that the Mac uses now, or null while there is none. */
    fun card(): String? = network()?.card

    /** The DNS servers of the network that this leads out to. */
    @Synchronized
    fun dns(): List<String> = (on?.first ?: network())?.dns ?: throw IOException("This Mac has no network")

    /** Opens it again if it ended by itself. */
    @Synchronized
    fun check() {
        if (Net.outside == 0 || xray?.running == true) return
        if (on != null) LogBus.w(null, "The way out beside the VPN had ended, opening it again")
        open()
    }

    @Synchronized
    fun close() {
        Net.outside = 0
        xray?.stop()
        xray = null
        on = null
    }

    companion object {
        fun config(network: MacNetwork, port: Int, ipv6: Boolean): String = buildJsonObject {
            putJsonObject("log") { put("loglevel", "warning") }
            // The Mac's own DNS settings lead into the VPN, so names are asked of the network's servers.
            putJsonObject("dns") {
                putJsonArray("servers") { network.dns.forEach { add(it) } }
                put("queryStrategy", if (ipv6) "UseIP" else "UseIPv4")
            }
            putJsonArray("inbounds") {
                addJsonObject {
                    put("listen", "127.0.0.1")
                    put("port", port)
                    put("protocol", "socks")
                    putJsonObject("settings") { put("udp", true) }
                }
            }
            putJsonArray("outbounds") {
                for (tied in listOf(true, false)) addJsonObject {
                    put("tag", if (tied) "outside" else "here")
                    put("protocol", "freedom")
                    putJsonObject("settings") {
                        // Without this, Xray refuses private addresses, which the local network has.
                        put("finalRules", buildJsonArray { addJsonObject { put("action", JsonPrimitive("allow")) } })
                    }
                    putJsonObject("streamSettings") {
                        putJsonObject("sockopt") {
                            put("domainStrategy", if (ipv6) "UseIP" else "UseIPv4")
                            if (tied) put("interface", network.card)
                        }
                    }
                }
            }
            // The Mac itself can't be reached through the network card.
            putJsonObject("routing") {
                putJsonArray("rules") {
                    addJsonObject {
                        putJsonArray("ip") { add("127.0.0.0/8") }
                        put("outboundTag", "here")
                    }
                }
            }
        }.toString()
    }
}
