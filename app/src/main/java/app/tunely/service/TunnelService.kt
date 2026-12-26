@file:OptIn(kotlinx.coroutines.FlowPreview::class)

package app.tunely.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import app.tunely.Attention
import app.tunely.R
import app.tunely.TunelyApp
import app.tunely.data.LogBus
import app.tunely.data.Net
import app.tunely.data.NetCopy
import app.tunely.data.NetPin
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.data.Used
import app.tunely.geo.AdBlock
import app.tunely.ssh.formatBytes
import app.tunely.ui.MainActivity
import app.tunely.vpn.AppRouter
import app.tunely.vpn.PinnedNetworks
import app.tunely.vpn.Requests
import app.tunely.vpn.VpnBridge
import app.tunely.xray.freePort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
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
        /** Runs [Store.chain] from the start, after it was changed. */
        const val ACTION_RESTART = "app.tunely.RESTART"
        /** Turns Tunely off: every connection, and the firewall. */
        const val ACTION_OFF = "app.tunely.OFF"
        /** Makes the firewall do what the settings say; see [VpnBridge.syncWall]. */
        const val ACTION_WALL = "app.tunely.WALL"
        /** Shows the internet speed, or stops doing so, as the settings say; see [SpeedMeter]. */
        const val ACTION_METER = "app.tunely.METER"
        const val EXTRA_ID = "id"
        /** ACTION_WALL: the user asked for it just now. */
        const val EXTRA_ASKED = "asked"
        /** ACTION_START: true to start as VPN (closes the chain), false as proxy. */
        const val EXTRA_VPN = "vpn"
        private const val NOTIFICATION_ID = 42

        @Volatile
        var running = false
            private set

        fun send(ctx: Context, action: String, id: String? = null) {
            val i = Intent(ctx, TunnelService::class.java).setAction(action)
            if (id != null) i.putExtra(EXTRA_ID, id)
            ContextCompat.startForegroundService(ctx, i)
        }

        /** After the settings for the firewall changed, or when nothing keeps it up. */
        fun syncWall(ctx: Context, asked: Boolean) = ContextCompat.startForegroundService(
            ctx, Intent(ctx, TunnelService::class.java).setAction(ACTION_WALL).putExtra(EXTRA_ASKED, asked),
        )

        /** Starts [id] on top of the running chain, as a proxy or as the VPN. */
        fun start(ctx: Context, id: String, vpn: Boolean) {
            val i = Intent(ctx, TunnelService::class.java).setAction(ACTION_START)
                .putExtra(EXTRA_ID, id).putExtra(EXTRA_VPN, vpn)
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
        if (SpeedMeter.on.value) SpeedMeter.start(this, this)
        goForeground()
        registerNetwork()
        watchScreen()
        watchInstalls()
        scope.launch {
            // Only for what it shows. Each time costs work here and in the system, and bytes change all the time.
            TunnelHub.status.map { all -> all.mapValues { (_, s) -> s.copy(sent = 0, received = 0, countedAt = 0, latencyMs = -1) } }
                .distinctUntilChanged().debounce(300).collect { updateNotification() }
        }
        scope.launch {
            VpnBridge.state.collect { updateNotification() }
        }
        scope.launch {
            combine(SpeedMeter.on, screenOn) { on, screen -> on && screen }.distinctUntilChanged()
                .collectLatest { if (it) SpeedMeter.watch() }
        }
        scope.launch {
            // Only when another number is to be seen.
            SpeedMeter.reading.map { r -> listOf(r.speed.up, r.speed.down, r.speed.total).map(::speedText) + used(r.today.mobile) + used(r.today.wifi) }
                .distinctUntilChanged().drop(1).collect { updateNotification() }
        }
        scope.launch {
            VpnBridge.state.map { it.takenAway }.distinctUntilChanged().drop(1).collect { main.post(::adapt) }
        }
        scope.launch {
            Store.vault.map { Triple(it.on, it.keepVpn, it.onNewApp) }.distinctUntilChanged().drop(1).collect { main.post(::adapt) }
        }
        scope.launch {
            // Another connection is chosen while one runs for some apps only. With a chain, its own start and stop see to that.
            Store.vault.map { v -> AppRouter.alone(v).takeIf { v.chain.isEmpty() } }.distinctUntilChanged().drop(1).collect { if (it != null) main.post(::adapt) }
        }
        scope.launch { Store.vault.map { it.appRoutes.filters }.distinctUntilChanged().drop(1).collect { Requests.recheck() } }
        scope.launch {
            Store.vault.map { it.ads.on to it.dns.alone }.distinctUntilChanged().drop(1).collect {
                main.post {
                    adapt()
                    // Who answers DNS may change, which is settled when the engine starts.
                    if (running) VpnBridge.reloadDns()
                }
            }
        }
        scope.launch {
            // Another list to read or to download.
            Store.vault.map { v -> v.ads.takeIf { it.on }?.let { it.list to it.iran } }.distinctUntilChanged().drop(1).collect { if (it != null) AdBlock.sync() }
        }
        scope.launch {
            // Apps or sites were given to other connections: start or stop those, then rebuild the VPN, which
            // also ends the open connections so none stays on the old route.
            // What filters say is looked up for each connection, so little of it needs a new start.
            Store.vault.map { listOf(it.appRoutes.copy(filters = emptyMap()), it.appRoutes.filterNeeds, it.routing, it.watched, it.watchAll, it.watchDirect) }.distinctUntilChanged().drop(1).collect {
                main.post {
                    if (!running) return@post
                    gaveUp.clear()
                    syncRunners()
                    if (stopIfIdle()) return@post
                    VpnBridge.reloadDns()
                    if (runners.isEmpty()) updateNotification()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        running = true
        goForeground()
        val id = intent?.getStringExtra(EXTRA_ID)
        when (intent?.action) {
            ACTION_START -> if (id != null) {
                if (Store.chain.any { it.id == id }) {
                    // Already running (its settings changed): restart it in place, same port and mode.
                    drop(id)
                } else if (id in AppRouter.beside(Store.vault.value) && (Store.chain.isNotEmpty() || !intent.hasExtra(EXTRA_VPN))) {
                    // Runs only for the apps or sites given to it: same, and try again if it had given up.
                    // With EXTRA_VPN and no chain, the user wants it for all.
                    drop(id)
                } else if (!Store.push(id, intent.getBooleanExtra(EXTRA_VPN, false))) {
                    LogBus.w(Store.profile(id), "Not started: a VPN already closes the chain. Stop it first")
                }
            }
            ACTION_STOP -> if (id != null) {
                Store.removeFrom(id).forEach { rid ->
                    runners.remove(rid)?.stop()
                    ports.remove(rid)
                    LogBus.i(Store.profile(rid), "Stopped")
                }
            }
            ACTION_RECONNECT -> if (id != null) runners[id]?.kick()
            ACTION_STOP_ALL, ACTION_OFF -> {
                if (intent?.action == ACTION_OFF) Store.setPower(false) else Store.clearChain()
                runners.values.forEach { it.stop() }
                runners.clear()
                ports.clear()
                nets.clear()
                LogBus.i(null, if (intent?.action == ACTION_OFF) "Tunely was turned off" else "All connections stopped")
            }
            ACTION_WALL -> VpnBridge.retryWall()
            ACTION_METER -> if (SpeedMeter.on.value) SpeedMeter.start(this, this) else SpeedMeter.stop(this, this)
            // Each goes through the one below it, so all of them start again. Those for single apps go on.
            ACTION_RESTART -> runners.keys.filter { it !in extras }.forEach { rid ->
                runners.remove(rid)?.stop()
                ports.remove(rid)
            }
            else -> {}
        }
        syncRunners()

        if (stopIfIdle(asked = intent?.getBooleanExtra(EXTRA_ASKED, false) == true)) return START_NOT_STICKY
        updateNotification()
        return START_STICKY
    }

    /** Stops the service if no connection runs, the firewall has nothing to do and the speed isn't shown. */
    private fun stopIfIdle(asked: Boolean = false): Boolean {
        val walled = VpnBridge.syncWall(this, asked)
        // What runs for single apps is of no use while Android doesn't bring their traffic here.
        if (!walled && Store.chain.isEmpty() && runners.isNotEmpty()) {
            runners.values.forEach { it.stop() }
            runners.clear()
            ports.clear()
            nets.clear()
            PinnedNetworks.hold(emptySet())
        }
        if (runners.isNotEmpty() || walled) return false
        if (SpeedMeter.wanted(this)) {
            updateNotification()
            return false
        }
        // Until Android destroys the service, a late update would put the notification back, to stay
        // there with nothing behind it.
        running = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
        return true
    }

    override fun onDestroy() {
        running = false
        netCallback?.let { runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
        runCatching { unregisterReceiver(screen) }
        runCatching { unregisterReceiver(installs) }
        Attention.screenOn = true
        runners.values.forEach { it.stop() }
        runners.clear()
        scope.cancel()
        SpeedMeter.stop(this, this)
        PinnedNetworks.onChange = {}
        PinnedNetworks.hold(emptySet())
        super.onDestroy()
    }

    private val main = Handler(Looper.getMainLooper())

    /** Each running connection's proxy port, kept while it stays in the chain (restarts reuse it). */
    private val ports = ConcurrentHashMap<String, Int>()

    /** The only network that each running connection may use, by its key in [runners]. */
    private val nets = ConcurrentHashMap<String, NetPin>()

    /** Running only for the apps and rules given to them, next to the chain. Main thread only. */
    private val extras = mutableSetOf<String>()

    /** Of those, the ones that hit an error only the user can fix. Not started again until something changes. */
    private val gaveUp = mutableSetOf<String>()

    /** How each connection of the chain was started: what it goes through, and whether as the VPN. Main thread only. */
    private val starts = mutableMapOf<String, Pair<String?, Boolean>>()

    /** The settings or the VPN changed, which may start or end what runs without the user's doing. */
    private fun adapt() {
        if (!running) return
        syncRunners()
        if (!stopIfIdle()) updateNotification()
    }

    /**
     * Makes the runners match [Store.chain]: stops those no longer in it, and starts the missing
     * ones from the bottom up, each connecting through the proxy of the one below. While the chain
     * is a VPN, the connections chosen for single apps or sites run next to it, each connecting directly.
     * Without a chain, those run that apps need which may only use the VPN.
     */
    private fun syncRunners() {
        val alone = if (VpnBridge.state.value.takenAway) emptyList() else AppRouter.alone(Store.vault.value)
        val forApps = if (Store.chain.isEmpty() && VpnBridge.state.value.takenAway) emptyList() else AppRouter.extras(Store.vault.value)
        if (Store.chain.lastOrNull()?.vpn != true && alone.isEmpty() && forApps.isEmpty()) gaveUp.clear()
        gaveUp -= Store.chain.map { it.id }.toSet()
        val chain = Store.chain.ifEmpty { alone.takeWhile { it.id !in gaveUp } }
        // Over the other network, for apps that may only use that one.
        val copies = if (AppRouter.supported) Store.vault.value.copies(Net.current) else emptyList()
        val copyKeys = copies.flatMap { c -> c.path.map { NetCopy.key(it, c.net) } }.toSet()
        val ids = chain.map { it.id }.toSet() + (forApps - gaveUp) + (copyKeys - gaveUp)
        // One that moves into the chain has to start again, to go through the connection below it.
        runners.keys.filter { it !in ids || (it in extras && it !in forApps) }.forEach { rid ->
            runners.remove(rid)?.stop()
            ports.remove(rid)
        }
        // The same when the VPN is turned on or off while a connection runs for some apps.
        chain.forEachIndexed { i, e ->
            val start = chain.getOrNull(i - 1)?.id to e.vpn
            // On the same port, so what goes through it goes on.
            if (starts.put(e.id, start) != start) runners.remove(e.id)?.stop()
        }
        starts.keys.retainAll(chain.map { it.id }.toSet())
        extras.clear()
        extras += forApps
        // Before any of them starts, so that none finds its network missing only because nobody asked for it.
        nets.keys.retainAll(ids)
        chain.forEach { nets[it.id] = Store.vault.value.netOf(it.id) }
        (forApps - gaveUp).forEach { nets[it] = Store.vault.value.netOf(it) }
        copies.forEach { c -> c.path.forEach { nets[NetCopy.key(it, c.net)] = c.net } }
        PinnedNetworks.hold(nets.values.toSet())

        val first = chain.firstOrNull()?.let { Store.profile(it.id) }
        var below = first?.let(::portBelow) ?: 0
        var belowName = first?.let(::nameBelow)
        var belowSsh = false
        for (e in chain) {
            val p = Store.profile(e.id) ?: break
            val port = ports.getOrPut(e.id) { if (p.proxyPort in 1..65535) p.proxyPort else freePort() }
            runners.getOrPut(e.id) {
                TunnelRunner(e.id, scope, port, below, e.vpn, belowName, belowSsh, waitsFor = waitsFor(e.id), onGiveUp = ::onRunnerGaveUp)
            }.start()
            below = port
            belowName = p.displayName
            belowSsh = p.isSsh
        }
        for (id in forApps - gaveUp) {
            val p = Store.profile(id) ?: continue
            val port = ports.getOrPut(id) { if (p.proxyPort in 1..65535) p.proxyPort else freePort() }
            runners.getOrPut(id) {
                TunnelRunner(id, scope, port, portBelow(p), vpn = false, viaName = nameBelow(p), waitsFor = waitsFor(id), onGiveUp = ::onRunnerGaveUp)
            }.start()
        }
        copies.forEach(::syncCopy)
    }

    /** Starts what is missing of a way over another network. */
    private fun syncCopy(copy: NetCopy) {
        var below = Net.outside(copy.net)
        var belowName: String? = PinnedNetworks.label(copy.net)
        var belowSsh = false
        for (id in copy.path) {
            val key = NetCopy.key(id, copy.net)
            val p = Store.profile(id) ?: return
            if (key in gaveUp) return
            val port = ports.getOrPut(key) { freePort() }
            runners.getOrPut(key) {
                TunnelRunner(id, scope, port, below, vpn = false, belowName, belowSsh, key, waitsFor(key), ::onRunnerGaveUp)
            }.start()
            below = port
            belowName = p.displayName
            belowSsh = p.isSsh
        }
    }

    /** What the first connection on a way goes through: nothing, or the way out over its only network. Keyhan's library ties its own sockets to that. */
    private fun portBelow(p: Profile): Int = if (p.isKeyhan) 0 else Net.below(p)

    private fun nameBelow(p: Profile): String? = if (p.net == NetPin.ANY) null else PinnedNetworks.label(p.net)

    private fun waitsFor(key: String): () -> String? = { PinnedNetworks.missing(nets[key] ?: NetPin.ANY) }

    /** Ends [id], and its second run over another network if it has one, to start again with its new settings. */
    private fun drop(id: String) = (listOf(id) + NetPin.entries.map { NetCopy.key(id, it) }).forEach { key ->
        gaveUp -= key
        runners.remove(key)?.stop()
    }

    /** A runner hit a login or host key error. Keep its error on screen, stop the service if nothing else runs. */
    private fun onRunnerGaveUp(id: String) = main.post {
        runners.remove(id)
        ports.remove(id)
        if (id in extras || Store.profile(id) == null || AppRouter.alone(Store.vault.value).any { it.id == id }) gaveUp += id
        // It left the chain, and so did everything on top of it.
        syncRunners()
        if (!stopIfIdle()) updateNotification()
    }

    private fun registerNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java)
        // The first answer to the callback comes a little later, and what starts now depends on it.
        runCatching { cm.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()?.let { Net.current = PinnedNetworks.kindOf(it) }
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val prev = lastNetwork
                lastNetwork = network
                if ((prev != null && prev != network) || lostSinceLast) {
                    lostSinceLast = false
                    LogBus.i(null, "Network changed, reconnecting tunnels")
                    runners.forEach { (key, r) -> if ((nets[key] ?: NetPin.ANY) == NetPin.ANY) r.kick() }
                }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val kind = PinnedNetworks.kindOf(caps)
                if (kind == Net.current) return
                Net.current = kind
                // What has to run a second time, over the other network, may be something else now, and
                // so may the apps that the firewall has to stop.
                main.post {
                    if (!running) return@post
                    if (runners.isNotEmpty()) syncRunners()
                    if (!stopIfIdle()) updateNotification()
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
        PinnedNetworks.onChange = { net -> runners.forEach { (key, r) -> if (nets[key] == net) r.kick() } }
    }

    private val screenOn = MutableStateFlow(true)

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            Attention.screenOn = intent.action == Intent.ACTION_SCREEN_ON
            screenOn.value = Attention.screenOn
        }
    }

    private fun watchScreen() {
        // Not to be had from the manifest.
        val both = IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) }
        ContextCompat.registerReceiver(this, screen, both, ContextCompat.RECEIVER_NOT_EXPORTED)
        Attention.screenOn = getSystemService(PowerManager::class.java).isInteractive
        screenOn.value = Attention.screenOn
    }

    private val installs = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) scope.launch(Dispatchers.IO) { NewApps.check(applicationContext) }
        }
    }

    private fun watchInstalls() {
        ContextCompat.registerReceiver(
            this, installs, IntentFilter(Intent.ACTION_PACKAGE_ADDED).apply { addDataScheme("package") }, ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // And what came while nobody was there to notice.
        scope.launch(Dispatchers.IO) { NewApps.check(applicationContext) }
    }

    private fun goForeground() {
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
    }

    /** On the main thread, where the service also ends: see [stopIfIdle]. */
    private fun updateNotification() {
        main.post {
            if (running) getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun used(u: Used) = "↓ ${formatBytes(u.down)}  ↑ ${formatBytes(u.up)}"

    /** The connections that run only for some apps while the VPN is off, or null for none. */
    private fun forSome(statuses: Map<String, TunnelStatus>): String? =
        AppRouter.beside(Store.vault.value).mapNotNull(Store::profile).takeIf { it.isNotEmpty() }?.joinToString(", ") { "${it.displayName} (${short(statuses[it.id])})" }

    private fun buildNotification(): Notification {
        val statuses = TunnelHub.status.value
        val active = Store.chain.mapNotNull { Store.profile(it.id) }
        val up = active.count { statuses[it.id]?.phase == Phase.CONNECTED }

        val guard = Store.vault.value.takeIf { active.isEmpty() && AppRouter.supported && it.stays }?.appRoutes
        val ads = AdBlock.on

        val title = when {
            guard != null -> if (guard.guards) "Firewall is on" else if (ads) "Ad blocker is on" else "Tunely is on"
            active.isEmpty() -> "Tunely"
            active.size == 1 -> active[0].displayName
            else -> "Chain: $up of ${active.size} up"
        }
        val text = when {
            guard != null -> listOf(guard.firewallSummary, if (ads && guard.guards) "Ad blocker on" else "", forSome(statuses) ?: "No connection").filter { it.isNotEmpty() }.joinToString(" · ")
            active.isEmpty() -> "VPN not connected"
            active.size == 1 -> describe(statuses[active[0].id], active[0].forwards.count { it.enabled }) +
                if (VpnBridge.state.value.let { it.up && it.ownerId == active[0].id }) " · VPN on" else ""
            else -> active.joinToString(" → ") { "${it.displayName} (${short(statuses[it.id])})" }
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
        if (active.isNotEmpty()) b.addAction(0, "Stop all", stopAll)
        if (guard != null) b.addAction(0, "Turn Tunely off", PendingIntent.getService(
            this, 3, Intent(this, TunnelService::class.java).setAction(ACTION_OFF), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        ))

        if (SpeedMeter.on.value) {
            val (speed, today) = SpeedMeter.reading.value
            val total = "Today ${used(today.all)}"
            val state = if (active.isEmpty() && guard == null) text else "$title: $text"
            b.setSmallIcon(IconCompat.createWithBitmap(SpeedMeter.icon(this, speed.total)))
                .setContentTitle("↓ ${speedText(speed.down)}   ↑ ${speedText(speed.up)}")
                .setContentText(total)
                .setSubText(if (guard != null) title else if (active.isEmpty()) "VPN not connected" else if (active.size == 1) "$title (${short(statuses[active[0].id])})" else title)
                .setStyle(NotificationCompat.BigTextStyle().bigText(
                    "$total\nMobile data ${used(today.mobile)}\nWi-Fi ${used(today.wifi)}\n$state",
                ))
        }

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
        Phase.RECONNECTING -> if (st.message.isNotEmpty()) st.message else "Reconnecting" + if (st.lastError.isNotBlank()) " · ${st.lastError}" else ""
        Phase.ERROR -> st.message
        else -> "Starting…"
    }
}
