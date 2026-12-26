package app.tunely.vpn

import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.annotation.RequiresApi
import app.tunely.data.AppRoutes
import app.tunely.data.DnsRoute
import app.tunely.data.LogBus
import app.tunely.data.Store
import app.tunely.data.Wall
import app.tunely.geo.GeoRules
import app.tunely.geo.IranianApps
import app.tunely.ui.MainActivity
import java.io.File
import java.util.concurrent.Executors

/**
 * The Android VPN. Started by [VpnBridge] when a server with VPN turned on connects.
 * Tunely's own app is left out of the VPN so its SSH connection goes straight to the server.
 */
class TunelyVpnService : VpnService() {

    companion object {
        const val ACTION_UP = "app.tunely.VPN_UP"
        /** Raise or drop the [wall], as the settings say. */
        const val ACTION_WALL = "app.tunely.VPN_WALL"
        const val EXTRA_PORT = "port"
        const val EXTRA_NAME = "name"
    }

    /** Engine start and stop block, so they run off the main thread, one at a time. */
    private val worker = Executors.newSingleThreadExecutor()
    private var tun: ParcelFileDescriptor? = null
    private var tunPort = 0
    @Volatile private var lastStart = 0
    /**
     * The firewall's own VPN, up while no connection has the VPN (see [AppRoutes.wall]), with only the
     * apps in it that it is about. Nobody reads what they send, so it leads nowhere, and costs nothing.
     * Only while some of them are to use mobile data next to Wi-Fi does the engine run for it.
     */
    private var wall: ParcelFileDescriptor? = null
    private var walled: Wall? = null
    /** The engine runs for the [wall]. */
    private var wallRuns = false

    /** One of the two is up. */
    private val holds: Boolean get() = tun != null || wall != null
    private var tunName = "Tunely"
    /** The SOCKS5 front that answers DNS, when the global DNS server is on. */
    private var front: DnsFront? = null
    /** Counts what each app uses. */
    private var meter: AppMeter? = null

    override fun onCreate() {
        super.onCreate()
        VpnBridge.service = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        if (intent?.action == ACTION_WALL) {
            worker.execute { if (tun == null && !raiseWall()) stopSelf(startId) }
            return START_NOT_STICKY
        }
        val port = intent?.getIntExtra(EXTRA_PORT, 0) ?: 0
        if (intent?.action != ACTION_UP || port == 0) {
            // Started by the system (for example always-on VPN) without a tunnel to carry it.
            worker.execute { if (!holds) stopSelf(startId) }
            return START_NOT_STICKY
        }
        val name = intent.getStringExtra(EXTRA_NAME) ?: "Tunely"
        worker.execute { up(port, name) }
        return START_NOT_STICKY
    }

