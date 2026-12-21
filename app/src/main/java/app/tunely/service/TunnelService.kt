@file:OptIn(kotlinx.coroutines.FlowPreview::class)

package app.tunely.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.tunely.R
import app.tunely.TunelyApp
import app.tunely.data.LogBus
import app.tunely.data.Store
import app.tunely.ui.MainActivity
import app.tunely.vpn.VpnBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/** The one foreground service that owns every running tunnel. */
class TunnelService : Service() {

    companion object {
        const val ACTION_START = "app.tunely.START"
        const val ACTION_STOP = "app.tunely.STOP"
        const val ACTION_RECONNECT = "app.tunely.RECONNECT"
        const val ACTION_STOP_ALL = "app.tunely.STOP_ALL"
        const val ACTION_START_ACTIVE = "app.tunely.START_ACTIVE"
        const val EXTRA_ID = "id"
        private const val NOTIFICATION_ID = 42

        @Volatile
        var running = false
            private set

        fun send(ctx: Context, action: String, id: String? = null) {
            val i = Intent(ctx, TunnelService::class.java).setAction(action)
            if (id != null) i.putExtra(EXTRA_ID, id)
            ContextCompat.startForegroundService(ctx, i)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val runners = ConcurrentHashMap<String, TunnelRunner>()
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var lastNetwork: Network? = null
    @Volatile private var lostSinceLast = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        goForeground()
        registerNetwork()
        scope.launch {
            TunnelHub.status.debounce(300).collect { updateNotification() }
        }
        scope.launch {
            VpnBridge.state.collect { updateNotification() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        val id = intent?.getStringExtra(EXTRA_ID)
        when (intent?.action) {
            ACTION_START -> if (id != null) {
                Store.setActive(id, true)
                runners.remove(id)?.stop()
                runnerFor(id).start()
            }
            ACTION_STOP -> if (id != null) {
                Store.setActive(id, false)
                runners.remove(id)?.stop()
                LogBus.i(Store.profile(id), "Stopped")
            }
            ACTION_RECONNECT -> if (id != null) runners[id]?.kick()
            ACTION_STOP_ALL -> {
                Store.profiles.filter { it.active }.forEach { Store.setActive(it.id, false) }
                runners.values.forEach { it.stop() }
                runners.clear()
                LogBus.i(null, "All tunnels stopped")
            }
            else -> Store.profiles.filter { it.active }.forEach { runnerFor(it.id).start() }
        }
        // Profiles that were deleted or switched off elsewhere.
        runners.keys.filter { Store.profile(it)?.active != true }.forEach { runners.remove(it)?.stop() }

        if (runners.isEmpty()) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        updateNotification()
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        netCallback?.let { runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
        runners.values.forEach { it.stop() }
        runners.clear()
        scope.cancel()
        super.onDestroy()
    }

    private val main = Handler(Looper.getMainLooper())

    private fun runnerFor(id: String): TunnelRunner =
        runners.getOrPut(id) { TunnelRunner(applicationContext, id, scope, ::onRunnerGaveUp) }

    /** A runner hit a login or host key error. Keep its error on screen, stop the service if nothing else runs. */
    private fun onRunnerGaveUp(id: String) = main.post {
        runners.remove(id)
        if (runners.isEmpty()) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else {
            updateNotification()
        }
    }

    private fun registerNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val prev = lastNetwork
                lastNetwork = network
                if ((prev != null && prev != network) || lostSinceLast) {
                    lostSinceLast = false
                    LogBus.i(null, "Network changed, reconnecting tunnels")
                    runners.values.forEach { it.kick() }
                }
            }

            override fun onLost(network: Network) {
                if (network == lastNetwork) {
                    lostSinceLast = true
                    LogBus.w(null, "Network lost")
                }
            }
        }
        runCatching { cm.registerDefaultNetworkCallback(cb); netCallback = cb }
    }

    private fun goForeground() {
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
    }

    private fun updateNotification() {
        if (!running) return
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val statuses = TunnelHub.status.value
        val active = Store.profiles.filter { it.active }
        val up = active.count { statuses[it.id]?.phase == Phase.CONNECTED }

        val title = when {
            active.isEmpty() -> "Tunely"
            active.size == 1 -> active[0].displayName
            else -> "$up of ${active.size} tunnels up"
        }
        val text = when {
            active.isEmpty() -> "Starting…"
            active.size == 1 -> describe(statuses[active[0].id], active[0].forwards.count { it.enabled }) +
                if (VpnBridge.state.value.let { it.up && it.ownerId == active[0].id }) " · VPN on" else ""
            else -> active.joinToString(" · ") { "${it.displayName}: ${short(statuses[it.id])}" }
        }

        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopAll = PendingIntent.getService(
            this, 1,
            Intent(this, TunnelService::class.java).setAction(ACTION_STOP_ALL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val b = NotificationCompat.Builder(this, TunelyApp.CHANNEL_TUNNELS)
            .setSmallIcon(R.drawable.ic_stat_tunnel)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(open)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "Stop all", stopAll)

        if (active.size == 1) {
            val reconnect = PendingIntent.getService(
                this, 2,
                Intent(this, TunnelService::class.java).setAction(ACTION_RECONNECT).putExtra(EXTRA_ID, active[0].id),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            b.addAction(0, "Reconnect now", reconnect)
            val st = statuses[active[0].id]
            if (st?.phase == Phase.CONNECTED) b.setWhen(st.since).setShowWhen(true).setUsesChronometer(true)
        }
        return b.build()
    }

    private fun short(st: TunnelStatus?): String = when (st?.phase) {
        Phase.CONNECTED -> "up"
        Phase.CONNECTING -> "connecting"
        Phase.RECONNECTING -> "retrying"
        Phase.ERROR -> "error"
        else -> "off"
    }

    private fun describe(st: TunnelStatus?, forwards: Int): String = when (st?.phase) {
        Phase.CONNECTED -> "Connected · $forwards forward" + if (forwards == 1) "" else "s"
        Phase.CONNECTING -> "Connecting…"
        Phase.RECONNECTING -> "Reconnecting" + if (st.lastError.isNotBlank()) " · ${st.lastError}" else ""
        Phase.ERROR -> st.message
        else -> "Starting…"
    }
}
