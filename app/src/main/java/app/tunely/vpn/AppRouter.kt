package app.tunely.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import androidx.annotation.RequiresApi
import app.tunely.data.AppRoutes
import app.tunely.data.ChainEntry
import app.tunely.data.LogBus
import app.tunely.data.NetPin
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.data.Vault
import app.tunely.service.OnNet
import app.tunely.service.Phase
import app.tunely.service.TunnelHub
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap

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
 *
 * An app may also be kept to Wi-Fi or mobile data ([AppRoutes.pinned]), whichever way it goes. One that may only
 * use the VPN ([AppRoutes.vpnOnly]) goes through its connection without a VPN for the others too, and no rule sends it direct.
 * One whose requests the user looks at ([Vault.looked]) is named, for [Requests], and goes its usual way.
 */
class AppRouter(ctx: Context) {
    private val app = ctx.applicationContext
    private val cm = app.getSystemService(ConnectivityManager::class.java)

    /** What was chosen for the app [pkg]: a way, a network, or both. */
    private data class Choice(val pkg: String, val target: String?, val net: NetPin)

    private class Uids(val routes: AppRoutes, val looked: Set<String>, val madeAt: Long, val targets: Map<Int, Choice>)

    @Volatile private var uids: Uids? = null
    /** Apps already mentioned in the log since the VPN started. */
    private val logged = ConcurrentHashMap.newKeySet<String>()

    /** The way of the SOCKS connection that came from [clientPort]. Its port is 0 if there is none, or what [DnsFront] has for other cases. */
    @RequiresApi(29)
    fun routeFor(clientPort: Int, default: Int): DnsFront.Route {
        val flow = Flows.take(clientPort)?.let { AppFlow.parse(it) } ?: return DnsFront.Route(unknown(default), pkg = nameOf(-1))
        val uid = runCatching { cm.getConnectionOwnerUid(flow.protocol, flow.app, flow.target) }.getOrDefault(-1)
        val choice = uids().targets[uid]
        return wayOf(choice, uid, default).copy(pkg = choice?.pkg ?: nameOf(uid))
    }

    /** Whose traffic it is, when that of all apps is looked at. */
    private fun nameOf(uid: Int): String? = if (Store.vault.value.looksAtAll) AppNames.of(app, uid) else null

    private fun wayOf(choice: Choice?, uid: Int, default: Int): DnsFront.Route {
        // In the VPN only to be looked at.
        if (choice == null && Store.vault.value.takesOthersIn) return DnsFront.Route(default, app = AppRoutes.DIRECT)
        val (pkg, target, net) = choice ?: return DnsFront.Route(
            when {
                !othersBlocked || uid >= 0 && uid % PER_USER < FIRST_APP -> default
                uid < 0 -> DnsFront.ONLY_DNS
                else -> DnsFront.BLOCKED
            },
        )
        if (net != NetPin.ANY) return pinned(pkg, target, net, default)
        if (target != null && target != AppRoutes.DIRECT) return DnsFront.Route(portFor(pkg, target, default), only = pkg in Store.vault.value.appRoutes.vpnOnly)
        // Only here to be looked at. What nothing was chosen for goes the way of all others, which the rules may change.
        val vault = Store.vault.value
        return when (vault.wayOfApp(pkg)) {
            AppRoutes.BLOCK -> DnsFront.Route(DnsFront.BLOCKED)
            AppRoutes.DIRECT -> if (target == null && vault.restDirect && !vault.appRoutes.onlyListed) DnsFront.Route(default) else DnsFront.Route(default, app = AppRoutes.DIRECT)
            else -> DnsFront.Route(default)
        }
    }

    /**
     * The way of a connection while no connection has the VPN: over the one network its app may use, or
     * nowhere. One that may only use the VPN goes through the connection that runs for it. Android itself, which looks up names for the apps, goes on as usual. [all]: every app is in
     * the VPN, and not only those that the firewall is about ([AppRoutes.wall]), so the others go on as usual too.
     */
    @RequiresApi(29)
    fun guardedRoute(clientPort: Int, all: Boolean): DnsFront.Route {
        val usual = DnsFront.Route(0, app = AppRoutes.DIRECT)
        val other = if (all && !othersBlocked) usual else DnsFront.Route(DnsFront.BLOCKED)
        val flow = Flows.take(clientPort)?.let { AppFlow.parse(it) } ?: return other.copy(pkg = nameOf(-1))
        val uid = runCatching { cm.getConnectionOwnerUid(flow.protocol, flow.app, flow.target) }.getOrDefault(-1)
        if (uid >= 0 && uid % PER_USER < FIRST_APP) return usual.copy(pkg = nameOf(uid))
        val (pkg, target) = uids().targets[uid] ?: return other.copy(pkg = nameOf(uid))
        if (target == AppRoutes.BLOCK || target == null && othersBlocked) return DnsFront.Route(DnsFront.BLOCKED, pkg = pkg)
        val vault = Store.vault.value
        if (pkg in vault.appRoutes.vpnOnly) return alone(pkg, target).copy(pkg = pkg)
        val net = vault.appRoutes.kept[pkg] ?: return (if (all && target != null || pkg in vault.looked) usual else other).copy(pkg = pkg)
        if (logged.add("$pkg>$net")) LogBus.i(null, "$pkg goes direct, over ${PinnedNetworks.label(net)} only")
        return DnsFront.Route(0, net, AppRoutes.DIRECT, pkg)
    }

