package app.tunely.geo

import app.tunely.Host
import app.tunely.data.LogBus
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.service.TunnelHub
import app.tunely.vpn.DnsResolver
import app.tunely.vpn.DnsWire
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/** One rule's lists, for the screens. */
data class GeoStatus(
    val ipRanges: Int = 0,
    val domains: Int = 0,
    /** When the lists were downloaded; 0 for the copy that ships with the app, or when there is none yet. */
    val updatedAt: Long = 0,
    val updating: Boolean = false,
    val error: String? = null,
)

/** The addresses and domains of one country or service. */
class SiteList(cidrs: List<String>, rules: List<String>) {
    /** IPv4 ranges as [start0, end0, start1, end1, ...], sorted, merged, unsigned in a Long. */
    private val ranges = GeoRules.buildRanges(cidrs)
    private val suffixes = HashSet<String>()
    private val fulls = HashSet<String>()
    private val keywords = ArrayList<String>()
    private val patterns = ArrayList<Regex>()

    init {
        rules.forEach { r ->
            val v = r.substringAfter(':')
            when (r.substringBefore(':')) {
                "domain" -> suffixes += v
                "full" -> fulls += v
                "keyword" -> keywords += v
                "regexp" -> runCatching { Regex(v) }.onSuccess { patterns += it }
            }
        }
    }

    val ipCount: Int get() = ranges.size / 2
    val domainCount: Int get() = suffixes.size + fulls.size + keywords.size + patterns.size

    /** [name] in lower case, without a dot at the end. */
    fun matchesDomain(name: String): Boolean {
        if (name in fulls) return true
        var d = name
        while (true) {
            if (d in suffixes) return true
            val i = d.indexOf('.')
            if (i < 0) break
            d = d.substring(i + 1)
        }
        return keywords.any { name.contains(it) } || patterns.any { it.containsMatchIn(name) }
    }

    /** [ip] is IPv4, unsigned. */
    fun matchesIp(ip: Long): Boolean = GeoRules.inRanges(ranges, ip)
}

/**
 * "Rules for sites": sends a country's or a service's traffic straight out of the phone, or to a
 * connection of its own. [app.tunely.vpn.DnsFront] asks [targetOf] about every connection while the
 * VPN is on; the rules themselves are [app.tunely.data.Vault.rules].
 *
 * The lists: Iran's domains from bootmortis/iran-hosted-domains (MIT), other domains from
 * v2fly/domain-list-community (MIT), addresses from Loyalsoldier/geoip (CC BY-SA 4.0). Iran's ship in
 * assets/geo; the others are downloaded into files/geo once there is a rule for them.
 *
 * When several rules match, services win over countries, and of two services the one with the
 * shorter list wins (YouTube over Google).
 */
object GeoRules {
    private const val STALE_MS = 7L * 24 * 3600 * 1000

    /** Each file on GitHub, then on jsDelivr. */
    private fun github(repo: String, file: String) =
        listOf("https://raw.githubusercontent.com/$repo/release/$file", "https://cdn.jsdelivr.net/gh/$repo@release/$file")

    private fun ipSource(name: String) = github("Loyalsoldier/geoip", "dat/$name.dat")

    /** In iran.dat, "ir" holds only .ir names; "all" is the whole .ir TLD plus the Iranian domains outside it. */
    private const val IRAN_LIST = "all"
    private val IRAN_SOURCE = github("bootmortis/iran-hosted-domains", "iran.dat")
    private val DOMAIN_SOURCE = github("v2fly/domain-list-community", "dlc.dat")

    /** The countries, besides Iran, whose sites have a list. The rest are known by their TLD and addresses. */
    private val COUNTRY_LISTS = mapOf("cn" to "cn", "ru" to "category-ru")

    private var dir: File? = null

    /** The lists read so far, by rule key. */
    @Volatile private var lists: Map<String, SiteList> = emptyMap()

    /** Addresses that a listed domain resolved to → its rule's key and when that expires, so they follow the rule too. */
    private val learned = ConcurrentHashMap<ByteBuffer, Pair<String, Long>>()

    private val _status = MutableStateFlow<Map<String, GeoStatus>>(emptyMap())
    val status: StateFlow<Map<String, GeoStatus>> = _status

    private fun setStatus(key: String, f: (GeoStatus) -> GeoStatus) = _status.update { it + (key to f(it[key] ?: GeoStatus())) }

    fun init() {
        if (dir != null) return
        dir = File(Host.current.files, "geo").apply { mkdirs() }
    }

