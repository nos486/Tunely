package app.tunely.service

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import app.tunely.R
import app.tunely.TunelyApp
import app.tunely.data.AppRoutes
import app.tunely.data.LogBus
import app.tunely.data.OnNewApp
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.ui.MainActivity
import app.tunely.vpn.AppRouter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.concurrent.thread

/**
 * Apps that were just installed: the firewall blocks them or lets them be, as [OnNewApp] says, and a
 * notification has the button for the other. Android tells of an install only to an app that is running,
 * which [TunnelService] is while it has something to do. Otherwise the watchdog looks.
 */
object NewApps {
    const val EXTRA_APP = "app"
    private const val SINCE = "since"

    /** The app whose notification was tapped, until its sheet is open. */
    val opened = MutableStateFlow<String?>(null)

    /** What Android's list of changed apps is asked with, for this start of the phone. Below 0 before the first time. */
    private var changes = -1

    /** Looks for apps installed since the last time. Not on the main thread. */
    @Synchronized
    fun check(ctx: Context) {
        val prefs = ctx.getSharedPreferences("new-apps", Context.MODE_PRIVATE)
        val vault = Store.vault.value
        val now = System.currentTimeMillis()
        // What comes while nobody wants to know is no news later.
        if (!AppRouter.supported || !vault.on || vault.onNewApp == OnNewApp.NOTHING || !prefs.contains(SINCE)) {
            prefs.edit().putLong(SINCE, now).apply()
            return
        }
        val pm = ctx.packageManager
        // Cheap, and nearly always says that there is nothing to look for.
        if (changes >= 0 && pm.getChangedPackages(changes) == null) return
        changes = pm.getChangedPackages(0)?.sequenceNumber ?: 0
        val since = prefs.getLong(SINCE, now)
        val new = pm.getInstalledPackages(0).filter { it.firstInstallTime > since }
        if (new.isEmpty()) return
        prefs.edit().putLong(SINCE, new.maxOf { it.firstInstallTime }).apply()
        new.map { it.packageName }.filter {
            it != ctx.packageName && it !in AppRoutes.ALWAYS_OUTSIDE && it !in vault.appRoutes.apps &&
                pm.checkPermission(Manifest.permission.INTERNET, it) == PackageManager.PERMISSION_GRANTED
        }.forEach { came(ctx, it) }
    }

    private fun came(ctx: Context, app: String) {
        val name = ctx.packageManager.run { runCatching { getApplicationLabel(getApplicationInfo(app, 0)).toString() } }.getOrDefault(app)
        val vault = Store.vault.value
        if (vault.onNewApp == OnNewApp.BLOCK && !vault.appRoutes.othersBlocked) {
            Store.setApp(app, AppRoutes.BLOCK)
            keepFirewall(ctx)
        }
        val blocked = vault.onNewApp == OnNewApp.BLOCK || vault.appRoutes.othersBlocked
        LogBus.i(null, "$name was installed" + if (blocked) ", and is blocked" else "")
        val b = NotificationCompat.Builder(ctx, TunelyApp.CHANNEL_NEW_APPS)
            .setSmallIcon(R.drawable.ic_stat_tunnel)
            .setContentTitle(if (blocked) "$name is blocked" else "$name can use the internet")
            .setContentText(if (blocked) "It was just installed. Allow it to use the internet?" else "It was just installed. Block it?")
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(
                ctx, app.hashCode(), Intent(ctx, MainActivity::class.java).putExtra(EXTRA_APP, app),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ))
        if (blocked) b.addAction(0, "Allow", answer(ctx, app, NewAppReceiver.ALLOW)).addAction(0, "Keep blocked", answer(ctx, app, NewAppReceiver.OK))
        else b.addAction(0, "Block", answer(ctx, app, NewAppReceiver.BLOCK)).addAction(0, "Allow", answer(ctx, app, NewAppReceiver.OK))
        runCatching { ctx.getSystemService(NotificationManager::class.java).notify(app, NOTIFICATION, b.build()) }
    }

    private fun answer(ctx: Context, app: String, action: String): PendingIntent = PendingIntent.getBroadcast(
        ctx, app.hashCode(), Intent(ctx, NewAppReceiver::class.java).setAction(action).putExtra(EXTRA_APP, app),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    const val NOTIFICATION = 43
}

/** The buttons of the notification about a new app. */
class NewAppReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = intent.getStringExtra(NewApps.EXTRA_APP) ?: return
        context.getSystemService(NotificationManager::class.java).cancel(app, NewApps.NOTIFICATION)
        val pending = goAsync()
        thread {
            try {
                when (intent.action) {
                    BLOCK -> Store.setApp(app, AppRoutes.BLOCK)
                    // While all others are blocked, it has to be one of those with a choice.
                    ALLOW -> Store.setApp(app, if (Store.vault.value.appRoutes.othersBlocked) SiteRules.VPN else null)
                }
                keepFirewall(context)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val BLOCK = "app.tunely.NEW_APP_BLOCK"
        const val ALLOW = "app.tunely.NEW_APP_ALLOW"
        /** It stays as it is. */
        const val OK = "app.tunely.NEW_APP_OK"
    }
}