    private fun up(port: Int, name: String) {
        if (!VpnBridge.wants(port)) return
        if (tun != null && tunPort == port) return
        teardown()
        tunName = name
        val fd = try {
            val b = Builder()
                .setSession(name)
                .setMtu(VpnConfig.MTU)
                .addAddress(VpnConfig.ADDRESS_V4, 32)
                .addDnsServer(VpnConfig.DNS_V4)
                .setBlocking(false)
            // IPv6 goes into the tunnel too, so it cannot leak around it. With IPv6 off (the default)
            // it is refused there at once (SOCKS "not allowed" / Xray blackhole), so apps fall back to IPv4.
            // "Local network direct": LAN, link-local and multicast stay out of the VPN entirely.
            val lan = Store.vault.value.bypassLan
            // With a company behind one of the connections, private addresses go in as well;
            // DnsFront sends the others to the local network.
            val skip = if (Store.vault.value.privateInVpn) VpnConfig.LOCAL_V4 - VpnConfig.PRIVATE_V4.toSet() else VpnConfig.LOCAL_V4
            if (lan) VpnConfig.routesExcluding(skip).forEach { (a, p) -> b.addRoute(a, p) }
            else b.addRoute("0.0.0.0", 0)
            runCatching {
                b.addAddress(VpnConfig.ADDRESS_V6, 128)
                if (lan) VpnConfig.routesExcludingV6(VpnConfig.LOCAL_V6).forEach { (a, p) -> b.addRoute(a, p) }
                else b.addRoute("::", 0)
            }
            // Lets apps that pick the Wi-Fi network themselves use it, which Cast and Quick Share do to
            // reach a device nearby. Android refuses that inside a VPN by default. Apps that don't
            // ask for a network, which is nearly all traffic, still go into the VPN.
            // While only some apps have internet, nobody may go around.
            if (lan && !Store.vault.value.appRoutes.othersBlocked) b.allowBypass()
            chooseApps(b)
            finish(b)
        } catch (e: Exception) {
            VpnBridge.onFailed("VPN could not start: ${e.message ?: e.javaClass.simpleName}")
            if (!raiseWall()) stopSelf()
            return
        }
        if (fd == null) {
            VpnBridge.onFailed("VPN permission was taken back. Connect the server again to allow it")
            dropWall()
            stopSelf()
            return
        }
        // Android put the new one in its place already.
        dropWall()
        val ownDns = Store.effectiveDns().route != DnsRoute.REMOTE
        // The front answers DNS (own DNS) and sends sites where the rules say.
        // It also sends apps to their own connections, and refuses blocked ones, when some were chosen.
        val routing = AppRouter.supported && Store.vault.value.splitsApps
        val useFront = ownDns || Store.vault.value.hasRules || routing
        GeoRules.sync()
        IranianApps.sync()
        val started = runEngine(fd, mapDns = !ownDns) {
            val route = if (routing) routeByApp(port) else null
            val enginePort = if (useFront) DnsFront(port, route = route).start().also { front = it }.port else port
            // Not worth staying offline for.
            if (AppMeter.supported) meter = runCatching { AppMeter(this).takeIf { it.start() } }.getOrNull()
            enginePort
        }
        if (!started) {
            stopFront()
            stopMeter()
            VpnBridge.onFailed("The VPN engine did not start")
            val walled = raiseWall()
            runCatching { fd.close() }
            if (!walled) stopSelf()
            return
        }
        tun = fd
        tunPort = port
        VpnBridge.onUp(lockdown = Build.VERSION.SDK_INT >= 29 && isLockdownEnabled)
    }

    /** Starts the engine on [fd], with the proxy whose port [proxy] gives. */
    private fun runEngine(fd: ParcelFileDescriptor, mapDns: Boolean, proxy: () -> Int): Boolean = try {
        val conf = File(cacheDir, "tproxy.yml")
        conf.writeText(VpnConfig.yaml(proxy(), mapDns))
        TProxy.TProxyStartService(conf.absolutePath, fd.fd)
    } catch (e: Throwable) {
        false
    }

    private fun stopFront() {
        front?.close()
        front = null
        runCatching { Flows.track(false) }
    }

    private fun finish(b: Builder, metered: Boolean = false): ParcelFileDescriptor? {
        b.setConfigureIntent(
            PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        )
        if (Build.VERSION.SDK_INT >= 29) b.setMetered(metered)
        return b.establish()
    }

    /**
     * Makes the [wall] what the settings say. False if there is none now. Its engine has to wait while
     * the one of a connection still runs: [run] false leaves it to a later [runWall].
     */
    private fun raiseWall(run: Boolean = true): Boolean {
        val wanted = VpnBridge.walled()
        if (wall != null && wanted == walled) return true
        // So that apps don't take it for Wi-Fi, and download what can wait.
        val metered = wanted?.mobile?.isNotEmpty() == true
        val fd = if (wanted == null) null else try {
            val b = Builder().setSession("Tunely firewall").setMtu(VpnConfig.MTU).setBlocking(false)
                .addAddress(VpnConfig.ADDRESS_V4, 32).addRoute("0.0.0.0", 0)
            runCatching { b.addAddress(VpnConfig.ADDRESS_V6, 128).addRoute("::", 0) }
            // The engine answers these, with names to be looked up over mobile data.
            if (metered) b.addDnsServer(VpnConfig.DNS_V4)
            if (wanted.allBut) {
                b.addDisallowedApplication(packageName)
                wanted.apps.forEach { runCatching { b.addDisallowedApplication(it) } }
                finish(b, metered)
            }
            // With none of them installed, an empty list would mean every app.
            else if (wanted.apps.count { runCatching { b.addAllowedApplication(it) }.isSuccess } == 0) null else finish(b, metered)
        } catch (e: Exception) {
            LogBus.w(null, "The firewall could not start: ${e.message ?: e.javaClass.simpleName}")
            null
        }
        dropWall()
        if (fd == null) {
            if (wanted != null) VpnBridge.onGone()
            return false
        }
        wall = fd
        walled = wanted
        if (run) runWall()
        VpnBridge.onWall(true)
        return true
    }

