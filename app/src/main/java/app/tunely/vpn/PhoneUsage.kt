package app.tunely.vpn

import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.net.ConnectivityManager
import android.os.Process
import androidx.annotation.RequiresApi
import app.tunely.Host
import app.tunely.data.LogBus
import app.tunely.data.Usage
import app.tunely.data.UsageHistory
import app.tunely.data.Used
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
import java.time.ZoneId

/** What the user cleared: nothing before [day] is shown, and of that day not [used]. */
@Serializable
data class ClearedUsage(val day: Long = 0, val used: Map<String, Used> = emptyMap())

/** Per app, the larger of the two counts. What went through the VPN is in both. */
fun larger(a: Map<String, Used>, b: Map<String, Used>): Map<String, Used> =
    a + b.filter { (app, u) -> u.total > (a[app]?.total ?: 0) }

private fun rest(all: Used?, part: Used?): Used {
    val a = all ?: Used()
    val p = part ?: Used()
    return Used((a.up - p.up).coerceAtLeast(0), (a.down - p.down).coerceAtLeast(0))
}

/**
 * Bytes a second that apps sent and received around the VPN in [ms]: what Android counted for each,
 * [all], less what the VPN's engine did, [vpn]. Android's count of the same traffic is a little
 * larger, for what a VPN adds to it, so a small rest is nothing.
 *
 * What the download manager fetches is its own for the engine, but for Android it is of the app that
 * asked for it. So it is taken from the apps with the most left.
 */
fun aroundVpn(all: Map<String, Used>, vpn: Map<String, Used>, ms: Long): Map<String, Used> {
    val own = vpn.toMutableMap()
    var fetched = rest(vpn[AppNames.DOWNLOADS], all[AppNames.DOWNLOADS])
    for (app in all.keys.sortedByDescending { rest(all[it], vpn[it]).total }) {
        if (fetched.total == 0L) break
        val left = rest(all[app], own[app])
        val part = Used(minOf(left.up, fetched.up), minOf(left.down, fetched.down))
        own[app] = (own[app] ?: Used()) + part
        fetched = rest(fetched, part)
    }
    return all.mapNotNull { (app, u) ->
        val left = rest(u, own[app])
        if (left.total < 2_048 || left.total < (own[app]?.total ?: 0) / 4) null
        else app to Used(left.up * 1000 / ms, left.down * 1000 / ms)
    }.toMap()
}

/** What was added to [before] until [now]. */
fun since(before: Map<String, Used>, now: Map<String, Used>): Map<String, Used> = now.mapValues { (app, u) -> rest(u, before[app]) }
    .filterValues { it.total > 0 }

/**
 * The apps that use the internet now, the fastest first: through the VPN by [vpn], which is new every
 * second and keeps its order, and around it by [around], which is the mean of some seconds. [phone] is
 * what the whole phone does now, so [around] is never shown as more than what is left of that.
 */
fun speedsOf(vpn: List<Pair<String, Used>>, around: Map<String, Used>, phone: Long): List<Pair<String, Used>> {
    val rest = (phone - vpn.sumOf { it.second.total }).coerceAtLeast(0)
    val sum = around.values.sumOf { it.total }
    if (sum == 0L) return vpn
    val part = (rest.toDouble() / sum).coerceAtMost(1.0)
    val direct = around.mapValues { (_, u) -> Used((u.up * part).toLong(), (u.down * part).toLong()) }.toMutableMap()
    val left = vpn.map { (app, u) -> app to u + (direct.remove(app) ?: Used()) }.toMutableList()
    val all = ArrayList<Pair<String, Used>>()
    for (d in direct.toList().sortedByDescending { it.second.total }) {
        while (left.isNotEmpty() && left.first().second.total >= d.second.total) all += left.removeAt(0)
        all += d
    }
    return all + left
}

/**
 * What each app uses, with the VPN, around it, or without one. [Usage] knows only what goes through
 * the VPN. Android counts everything for every app, and tells it to apps with "Usage access". It has
 * days from before Tunely was installed too.
 *
 * Android counts what an app sent through a VPN as that app's, and the part of the VPN app, which is
 * the same bytes once more, is left out here. Nothing is read while no page shows it: Android counts anyway.
 */
object PhoneUsage {
    /** Android gives new counts no more often than every 15 seconds. */
    private const val READ_MS = 15_500L
    /** Counts further apart say nothing about the speed now. */
    private const val SPEED_MS = 40_000L
    /** An app that used this much between two readings was really used. */
    private const val USED = 20_000L

    data class State(
        /** Whether Android tells. */
        val allowed: Boolean = false,
        val days: Map<Long, Map<String, Used>> = emptyMap(),
        /** Bytes a second around the VPN. */
        val around: Map<String, Used> = emptyMap(),
        val last: Map<String, Long> = emptyMap(),
    )

    private class Reading(val at: Long, val day: Long, val all: Map<String, Used>, val vpn: Map<String, Used>)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private val json = Json { ignoreUnknownKeys = true }
    private var before: Reading? = null
    private var cleared: ClearedUsage? = null

    private fun today() = LocalDate.now().toEpochDay()