    /** The way of an app that may only use the VPN, while there is none for the others. */
    private fun alone(pkg: String, target: String?): DnsFront.Route {
        val vault = Store.vault.value
        val net = vault.appRoutes.pinned[pkg] ?: NetPin.ANY
        val id = target?.takeIf { it != SiteRules.VPN } ?: vault.plan.lastOrNull()?.id
        val port = id?.let { OnNet.portOf(it, net) } ?: 0
        if (logged.add("$pkg>$id>$net>${port > 0}")) {
            if (port > 0) LogBus.i(Store.profile(id), "$pkg goes through this connection: it may only use the VPN")
            else LogBus.w(Store.profile(id), "$pkg has no internet: it may only use the VPN, and its connection is not running")
        }
        return DnsFront.Route(port, net, target ?: SiteRules.VPN, only = true)
    }

    private fun portFor(pkg: String, target: String, default: Int): Int {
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

    /** The way of an app that may only use [net]. [target] is what was chosen for it, if anything. */
    private fun pinned(pkg: String, target: String?, net: NetPin, default: Int): DnsFront.Route {
        val vault = Store.vault.value
        val way = vault.wayOfApp(pkg)
        if (way == AppRoutes.BLOCK) return DnsFront.Route(DnsFront.BLOCKED)
        // With [Vault.restDirect], an app without a choice goes direct too, but only after the rules.
        val byRules = target == null && vault.restDirect && !vault.appRoutes.onlyListed
        if (way == AppRoutes.DIRECT && !byRules) {
            if (logged.add("$pkg>$way>$net")) LogBus.i(null, "$pkg goes direct, over ${PinnedNetworks.label(net)} only")
            return DnsFront.Route(default, net, AppRoutes.DIRECT)
        }
        val id = way.takeIf { it != SiteRules.VPN && it != AppRoutes.DIRECT } ?: vault.chain.lastOrNull()?.id
        val port = id?.let { OnNet.portOf(it, net) } ?: 0
        if (!byRules && logged.add("$pkg>$id>$net>${port > 0}")) {
            if (port > 0) LogBus.i(Store.profile(id), "$pkg goes through this connection, over ${PinnedNetworks.label(net)} only")
            else LogBus.w(Store.profile(id), "$pkg has no internet: it may only use ${PinnedNetworks.label(net)}, and this connection doesn't run over that now")
        }
        return DnsFront.Route(port, net, target, only = pkg in vault.appRoutes.vpnOnly)
    }

    private val othersBlocked: Boolean get() = Store.vault.value.appRoutes.othersBlocked

    private fun unknown(default: Int): Int = if (othersBlocked) DnsFront.ONLY_DNS else default

    /** What was chosen, by uid. Made again now and then, because reinstalling an app changes its uid. */
    @RequiresApi(29)
    private fun uids(): Uids {
        val routes = Store.vault.value.appRoutes
        val looked = Store.vault.value.looked
        val now = System.currentTimeMillis()
        uids?.let { if (it.routes === routes && it.looked == looked && now - it.madeAt in 0..60_000) return it }
        val map = HashMap<Int, Choice>()
        val pinned = routes.pinned
        (routes.apps.filterValues { it != AppRoutes.DIRECT }.keys + pinned.keys + looked).forEach { pkg ->
            runCatching { app.packageManager.getPackageUid(pkg, 0) }.onSuccess { map[it] = Choice(pkg, routes.apps[pkg], pinned[pkg] ?: NetPin.ANY) }
        }
        return Uids(routes, looked, now, map).also { uids = it }
    }

    companion object {
        /** Uids below this are Android's own parts. One of them asks for the names that all apps look up. */
        private const val FIRST_APP = 10_000
        private const val PER_USER = 100_000

        /** Android 10 is the first that tells a VPN which app a connection belongs to. */
        val supported: Boolean get() = Build.VERSION.SDK_INT >= 29

        /** Connections that have to run next to the chain because apps or rules were given to them. */
        fun extras(v: Vault): List<String> = v.appConnections(apps = supported)

        /** Those that run without a VPN for all, in the place of the chain, for apps that may use nothing else. */
        fun alone(v: Vault): List<ChainEntry> = if (supported) v.alone else emptyList()

        /** All that run without being in the chain. */
        fun beside(v: Vault): List<String> = extras(v) + alone(v).map { it.id }
    }
}
