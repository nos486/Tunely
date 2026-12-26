package app.tunely.data

import app.tunely.Host
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.time.LocalDate

/** Bytes, or bytes a second. */
@Serializable
data class Used(val up: Long = 0, val down: Long = 0) {
    val total: Long get() = up + down
    operator fun plus(o: Used) = Used(up + o.up, down + o.down)
}

/** What each app used on each day, and when it last used the internet for more than a sign of life. Apps are Android packages, or paths on a Mac. */
@Serializable
data class UsageHistory(
    /** By the day's number since 1970. */
    val days: Map<Long, Map<String, Used>> = emptyMap(),
    val last: Map<String, Long> = emptyMap(),
) {
    /** Each app's use in the last [n] days, [today] included. The one that used the most comes first. */
    fun apps(n: Int, today: Long): List<Pair<String, Used>> {
        val sum = HashMap<String, Used>()
        for (d in today - n + 1..today) days[d]?.forEach { (app, u) -> sum[app] = (sum[app] ?: Used()) + u }
        return sum.toList().sortedByDescending { it.second.total }
    }

    /** The last [n] days one by one, today last: of all apps, or of [app]. */
    fun daily(n: Int, today: Long, app: String? = null): List<Used> = (today - n + 1..today).map { d ->
        val all = days[d].orEmpty()
        if (app != null) all[app] ?: Used() else all.values.fold(Used(), Used::plus)
    }
}

/**
 * How much each app uses the internet through the VPN: now, and on each of the last [KEEP_DAYS] days.
 *
 * Made to cost no battery. The bytes are counted where they pass anyway; here they arrive as sums
 * ([report]), every second only while somebody looks ([watch]). The file is written every
 * [SAVE_MS] at most, when a report comes in, and when the VPN stops. No timer runs for it.
 */
object Usage {
    const val KEEP_DAYS = 90
    private const val SAVE_MS = 10 * 60_000L

    /** Sums further apart than this say nothing about the speed now. */
    private const val SPEED_MS = 5_000L
    private const val ACTIVE_MS = 10_000L

    private val json = Json { ignoreUnknownKeys = true }

    private val _history = MutableStateFlow(UsageHistory())
    val history: StateFlow<UsageHistory> = _history

    /**
     * Bytes a second of the apps that use the internet now. Those that did in the last [ACTIVE_MS] are
     * in it too, and the order is that of their use over some seconds, so that a list of them stays calm.
     */
    private val _speeds = MutableStateFlow<List<Pair<String, Used>>>(emptyList())
    val speeds: StateFlow<List<Pair<String, Used>>> = _speeds

    /** What [speeds] is ordered by. */
    private var weights: Map<String, Double> = emptyMap()

    /** Something counts, so what is not in [speeds] does not use the internet. */
    private val _counting = MutableStateFlow(false)
    val counting: StateFlow<Boolean> = _counting

    /** How many are looking at [speeds]. */
    private val _watchers = MutableStateFlow(0)
    val watchers: StateFlow<Int> = _watchers

    /** Makes a [report] now. */
    @Volatile private var source: (() -> Unit)? = null

    private var file: File? = null
    private var changed = false
    private var savedAt = 0L
    private var seen: Map<String, Used> = emptyMap()
    private var seenAt = 0L

    /** When each app in [speeds] last sent or received anything. */
    private var moved: Map<String, Long> = emptyMap()

    @Synchronized
    fun init() {
        val f = File(Host.current.files, "usage.json")
        file = f
        savedAt = System.currentTimeMillis()
        _history.value = runCatching { json.decodeFromString(UsageHistory.serializer(), f.readText()) }.getOrDefault(UsageHistory())
    }

    /** Something counts from now on. [report] is asked every second while somebody looks; null if reports come by themselves. */
    fun started(report: (() -> Unit)?) {
        source = report
        _counting.value = true
    }

    /**
     * [sums] is what each app has used since the program started, and [last] when each was last really
     * used, or 0. Without it, that is now for all that sent or received anything since the last report.
     */
    @Synchronized
    fun report(sums: Map<String, Used>, last: Map<String, Long>? = null, now: Long = System.currentTimeMillis(), today: Long = LocalDate.now().toEpochDay()) {
        val new = HashMap<String, Used>()
        sums.forEach { (app, s) ->
            val old = seen[app] ?: Used()
            val u = Used((s.up - old.up).coerceAtLeast(0), (s.down - old.down).coerceAtLeast(0))
            if (u.total > 0) new[app] = u
        }
        val ms = now - seenAt
        seen = sums
        seenAt = now
        if (new.isNotEmpty()) {
            _history.update { h ->
                val day = h.days[today].orEmpty()
                val days = h.days.filterKeys { it > today - KEEP_DAYS } + (today to day + new.mapValues { (app, u) -> (day[app] ?: Used()) + u })
                val known = days.values.flatMapTo(HashSet()) { it.keys }
                UsageHistory(days, (h.last + usedAt(new.keys, last, h.last, now)).filterKeys { it in known })
            }
            changed = true
        }
        if (ms in 1..SPEED_MS) {
            moved = (moved + new.mapValues { now }).filterValues { now - it <= ACTIVE_MS }
            val apps = (weights.keys + new.keys).filter { it in moved }
            val speeds = apps.associateWith { app -> new[app]?.let { Used(it.up * 1000 / ms, it.down * 1000 / ms) } ?: Used() }
            weights = speeds.mapValues { (app, s) -> (weights[app] ?: 0.0) * 0.8 + s.total }
            _speeds.value = speeds.toList().sortedByDescending { weights[it.first] }
        } else noSpeeds()
        if (now - savedAt !in 0..SAVE_MS) save(now)
    }

    private fun usedAt(apps: Set<String>, last: Map<String, Long>?, before: Map<String, Long>, now: Long): Map<String, Long> =
        if (last == null) apps.associateWith { now }
        // A clock that was set back must not keep an app in front.
        else apps.associateWith { maxOf(last[it] ?: 0, before[it] ?: 0).coerceAtMost(now) }.filterValues { it > 0 }

    /** Nothing counts any more: the last sums are in. */
    @Synchronized
    fun stopped() {
        source = null
        _counting.value = false
        noSpeeds()
        save()
    }

    private fun noSpeeds() {
        weights = emptyMap()
        moved = emptyMap()
        _speeds.value = emptyList()
    }

    @Synchronized
    fun save(now: Long = System.currentTimeMillis()) {
        savedAt = now
        val f = file ?: return
        if (!changed) return
        try {
            val tmp = File(f.path + ".tmp")
            tmp.writeText(json.encodeToString(UsageHistory.serializer(), _history.value))
            if (!tmp.renameTo(f)) {
                f.writeText(tmp.readText())
                tmp.delete()
            }
            changed = false
        } catch (e: Exception) {
            LogBus.w(null, "The data usage was not saved: ${e.message}")
        }
    }

    @Synchronized
    fun clear() {
        _history.value = UsageHistory()
        noSpeeds()
        changed = true
        save()
    }

    /** Keeps [speeds] and [history] up to date, for as long as a screen shows them. */
    suspend fun watch() {
        _watchers.update { it + 1 }
        try {
            while (true) {
                withContext(Dispatchers.IO) { source?.invoke() }
                delay(1_000)
            }
        } finally {
            _watchers.update { it - 1 }
        }
    }
}
