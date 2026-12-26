package app.tunely.vpn

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import androidx.annotation.RequiresApi

/**
 * Tells which app opened the page that a browser shows ([OpenedPages]), for "pages it opens go direct
 * too". A VPN only sees that a connection is the browser's, so this asks Android which screens came to
 * the front, which needs "Usage access". It asks only when a browser makes a connection.
 */
@RequiresApi(29)
class BrowserPages(ctx: Context) {
    private val app = ctx.applicationContext
    private val stats = app.getSystemService(UsageStatsManager::class.java)
    /** The browsers on this phone. */
    val browsers: Set<String> = packages(Intent(Intent.ACTION_VIEW, Uri.fromParts("http", "", null)).addCategory(Intent.CATEGORY_BROWSABLE))
    // On some phones the list of recent apps is part of the system's own screens.
    private val homes = packages(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)) + "com.android.systemui"

    private var pages = newPages()
    /** The time of the last event read, and when they were last asked for. */
    private var last = 0L
    private var asked = 0L

    private fun newPages() = OpenedPages({ it in browsers }, { it in homes })

    private fun packages(i: Intent): Set<String> =
        app.packageManager.queryIntentActivities(i, PackageManager.MATCH_ALL).mapTo(HashSet()) { it.activityInfo.packageName }

    /**
     * The app that opened what [browser] shows, if [wanted] says so of it. The browser may connect just
     * before its screen is in front, so while a wanted app still is, this waits a moment.
     */
    fun openerOf(browser: String, wanted: (String) -> Boolean): String? {
        repeat(TRIES) { i ->
            val front = synchronized(this) {
                read()
                pages.openerOf(browser)?.let { return it.takeIf(wanted) }
                pages.front
            }
            if (front == null || !wanted(front)) return null
            if (i < TRIES - 1) Thread.sleep(WAIT_MS)
        }
        return null
    }

    /** The browser in front and the app that opened what it shows, if [wanted] says so of it. */
    fun current(wanted: (String) -> Boolean): Pair<String, String>? = synchronized(this) {
        read()
        val browser = pages.front?.takeIf { it in browsers } ?: return null
        pages.openerOf(browser)?.takeIf(wanted)?.let { browser to it }
    }

    /** The app in front, as far as is known. */
    val front: String? get() = synchronized(this) { pages.front }

    private fun read() {
        val now = System.currentTimeMillis()
        // A page brings many connections at once.
        if (now - asked in 0 until FRESH_MS) return
        asked = now
        if (last > now) {
            // The phone's clock was set back.
            last = 0
            pages = newPages()
        }
        val events = runCatching { stats.queryEvents(maxOf(last + 1, now - LOOK_BACK_MS), now + 1) }.getOrNull() ?: return
        val e = UsageEvents.Event()
        while (events.getNextEvent(e)) {
            last = maxOf(last, e.timeStamp)
            if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED) pages.shown(e.packageName ?: continue, e.className.orEmpty())
        }
    }

    companion object {
        private const val TRIES = 5
        private const val WAIT_MS = 120L
        private const val FRESH_MS = 100L
        private const val LOOK_BACK_MS = 60 * 60_000L

        private const val MONTH_MS = 30 * 24 * 3600_000L

        /** When each app was last on the screen, in the last month. Empty without "Usage access". Slow: not on the main thread. */
        fun opened(ctx: Context): Map<String, Long> {
            if (!allowed(ctx)) return emptyMap()
            val now = System.currentTimeMillis()
            return runCatching { ctx.getSystemService(UsageStatsManager::class.java).queryAndAggregateUsageStats(now - MONTH_MS, now) }
                .getOrNull().orEmpty().mapValues { it.value.lastTimeVisible }
        }

        /** Whether the user gave Tunely "Usage access". */
        fun allowed(ctx: Context): Boolean = runCatching {
            ctx.getSystemService(AppOpsManager::class.java)
                .unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName) == AppOpsManager.MODE_ALLOWED
        }.getOrDefault(false)
    }
}
