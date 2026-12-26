package app.tunely.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.TrafficStats
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import app.tunely.Host
import app.tunely.data.LogBus
import app.tunely.data.Used
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.time.LocalDate
import java.util.Locale

/** What the whole phone sent and received on one day. */
@Serializable
data class DayUse(val day: Long = 0, val mobile: Used = Used(), val wifi: Used = Used()) {
    val all: Used get() = mobile + wifi
}

/** What [PhoneCounter] goes on from when Tunely starts again. */
@Serializable
data class CounterState(
    val use: DayUse = DayUse(),
    /** Which start of the phone [seen] is of: the system counts from zero after each. */
    val boot: Int = 0,
    /** What the system had counted for each network interface. */
    val seen: Map<String, Used> = emptyMap(),
    val mobile: Set<String> = emptySet(),
)

/**
 * Adds up a day's traffic from the system's own counts for each real network interface. The VPN's
 * interface is not among them: what goes through it goes out through a real one too.
 */
class PhoneCounter(before: CounterState?, private val boot: Int, today: Long, private val read: (String) -> Used?) {
    private val seen = HashMap<String, Used>()
    private val mobile = HashSet<String>()
    private var use = DayUse(today)

    init {
        // After a longer gap nobody can tell which day the bytes in it are of.
        if (before != null && before.use.day == today) {
            use = before.use
            if (before.boot == boot) {
                seen += before.seen
                mobile += before.mobile
            }
        }
    }

    val state: CounterState @Synchronized get() = CounterState(use, boot, seen.toMap(), mobile.toSet())

    /** The phone uses [iface] from now on. */
    @Synchronized
    fun add(iface: String, isMobile: Boolean) {
        if (isMobile) mobile += iface else mobile -= iface
        if (iface !in seen) seen[iface] = read(iface) ?: Used()
    }

    /** Adds what passed since the last time to [day], and returns it. */
    @Synchronized
    fun count(day: Long): Used {
        if (use.day != day) use = DayUse(day)
        var sum = Used()
        for ((iface, old) in seen.toMap()) {
            // An interface that is gone for now may have no count; it goes on when it is back.
            val now = read(iface)?.takeIf { it.total > 0 } ?: continue
            seen[iface] = now
            // It started from zero.
            if (now.up < old.up || now.down < old.down) continue
            val new = Used(now.up - old.up, now.down - old.down)
            sum += new
            use = if (iface in mobile) use.copy(mobile = use.mobile + new) else use.copy(wifi = use.wifi + new)
        }
        return sum
    }
}

/** A speed as a number of three places at most, and its unit. */
fun speedParts(bytes: Long): Pair<String, String> {
    val kb = bytes.coerceAtLeast(0) / 1024.0
    if (kb < 999.5) return Math.round(kb).toString() to "KB/s"
    val mb = kb / 1024
    return (if (mb < 9.95) String.format(Locale.US, "%.1f", mb) else Math.round(mb).toString()) to "MB/s"
}

fun speedText(bytes: Long): String = speedParts(bytes).let { (n, unit) -> "$n $unit" }

/**
 * The speed of the phone's internet and what it used today, for the notification: with a VPN or
 * without. It looks every second, but only while the screen is on. The system counts all the time,
 * so nothing is missed in between.
 */
object SpeedMeter {
    data class Reading(val speed: Used, val today: DayUse)

    private const val SETTING = "speedMeter"
    private const val SAVE_MS = 10 * 60_000L
    /** Counts further apart than this say nothing about the speed now. */
    private const val SPEED_MS = 5_000L
    private const val SHORT_MS = 700L
    private const val RECENT = 60

    private val json = Json { ignoreUnknownKeys = true }

    private val _on = MutableStateFlow(Host.current.setting(SETTING, 1) == 1)
    /** The user's choice. */
    val on: StateFlow<Boolean> = _on

    private val _reading = MutableStateFlow(Reading(Used(), DayUse()))
    val reading: StateFlow<Reading> = _reading

    private val _recent = MutableStateFlow<List<Used>>(emptyList())
    /** The speeds of the last minute, one for each second, the newest last. */
    val recent: StateFlow<List<Used>> = _recent

    /** Who needs it now: the notification, or a page. */
    private val users = HashSet<Any>()
    private var counter: PhoneCounter? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var countedAt = 0L
    private var savedAt = 0L

    fun turn(on: Boolean) {
        Host.current.setSetting(SETTING, if (on) 1 else 0)
        _on.value = on
    }

    /** Without notifications there is nowhere to show it. */
    fun wanted(ctx: Context): Boolean = on.value && NotificationManagerCompat.from(ctx).areNotificationsEnabled()

