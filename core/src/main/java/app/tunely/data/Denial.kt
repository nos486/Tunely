package app.tunely.data

import kotlinx.serialization.Serializable
import java.net.InetAddress

/** Somewhere an app may not go: [AppRoutes.denied]. */
@Serializable
data class Denial(
    /** An address, a range, or a name with all under it, as in [OwnRule.sites]; an IPv6 address too. Empty for everywhere. */
    val site: String = "",
    /** 0 for every port. */
    val port: Int = 0,
) {
    val label: String
        get() = when {
            site.isEmpty() -> "Port $port"
            port == 0 -> site
            ':' in site -> "[$site]:$port"
            else -> "$site:$port"
        }

    companion object {
        /** What people type: 1.2.3.4, 10.0.0.0/8, example.com, example.com:443 or :25. Null if it is none of these. */
        fun parse(text: String): Denial? {
            val t = text.trim().substringAfter("://").trimEnd('/')
            if (t.isEmpty()) return null
            val (host, port) = when {
                t.startsWith("[") -> t.substring(1).substringBefore(']') to t.substringAfter(']').removePrefix(":")
                t.count { it == ':' } == 1 -> t.substringBefore(':') to t.substringAfter(':').substringBefore('/')
                else -> t to ""
            }
            val p = if (port.isEmpty()) 0 else port.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            if (host.isEmpty()) return if (p == 0) null else Denial(port = p)
            if (':' in host) return ipv6(host)?.let { Denial(it, p) }
            return SiteText.parse(host).takeIf { it.bad.isEmpty() }?.sites?.singleOrNull()?.let { Denial(it, p) }
        }

        /** [s] as Java writes it, so that two ways to write one address are the same. */
        private fun ipv6(s: String): String? =
            if (s.any { it !in "0123456789abcdefABCDEF:." }) null else runCatching { InetAddress.getByName(s).hostAddress?.substringBefore('%') }.getOrNull()
    }
}

/** The [Denial]s that hold for one app, made ready for looking things up. */
class Denials(list: List<Denial>) {
    private val ports = list.filter { it.site.isEmpty() }.mapTo(HashSet()) { it.port }
    private val ranges = list.mapNotNull { d -> SiteText.range(d.site)?.let { it to d.port } }
    private val ipv6 = list.filter { ':' in it.site }
    private val names = list.filter { it.site.isNotEmpty() && ':' !in it.site && SiteText.range(it.site) == null }.groupBy({ it.site }, { it.port })

    val hasNames: Boolean get() = names.isNotEmpty()

    /** A name has to be looked up to know whether it is denied. */
    val hasRanges: Boolean get() = ranges.isNotEmpty()

    /** Whether [port] at the site [name], or at [address], is denied. Null for what isn't known. */
    fun deny(name: String?, address: String?, port: Int): Boolean =
        port in ports || name != null && denyName(name, port) || address != null && denyAddress(address, port)

    private fun denyName(name: String, port: Int): Boolean {
        if (names.isEmpty()) return false
        var d = name.lowercase().trimEnd('.')
        while (true) {
            if (names[d]?.any { it == 0 || it == port } == true) return true
            val i = d.indexOf('.')
            if (i < 0) return false
            d = d.substring(i + 1)
        }
    }

    private fun denyAddress(address: String, port: Int): Boolean {
        if (':' in address) return ipv6.any { it.site == address && (it.port == 0 || it.port == port) }
        val ip = SiteText.range(address)?.first ?: return false
        return ranges.any { (r, p) -> ip in r && (p == 0 || p == port) }
    }

    companion object {
        @Volatile private var made: Pair<Map<String, List<Denial>>, Map<String, Denials>> = emptyMap<String, List<Denial>>() to emptyMap()

        /** Those of [app], with the ones for every app. Null if there are none. The same object until one changes. */
        fun of(app: String?): Denials? {
            val all = Store.vault.value.appRoutes.denied
            if (app == null || all.isEmpty()) return null
            val now = made.takeIf { it.first === all } ?: run {
                val every = all[AppRoutes.EVERY].orEmpty()
                (all to (all.mapValues { (a, own) -> Denials(if (a == AppRoutes.EVERY) own else own + every) })).also { made = it }
            }
            return now.second[app] ?: now.second[AppRoutes.EVERY]
        }
    }
}
