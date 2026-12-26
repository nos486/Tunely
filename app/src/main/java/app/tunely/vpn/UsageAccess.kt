package app.tunely.vpn

import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Process
import android.provider.Settings
import androidx.annotation.RequiresApi

/** What Android tells about other apps once the user gave Tunely "Usage access". Nothing depends on it. */
@RequiresApi(29)
object UsageAccess {
    private const val MONTH_MS = 30 * 24 * 3600_000L

    fun allowed(ctx: Context): Boolean = runCatching {
        ctx.getSystemService(AppOpsManager::class.java)
            .unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName) == AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    /** Opens Android's page where it is given. */
    fun ask(ctx: Context) {
        // Some phones only have the list of all apps.
        val one = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.fromParts("package", ctx.packageName, null))
        runCatching { ctx.startActivity(one) }.onFailure { runCatching { ctx.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) } }
    }

    /** When each app was last on the screen, in the last month. Empty without access. Slow: not on the main thread. */
    fun opened(ctx: Context): Map<String, Long> {
        if (!allowed(ctx)) return emptyMap()
        val now = System.currentTimeMillis()
        return runCatching { ctx.getSystemService(UsageStatsManager::class.java).queryAndAggregateUsageStats(now - MONTH_MS, now) }
            .getOrNull().orEmpty().mapValues { it.value.lastTimeVisible }
    }
}
