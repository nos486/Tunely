package app.tunely.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import androidx.annotation.RequiresApi
import app.tunely.data.Usage
import app.tunely.data.Used
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Tells [Usage] what each app uses while the VPN is on.
 *
 * The engine counts ([Meter]). This asks Android whose each new connection is, once, and reads the
 * sums when a screen shows them, when the VPN stops, and now and then when a new connection comes in.
 * So it only runs when the phone is awake for that connection anyway.
 */
@RequiresApi(29)
class AppMeter(ctx: Context) {
    private val app = ctx.applicationContext
    private val cm = app.getSystemService(ConnectivityManager::class.java)

    private var asker: Thread? = null

    /** False if there is no memory for it. The VPN works without. */
    fun start(): Boolean {
        if (!Meter.count(true)) return false
        Usage.started(::report)
        asker = thread(name = "app-meter", isDaemon = true) {
            val flow = ByteArray(AppFlow.SIZE)
            var reported = System.nanoTime()
            while (true) {
                val n = Meter.next(flow)
                if (n < 0) break
                val uid = runCatching {
                    AppFlow.parse(flow)?.let { cm.getConnectionOwnerUid(it.protocol, it.app, it.target) }
                }.getOrNull() ?: -1
                Meter.owner(n, uid)
                // While somebody looks, reports come by themselves.
                if (System.nanoTime() - reported > REPORT_NS && Usage.watchers.value == 0) {
                    reported = System.nanoTime()
                    report()
                }
            }
        }
        return true
    }

    /** After the engine has stopped, so that its last connections are in. */
    fun stop() {
        report()
        Meter.count(false)
        asker?.join(1_000)
        Usage.stopped()
    }

    @Synchronized
    private fun report() {
        val all = Meter.read() ?: return
        val sums = HashMap<String, Used>()
        val last = HashMap<String, Long>()
        for (i in all.indices step 4) {
            val name = AppNames.of(app, all[i].toInt())
            sums[name] = (sums[name] ?: Used()) + Used(all[i + 1], all[i + 2])
            last[name] = maxOf(last[name] ?: 0, all[i + 3] * 1000)
        }
        Usage.report(sums, last)
    }

    companion object {
        /** Android's own parts, which share a few uids. This is the package with their name and icon. */
        const val SYSTEM = "android"
        const val UNKNOWN = "?"

        private const val REPORT_NS = 5 * 60_000_000_000L

        /** Android 10 is the first that tells a VPN which app a connection belongs to. */
        val supported: Boolean get() = Build.VERSION.SDK_INT >= 29
    }
}

/** uid → package. An app that is installed again gets another uid, so this stays true. */
object AppNames {
    /** Android's download manager. It shares its uid with parts that never use the internet. */
    private const val DOWNLOADS = "com.android.providers.downloads"
    private const val FIRST_APP = 10_000
    private const val PER_USER = 100_000

    private val names = ConcurrentHashMap<Int, String>()

    /** The package of [uid], the first of those that share it, or [AppMeter.SYSTEM] or [AppMeter.UNKNOWN]. */
    fun of(ctx: Context, uid: Int): String = names.getOrPut(uid) {
        if (uid < 0) return@getOrPut AppMeter.UNKNOWN
        if (uid % PER_USER < FIRST_APP) return@getOrPut AppMeter.SYSTEM
        val pm = ctx.packageManager
        // Refused for the apps of another user of this phone.
        val all = runCatching { pm.getPackagesForUid(uid) }.getOrNull()?.sorted().orEmpty()
        all.firstOrNull { it == DOWNLOADS || pm.getLaunchIntentForPackage(it) != null } ?: all.firstOrNull() ?: AppMeter.UNKNOWN
    }
}