    /**
     * Starts the engine for the [wall] if some of its apps are to use mobile data. It sleeps until one of
     * them sends something, and mobile data is only on while they do ([PinnedNetworks]). Without the
     * engine they have no internet, but none goes over Wi-Fi either.
     */
    private fun runWall() {
        val fd = wall ?: return
        if (wallRuns || walled?.mobile.isNullOrEmpty() || !AppRouter.supported) return
        wallRuns = runEngine(fd, mapDns = true) {
            if (!Flows.track(true)) throw IllegalStateException("no memory to track apps")
            val router = AppRouter(this)
            DnsFront(0) { client -> router.guardedRoute(client) }.start().also { front = it }.port
        }
        if (!wallRuns) {
            stopFront()
            LogBus.w(null, "The firewall could not send apps over mobile data, so they have no internet now")
        }
    }

    private fun dropWall() {
        if (wallRuns) {
            runCatching { TProxy.TProxyStopService() }
            stopFront()
            wallRuns = false
        }
        runCatching { wall?.close() }
        wall = null
        walled = null
        VpnBridge.onWall(false)
    }

    /**
     * Which apps the VPN covers. Normally all but Tunely, whose own connections must go straight to
     * the servers, and [AppRoutes.outside]. Android takes a list of apps to leave out or of apps
     * to let in, never both; the second is for "other apps direct".
     */
    private fun chooseApps(b: Builder) {
        // An app is kept to one network inside the VPN, which only works where apps can be told apart.
        val routes = Store.vault.value.appRoutes.let { if (AppRouter.supported) it else it.copy(nets = emptyMap()) }
        if (routes.onlyListed && AppRouter.supported) {
            val added = routes.inside.count { runCatching { b.addAllowedApplication(it) }.isSuccess }
            // With none of them installed, an empty list would mean every app, Tunely included.
            if (added > 0) return
        }
        b.addDisallowedApplication(packageName)
        routes.outside(Store.vault.value.bypassLan).forEach { runCatching { b.addDisallowedApplication(it) } }
    }

    @RequiresApi(29)
    private fun routeByApp(default: Int): (Int) -> DnsFront.Route {
        if (!Flows.track(true)) throw IllegalStateException("no memory to track apps")
        val router = AppRouter(this)
        return { client -> router.routeFor(client, default) }
    }

    private fun stopMeter() {
        val m = meter ?: return
        meter = null
        if (AppMeter.supported) runCatching { m.stop() }
    }

    /** With [guard], the [wall] takes over first, so that the apps it is about find no gap. */
    private fun teardown(guard: Boolean = false) {
        if (tun == null) return
        if (guard) raiseWall(run = false)
        runCatching { TProxy.TProxyStopService() }
        stopMeter()
        runCatching { tun?.close() }
        stopFront()
        tun = null
        tunPort = 0
        if (guard) runWall()
    }

    /** Builds the VPN again on the same proxy, so a new DNS route takes effect. */
    fun reload() {
        worker.execute {
            val port = tunPort
            if (tun == null || port == 0) return@execute
            teardown()
            up(port, tunName)
        }
    }

    /** Called by [VpnBridge] when the tunnel that owns the VPN stops. */
    fun shutdown() {
        worker.execute {
            teardown(guard = true)
            stopIfEmpty()
        }
    }

    /** The settings changed: raises, drops or changes the [wall], unless a connection has the VPN. */
    fun syncWall() {
        worker.execute {
            if (tun == null) raiseWall()
            stopIfEmpty()
        }
    }

    private fun stopIfEmpty() {
        // With an owner, a new connection is on its way to here.
        // And one that was asked for since the last start is not to be missed.
        if (!holds && VpnBridge.state.value.ownerId == null) stopSelf(lastStart)
    }

    override fun onRevoke() {
        worker.execute {
            teardown()
            dropWall()
        }
        VpnBridge.onRevoked()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        if (VpnBridge.service === this) {
            VpnBridge.service = null
            VpnBridge.onGone()
        }
        worker.execute {
            teardown()
            dropWall()
        }
        worker.shutdown()
        super.onDestroy()
    }
}
