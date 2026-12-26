package app.tunely.data

import kotlinx.serialization.Serializable
import java.net.InetAddress

@Serializable
enum class Protocol { ANY, TCP, UDP }

/**
 * What happens to one app's traffic to some place, or to that of every app: [AppRoutes.filters]. Of two that
 * match, the app's own wins over one for every app, and then the narrower one: see [Filters].
 */
@Serializable
data class Filter(
    /** An address, a range, or a name with all under it, as in [OwnRule.sites]; an IPv6 address too. Empty for everywhere. */
    val site: String = "",
    /** 0 for every port. */
    val port: Int = 0,
    val protocol: Protocol = Protocol.ANY,
    /**
     * [AppRoutes.BLOCK], [ALLOW], or where it goes while the VPN is on: [AppRoutes.DIRECT], [SiteRules.VPN] or
     * a connection's id. Without the VPN, only the first two say anything.
     */
    val target: String = AppRoutes.BLOCK,
    val on: Boolean = true,
) {
    /** Whether [o] is about the same traffic, whatever happens to it. */
    fun sameAs(o: Filter): Boolean = site == o.site && port == o.port && protocol == o.protocol

    /** It sends traffic another way, instead of blocking or allowing it. */
    val routes: Boolean get() = target != AppRoutes.BLOCK && target != ALLOW

    /** What it is about: "example.com", "1.2.3.4:443", "UDP port 443" or "Everything". */
    val label: String
        get() {
            val kind = if (protocol == Protocol.ANY) "" else protocol.name
            val place = when {
                site.isEmpty() -> return if (port > 0) "$kind port $port".trim().replaceFirstChar(Char::uppercase) else if (kind.isEmpty()) "Everything" else "All $kind"
                port == 0 -> site
                ':' in site -> "[$site]:$port"
                else -> "$site:$port"
            }
            return if (kind.isEmpty()) place else "$place $kind"
        }

    companion object {
        /** A [target]: goes the way it would without filters. An exception from a wider one. */
        const val ALLOW = "allow"

        /** What people type: 1.2.3.4, 10.0.0.0/8, example.com, example.com:443, :25, or * for everywhere. Null if it is none of these. */
        fun parse(text: String): Filter? {
            val t = text.trim().substringAfter("://").trimEnd('/')
            if (t.isEmpty()) return null
            val (host, port) = when {
                t.startsWith("[") -> t.substring(1).substringBefore(']') to t.substringAfter(']').removePrefix(":")
                t.count { it == ':' } == 1 -> t.substringBefore(':') to t.substringAfter(':').substringBefore('/')
                else -> t to ""
            }
            val p = if (port.isEmpty()) 0 else port.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            if (host == "*") return Filter(port = p)
            if (host.isEmpty()) return if (p == 0) null else Filter(port = p)
            if (':' in host) return ipv6(host)?.let { Filter(it, p) }
            return SiteText.parse(host).takeIf { it.bad.isEmpty() }?.sites?.singleOrNull()?.let { Filter(it, p) }
        }

        /** [s] as Java writes it, so that two ways to write one address are the same. */
        private fun ipv6(s: String): String? =
            if (s.any { it !in "0123456789abcdefABCDEF:." }) null else runCatching { InetAddress.getByName(s).hostAddress?.substringBefore('%') }.getOrNull()
    }
}

/**
 * The [Filter]s that hold for one app, made ready for looking things up: its [own], then those for [every] app.
 * In each, a site's name wins over an address, and that over what is about everywhere. Of two names the longer
 * wins, of two ranges the narrower, and then the one that says a port or a protocol.
 */
class Filters(own: List<Filter>, every: List<Filter> = emptyList()) {
    private class Ready(val filter: Filter) {
        val range = SiteText.range(filter.site)
        val v6 = ':' in filter.site
        val isAddress = range != null || v6
        val isName = filter.site.isNotEmpty() && !isAddress

        /** [ip] is [address] as a number, if it is IPv4. */
        fun fits(name: String?, address: String?, ip: Long?, port: Int, tcp: Boolean): Boolean {
            if (filter.port != 0 && filter.port != port || filter.protocol == (if (tcp) Protocol.UDP else Protocol.TCP)) return false
            return when {
                isName -> name != null && name.endsWith(filter.site) && (name.length == filter.site.length || name[name.length - filter.site.length - 1] == '.')
                v6 -> address == filter.site
                range != null -> ip != null && ip in range
                else -> true
            }
        }
    }

    private val lists: List<List<Ready>> = listOf(own, every).map { list ->
        list.filter { it.on }.map(::Ready).sortedWith(
            compareBy<Ready>({ if (it.isName) 0 else if (it.isAddress) 1 else 2 }, { if (it.isName) -it.filter.site.length else 0 }, { it.range?.size ?: 0L })
                .thenBy { if (it.filter.port != 0) 0 else 1 }.thenBy { if (it.filter.protocol != Protocol.ANY) 0 else 1 },
        )
    }.filter { it.isNotEmpty() }

    /** The one that holds for [port] at the site [name], or at [address], or null. Null for what isn't known. */
    fun find(name: String?, address: String?, port: Int, tcp: Boolean = true): Filter? = first(name, address, port, tcp)?.filter

    private fun first(name: String?, address: String?, port: Int, tcp: Boolean, of: List<List<Ready>> = lists): Ready? {
        val n = name?.lowercase()?.trimEnd('.')
        val ip = address?.takeIf { ':' !in it }?.let { SiteText.range(it)?.first }
        for (list in of) list.firstOrNull { it.fits(n, address, ip, port, tcp) }?.let { return it }
        return null
    }

    /** The site [name] has to be looked up, because its address may say more. */
    fun needsAddress(name: String?, port: Int, tcp: Boolean): Boolean = more(name, null, port, tcp, { it.isAddress }) { it.isName }

    /** Somebody has to find out what site is asked for at [address], because its name may say more. */
    fun needsName(address: String?, port: Int, tcp: Boolean): Boolean = more(null, address, port, tcp, { it.isName }) { false }

    /** Goes through the lists until one settles it: with something that [beats] what isn't known, or with nothing in it that is [about] that. */
    private fun more(name: String?, address: String?, port: Int, tcp: Boolean, about: (Ready) -> Boolean, beats: (Ready) -> Boolean): Boolean {
        for (list in lists) {
            val hit = first(name, address, port, tcp, listOf(list))
            if (hit != null && beats(hit)) return false
            if (list.any(about)) return true
            if (hit != null) return false
        }
        return false
    }

    companion object {
        @Volatile private var made: Pair<Map<String, List<Filter>>, Map<String, Filters>> = emptyMap<String, List<Filter>>() to emptyMap()

        /** Those of [app], with the ones for every app. Null if there are none. The same object until one changes. */
        fun of(app: String?): Filters? {
            val all = Store.vault.value.appRoutes.filters
            if (app == null || all.isEmpty()) return null
            val now = made.takeIf { it.first === all } ?: run {
                val every = all[AppRoutes.EVERY].orEmpty()
                (all to (all.mapValues { (a, own) -> if (a == AppRoutes.EVERY) Filters(emptyList(), own) else Filters(own, every) })).also { made = it }
            }
            return now.second[app] ?: now.second[AppRoutes.EVERY]
        }
    }
}
