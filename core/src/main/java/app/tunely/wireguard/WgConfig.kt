package app.tunely.wireguard

import app.tunely.tunnel.VpnConfigException
import app.tunely.vpn.Socks5Client
import java.net.URLDecoder
import java.util.Base64

/** A WireGuard file: this phone's key and address, and one server. Takes AmneziaWG's additions too. */
class WgConfig(
    val privateKey: ByteArray,
    /** This phone's IPv4 address in the tunnel. */
    val address: String,
    val dns: List<String>,
    val mtu: Int,
    val serverKey: ByteArray,
    val presharedKey: ByteArray,
    val host: String,
    val port: Int,
    /** Seconds between signs of life, or 0. */
    val keepalive: Int,
    /** Three bytes that some servers, such as Cloudflare WARP, want in every packet. */
    val reserved: ByteArray,
    val disguise: Disguise,
) {
    /**
     * AmneziaWG: makes WireGuard hard to recognise, with random packets before the first real one,
     * random bytes in front of the first two messages, and other numbers for the four kinds of message.
     */
    data class Disguise(
        val junkCount: Int = 0,
        val junkMin: Int = 0,
        val junkMax: Int = 0,
        val initPadding: Int = 0,
        val responsePadding: Int = 0,
        val types: List<Int> = listOf(1, 2, 3, 4),
    ) {
        val active get() = this != Disguise()
    }

    companion object {
        fun looksLikeConfig(text: String): Boolean =
            Regex("^\\s*\\[Interface]", setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE)).containsMatchIn(text) &&
                Regex("^\\s*PrivateKey\\s*=", setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE)).containsMatchIn(text)

        fun looksLikeLink(text: String): Boolean =
            text.trim().let { (it.startsWith("wireguard://", true) || it.startsWith("wg://", true)) && '\n' !in it }

        fun parse(text: String): WgConfig {
            val own = HashMap<String, String>()
            val peers = mutableListOf<HashMap<String, String>>()
            var section: HashMap<String, String>? = null
            for (raw in text.lines()) {
                val line = raw.substringBefore('#').trim()
                if (line.isEmpty()) continue
                if (line.startsWith("[")) {
                    section = when (line.lowercase()) {
                        "[interface]" -> own
                        "[peer]" -> HashMap<String, String>().also { peers += it }
                        else -> null
                    }
                    continue
                }
                val key = line.substringBefore('=').trim().lowercase()
                val value = line.substringAfter('=', "").trim()
                section?.merge(key, value) { a, b -> "$a, $b" }
            }
            val peer = peers.filter { it["endpoint"] != null }.let { all -> all.firstOrNull { "0.0.0.0/0" in it["allowedips"].orEmpty() } ?: all.firstOrNull() }
                ?: throw VpnConfigException("This file names no server (a [Peer] with an Endpoint)")
            fun list(s: String?) = s.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val address = list(own["address"]).map { it.substringBefore('/') }.firstOrNull { ':' !in it && Socks5Client.isIpLiteral(it) }
                ?: throw VpnConfigException("This file gives the phone no IPv4 address")
            val endpoint = peer.getValue("endpoint")
            val port = endpoint.substringAfterLast(':').toIntOrNull()?.takeIf { it in 1..65535 } ?: throw VpnConfigException("The server's address in this file is not valid")
            fun number(name: String, range: IntRange, default: Int): Int {
                val v = own[name] ?: return default
                return v.toIntOrNull()?.takeIf { it in range } ?: throw VpnConfigException("\"$name = $v\" in this file is not valid")
            }
            for (name in listOf("s3", "s4")) if (number(name, 0..1280, 0) != 0) throw VpnConfigException("This file uses a newer AmneziaWG than Tunely knows ($name)")
            if (own.keys.any { it.matches(Regex("i[1-5]|j[1-3]|itime")) && own[it]!!.isNotEmpty() }) throw VpnConfigException("This file uses a newer AmneziaWG than Tunely knows (I1)")
            val types = (1..4).map { n ->
                val v = own["h$n"] ?: return@map n
                v.toLongOrNull()?.takeIf { it in 1..0xFFFFFFFFL }?.toInt() ?: throw VpnConfigException("This file uses a newer AmneziaWG than Tunely knows (h$n)")
            }
            if (types.distinct().size != 4) throw VpnConfigException("H1 to H4 in this file must differ")
            val reserved = list(own["reserved"] ?: peer["reserved"])
            return WgConfig(
                privateKey = key(own["privatekey"], "PrivateKey"),
                address = address,
                dns = list(own["dns"]).filter { ':' !in it && Socks5Client.isIpLiteral(it) },
                mtu = number("mtu", 576..9000, DEFAULT_MTU),
                serverKey = key(peer["publickey"], "PublicKey"),
                presharedKey = peer["presharedkey"]?.takeIf { it.isNotEmpty() }?.let { key(it, "PresharedKey") } ?: ByteArray(32),
                host = endpoint.substringBeforeLast(':').trim('[', ']'),
                port = port,
                keepalive = peer["persistentkeepalive"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 0,
                reserved = reserved.mapNotNull { it.toIntOrNull()?.toByte() }.takeIf { it.size == 3 }?.toByteArray() ?: ByteArray(3),
                disguise = Disguise(
                    number("jc", 0..128, 0), number("jmin", 0..1280, 0), number("jmax", 0..1280, 0), number("s1", 0..1280, 0), number("s2", 0..1280, 0), types,
                ).also { if (it.junkMax < it.junkMin) throw VpnConfigException("Jmax in this file is less than Jmin") },
            )
        }

        private fun key(text: String?, name: String): ByteArray {
            val b = text?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
            return b?.takeIf { it.size == 32 } ?: throw VpnConfigException(if (text == null) "This file has no $name" else "The $name in this file is not valid")
        }

        /** The file that says the same as a wireguard:// link, as v2rayNG and others share them, and its name. */
        fun fromLink(link: String): Pair<String, String> {
            fun decode(s: String) = URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
            try {
                val rest = link.trim().substringAfter("://")
                val main = rest.substringBefore('#')
                val query = main.substringAfter('?', "").split('&').filter { '=' in it }
                    .associate { it.substringBefore('=').lowercase() to decode(it.substringAfter('=')) }
                val at = main.substringBefore('?').trimEnd('/')
                fun line(name: String, value: String?) = if (value.isNullOrBlank()) "" else "$name = $value\n"
                val own = if ('@' in at) decode(at.substringBeforeLast('@')) else query["privatekey"] ?: query["pk"]
                val text = "[Interface]\n" + line("PrivateKey", own) + line("Address", query["address"] ?: query["ip"]) + line("DNS", query["dns"]) +
                    line("MTU", query["mtu"]) + line("Reserved", query["reserved"]) + listOf("jc", "jmin", "jmax", "s1", "s2", "h1", "h2", "h3", "h4").joinToString("") { line(it, query[it]) } +
                    "\n[Peer]\n" + line("PublicKey", query["publickey"]) + line("PresharedKey", query["presharedkey"]) +
                    line("PersistentKeepalive", query["keepalive"] ?: query["persistentkeepalive"]) + line("AllowedIPs", "0.0.0.0/0") + line("Endpoint", at.substringAfterLast('@'))
                return text to decode(rest.substringAfter('#', ""))
            } catch (_: IllegalArgumentException) {
                throw VpnConfigException("This WireGuard link is damaged")
            }
        }

        private const val DEFAULT_MTU = 1380
    }
}
