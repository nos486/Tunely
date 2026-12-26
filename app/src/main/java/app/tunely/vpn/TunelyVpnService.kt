package app.tunely.vpn

import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.annotation.RequiresApi
import app.tunely.data.AppRoutes
import app.tunely.data.DnsRoute
import app.tunely.data.Store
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
        const val EXTRA_PORT = "port"
        const val EXTRA_NAME = "name"
    }

    /** Engine start and stop block, so they run off the main thread, one at a time. */
    private val worker = Executors.newSingleThreadExecutor()
    private var tun: ParcelFileDescriptor? = null
    private var tunPort = 0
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
        val port = intent?.getIntExtra(EXTRA_PORT, 0) ?: 0
        if (intent?.action != ACTION_UP || port == 0) {
            // Started by the system (for example always-on VPN) without a tunnel to carry it.
            if (tun == null) stopSelf()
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
            if (lan) b.allowBypass()
            chooseApps(b)
            b.setConfigureIntent(
                PendingIntent.getActivity(
                    this, 0, Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            if (Build.VERSION.SDK_INT >= 29) b.setMetered(false)
            b.establish()
        } catch (e: Exception) {
            VpnBridge.onFailed("VPN could not start: ${e.message ?: e.javaClass.simpleName}")
            stopSelf()
            return
        }
        if (fd == null) {
            VpnBridge.onFailed("VPN permission was taken back. Connect the server again to allow it")
            stopSelf()
            return
        }
        val conf = File(cacheDir, "tproxy.yml")
        val ownDns = Store.effectiveDns().route != DnsRoute.REMOTE
        // The front answers DNS (own DNS) and sends sites where the rules say.
        // It also sends apps to their own connections, and refuses blocked ones, when some were chosen.
        val routing = AppRouter.supported && Store.vault.value.appRoutes.splits
        val useFront = ownDns || Store.vault.value.hasRules || routing
        GeoRules.sync()
        IranianApps.sync()
        val started = try {
            val route = if (routing) routeByApp(port) else null
            val enginePort = if (useFront) DnsFront(port, route = route).start().also { front = it }.port else port
            conf.writeText(VpnConfig.yaml(enginePort, mapDns = !ownDns))
            // Not worth staying offline for.
            if (AppMeter.supported) meter = runCatching { AppMeter(this).takeIf { it.start() } }.getOrNull()
            TProxy.TProxyStartService(conf.absolutePath, fd.fd)
        } catch (e: Throwable) {
            false
        }
        if (!started) {
            front?.close()
            front = null
            stopMeter()
            if (routing) runCatching { Flows.track(false) }
            runCatching { fd.close() }
            VpnBridge.onFailed("The VPN engine did not start")
            stopSelf()
            return
        }
        tun = fd
        tunPort = port
        VpnBridge.onUp()
    }

    /**
     * Which apps the VPN covers. Normally all but Tunely, whose own connections must go straight to
     * the servers, and [AppRoutes.outside]. Android takes a list of apps to leave out or of apps
     * to let in, never both; the second is for "other apps direct".
     */
    private fun chooseApps(b: Builder) {
        val routes = Store.vault.value.appRoutes
        if (routes.onlyListed && AppRouter.supported) {
            val added = routes.inside.count { runCatching { b.addAllowedApplication(it) }.isSuccess }
            // With none of them installed, an empty list would mean every app, Tunely included.
            if (added > 0) return
        }
        b.addDisallowedApplication(packageName)
        routes.outside(Store.vault.value.bypassLan).forEach { runCatching { b.addDisallowedApplication(it) } }
    }

    @RequiresApi(29)
    private fun routeByApp(default: Int): (Int) -> Int {
        if (!Flows.track(true)) throw IllegalStateException("no memory to track apps")
        val router = AppRouter(this)
        return { client -> router.portFor(client, default) }
    }

    private fun stopMeter() {
        val m = meter ?: return
        meter = null
        if (AppMeter.supported) runCatching { m.stop() }
    }

    private fun teardown() {
        if (tun == null) return
        runCatching { TProxy.TProxyStopService() }
        stopMeter()
        runCatching { tun?.close() }
        front?.close()
        front = null
        Flows.track(false)
        tun = null
        tunPort = 0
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
        worker.execute { teardown() }
        stopSelf()
    }

    override fun onRevoke() {
        worker.execute { teardown() }
        VpnBridge.onRevoked()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        if (VpnBridge.service === this) VpnBridge.service = null
        worker.execute { teardown() }
        worker.shutdown()
        super.onDestroy()
    }
}
