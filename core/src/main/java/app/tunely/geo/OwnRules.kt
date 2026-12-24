package app.tunely.geo

import app.tunely.data.IpRange
import app.tunely.data.OwnRule
import app.tunely.data.SiteText
import app.tunely.data.Store
import app.tunely.vpn.DnsWire
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/** The user's own rules ([OwnRule]) made ready for looking things up. */
class OwnRules(rules: List<OwnRule>) {
    private val ranges = ArrayList<Pair<IpRange, String>>()
    private val names = HashMap<String, String>()

    init {
        for (r in rules) if (r.on) for (s in r.sites) {
            val range = SiteText.range(s)
            if (range != null) ranges += range to r.target else names.putIfAbsent(s, r.target)
        }
        // The narrowest is found first. The sort keeps the user's order among equals.
        ranges.sortBy { it.first.size }
    }

    val isEmpty: Boolean get() = ranges.isEmpty() && names.isEmpty()

    /** A name without a rule can still have an address with one. */
    val hasRanges: Boolean get() = ranges.isNotEmpty()

    /** Where the site [name] goes, or null. */
    fun ofName(name: String): String? {
        if (names.isEmpty()) return null
        var d = name.lowercase().trimEnd('.')
        while (true) {
            names[d]?.let { return it }
            val i = d.indexOf('.')
            if (i < 0) return null
            d = d.substring(i + 1)
        }
    }

    fun ofAddress(address: ByteArray): String? {
        learned[ByteBuffer.wrap(address)]?.let { (name, until) -> if (until > System.currentTimeMillis()) ofName(name)?.let { return it } }
        if (ranges.isEmpty() || address.size != 4) return null
        val ip = ByteBuffer.wrap(address).int.toLong() and 0xFFFFFFFFL
        return ranges.firstOrNull { ip in it.first }?.second
    }

    companion object {
        private const val MAX_LEARNED = 5_000
        private const val LEARNED_MS = 10 * 60_000L

        @Volatile private var made: Pair<List<OwnRule>, OwnRules> = emptyList<OwnRule>() to OwnRules(emptyList())

        /** The rules as they are now. */
        val now: OwnRules
            get() {
                val rules = Store.vault.value.ownRules
                made.let { if (it.first == rules) return it.second }
                return OwnRules(rules).also { made = rules to it }
            }

        /** Addresses that a site with a rule was found at → its name and when that is forgotten. */
        private val learned = ConcurrentHashMap<ByteBuffer, Pair<String, Long>>()

        /** Notes what the DNS [answer] says about a site with a rule, for the connections to it that follow. */
        fun learn(query: ByteArray, answer: ByteArray) {
            val name = DnsWire.questionName(query) ?: return
            if (now.ofName(name) == null) return
            val t = System.currentTimeMillis()
            if (learned.size > MAX_LEARNED) learned.values.removeIf { it.second < t }
            DnsWire.addresses(answer).forEach { a ->
                runCatching { InetAddress.getByName(a).address }.onSuccess { learned[ByteBuffer.wrap(it)] = name to t + LEARNED_MS }
            }
        }
    }
}
