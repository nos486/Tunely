package app.tunely.geo

import android.content.Context
import android.content.res.AssetManager
import app.tunely.data.LogBus
import app.tunely.data.Store
import app.tunely.service.TunnelHub
import app.tunely.vpn.DnsResolver
import app.tunely.vpn.DnsWire
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

data class GeoStatus(
    val ipRanges: Int = 0,
    val domains: Int = 0,
    /** When the lists were downloaded; 0 for the copy that ships with the app. */
    val updatedAt: Long = 0,
    val updating: Boolean = false,
    val error: String? = null,
)

/**
 * "Iran without VPN": Iran's domains from bootmortis/iran-hosted-domains (iran.dat, MIT) and its
 * address ranges from Loyalsoldier/geoip (dat/ir.dat, CC BY-SA 4.0). While the VPN is on, [app.tunely.vpn.DnsFront]
 * sends connections to these addresses and domains straight out of the phone instead of into the chain.
 *
 * A copy ships in assets/geo; [update] downloads the newest one into files/geo.
 */
object IranRules {
    private const val IP_FILE = "ir-ip.txt"
    private const val SITE_FILE = "ir-site.txt"
    private const val STALE_MS = 7L * 24 * 3600 * 1000

    private const val IP_CODE = "ir"
    private val IP_SOURCES = listOf(
        "https://raw.githubusercontent.com/Loyalsoldier/geoip/release/dat/ir.dat",
        "https://cdn.jsdelivr.net/gh/Loyalsoldier/geoip@release/dat/ir.dat",
    )

    /** In iran.dat, "ir" holds only .ir names; "all" is the whole .ir TLD plus the Iranian domains outside it. */
    private const val SITE_CODE = "all"
    private val SITE_SOURCES = listOf(
        "https://raw.githubusercontent.com/bootmortis/iran-hosted-domains/release/iran.dat",
        "https://cdn.jsdelivr.net/gh/bootmortis/iran-hosted-domains@release/iran.dat",
    )

    private var dir: File? = null
    private var assets: AssetManager? = null

    /** IPv4 ranges as [start0, end0, start1, end1, ...], sorted, merged, unsigned in a Long. */
    @Volatile private var ranges = LongArray(0)
    @Volatile private var suffixes: Set<String> = emptySet()
    @Volatile private var fulls: Set<String> = emptySet()
    @Volatile private var keywords: List<String> = emptyList()
    @Volatile private var loaded = false

    /** Addresses that a listed domain resolved to (IPv4 as Int → expiry), so they go direct too. */
    private val learned = ConcurrentHashMap<Int, Long>()

    private val _status = MutableStateFlow(GeoStatus())
    val status: StateFlow<GeoStatus> = _status

    val enabled: Boolean get() = Store.vault.value.bypassIran

    fun init(ctx: Context) {
        if (dir != null) return
        dir = File(ctx.filesDir, "geo").apply { mkdirs() }
        assets = ctx.applicationContext.assets
    }

    /** Loads the lists in the background, and refreshes them if they are over a week old. */
    fun warmUp(ctx: Context) {
        init(ctx)
        thread(isDaemon = true, name = "iran-rules") {
            ensureLoaded()
            val s = _status.value
            if (System.currentTimeMillis() - s.updatedAt > STALE_MS) runCatching { update() }
        }
    }

    @Synchronized
    fun ensureLoaded() {
        if (loaded) return
        try {
            load()
        } catch (e: Exception) {
            LogBus.w(null, "Iran lists could not be read: ${e.message}")
        }
        loaded = true
    }

    private fun open(name: String): Pair<InputStream, Long> {
        val f = dir?.let { File(it, name) }
        if (f != null && f.isFile && f.length() > 0) return f.inputStream() to f.lastModified()
        return (assets ?: throw IOException("not initialized")).open("geo/$name") to 0L
    }

    private fun load() {
        val (ipIn, ipTime) = open(IP_FILE)
        val cidrs = ipIn.bufferedReader().useLines { it.map(String::trim).filter(String::isNotEmpty).toList() }
        val (siteIn, siteTime) = open(SITE_FILE)
        val rules = siteIn.bufferedReader().useLines { it.map(String::trim).filter(String::isNotEmpty).toList() }
        apply(cidrs, rules, minOf(ipTime, siteTime))
    }

