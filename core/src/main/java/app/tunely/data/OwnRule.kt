package app.tunely.data

import app.tunely.vpn.VpnConfig
import kotlinx.serialization.Serializable
import java.net.IDN

/**
 * A rule for addresses and sites that the user typed in ("My lists"). It wins over the rules for
 * services and countries; of two such rules, the one with the narrower range or the longer name
 * wins, so a part of a range can go another way than the rest.
 */
@Serializable
data class OwnRule(
    val id: String = newId(),
    val name: String = "",
    /** As [SiteText.parse] writes them: 10.0.0.0/8, 1.2.3.4-1.2.3.9, or example.com with all under it. */
    val sites: List<String> = emptyList(),
    /** A connection's id, [AppRoutes.DIRECT], [AppRoutes.BLOCK] or [SiteRules.VPN]. */
    val target: String = AppRoutes.DIRECT,
    val on: Boolean = true,
) {
    val displayName: String get() = name.ifBlank { sites.firstOrNull() ?: "Empty list" }
}

/** IPv4 addresses from [first] to [last], unsigned. */
data class IpRange(val first: Long, val last: Long) {
    val size: Long get() = last - first + 1
    operator fun contains(ip: Long): Boolean = ip in first..last
    fun meets(o: IpRange): Boolean = first <= o.last && o.first <= last
}

/** What people type into a rule of their own. */
object SiteText {
    /** [bad] holds the parts that are neither an address, a range nor a site. */
    class Parsed(val sites: List<String>, val bad: List<String>)

    /** One or more addresses and sites, separated by spaces, commas or new lines. A line's part after # is a remark. */
    fun parse(text: String): Parsed {
        val sites = LinkedHashSet<String>()
        val bad = ArrayList<String>()
        text.lineSequence().map { it.substringBefore('#') }.joinToString(" ")
            .replace(DASH, "-").split(SEPARATORS).filter { it.isNotEmpty() }
            .forEach { word -> one(word)?.let { sites += it } ?: run { bad += word } }
        return Parsed(sites.toList(), bad)
    }

    private fun one(word: String): String? {
        val w = word.trim('"', '\'').substringAfter("://")
        // Nothing but digits and what stands between them: meant as an address, never as a site.
        if (w.isNotEmpty() && w.all { it.isDigit() || it in "./-" }) return range(w)?.let { w }
        val host = w.substringBefore('/').substringBefore(':').removePrefix("*").trim('.').lowercase()
        val ascii = runCatching { IDN.toASCII(host) }.getOrNull() ?: return null
        if (ascii.length > 253 || ascii.none { it.isLetter() } && !ascii.contains("xn--")) return if (range(ascii) != null) ascii else null
        return ascii.takeIf { it.split('.').all(LABEL::matches) }
    }

    /** The range that [site] stands for, or null if it is a name. */
    fun range(site: String): IpRange? {
        val dash = site.indexOf('-')
        if (dash > 0) {
            val a = address(site.substring(0, dash)) ?: return null
            val b = address(site.substring(dash + 1)) ?: return null
            return IpRange(a, b).takeIf { a <= b }
        }
        val a = address(site.substringBefore('/')) ?: return null
        val bits = if ('/' in site) site.substringAfter('/').toIntOrNull()?.takeIf { it in 0..32 } ?: return null else 32
        val size = 1L shl (32 - bits)
        val first = a and (size - 1).inv()
        return IpRange(first, first + size - 1)
    }

    private fun address(s: String): Long? {
        val p = s.split('.')
        if (p.size != 4) return null
        return p.fold(0L) { v, x ->
            if (x.isEmpty() || x.length > 3 || !x.all { it in '0'..'9' }) return null
            (v shl 8) or (x.toLong().takeIf { it <= 255 } ?: return null)
        }
    }

    private val PRIVATE = VpnConfig.PRIVATE_V4.mapNotNull(::range)

    /** Has [site] to do with private addresses, which otherwise stay on the local network? */
    fun isPrivate(site: String): Boolean = range(site)?.let { r -> PRIVATE.any(r::meets) } == true

    private val DASH = Regex("""(?<=\d)[ \t]*[-–][ \t]*(?=\d+\.)""")
    private val SEPARATORS = Regex("""[\s,;،]+""")
    private val LABEL = Regex("""[a-z0-9_]([a-z0-9_-]{0,61}[a-z0-9_])?""")
}
