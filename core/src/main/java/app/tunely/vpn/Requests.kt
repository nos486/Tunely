package app.tunely.vpn

import app.tunely.Host
import app.tunely.data.AppRoutes
import app.tunely.data.Filter
import app.tunely.data.Filters
import app.tunely.data.LogBus
import app.tunely.data.Store
import java.io.File
import java.time.LocalDate
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One connection of an app, or what it sends to one place over UDP, as it is now. */
data class Request(
    val id: Long,
    val app: String,
    /** When it began, in ms since 1970. */
    val time: Long,
    val tcp: Boolean,
    /** The site, if it is known. */
    val name: String?,
    /** The address, if it is known: often only the far end of the VPN looks it up. */
    val ip: String?,
    val port: Int,
    val up: Long,
    val down: Long,
    val state: Requests.State,
    val why: Requests.Why?,
    /** What it says, where that isn't encrypted, such as "GET /index.html". */
    val says: String?,
    /** It is encrypted with TLS. */
    val tls: Boolean,
    /** The way it went, as a filter's target has it, or null if it never got that far. */
    val way: String? = null,
) {
    val host: String get() = name ?: ip ?: "?"
    val blocked: Boolean get() = state == Requests.State.BLOCKED
    val protocol: String get() = if (tls) "TLS" else if (says != null) "HTTP" else if (tcp) "TCP" else if (port == 443) "QUIC" else "UDP"
}

/** One place that an app talks to: all its requests to a site, or to an address without a name, and a port. */
data class Destination(
    val host: String,
    val port: Int,
    /** Every address that was seen for it. */
    val ips: List<String>,
    val apps: List<String>,
    val requests: Int,
    val blocked: Int,
    val up: Long,
    val down: Long,
    val last: Long,
    val protocol: String,
)

/** How many requests there were, and how many of them were blocked. */
@Serializable
data class RequestCount(val all: Long = 0, val blocked: Long = 0) {
    operator fun plus(o: RequestCount) = RequestCount(all + o.all, blocked + o.blocked)
}

/**
 * What the apps that the user looks at ([app.tunely.data.Vault.records]) ask for. [DnsFront] tells of each
 * connection. The last [KEEP] are kept in memory only, since they say a lot about somebody; how many there
 * were on each day is saved. For all other apps nothing here runs.
 */
object Requests {
    enum class State { OPEN, DONE, BLOCKED, FAILED }

    /** Why one was blocked, or failed. */
    enum class Why {
        /** The app has no internet at all. */
        APP,
        /** The user blocked this place for the app. */
        DENIED,
        /** The ad blocker knows it. */
        AD,
        /** A rule for sites blocks it. */
        RULE,
        /** The connection it has to go through isn't there, or can't reach it. */
        UNREACHABLE,
    }

    const val KEEP = 3_000
    const val KEEP_DAYS = 30
    private const val SAVE_MS = 10 * 60_000L
    private const val NAMES = 5_000
    private const val NAME_MS = 60 * 60_000L
    private const val MAX_SAYS = 300
    private val HTTP = Regex("(GET|POST|PUT|HEAD|DELETE|OPTIONS|PATCH|CONNECT) (\\S+) HTTP/1\\.[01]")

    private val json = Json { ignoreUnknownKeys = true }
    private val ids = AtomicLong()
    private val recent = ArrayDeque<Live>()

    /** By the day's number since 1970, then by app. */
    private var counts: Map<Long, Map<String, RequestCount>>? = null
    private var changed = false
    private var savedAt = 0L

    /** The file that is being written, if any. */
    @Volatile var dump: Dump? = null
        private set

