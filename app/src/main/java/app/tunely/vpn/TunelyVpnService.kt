package app.tunely.vpn

import android.Manifest
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.OsConstants
import androidx.annotation.RequiresApi
import app.tunely.data.AppRoutes
import app.tunely.data.DnsRoute
import app.tunely.data.LogBus
import app.tunely.data.Store
import app.tunely.geo.AdBlock
import app.tunely.geo.GeoRules
import app.tunely.geo.IranianApps
import app.tunely.ui.MainActivity
import java.io.File
import java.util.concurrent.Executors

/**
 * The Android VPN. Started by [VpnBridge] when a server with VPN turned on connects, or for the firewall.
 * Tunely's own app is left out of the VPN so its SSH connection goes straight to the server.
 *
 * Android's VPN ([tun]) and what carries its traffic ([Carry]) are kept apart. Another connection only means
 * another carrier, and Android notices nothing. When Android has to be given a new VPN, because other apps or
 * addresses belong in it, the new one takes over before the old one goes. So there is no moment in between in
 * which apps go out around it: what they send then waits, or is lost.
 */
class TunelyVpnService : VpnService() {

    companion object {
        /** Make the VPN what [VpnBridge] and the settings say now. */
        const val ACTION_SYNC = "app.tunely.VPN_SYNC"
    }

    /** Who takes what apps send into the VPN. */
    private sealed interface Carry {
        /** The connection whose proxy is on [port]. */
        data class Tunnel(val port: Int) : Carry
        /** Tunely itself, without a connection for all: each app over the network it may use, or through a connection that runs only for it. */
        data object Direct : Carry
        /** Without a connection, only the names that apps look up come here ([Shape.names]), and Tunely answers. */
        data object Names : Carry
        /** Nobody reads it, so it leads nowhere, and costs nothing. */
        data object Nobody : Carry
    }

    /** What Android is told about a VPN. While this stays the same, so does the VPN. */
    private data class Shape(
        val apps: Set<String>,
        /** All but [apps] are in it, instead of only those. */
        val allBut: Boolean,
        /** IPv4 networks that stay out of it. Null for none, and for no IPv6 ones either. */
        val skip: List<String>? = null,
        val bypass: Boolean = false,
        val metered: Boolean = false,
        /** Only Tunely's DNS server is in it. All else that the apps send goes out as if there were no VPN. */
        val names: Boolean = false,
    )

    /** [whole]: for all that a connection would carry, not only for what the firewall has to stop. */
    private class Plan(val shape: Shape, val carry: Carry, val whole: Boolean)

    /** Engine start and stop block, so they run off the main thread, one at a time. */
    private val worker = Executors.newSingleThreadExecutor()
    private var tun: ParcelFileDescriptor? = null
    private var shape: Shape? = null
    private var carry: Carry? = null
    private var whole = false
    @Volatile private var lastStart = 0
    /** The SOCKS5 front that answers DNS, when the global DNS server is on, and tells apps apart. */
    private var front: DnsFront? = null
    /** Counts what each app uses. */
    private var meter: AppMeter? = null

    override fun onCreate() {
        super.onCreate()
        VpnBridge.service = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        // Otherwise started by the system (for example always-on VPN), without anything to carry it.
        if (intent?.action == ACTION_SYNC) sync() else worker.execute { stopIfEmpty() }
        return START_NOT_STICKY
    }

    /**
     * The settings, or the connection that has the VPN, changed. With [again], what carries the traffic
     * starts again in any case, which ends all open connections, so none stays on its old way.
     */
    fun sync(again: Boolean = false) {
        worker.execute {
            follow(again)
            stopIfEmpty()
        }
    }