    // ---- Matching ----

    private class Entry(val key: String, val target: String, val list: SiteList)

    /** The rules in the order they are tried, made again when a rule or a list changes. */
    private class Active(val rules: Map<String, String>, val lists: Map<String, SiteList>) {
        val entries = rules.mapNotNull { (key, target) -> lists[key]?.let { Entry(key, target, it) } }
            .sortedWith(compareBy({ SiteRules.isCountry(it.key) }, { it.list.domainCount }))
    }

    @Volatile private var active = Active(emptyMap(), emptyMap())

    private fun entries(): List<Entry> {
        val rules = Store.vault.value.rules
        val now = lists
        active.let { if (it.lists === now && it.rules == rules) return it.entries }
        return Active(rules, now).also { active = it }.entries
    }

    private fun entryOf(name: String): Entry? {
        val n = name.lowercase().trimEnd('.')
        return entries().firstOrNull { it.list.matchesDomain(n) }
    }

    /**
     * Where [host] (a name or an address) goes: a connection's id, AppRoutes.DIRECT or SiteRules.VPN.
     * Null when no rule is about it. Without [learned], an address is only looked for in the lists.
     */
    fun targetOf(host: String, learned: Boolean = true): String? {
        if (':' !in host && parseIpv4(host) == null) return entryOf(host)?.target
        return runCatching { InetAddress.getByName(host).address }.getOrNull()?.let { targetOf(it, learned) }
    }

    /** The same for an address. IPv6 ones are known only by the names that led to them. */
    fun targetOf(address: ByteArray, learned: Boolean = true): String? {
        val entries = entries()
        if (entries.isEmpty()) return null
        val a = ByteBuffer.wrap(address)
        if (learned) this.learned[a]?.let { (key, until) ->
            if (until > System.currentTimeMillis()) entries.firstOrNull { it.key == key }?.let { return it.target }
            else this.learned.remove(a)
        }
        if (address.size != 4) return null
        val ip = ByteBuffer.wrap(address).int.toLong() and 0xFFFFFFFFL
        return entries.firstOrNull { it.list.matchesIp(ip) }?.target
    }

    /**
     * Notes the addresses in [answer] when [query] is for a listed domain, so connections to them
     * follow its rule even if the address itself isn't in a list (an Iranian site on a foreign CDN).
     */
    fun learn(query: ByteArray, answer: ByteArray) {
        val type = DnsWire.questionType(query)
        if (type != DnsWire.TYPE_A && type != DnsWire.TYPE_AAAA) return
        learn(DnsWire.questionName(query) ?: return, DnsWire.addresses(answer))
    }

    /** Notes that the site [name] is at [addresses], if there is a rule for it. */
    fun learn(name: String, addresses: List<String>) {
        val key = entryOf(name)?.key ?: return
        val now = System.currentTimeMillis()
        if (learned.size > MAX_LEARNED) learned.values.removeIf { it.second < now }
        addresses.forEach { a ->
            runCatching { InetAddress.getByName(a).address }.onSuccess { learned[ByteBuffer.wrap(it)] = key to now + 10 * 60_000 }
        }
    }

    private const val MAX_LEARNED = 5_000

    // ---- Lists ----

    private fun ipFile(key: String) = "$key-ip.txt"
    internal fun siteFile(key: String) = "$key-site.txt"

    private fun ipName(key: String): String? = SiteRules.service(key)?.ips ?: key.takeIf { SiteRules.isCountry(it) }
    private fun hasDomains(key: String) = SiteRules.service(key) != null || key == SiteRules.IRAN || key in COUNTRY_LISTS

    /** The files [key]'s lists are kept in. */
    private fun files(key: String): List<String> =
        listOfNotNull(ipFile(key).takeIf { ipName(key) != null }, siteFile(key).takeIf { hasDomains(key) })

    /**
     * Reads the lists of the current rules in the background, and downloads those that are missing
     * or over a week old. [onlyMissing] leaves the old ones for another time.
     */
    fun sync(onlyMissing: Boolean = false) {
        thread(isDaemon = true, name = "geo-rules") {
            val keys = Store.vault.value.rules.keys
            keys.forEach { ensureLoaded(it) }
            runCatching {
                update {
                    val now = System.currentTimeMillis()
                    keys.filter { k -> missing(k) || !onlyMissing && now - age(k) > STALE_MS }
                }
            }
        }
    }

    /** When [key]'s lists were downloaded, or 0 if they weren't. */
    private fun age(key: String): Long = files(key).minOfOrNull { File(dir, it).lastModified() } ?: 0

