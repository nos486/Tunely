package app.tunely.geo

import app.tunely.Host
import app.tunely.data.AdList
import app.tunely.data.LogBus
import app.tunely.data.Store
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.time.LocalDate
import kotlin.concurrent.thread

/** Many names, each also standing for all names under it. Only a number of 64 bits is kept of each, so 200,000 take less than 2 MB. */
class NameSet(hashes: LongArray) {
    private val sorted = hashes.sortedArray()
    val size: Int get() = sorted.size

    fun bytes(): ByteArray = ByteBuffer.allocate(sorted.size * 8).also { it.asLongBuffer().put(sorted) }.array()

    /** [name] in lower case, without a dot at the end. */
    fun covers(name: String): Boolean {
        // From the end, so that each part that a name in here may be is met on the way.
        var h = SEED
        for (i in name.indices.reversed()) {
            if (name[i] == '.' && sorted.binarySearch(h) >= 0) return true
            h = next(h, name[i])
        }
        return sorted.binarySearch(h) >= 0
    }

    companion object {
        private const val SEED = -0x340d631b7bdddcdbL
        private fun next(h: Long, c: Char) = (h xor c.code.toLong()) * 0x100000001b3L

        private fun hash(name: String): Long {
            var h = SEED
            for (i in name.indices.reversed()) h = next(h, name[i])
            return h
        }

        fun read(bytes: ByteArray) = NameSet(LongArray(bytes.size / 8).also { ByteBuffer.wrap(bytes).asLongBuffer().get(it) })

        /** Reads a list with a name on each line, alone or as in a hosts file. */
        fun parse(text: String): NameSet = NameSet(text.lineSequence().mapNotNull(::nameIn).map(::hash).distinct().toList().toLongArray())

        /** The name on a [line] of a list or that a user typed, or null. */
        fun nameIn(line: String): String? {
            val name = line.substringBefore('#').trim().split(' ', '\t').last().lowercase().trim('.')
            // Not a whole TLD, nor an address.
            if ('.' !in name || !name.all { it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '-' || it == '_' }) return null
            return name.takeIf { GeoRules.parseIpv4(it) == null }
        }
    }
}

/** How many names were looked up, and how many of them were not answered because they are for ads. */
@Serializable
data class AdCount(val asked: Long = 0, val blocked: Long = 0) {
    operator fun plus(o: AdCount) = AdCount(asked + o.asked, blocked + o.blocked)
}

@Serializable
data class AdHistory(
    /** By the day's number since 1970. */
    val days: Map<Long, AdCount> = emptyMap(),
    /** How often each name was blocked. The rarest are forgotten when there are too many. */
    val names: Map<String, Long> = emptyMap(),
) {
    fun last(n: Int, today: Long): AdCount = (today - n + 1..today).fold(AdCount()) { sum, d -> sum + (days[d] ?: AdCount()) }
    fun top(n: Int): List<Pair<String, Long>> = names.toList().sortedByDescending { it.second }.take(n)
}

/** One downloaded list. */
data class AdListStatus(val names: Int = 0, val updatedAt: Long = 0, val updating: Boolean = false, val error: String? = null)

/**
 * The ad blocker: names that are only for ads and trackers are not looked up, or not connected to where
 * the names are looked up at the far end. What is on is in [app.tunely.data.Vault.ads].
 *
 * The lists are HaGeZi's (GPL-3.0) and PersianBlocker's (AGPL-3.0). They are not part of the app: it downloads
 * them once the ad blocker is on, and again when they are over a week old.
 *
 * Like the data usage, the counts are saved every [SAVE_MS] at most, when something is counted. No timer runs for them.
 */
object AdBlock {
    private const val STALE_MS = 7L * 24 * 3600 * 1000
    private const val RETRY_MS = 5 * 60_000L
    private const val SAVE_MS = 10 * 60_000L
    private const val KEEP_DAYS = 30
    private const val MAX_NAMES = 1_000
    private const val IRAN = "iran"

    /** A browser that finds no such name leaves looking up names to the system, instead of a DNS server of its own (Firefox). */
    const val CANARY = "use-application-dns.net"

    private fun sources(key: String): List<String> = when (key) {
        IRAN -> both("MasterKia/PersianBlocker", "PersianBlockerHosts.txt")
        AdList.LIGHT.name -> both("hagezi/dns-blocklists", "wildcard/light-onlydomains.txt")
        AdList.PRO.name -> both("hagezi/dns-blocklists", "wildcard/pro-onlydomains.txt")
        else -> both("hagezi/dns-blocklists", "wildcard/multi-onlydomains.txt")
    }

    private fun both(repo: String, file: String) =
        listOf("https://raw.githubusercontent.com/$repo/main/$file", "https://cdn.jsdelivr.net/gh/$repo@main/$file")

    private val json = Json { ignoreUnknownKeys = true }
    private var dir: File? = null

    /** The lists read so far, by key. */
    @Volatile private var lists: Map<String, NameSet> = emptyMap()
    @Volatile private var triedAt = 0L

    private val _status = MutableStateFlow(AdListStatus())
    /** The lists in use, taken together. */
    val status: StateFlow<AdListStatus> = _status

    private val days = HashMap<Long, AdCount>()
    private val names = HashMap<String, Long>()
    private var changed = false
    private var savedAt = 0L
    private var countedOn = 0L