    /** What is wanted now, or null for no VPN. */
    private fun plan(): Plan? {
        val port = VpnBridge.port()
        if (port != 0) return Plan(wholeShape(), Carry.Tunnel(port), whole = true)
        if (!VpnBridge.guards() && !whole) return null
        val vault = Store.vault.value
        // On the way from one connection to the next, or to the first one, nothing goes out around them.
        if (vault.chain.lastOrNull()?.vpn == true && !VpnBridge.state.value.takenAway && (VpnBridge.guards() || whole && carry != Carry.Direct))
            return Plan(wholeShape(), Carry.Nobody, whole = true)
        if (!VpnBridge.guards()) return null
        if (VpnBridge.carriesAll()) return Plan(wholeShape(), Carry.Direct, whole = true)
        val wall = VpnBridge.walled()
        val apps = installed(wall?.apps.orEmpty())
        // With none of them installed, an empty list would mean every app.
        val walls = wall != null && (apps.isNotEmpty() || wall.allBut)
        // Android has one list of apps and one of addresses for a VPN. To stop some apps and hear the names that the others look up, all has to go in.
        // The same while Android blocks all that is not in the VPN.
        val lockdown = Build.VERSION.SDK_INT >= 29 && isLockdownEnabled
        if (VpnBridge.names()) return if (walls || lockdown) Plan(wholeShape(), Carry.Direct, whole = true) else Plan(namesShape(), Carry.Names, whole = false)
        if (lockdown) return Plan(wholeShape(), Carry.Direct, whole = true)
        if (wall == null || !walls) return idle()?.let { Plan(Shape(setOf(it), allBut = false), Carry.Nobody, whole = false) } ?: Plan(wholeShape(), Carry.Direct, whole = true)
        // Metered, so that apps on mobile data don't take it for Wi-Fi, and download what can wait.
        return Plan(Shape(if (wall.allBut) apps + packageName else apps, wall.allBut, metered = wall.mobile.isNotEmpty()), if (wall.carries) Carry.Direct else Carry.Nobody, whole = false)
    }

    private var idler: String? = null

    /**
     * An app for the VPN that has nothing to do: one that Android gives no internet anyway. With it alone in
     * the VPN, that stays up, no other app sees or feels it, and nothing has to be carried, which would cost
     * battery. Null if there is none, which no phone is known for.
     */
    private fun idle(): String? {
        fun offline(app: String) = packageManager.checkPermission(Manifest.permission.INTERNET, app) != PackageManager.PERMISSION_GRANTED
        idler?.takeIf { installed(setOf(it)).isNotEmpty() && offline(it) }?.let { return it }
        return runCatching {
            // Android's own parts, below that, may have more than their permissions say. Preinstalled apps first: they don't go away.
            packageManager.getInstalledApplications(0).filter { it.uid % 100_000 >= Process.FIRST_APPLICATION_UID }
                .sortedWith(compareBy({ it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }, { it.packageName })).firstOrNull { offline(it.packageName) }?.packageName
        }.getOrNull().also { idler = it }
    }

    private fun follow(again: Boolean = false) {
        val next = plan() ?: return close()
        if (tun == null || next.shape != shape) {
            val fd = try {
                establish(next.shape)
            } catch (e: Exception) {
                return failed("VPN could not start: ${e.message ?: e.javaClass.simpleName}")
            }
            if (fd == null) {
                close()
                VpnBridge.onGone()
                VpnBridge.onFailed("VPN permission was taken back. Connect the server again to allow it")
                return
            }
            // Android put the new one in the place of the old one already.
            stopEngine()
            runCatching { tun?.close() }
            tun = fd
            shape = next.shape
        } else if (next.carry == carry && !again) {
            whole = next.whole
            if (carry is Carry.Tunnel) up()
            return
        } else stopEngine()
        whole = next.whole
        carry = next.carry
        when (val c = next.carry) {
            is Carry.Tunnel -> if (!startTunnel(c.port)) return failed("The VPN engine did not start")
            Carry.Direct -> if (!startDirect()) {
                LogBus.w(null, "The VPN engine did not start, so Tunely can't send apps on without a connection")
                // Those that may only use mobile data have no internet now, but none goes over Wi-Fi either. All the others must not suffer for it.
                if (whole) return close()
            }
            Carry.Names -> if (!startNames()) {
                LogBus.w(null, "The VPN engine did not start, so names are not looked up by Tunely")
                return close()
            }
            Carry.Nobody -> {}
        }
        if (carry != Carry.Nobody) AdBlock.sync()
        VpnBridge.onWall(carry !is Carry.Tunnel)
        if (carry is Carry.Tunnel) up()
    }

    private fun up() {
        if (!VpnBridge.state.value.up) VpnBridge.onUp(lockdown = Build.VERSION.SDK_INT >= 29 && isLockdownEnabled)
    }