    private fun apply(cidrs: List<String>, rules: List<String>, time: Long) {
        ranges = buildRanges(cidrs)
        val suf = HashSet<String>()
        val full = HashSet<String>()
        val kw = ArrayList<String>()
        rules.forEach { r ->
            val v = r.substringAfter(':')
            when (r.substringBefore(':')) {
                "domain" -> suf += v
                "full" -> full += v
                "keyword" -> kw += v
            }
        }
        suffixes = suf
        fulls = full
        keywords = kw
        learned.clear()
        _status.value = _status.value.copy(ipRanges = ranges.size / 2, domains = suf.size + full.size + kw.size, updatedAt = time)
    }

    /** True when [host] (a name or an IPv4 literal) is in Iran. */
    fun matchesHost(host: String): Boolean {
        val ip = parseIpv4(host)
        return if (ip != null) matchesIp(ip) else matchesDomain(host)
    }

    fun matchesDomain(name: String): Boolean {
        if (!loaded) return false
        val n = name.lowercase().trimEnd('.')
        if (n in fulls) return true
        var i = 0
        var d = n
        while (true) {
            if (d in suffixes) return true
            i = d.indexOf('.')
            if (i < 0) break
            d = d.substring(i + 1)
        }
        return keywords.any { n.contains(it) }
    }

    /** [ip] is IPv4 as a signed Int, big-endian. */
    fun matchesIp(ip: Int): Boolean {
        if (!loaded) return false
        learned[ip]?.let { if (it > System.currentTimeMillis()) return true else learned.remove(ip) }
        return inRanges(ranges, ip.toLong() and 0xFFFFFFFFL)
    }

    fun matchesIp(addr: ByteArray): Boolean = addr.size == 4 && matchesIp(toInt(addr))

    /**
     * Notes the addresses in [answer] when [query] is for a listed domain, so connections to them go
     * direct even if the address itself isn't in the IP list (an Iranian site on a foreign CDN).
     * The question itself was asked the way the DNS settings say (through the tunnel, for example):
     * nothing about it leaves outside the chosen route.
     */
    fun learn(query: ByteArray, answer: ByteArray) {
        if (!enabled || !loaded) return
        if (DnsWire.questionType(query) != DnsWire.TYPE_A) return
        val name = DnsWire.questionName(query) ?: return
        if (!matchesDomain(name)) return
        val until = System.currentTimeMillis() + 10 * 60_000
        DnsWire.addresses(answer).forEach { a -> parseIpv4(a)?.let { learned[it] = until } }
    }

    /**
     * Downloads the newest lists (through the running chain if there is one, else directly; GitHub,
     * then jsDelivr), keeps only Iran's entries, and switches to them. Blocking; throws on failure.
     */
    fun update() {
        val d = dir ?: throw IOException("not initialized")
        _status.value = _status.value.copy(updating = true, error = null)
        try {
            val ipDat = fetch(IP_SOURCES)
            val siteDat = fetch(SITE_SOURCES)
            val cidrs = GeoDat.cidrs(ipDat, IP_CODE)
            val rules = GeoDat.domains(siteDat, SITE_CODE)
            if (cidrs.size < 100 || rules.size < 100) throw IOException("The downloaded lists look too small")
            writeAtomic(File(d, IP_FILE), cidrs.joinToString("\n") + "\n")
            writeAtomic(File(d, SITE_FILE), rules.joinToString("\n") + "\n")
            synchronized(this) {
                apply(cidrs, rules, System.currentTimeMillis())
                loaded = true
            }
            LogBus.ok(null, "Iran lists updated: ${cidrs.size} IP ranges, ${rules.size} domains")
            _status.value = _status.value.copy(updating = false)
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            LogBus.w(null, "Iran lists not updated: $msg")
            _status.value = _status.value.copy(updating = false, error = msg)
            throw e
        }
    }

    private fun writeAtomic(f: File, text: String) {
        val tmp = File(f.path + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) {
            f.writeText(text)
            tmp.delete()
        }
    }

    private fun fetch(urls: List<String>): ByteArray {
        val top = Store.chain.lastOrNull()?.let { TunnelHub.get(it.id)?.proxyPort } ?: 0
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

    private fun toInt(a: ByteArray): Int =
        ((a[0].toInt() and 0xFF) shl 24) or ((a[1].toInt() and 0xFF) shl 16) or ((a[2].toInt() and 0xFF) shl 8) or (a[3].toInt() and 0xFF)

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