    fun init() {
        if (dir != null) return
        val d = File(Host.current.files, "ads").apply { mkdirs() }
        dir = d
        val h = runCatching { json.decodeFromString(AdHistory.serializer(), File(d, "counts.json").readText()) }.getOrDefault(AdHistory())
        synchronized(days) {
            days += h.days
            names += h.names
            savedAt = System.currentTimeMillis()
        }
    }

    // ---- Matching ----

    val on: Boolean get() = Store.vault.value.ads.on

    private fun keys(): List<String> = Store.vault.value.ads.let { listOfNotNull(it.list.name, IRAN.takeIf { _ -> it.iran }) }

    /** Whether [name] is for ads, and not one that the user allows. */
    fun blocks(name: String): Boolean {
        val ads = Store.vault.value.ads
        if (!ads.on) return false
        val n = name.lowercase().trimEnd('.')
        val now = lists
        val keys = keys()
        // It could not be downloaded when it was turned on.
        if (keys.any { it !in now } && System.currentTimeMillis() - triedAt !in 0..RETRY_MS) sync()
        return keys.any { now[it]?.covers(n) == true } && !allows(ads.allowed, n)
    }

    private fun allows(allowed: Set<String>, name: String): Boolean =
        allowed.isNotEmpty() && generateSequence(name) { it.substringAfter('.', "").ifEmpty { null } }.any { it in allowed }

    /** An app wants to know where [name] is. True if it is for ads. Both are counted. */
    fun stops(name: String): Boolean {
        if (!on) return false
        return blocks(name).also { count(name, it) }
    }

    /** The same for a name that was, or may have been, counted when it was looked up. Only a blocked one is counted. */
    fun stopsLate(name: String): Boolean = blocks(name).also { if (it) count(name, true) }

    // ---- Counts ----

    internal fun count(name: String, blocked: Boolean, today: Long = LocalDate.now().toEpochDay()) {
        val now = System.currentTimeMillis()
        val newDay: Boolean
        val save: Boolean
        synchronized(days) {
            newDay = countedOn != 0L && countedOn != today
            countedOn = today
            days[today] = (days[today] ?: AdCount()) + AdCount(1, if (blocked) 1 else 0)
            if (blocked) {
                names.merge(name.lowercase().trimEnd('.'), 1L, Long::plus)
                if (names.size > MAX_NAMES) names.keys.retainAll(names.entries.sortedByDescending { it.value }.take(MAX_NAMES / 2).mapTo(HashSet()) { it.key })
            }
            if (newDay) days.keys.removeIf { it <= today - KEEP_DAYS }
            changed = true
            save = now - savedAt !in 0..SAVE_MS
        }
        if (save) save(now)
        // The VPN may be up for weeks.
        if (newDay) sync()
    }

    /** The counts as they are now. */
    fun history(): AdHistory = synchronized(days) { AdHistory(days.toMap(), names.toMap()) }

    @Synchronized
    fun save(now: Long = System.currentTimeMillis()) {
        val d = dir ?: return
        synchronized(days) {
            savedAt = now
            if (!changed) return
            changed = false
        }
        runCatching { GeoRules.writeAtomic(File(d, "counts.json"), json.encodeToString(AdHistory.serializer(), history())) }
            .onFailure { LogBus.w(null, "The counts of the ad blocker were not saved: ${it.message}") }
    }

    fun clearCounts() {
        synchronized(days) {
            days.clear()
            names.clear()
            changed = true
        }
        save()
    }

    // ---- Lists ----

    private fun file(key: String) = File(dir ?: throw IOException("not initialized"), "$key.bin")

    private val updateLock = Any()

    /** Reads the lists in use in the background, and downloads those that are missing or old, or with [all] every one. */
    fun sync(all: Boolean = false) {
        if (!on || dir == null) return
        triedAt = System.currentTimeMillis()
        thread(isDaemon = true, name = "ad-lists") { synchronized(updateLock) { update(all) } }
    }

    private fun update(all: Boolean) {
        val keys = keys()
        for (k in keys) if (k !in lists) runCatching { file(k).takeIf { it.length() > 0 }?.readBytes()?.let { put(k, NameSet.read(it)) } }
        // Those that were chosen before only take memory.
        lists = lists.filterKeys { it in keys }
        show(keys)
        val now = System.currentTimeMillis()
        val old = keys.filter { all || it !in lists || now - file(it).lastModified() !in 0..STALE_MS }
        if (old.isEmpty()) return
        _status.update { it.copy(updating = true, error = null) }
        var error: String? = null
        for (k in old) try {
            val set = NameSet.parse(GeoRules.fetch(sources(k)).decodeToString())
            if (set.size < 100) throw IOException("The downloaded list looks too small")
            val f = file(k)
            val tmp = File(f.path + ".tmp")
            tmp.writeBytes(set.bytes())
            if (!tmp.renameTo(f)) throw IOException("The list could not be saved")
            put(k, set)
            LogBus.ok(null, "Ad blocker: list updated, ${set.size} names")
        } catch (e: Exception) {
            error = e.message ?: e.javaClass.simpleName
            LogBus.w(null, "Ad blocker: a list was not updated: $error")
        }
        show(keys)
        _status.update { it.copy(updating = false, error = error) }
    }

    internal fun put(key: String, set: NameSet) {
        lists = lists + (key to set)
    }

    private fun show(keys: List<String>) = _status.update { s ->
        s.copy(names = keys.sumOf { lists[it]?.size ?: 0 }, updatedAt = keys.minOfOrNull { file(it).lastModified() } ?: 0)
    }
}