    /** One that is being recorded. The threads that carry its two directions tell what passes. */
    class Live internal constructor(val app: String, val tcp: Boolean, host: String, val port: Int) {
        val id = ids.incrementAndGet()
        val time = System.currentTimeMillis()
        @Volatile var name: String? = if (Socks5Client.isIpLiteral(host)) nameAt(host) else host
            private set
        @Volatile var ip: String? = host.takeIf(Socks5Client::isIpLiteral)
            private set
        private val up = AtomicLong()
        private val down = AtomicLong()
        @Volatile private var state = State.OPEN
        @Volatile private var why: Why? = null
        @Volatile private var says: String? = null
        @Volatile private var tls = false
        /** The way it goes: a connection's id, [AppRoutes.DIRECT] or [app.tunely.data.SiteRules.VPN]. */
        @Volatile var way: String? = null
        /** The target of the filter that sent it there, if one did. */
        @Volatile var rule: String? = null
        /** Ends the connection itself. */
        @Volatile var cut: (() -> Unit)? = null

        val blocked: Boolean get() = state == State.BLOCKED

        /** The site's name turned out to be [name]. */
        fun named(name: String) {
            this.name = name
        }

        /** It was found at [address]. */
        fun at(address: String) {
            ip = address
        }

        /** The app sends the first [n] bytes of [buf] after [from]. */
        fun sent(buf: ByteArray, n: Int, from: Int) {
            if (up.getAndAdd(n.toLong()) == 0L && tcp) look(buf, from, n)
            dump?.data(this, true, buf, from, n)
        }

        fun sent(buf: ByteArray, n: Int) = sent(buf, n, 0)

        fun got(buf: ByteArray, n: Int) = got(buf, n, 0)

        fun got(buf: ByteArray, n: Int, from: Int) {
            down.addAndGet(n.toLong())
            dump?.data(this, false, buf, from, n)
        }

        private fun look(buf: ByteArray, from: Int, n: Int) {
            if (n < 5) return
            if (buf[from].toInt() == 22 && buf[from + 1].toInt() == 3) {
                tls = true
                TlsHello.serverName(buf.copyOfRange(from, from + n))?.let(::named)
                return
            }
            val lines = String(buf, from, minOf(n, 4_096), Charsets.ISO_8859_1).lineSequence()
            val (method, path) = HTTP.matchEntire(lines.first())?.destructured ?: return
            says = "$method $path".take(MAX_SAYS)
            lines.drop(1).takeWhile { it.isNotEmpty() }.firstOrNull { it.startsWith("host:", ignoreCase = true) }
                ?.substringAfter(':')?.trim()?.substringBefore(':')?.lowercase()?.takeIf { it.isNotEmpty() && !Socks5Client.isIpLiteral(it) }?.let(::named)
        }

        fun end() = finish(State.DONE, null)

        fun fail() = finish(State.FAILED, Why.UNREACHABLE)

        fun refuse(why: Why) = finish(State.BLOCKED, why)

        private fun finish(to: State, why: Why?) {
            synchronized(this) {
                if (state != State.OPEN) return
                state = to
                this.why = why
            }
            if (to == State.BLOCKED) count(app, RequestCount(blocked = 1))
            dump?.end(this, to != State.DONE)
        }

        internal fun filter(): Filter? = Filters.of(app)?.find(name, ip, port, tcp)

        internal val open: Boolean get() = state == State.OPEN

        fun now() = Request(id, app, time, tcp, name, ip, port, up.get(), down.get(), state, why, says, tls, way)
    }

    /** Notes a new connection of [app] to [host], a name or an address. Null if nobody looks at that app. */
    fun begin(app: String?, tcp: Boolean, host: String, port: Int): Live? {
        if (app == null || !Store.vault.value.records(app)) return null
        val live = Live(app, tcp, host, port)
        synchronized(recent) {
            recent.addLast(live)
            if (recent.size > KEEP) recent.removeFirst()
        }
        count(app, RequestCount(all = 1))
        return live
    }

    /** The last ones of [app], or of all apps, the newest first. */
    fun list(app: String? = null): List<Request> =
        synchronized(recent) { recent.toList() }.asReversed().filter { app == null || it.app == app }.map { it.now() }