    /** Goes on with what is left without the connection that had the VPN, if one did. */
    private fun failed(reason: String) {
        val had = VpnBridge.port() != 0
        close()
        if (!had) return LogBus.w(null, reason)
        VpnBridge.onFailed(reason)
        follow()
    }

    private fun establish(s: Shape): ParcelFileDescriptor? {
        val b = Builder()
            .setSession("Tunely")
            .setMtu(VpnConfig.MTU)
            .addAddress(VpnConfig.ADDRESS_V4, 32)
            .addDnsServer(VpnConfig.DNS_V4)
            .setBlocking(false)
        if (s.names) {
            b.addRoute(VpnConfig.DNS_V4, 32)
            // Otherwise Android stops all IPv6 of the apps, because the VPN has no address of that kind.
            b.allowFamily(OsConstants.AF_INET6)
            b.allowBypass()
        } else routes(b, s)
        s.apps.forEach { if (s.allBut) b.addDisallowedApplication(it) else b.addAllowedApplication(it) }
        b.setConfigureIntent(
            PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        )
        if (Build.VERSION.SDK_INT >= 29) b.setMetered(s.metered)
        return b.establish()
    }

    private fun routes(b: Builder, s: Shape) {
        // IPv6 goes into the tunnel too, so it cannot leak around it. With IPv6 off (the default)
        // it is refused there at once (SOCKS "not allowed" / Xray blackhole), so apps fall back to IPv4.
        // "Local network direct": LAN, link-local and multicast stay out of the VPN entirely.
        if (s.skip != null) VpnConfig.routesExcluding(s.skip).forEach { (a, p) -> b.addRoute(a, p) }
        else b.addRoute("0.0.0.0", 0)
        runCatching {
            b.addAddress(VpnConfig.ADDRESS_V6, 128)
            if (s.skip != null) VpnConfig.routesExcludingV6(VpnConfig.LOCAL_V6).forEach { (a, p) -> b.addRoute(a, p) }
            else b.addRoute("::", 0)
        }
        if (s.bypass) b.allowBypass()
    }

    /** All apps but Tunely, and those that the user sends direct: some of these don't work when they see a VPN. */
    private fun namesShape(): Shape {
        val direct = Store.vault.value.appRoutes.apps.filterValues { it == AppRoutes.DIRECT }.keys + AppRoutes.ALWAYS_OUTSIDE
        return Shape(installed(direct) + packageName, allBut = true, names = true)
    }

    /**
     * The VPN for all that a connection carries. Normally all apps are in it but Tunely, whose own connections must go
     * straight to the servers, and [AppRoutes.outside]. Android takes a list of apps to leave out or of apps
     * to let in, never both; the second is for "other apps direct".
     */
    private fun wholeShape(): Shape {
        val vault = Store.vault.value
        // An app is kept to one network inside the VPN, which only works where apps can be told apart.
        val routes = vault.appRoutes.let { if (AppRouter.supported) it else it.copy(nets = emptyMap()) }
        // With a company behind one of the connections, private addresses go in as well;
        // DnsFront sends the others to the local network.
        val skip = if (!vault.bypassLan) null else if (vault.privateInVpn) VpnConfig.LOCAL_V4 - VpnConfig.PRIVATE_V4.toSet() else VpnConfig.LOCAL_V4
        // Lets apps that pick the Wi-Fi network themselves use it, which Cast and Quick Share do to
        // reach a device nearby. Android refuses that inside a VPN by default. Apps that don't
        // ask for a network, which is nearly all traffic, still go into the VPN.
        // While only some apps have internet, or some may only use the VPN, nobody may go around.
        val bypass = vault.bypassLan && !routes.othersBlocked && routes.vpnOnly.isEmpty()
        // Those that the user looks at are in it whichever way they go: AppRouter sends the direct ones on directly.
        val looked = if (AppRouter.supported) vault.looked else emptySet()
        if (routes.onlyListed && AppRouter.supported && !vault.takesOthersIn) {
            // With none of them installed, an empty list would mean every app, Tunely included.
            installed(routes.inside + looked).takeIf { it.isNotEmpty() }?.let { return Shape(it, allBut = false, skip, bypass) }
        }
        return Shape(installed(routes.outside(vault.bypassLan) - looked) + packageName, allBut = true, skip, bypass)
    }