    /** Has [TunnelService] running if only for this. */
    fun keepUp(ctx: Context) {
        if (TunnelService.running || !wanted(ctx)) return
        try {
            TunnelService.send(ctx, TunnelService.ACTION_METER)
        } catch (e: Exception) {
            LogBus.w(null, "The internet speed could not be shown: ${e.message}")
        }
    }

    private fun today() = LocalDate.now().toEpochDay()

    private fun file() = File(Host.current.files, "phone-usage.json")

    @Synchronized
    fun start(ctx: Context, user: Any) {
        users += user
        if (counter != null) return
        val before = runCatching { json.decodeFromString(CounterState.serializer(), file().readText()) }.getOrNull()
        val boot = Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, 0)
        val c = PhoneCounter(before, boot, today(), ::readInterface)
        counter = c
        savedAt = SystemClock.elapsedRealtime()
        countedAt = 0
        _reading.value = Reading(Used(), c.state.use)
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) {
                val name = link.interfaceName ?: return
                c.add(name, cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true)
            }
        }
        // A request leaves VPNs out unless it says otherwise.
        val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        runCatching { cm.registerNetworkCallback(request, cb); callback = cb }
    }

    /** Counts for as long as a page shows it, with the notification or without. */
    suspend fun look(ctx: Context) {
        val me = Any()
        withContext(Dispatchers.IO) { start(ctx.applicationContext, me) }
        try {
            watch()
        } finally {
            stop(ctx.applicationContext, me)
        }
    }

    /** Counts every second until cancelled. */
    suspend fun watch() {
        try {
            while (true) {
                count(last = false)
                delay(1_000)
            }
        } finally {
            count(last = true)
            save()
        }
    }

    @Synchronized
    private fun count(last: Boolean) {
        val c = counter ?: return
        val now = SystemClock.elapsedRealtime()
        val ms = now - countedAt
        // The notification and a page may both ask.
        if (!last && ms < SHORT_MS) return
        val new = c.count(today())
        countedAt = now
        // Of too short a time it would jump about.
        val speed = if (ms in SHORT_MS..SPEED_MS) Used(new.up * 1000 / ms, new.down * 1000 / ms) else if (ms < SHORT_MS) _reading.value.speed else Used()
        _reading.value = Reading(speed, c.state.use)
        if (ms > SPEED_MS) _recent.value = emptyList()
        else if (ms >= SHORT_MS) _recent.value = (_recent.value + speed).takeLast(RECENT)
        if (now - savedAt > SAVE_MS) save()
    }

    @Synchronized
    fun stop(ctx: Context, user: Any) {
        users -= user
        if (counter == null || users.isNotEmpty()) return
        callback?.let { cb -> runCatching { ctx.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) } }
        callback = null
        count(last = true)
        save()
        counter = null
    }

    @Synchronized
    private fun save() {
        val c = counter ?: return
        savedAt = SystemClock.elapsedRealtime()
        try {
            val f = file()
            val tmp = File(f.path + ".tmp")
            tmp.writeText(json.encodeToString(CounterState.serializer(), c.state))
            if (!tmp.renameTo(f)) {
                f.writeText(tmp.readText())
                tmp.delete()
            }
        } catch (e: Exception) {
            LogBus.w(null, "Today's data usage was not saved: ${e.message}")
        }
    }

    /** Before Android 12 these are there too, but not in the SDK. */
    private val hidden by lazy {
        runCatching {
            TrafficStats::class.java.getMethod("getTxBytes", String::class.java) to TrafficStats::class.java.getMethod("getRxBytes", String::class.java)
        }.getOrNull()
    }

    internal fun readInterface(name: String): Used? {
        val (up, down) = if (Build.VERSION.SDK_INT >= 31) TrafficStats.getTxBytes(name) to TrafficStats.getRxBytes(name)
        else hidden?.let { (tx, rx) -> runCatching { tx.invoke(null, name) as Long to rx.invoke(null, name) as Long }.getOrNull() } ?: return null
        return if (up < 0 || down < 0) null else Used(up, down)
    }

    /** The number over its unit, to be the icon in the status bar. Only its shape counts there, Android gives the color. */
    fun icon(ctx: Context, bytes: Long): Bitmap {
        val size = Math.round(24 * ctx.resources.displayMetrics.density)
        val (number, unit) = speedParts(bytes)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        }
        fun line(text: String, height: Float, baseline: Float) {
            paint.textSize = size * height
            val width = paint.measureText(text)
            if (width > size) paint.textSize *= size / width
            canvas.drawText(text, size / 2f, size * baseline, paint)
        }
        line(number, 0.72f, 0.56f)
        line(unit, 0.44f, 0.94f)
        return bitmap
    }
}