    private fun missing(key: String): Boolean = key != SiteRules.IRAN && age(key) == 0L

    @Synchronized
    private fun ensureLoaded(key: String) {
        if (key in lists) return
        try {
            val names = files(key)
            val ips = if (ipFile(key) in names) read(ipFile(key)) else emptyList()
            val sites = if (siteFile(key) in names) read(siteFile(key)) else emptyList()
            // A download that isn't there yet; the TLD works without it.
            put(key, ips ?: emptyList(), sites ?: emptyList(), age(key))
        } catch (e: Exception) {
            LogBus.w(null, "The lists for ${SiteRules.name(key)} could not be read: ${e.message}")
        }
    }

    /** The lines of a list: the downloaded one, or for Iran the one in the app. Null if there is none. */
    internal fun read(name: String): List<String>? {
        val f = File(dir ?: throw IOException("not initialized"), name)
        val input = when {
            f.isFile && f.length() > 0 -> f.inputStream()
            name.startsWith(SiteRules.IRAN + "-") -> Host.current.asset("geo/$name")
            else -> return null
        }
        return input.bufferedReader().useLines { it.map(String::trim).filter(String::isNotEmpty).toList() }
    }

    @Synchronized
    internal fun put(key: String, cidrs: List<String>, rules: List<String>, time: Long) {
        val tld = key.takeIf { SiteRules.isCountry(it) }?.let { SiteRules.tld(it) }
        val list = SiteList(cidrs, if (tld != null) rules + "domain:$tld" else rules)
        lists = lists + (key to list)
        learned.clear()
        setStatus(key) { it.copy(ipRanges = list.ipCount, domains = list.domainCount, updatedAt = time) }
    }

    private val updateLock = Any()

    /** Downloads the newest lists of every rule. Blocking; throws if one of them failed. */
    fun updateAll() = update { Store.vault.value.rules.keys.toList() }

    /**
     * Downloads the lists of the rules [which] names, through the running chain if there is one, else
     * directly, and switches to them. One at a time: a second call waits, and only then asks [which].
     */
    private fun update(which: () -> List<String>) = synchronized(updateLock) {
        val keys = which()
        keys.forEach { k -> setStatus(k) { it.copy(updating = true, error = null) } }
        // Every service is in this one file, so it is downloaded once.
        val community = lazy { fetch(DOMAIN_SOURCE) }
        var failure: Exception? = null
        for (key in keys) {
            try {
                download(key, community)
                setStatus(key) { it.copy(updating = false) }
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                LogBus.w(null, "Lists for ${SiteRules.name(key)} not updated: $msg")
                setStatus(key) { it.copy(updating = false, error = msg) }
                failure = e
            }
        }
        failure?.let { throw it }
        Unit
    }

    private fun download(key: String, community: Lazy<ByteArray>) {
        val d = dir ?: throw IOException("not initialized")
        // Addresses are matched as IPv4 only.
        val cidrs = ipName(key)?.let { name -> GeoDat.cidrs(fetch(ipSource(name)), name).filter { ':' !in it } }
        val rules = when {
            key == SiteRules.IRAN -> GeoDat.domains(fetch(IRAN_SOURCE), IRAN_LIST)
            hasDomains(key) -> GeoDat.domains(community.value, SiteRules.service(key)?.list ?: COUNTRY_LISTS.getValue(key))
            else -> null
        }
        val least = if (key == SiteRules.IRAN) 100 else 1
        if (rules != null && rules.size < least || key == SiteRules.IRAN && cidrs.orEmpty().size < least) {
            throw IOException("The downloaded list looks too small")
        }
        if (cidrs != null) writeAtomic(File(d, ipFile(key)), cidrs.joinToString("\n", postfix = "\n"))
        if (rules != null) writeAtomic(File(d, siteFile(key)), rules.joinToString("\n", postfix = "\n"))
        put(key, cidrs.orEmpty(), rules.orEmpty(), System.currentTimeMillis())
        LogBus.ok(null, "Lists for ${SiteRules.name(key)} updated: ${cidrs.orEmpty().size} IP ranges, ${rules.orEmpty().size} domains")
    }

    internal fun writeAtomic(f: File, text: String) {
        val tmp = File(f.path + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) {
            f.writeText(text)
            tmp.delete()
        }
    }