    /** [own] with what Android counted. */
    fun merge(own: UsageHistory, s: State): UsageHistory {
        if (s.days.isEmpty()) return own
        val days = (own.days.keys + s.days.keys).associateWith { day ->
            val mine = own.days[day].orEmpty()
            // Android has downloads in the app that asked for them, so they would be there twice.
            s.days[day]?.let { larger(mine - AppNames.DOWNLOADS, it) } ?: mine
        }
        val last = (own.last.keys + s.last.keys).associateWith { maxOf(own.last[it] ?: 0, s.last[it] ?: 0) }
        return UsageHistory(days, last)
    }

    fun history(): UsageHistory = merge(Usage.history.value, _state.value)

    /** Keeps [state] up to date for as long as a page shows it. */
    suspend fun watch(ctx: Context, days: Int = 1) {
        if (!AppMeter.supported) return
        while (true) {
            load(ctx, days)
            delay(READ_MS)
        }
    }

    /** Reads today, and those of the last [days] that are not known yet. */
    suspend fun load(ctx: Context, days: Int = 1) {
        if (AppMeter.supported) withContext(Dispatchers.IO) { read(ctx.applicationContext, days) }
    }

    @RequiresApi(29)
    @Synchronized
    private fun read(ctx: Context, days: Int) {
        if (!UsageAccess.allowed(ctx)) {
            before = null
            _state.value = State()
            return
        }
        val day = today()
        val now = System.currentTimeMillis()
        // A page and a sheet over it may both ask, and there is nothing new so soon.
        val old = before?.takeIf { it.day == day && now >= it.at }
        if (old == null || now - old.at >= READ_MS - 1_500) readToday(ctx, day, now, old)
        for (d in day - 1 downTo day - days + 1) {
            if (d in done) continue
            val u = ask(ctx, d) ?: continue
            done += d
            if (u.isNotEmpty()) _state.update { it.copy(days = it.days + (d to u)) }
        }
    }

    @RequiresApi(29)
    private fun readToday(ctx: Context, day: Long, now: Long, old: Reading?) {
        val all = ask(ctx, day) ?: return _state.update { it.copy(allowed = true, around = emptyMap()) }
        val vpn = Usage.history.value.days[day].orEmpty()
        before = Reading(now, day, all, vpn)
        val new = if (old != null) since(old.all, all) else emptyMap()
        val around = if (old != null && now - old.at < SPEED_MS) aroundVpn(new, since(old.vpn, vpn), now - old.at) else emptyMap()
        val used = new.filterValues { it.total >= USED }.mapValues { now }
        _state.update { s ->
            // When there is nothing better: when the app was last on the screen.
            val first = if (s.last.isEmpty()) UsageAccess.opened(ctx).filterKeys { it in all } else emptyMap()
            // What was read of a day before it was over is not all of it.
            State(true, s.days.filterKeys { it in done } + (day to all), around, first + s.last + used)
        }
    }

    /** The days that are over and have been read. */
    private val done = HashSet<Long>()

    /** What each app used on [day], or null if Android doesn't tell. */
    @RequiresApi(29)
    private fun ask(ctx: Context, day: Long): Map<String, Used>? {
        val c = cleared()
        if (day < c.day) return emptyMap()
        val from = start(day)
        val to = minOf(start(day + 1), System.currentTimeMillis() + 60_000)
        val stats = ctx.getSystemService(NetworkStatsManager::class.java)
        val sums = HashMap<Int, Used>()
        var answers = 0
        @Suppress("DEPRECATION")
        for (type in listOf(ConnectivityManager.TYPE_MOBILE, ConnectivityManager.TYPE_WIFI)) try {
            stats.querySummary(type, null, from, to)?.use { all ->
                val b = NetworkStats.Bucket()
                while (all.hasNextBucket()) {
                    all.getNextBucket(b)
                    sums[b.uid] = (sums[b.uid] ?: Used()) + Used(b.txBytes, b.rxBytes)
                }
                answers++
            }
        } catch (e: Exception) {
            if (failed.add(type)) LogBus.w(null, "Android did not tell what apps used: ${e.message}")
        }
        if (answers == 0) return null
        sums -= Process.myUid()
        val apps = HashMap<String, Used>()
        sums.forEach { (uid, u) -> if (u.total > 0) AppNames.of(ctx, uid).let { apps[it] = (apps[it] ?: Used()) + u } }
        return if (day == c.day) since(c.used, apps) else apps
    }

    private val failed = HashSet<Int>()

    private fun start(day: Long) = LocalDate.ofEpochDay(day).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun file() = File(Host.current.files, "usage-cleared.json")

    private fun cleared(): ClearedUsage = cleared ?: runCatching { json.decodeFromString(ClearedUsage.serializer(), file().readText()) }
        .getOrDefault(ClearedUsage()).also { cleared = it }

    /** Android's own counts can't be deleted, so what they are now is left out from now on. */
    suspend fun clear(ctx: Context) = withContext(Dispatchers.IO) { forget(ctx.applicationContext) }

    @Synchronized
    private fun forget(ctx: Context) {
        Usage.clear()
        val day = today()
        cleared = ClearedUsage(day)
        if (AppMeter.supported && UsageAccess.allowed(ctx)) cleared = ClearedUsage(day, ask(ctx, day).orEmpty())
        runCatching { file().writeText(json.encodeToString(ClearedUsage.serializer(), cleared!!)) }
        before = null
        done.clear()
        _state.update { State(allowed = it.allowed) }
    }
}