    /** The same by where they went, the last used place first. */
    fun destinations(list: List<Request>): List<Destination> = list.groupBy { it.host to it.port }.map { (to, all) ->
        Destination(
            to.first, to.second, all.mapNotNull { it.ip }.distinct(), all.map { it.app }.distinct(), all.size, all.count { it.blocked },
            all.sumOf { it.up }, all.sumOf { it.down }, all.maxOf { it.time }, all.first().protocol,
        )
    }.sortedByDescending { it.last }

    /** After the user changed a filter: ends what is open to where the app may not go, or goes another way from now on. */
    fun recheck() {
        val vpn = Store.vault.value.chain.lastOrNull()?.vpn == true
        synchronized(recent) { recent.toList() }.filter { it.open }.forEach { live ->
            val now = live.filter()
            if (now?.target == AppRoutes.BLOCK) live.refuse(Why.DENIED)
            // Over UDP, each datagram is looked at anew.
            else if (!vpn || !live.tcp || now?.takeIf { it.routes }?.target == live.rule) return@forEach
            runCatching { live.cut?.invoke() }
        }
    }

    fun clear() {
        synchronized(recent) { recent.clear() }
        names.clear()
        synchronized(this) {
            counts = emptyMap()
            changed = true
        }
        save()
    }

    // ---- Names ----

    private val names = ConcurrentHashMap<String, Pair<String, Long>>()

    /** Notes which site the addresses in a DNS [answer] belong to, for connections that only say the address. */
    fun learn(query: ByteArray, answer: ByteArray) {
        if (!Store.vault.value.looks) return
        val name = DnsWire.questionName(query)?.takeIf { it.isNotEmpty() } ?: return
        val now = System.currentTimeMillis()
        if (names.size > NAMES) names.values.removeIf { it.second < now }
        if (names.size > NAMES) names.clear()
        DnsWire.addresses(answer).forEach { names[it] = name to now + NAME_MS }
    }

    /** The site that was last found at [address], if any. */
    fun nameAt(address: String): String? = names[address]?.takeIf { it.second > System.currentTimeMillis() }?.first

    // ---- Counts ----

    private val file: File get() = File(Host.current.files, "requests.json")

    private fun loaded(): Map<Long, Map<String, RequestCount>> = counts
        ?: runCatching { json.decodeFromString<Map<Long, Map<String, RequestCount>>>(file.readText()) }.getOrDefault(emptyMap()).also { counts = it }

    private fun count(app: String, n: RequestCount) {
        val now = System.currentTimeMillis()
        val due = synchronized(this) {
            val today = LocalDate.now().toEpochDay()
            val day = loaded()[today].orEmpty()
            counts = loaded().filterKeys { it > today - KEEP_DAYS } + (today to day + (app to (day[app] ?: RequestCount()) + n))
            changed = true
            now - savedAt !in 0..SAVE_MS
        }
        if (due) save(now)
    }

    /** How many there were in the last [days] days, of [app] or of all. */
    @Synchronized
    fun count(days: Int, app: String? = null, today: Long = LocalDate.now().toEpochDay()): RequestCount =
        loaded().filterKeys { it in today - days + 1..today }.values.flatMap { d -> if (app == null) d.values else listOfNotNull(d[app]) }.fold(RequestCount(), RequestCount::plus)

    @Synchronized
    fun save(now: Long = System.currentTimeMillis()) {
        savedAt = now
        if (!changed) return
        try {
            val tmp = File(file.path + ".tmp")
            tmp.writeText(json.encodeToString(loaded()))
            if (!tmp.renameTo(file)) throw java.io.IOException("could not replace the old file")
            changed = false
        } catch (e: Exception) {
            LogBus.w(null, "The number of requests was not saved: ${e.message}")
        }
    }

    // ---- Dump ----

    /** Writes what passes from now on to [to], of [app] only if that isn't null. Ends the last one. */
    @Synchronized
    fun startDump(to: File, app: String?) {
        stopDump()
        dump = Dump(to, app)
    }

    /** Ends the file. Returns what was written, or null if nothing was being written. */
    @Synchronized
    fun stopDump(): Dump? {
        val d = dump ?: return null
        dump = null
        d.close()
        return d
    }
}
