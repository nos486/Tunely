package app.tunely

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.util.Log
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import app.tunely.data.Level
import app.tunely.data.LogBus
import app.tunely.data.Store
import app.tunely.data.Usage
import app.tunely.service.WatchdogWorker
import app.tunely.ssh.JschSetup
import java.util.concurrent.TimeUnit

class TunelyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        JschSetup.init()
        Host.current = AndroidHost(this)
        app.tunely.vpn.PinnedNetworks.init(this)
        LogBus.mirror = { level, text ->
            when (level) {
                Level.ERROR -> Log.e("Tunely", text)
                Level.WARN -> Log.w("Tunely", text)
                else -> Log.i("Tunely", text)
            }
        }
        Store.init()
        app.tunely.geo.GeoRules.init()
        app.tunely.geo.AdBlock.init()
        Usage.init()

        // If the last run went down with a crash (often Keyhan's native library), surface what
        // Android kept about it so it shows on the Logs screen and can be shared.
        app.tunely.keyhan.KeyhanCrashReport.collect(this)

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_TUNNELS, "Connection and internet speed", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while Tunely keeps connections up or shows the internet speed"
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERTS, "Problems", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Login failures and server identity changes"
            }
        )

        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_NEW_APPS, "New apps", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Asks whether an app you just installed may use the internet"
            }
        )

        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "tunely-watchdog",
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<WatchdogWorker>(15, TimeUnit.MINUTES).build(),
        )
    }

    companion object {
        const val CHANNEL_TUNNELS = "tunnels"
        const val CHANNEL_ALERTS = "alerts"
        const val CHANNEL_NEW_APPS = "new-apps"
    }
}