    /** Android refuses the names of others. */
    private fun installed(apps: Set<String>): Set<String> =
        apps.filterTo(HashSet()) { runCatching { packageManager.getApplicationInfo(it, 0) }.isSuccess }

    private fun startTunnel(port: Int): Boolean {
        val ownDns = Store.effectiveDns().route != DnsRoute.REMOTE
        // The front answers DNS (own DNS) and sends sites where the rules say.
        // It also sends apps to their own connections, and refuses blocked ones, when some were chosen.
        val routing = AppRouter.supported && Store.vault.value.let { it.splitsApps || it.looks }
        val useFront = ownDns || Store.vault.value.hasRules || routing || AdBlock.on
        GeoRules.sync()
        IranianApps.sync()
        return startEngine(mapDns = !ownDns) {
            val route = if (routing) byApp { router, client -> router.routeFor(client, port) } else null
            val enginePort = if (useFront) DnsFront(port, route = route).start().also { front = it }.port else port
            // Not worth staying offline for.
            if (AppMeter.supported) meter = runCatching { AppMeter(this).takeIf { it.start() } }.getOrNull()
            enginePort
        }
    }

    /**
     * Without a connection. The engine sleeps until an app sends something, and mobile data next to Wi-Fi is
     * only on while one that may use nothing else does ([PinnedNetworks]).
     */
    private fun startDirect(): Boolean {
        if (!AppRouter.supported) return false
        val all = whole
        // The user's own DNS servers are asked by Tunely. Otherwise an app's names are looked up where its connections go out.
        // So it has to be with apps that may only use the VPN: Android may ask for them, and then nobody can tell whose question it is.
        val ownDns = Store.vault.value.let { it.dns.alone && it.appRoutes.vpnOnly.isEmpty() }
        return startEngine(mapDns = !ownDns) {
            DnsFront(0, dnsHere = ownDns, route = byApp { router, client -> router.guardedRoute(client, all) }).start().also { front = it }.port
        }
    }

    /** The engine sleeps until an app looks up a name. */
    private fun startNames(): Boolean = AppRouter.supported && startEngine(mapDns = false) {
        // What the apps then do with an address is not Tunely's business, so they are told IPv6 ones too.
        DnsFront(0, dnsHere = true, ipv6 = { true }).start().also { front = it }.port
    }

    @RequiresApi(29)
    private fun byApp(way: (AppRouter, Int) -> DnsFront.Route): (Int) -> DnsFront.Route {
        if (!Flows.track(true)) throw IllegalStateException("no memory to track apps")
        val router = AppRouter(this)
        return { client -> way(router, client) }
    }

    /** Starts the engine on [tun], with the proxy whose port [proxy] gives. */
    private fun startEngine(mapDns: Boolean, proxy: () -> Int): Boolean {
        val ok = try {
            val conf = File(cacheDir, "tproxy.yml")
            conf.writeText(VpnConfig.yaml(proxy(), mapDns))
            TProxy.TProxyStartService(conf.absolutePath, tun!!.fd)
        } catch (e: Throwable) {
            false
        }
        if (!ok) stopEngine()
        return ok
    }

    /** What apps send from now on waits in [tun], which stays open. */
    private fun stopEngine() {
        if (carry == null || carry == Carry.Nobody) return
        carry = null
        runCatching { TProxy.TProxyStopService() }
        val m = meter
        meter = null
        if (m != null && AppMeter.supported) runCatching { m.stop() }
        front?.close()
        front = null
        Requests.save()
        runCatching { Flows.track(false) }
    }

    private fun close() {
        stopEngine()
        runCatching { tun?.close() }
        tun = null
        shape = null
        carry = null
        whole = false
        AdBlock.save()
        VpnBridge.onWall(false)
    }

    private fun stopIfEmpty() {
        // With an owner, a new connection is on its way to here.
        // And one that was asked for since the last start is not to be missed.
        if (tun == null && VpnBridge.state.value.ownerId == null) stopSelf(lastStart)
    }

    override fun onRevoke() {
        VpnBridge.onRevoked()
        worker.execute { close() }
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        if (VpnBridge.service === this) {
            VpnBridge.service = null
            VpnBridge.onGone()
        }
        worker.execute { close() }
        worker.shutdown()
        super.onDestroy()
    }
}