    internal fun fetch(urls: List<String>): ByteArray {
        val top = Store.vault.value.let { it.chain.lastOrNull()?.id ?: it.proxies.firstOrNull()?.id }?.let { TunnelHub.get(it)?.proxyPort } ?: 0
        val ports = listOfNotNull(top.takeIf { it > 0 }, 0)
        var last: Exception? = null
        for (port in ports) for (url in urls) {
            try {
                return get(url, port)
            } catch (e: Exception) {
                last = e
            }
        }
        throw IOException("${urls.first().substringAfterLast('/')}: ${last?.message ?: "download failed"}", last)
    }

    /** A plain HTTP/1.1 GET over TLS, through the SOCKS5 proxy on [socksPort] when it isn't 0. */
    internal fun get(url: String, socksPort: Int, redirects: Int = 3, readTimeoutMs: Int = 30_000): ByteArray {
        val u = URI(url)
        val host = u.host ?: throw IOException("bad URL")
        val port = if (u.port > 0) u.port else 443
        DnsResolver.open(host, port, socksPort, tls = true).use { s ->
            s.soTimeout = readTimeoutMs
            val out = s.getOutputStream()
            out.write(
                ("GET ${u.rawPath}${u.rawQuery?.let { "?$it" } ?: ""} HTTP/1.1\r\n" +
                    "Host: $host\r\nUser-Agent: Tunely\r\nAccept: */*\r\nConnection: close\r\n\r\n").toByteArray(),
            )
            out.flush()
            val input = BufferedInputStream(s.getInputStream())
            val status = DnsResolver.readLine(input) ?: throw IOException("no answer from $host")
            val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("not HTTP")
            var length = -1
            var chunked = false
            var location: String? = null
            while (true) {
                val line = DnsResolver.readLine(input) ?: break
                if (line.isEmpty()) break
                val k = line.substringBefore(':').trim().lowercase()
                val v = line.substringAfter(':', "").trim()
                when (k) {
                    "content-length" -> length = v.toIntOrNull() ?: -1
                    "transfer-encoding" -> chunked = v.contains("chunked", true)
                    "location" -> location = v
                }
            }
            if (code in 300..399 && location != null && redirects > 0) {
                return get(u.resolve(location).toString(), socksPort, redirects - 1, readTimeoutMs)
            }
            if (code != 200) throw IOException("HTTP $code from $host")
            return when {
                chunked -> DnsResolver.readChunked(input)
                length >= 0 -> ByteArray(length).also { DataInputStream(input).readFully(it) }
                else -> input.readBytes()
            }
        }
    }

    // ---- IPv4 ranges ----

    /** Iran's addresses, from the list in the app or a newer one, whether or not there is a rule for Iran. */
    private val iran by lazy { buildRanges(read(ipFile(SiteRules.IRAN)).orEmpty()) }

    /** Whether [ip] is an IPv4 address in Iran. */
    fun inIran(ip: String): Boolean {
        val a = parseIpv4(ip) ?: return false
        return runCatching { inRanges(iran, a.toLong() and 0xFFFFFFFFL) }.getOrDefault(false)
    }

    fun parseIpv4(s: String): Int? {
        val p = s.split('.')
        if (p.size != 4) return null
        var v = 0
        for (x in p) {
            val n = x.toIntOrNull() ?: return null
            if (n !in 0..255) return null
            v = (v shl 8) or n
        }
        return v
    }

    /** IPv4 CIDRs to sorted, merged [start, end] pairs. IPv6 entries are skipped. */
    fun buildRanges(cidrs: List<String>): LongArray {
        val list = cidrs.mapNotNull { c ->
            val ip = parseIpv4(c.substringBefore('/')) ?: return@mapNotNull null
            val bits = c.substringAfter('/', "32").toIntOrNull()?.takeIf { it in 0..32 } ?: return@mapNotNull null
            val size = 1L shl (32 - bits)
            val start = (ip.toLong() and 0xFFFFFFFFL) and (size - 1).inv()
            start to start + size - 1
        }.sortedBy { it.first }
        val out = ArrayList<Long>()
        for ((s, e) in list) {
            if (out.isNotEmpty() && s <= out[out.size - 1] + 1) {
                if (e > out[out.size - 1]) out[out.size - 1] = e
            } else {
                out += s; out += e
            }
        }
        return out.toLongArray()
    }

    fun inRanges(r: LongArray, ip: Long): Boolean {
        var lo = 0
        var hi = r.size / 2 - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            when {
                ip < r[mid * 2] -> hi = mid - 1
                ip > r[mid * 2 + 1] -> lo = mid + 1
                else -> return true
            }
        }
        return false
    }
}
