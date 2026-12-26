package app.tunely.service

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.app.NotificationCompat
import androidx.work.Worker
import androidx.work.WorkerParameters
import app.tunely.R
import app.tunely.TunelyApp
import app.tunely.data.LogBus
import app.tunely.data.Store
import app.tunely.ui.MainActivity
import app.tunely.vpn.AppRouter
import app.tunely.vpn.VpnBridge

/** Starts the chain again after a reboot (connections with "Start on boot") or after an app update. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val isUpdate = intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        // After a reboot, bring the chain back from the bottom up to the first connection without
        // "Start on boot". After an update, the chain that was running keeps running.
        if (!isUpdate) Store.setChain(Store.bootChain())
        val count = Store.chain.size
        if (count == 0) {
            keepFirewall(context)
            SpeedMeter.keepUp(context)
            return
        }
        LogBus.i(null, (if (isUpdate) "App updated" else "Phone started") + ", starting $count tunnel(s)")
        try {
            TunnelService.send(context, TunnelService.ACTION_START_ACTIVE)
        } catch (e: Exception) {
            LogBus.e(null, "Could not start tunnels: ${e.message}")
        }
    }
}

/** Without a connection to start, the firewall may have something to do all the same. Another VPN app is left alone. */
fun keepFirewall(ctx: Context) {
    // The service may run only to show the internet speed.
    if (TunnelService.running && (Store.chain.isNotEmpty() || VpnBridge.state.value.walled)) return
    if (!AppRouter.supported || !Store.vault.value.stays || VpnBridge.othersVpn(ctx)) return
    try {
        TunnelService.syncWall(ctx, asked = false)
    } catch (e: Exception) {
        LogBus.e(null, "Could not start the firewall: ${e.message}")
    }
}

/** Every 15 minutes: if tunnels should be up but the service was killed, start it again. */
class WatchdogWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        if (Store.chain.isNotEmpty() && !TunnelService.running) {
            LogBus.w(null, "Watchdog: service was not running, restarting it")
            try {
                TunnelService.send(applicationContext, TunnelService.ACTION_START_ACTIVE)
            } catch (e: Exception) {
                LogBus.e(null, "Watchdog could not restart the service: ${e.message}")
            }
        } else {
            keepFirewall(applicationContext)
            SpeedMeter.keepUp(applicationContext)
        }
        NewApps.check(applicationContext)
        return Result.success()
    }
}

/** Quick Settings tile: stop everything, or bring back the last chain. */
class TunnelTile : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        refresh(isOn())
    }

    override fun onClick() {
        super.onClick()
        val on = isOn()
        try {
            if (on) {
                TunnelService.send(this, TunnelService.ACTION_STOP_ALL)
            } else {
                Store.setChain(Store.tileChain())
                if (Store.chain.isNotEmpty()) TunnelService.send(this, TunnelService.ACTION_START_ACTIVE)
            }
            refresh(!on)
        } catch (e: Exception) {
            LogBus.e(null, "Tile: ${e.message}")
        }
    }

    private fun isOn() = TunnelService.running && Store.chain.isNotEmpty()

    private fun refresh(on: Boolean) {
        val tile = qsTile ?: return
        tile.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Tunely"
        tile.updateTile()
    }
}

object Notifier {
    fun alert(ctx: Context, id: Int, title: String, text: String) {
        val open = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(ctx, TunelyApp.CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_tunnel)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        runCatching { ctx.getSystemService(NotificationManager::class.java).notify(1000 + (id and 0xFFFF), n) }
    }
}
