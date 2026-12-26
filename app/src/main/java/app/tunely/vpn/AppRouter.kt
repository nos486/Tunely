package app.tunely.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.PowerManager
import androidx.annotation.RequiresApi
import app.tunely.data.AppRoutes
import app.tunely.data.LogBus
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.data.Vault
import app.tunely.service.Phase
import app.tunely.service.TunnelHub
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/** An app's own connection inside the VPN, as the engine saw it. */
data class AppFlow(val protocol: Int, val app: InetSocketAddress, val target: InetSocketAddress) {
    companion object {
        const val SIZE = 38

        /** Reads the layout written by tunely-flows.c; null if [b] isn't one. */
        fun parse(b: ByteArray): AppFlow? {
            if (b.size != SIZE) return null
            val n = b[1].toInt()
            if (n != 4 && n != 16) return null
            fun port(i: Int) = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
            fun ip(i: Int) = InetAddress.getByAddress(b.copyOfRange(i, i + n))
            return AppFlow(b[0].toInt(), InetSocketAddress(ip(6), port(2)), InetSocketAddress(ip(22), port(4)))
        }
    }
}

/**
 * Sends each app's traffic to the connection chosen for it ([AppRoutes]).
 *
 * Android runs one VPN at a time, so this happens inside Tunely's: [DnsFront] asks here which proxy
 * each connection belongs to. The engine notes the app's addresses ([Flows]), Android says which app
 * owns them, and the app's connection has its own proxy port. Apps without a choice, and connections
 * whose app can't be told, use the VPN's own connection. If an app's connection is down, its traffic
 * is refused; it never falls back to another one. So is all traffic of a blocked app. While all other
 * apps are blocked, an app that can't be told is too, and only Android itself goes on as usual.
 */
class AppRouter(ctx: Context) {
    private val app = ctx.applicationContext
    private val cm = app.getSystemService(ConnectivityManager::class.java)

    private class Uids(val routes: AppRoutes, val madeAt: Long, val targets: Map<Int, Pair<String, String>>, val browsers: Map<Int, String>)

    @Volatile private var uids: Uids? = null
    /** Apps already mentioned in the log since the VPN started. */
    private val logged = ConcurrentHashMap.newKeySet<String>()

    /** The proxy port for the SOCKS connection that came from [clientPort]; 0 if there is none, or what [DnsFront] has for other cases. */
    @RequiresApi(29)
    fun portFor(clientPort: Int, default: Int): Int {
        browserPorts.remove(clientPort)
        val flow = Flows.take(clientPort)?.let { AppFlow.parse(it) } ?: return unknown(default)
        val uid = runCatching { cm.getConnectionOwnerUid(flow.protocol, flow.app, flow.target) }.getOrDefault(-1)
        val now = uids()
        // A choice for the browser itself comes first.
        val (pkg, target) = now.targets[uid] ?: return when {
            isDirectPage(now, uid) -> DnsFront.STRAIGHT
            !othersBlocked || uid >= 0 && uid % PER_USER < FIRST_APP -> {
                now.browsers[uid]?.let { browserPorts[clientPort] = it }
                default
            }
            uid < 0 -> DnsFront.ONLY_DNS
            else -> DnsFront.BLOCKED
        }
        if (target == AppRoutes.BLOCK) {
            if (logged.add("$pkg>$target")) LogBus.i(null, "$pkg has no internet: you blocked it")
            return DnsFront.BLOCKED
        }
        if (target == SiteRules.VPN) return DnsFront.CHOSEN
        val profile = Store.profile(target) ?: return unknown(default)
        val st = TunnelHub.get(target)
        val port = st?.proxyPort?.takeIf { st.phase != Phase.ERROR } ?: 0
        if (logged.add("$pkg>$target>${port > 0}")) {
            if (port > 0) LogBus.i(profile, "$pkg goes through this connection")
            else LogBus.w(profile, "$pkg is blocked: its connection is not running")
        }
        return if (port == default) DnsFront.CHOSEN else port
    }

    private val othersBlocked: Boolean get() = Store.vault.value.appRoutes.othersBlocked

    private fun unknown(default: Int): Int = if (othersBlocked) DnsFront.ONLY_DNS else default

    private val pages by lazy { BrowserPages(app) }

    /** The connection is a browser's, and it shows a page that a direct app opened. */
    @RequiresApi(29)
    private fun isDirectPage(now: Uids, uid: Int): Boolean {
        val browser = now.browsers[uid] ?: return false
        return pages.openerOf(browser) { now.routes.apps[it] == AppRoutes.DIRECT } != null
    }

    /** Browsers' connections that use the VPN: the port they come from → the browser. */
    private val browserPorts = ConcurrentHashMap<Int, String>()
    @Volatile private var watcher: Thread? = null

    /**
     * Looks out for pages that direct apps open. A browser often has connections to the page's site from
     * before, or makes them before it comes to the front, and would go on using them through the VPN. So
     * those of the browser are ended once such a page is there. Only runs while the screen is on.
     */
    @RequiresApi(29)
    fun watch(front: DnsFront) {
        val power = app.getSystemService(PowerManager::class.java)
        watcher = thread(name = "browser-pages", isDaemon = true) {
            var page: Pair<String, String>? = null
            var allowed = true
            fun direct(pkg: String) = Store.vault.value.appRoutes.apps[pkg] == AppRoutes.DIRECT
            try {
                while (true) {
                    if (power.isInteractive) {
                        val may = BrowserPages.allowed(app)
                        if (!may && allowed) LogBus.w(null, "Pages that direct apps open in the browser still use the VPN: Tunely has no Usage access")
                        allowed = may
                        val now = if (may) pages.current(::direct) else null
                        if (now != null && now != page) {
                            val (browser, opener) = now
                            LogBus.i(null, "$opener opened a page in $browser: it goes direct too")
                            front.drop(browserPorts.filterValues { it == browser }.keys)
                        }
                        page = now
                    }
                    Thread.sleep(if (!power.isInteractive) 5_000 else if (pages.front?.let(::direct) == true) 300 else 1_000)
                }
            } catch (_: InterruptedException) {
            }
        }
    }

    fun close() {
        val w = watcher ?: return
        watcher = null
        w.interrupt()
    }

    /** What was chosen, by uid, and the browsers if direct apps take them along. Made again now and then, because reinstalling an app changes its uid. */
    @RequiresApi(29)
    private fun uids(): Uids {
        val routes = Store.vault.value.appRoutes
        val now = System.currentTimeMillis()
        uids?.let { if (it.routes === routes && now - it.madeAt in 0..60_000) return it }
        val map = HashMap<Int, Pair<String, String>>()
        routes.apps.forEach { (pkg, target) ->
            if (target != AppRoutes.DIRECT) runCatching { app.packageManager.getPackageUid(pkg, 0) }.onSuccess { map[it] = pkg to target }
        }
        val browsers = HashMap<Int, String>()
        if (routes.followsPages) pages.browsers.forEach { pkg ->
            runCatching { app.packageManager.getPackageUid(pkg, 0) }.onSuccess { browsers[it] = pkg }
        }
        return Uids(routes, now, map, browsers).also { uids = it }
    }

    companion object {
        /** Uids below this are Android's own parts. One of them asks for the names that all apps look up. */
        private const val FIRST_APP = 10_000
        private const val PER_USER = 100_000

        /** Android 10 is the first that tells a VPN which app a connection belongs to. */
        val supported: Boolean get() = Build.VERSION.SDK_INT >= 29

        /** Connections that have to run next to the chain because apps or rules were given to them. */
        fun extras(v: Vault): List<String> = v.appConnections(apps = supported)
    }
}
