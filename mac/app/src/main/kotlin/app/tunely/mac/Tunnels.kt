package app.tunely.mac

import app.tunely.data.LogBus
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.service.TunnelRunner
import app.tunely.xray.freePort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.net.NetworkInterface

/** Runs the chain, as TunnelService does on Android. Everything here happens in order, on [one]. */
@OptIn(ExperimentalCoroutinesApi::class)
class Tunnels(private val host: MacHost) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val one = Dispatchers.Default.limitedParallelism(1)
    private val runners = LinkedHashMap<String, TunnelRunner>()

    /** Each running connection's proxy port, kept while it stays in the chain. */
    private val ports = HashMap<String, Int>()

    /** Running next to the chain, only for the sites that a rule gives them. */
    private var extras = emptySet<String>()

    /** Of those, the ones that hit an error only the user can fix. Not started again until something changes. */
    private val gaveUp = mutableSetOf<String>()

    init {
        scope.launch(one) { watchNetwork() }
        scope.launch(one) {
            Store.vault.map { it.rules }.distinctUntilChanged().drop(1).collect {
                gaveUp.clear()
                sync()
            }
        }
        scope.launch(one) {
            Store.vault.map { listOf(it.bypassLan, it.ipv6, it.dns.route) }.distinctUntilChanged().drop(1).collect {
                if (runners.isNotEmpty()) host.openWayOut()
                host.refreshVpn()
            }
        }
    }

    /** Starts [p] on top of the chain; [system] sends the Mac's apps through it. Starts it again if it runs. */
    fun start(p: Profile, system: Boolean) = act {
        when {
            Store.chain.any { it.id == p.id } -> runners.remove(p.id)?.stop()
            p.id in extras && Store.chainClosed -> {
                gaveUp -= p.id
                runners.remove(p.id)?.stop()
            }
            !supported(p) -> LogBus.w(p, UNSUPPORTED)
            p.isKeyhan && Store.chain.isNotEmpty() -> LogBus.w(p, "Not started: Keyhan connects directly. Stop the other connection first")
            !Store.push(p.id, system) -> LogBus.w(p, "Not started: the last connection has this Mac's traffic. Stop it first")
        }
        sync()
    }

    /** Stops [id] and what runs on top of it. */
    fun stop(id: String) = act {
        Store.removeFrom(id).forEach { rid ->
            runners.remove(rid)?.stop()
            ports.remove(rid)
            LogBus.i(Store.profile(rid), "Stopped")
        }
        sync()
    }

    fun stopAll() = act {
        Store.clearChain()
        sync()
        LogBus.i(null, "All connections stopped")
    }

    /** Brings back the chain of the last time, up to the first connection that can't run here. */
    fun resume() = act {
        Store.setChain(Store.chain.ifEmpty { Store.tileChain() }.takeWhile { e -> Store.profile(e.id)?.let(::supported) == true })
        sync()
    }

    /** The program ends: closes everything but remembers the chain as running. */
    fun close() = synchronized(runners) {
        runners.values.toList().asReversed().forEach { it.stop() }
        runners.clear()
    }

    private fun act(block: () -> Unit) {
        scope.launch(one) { block() }
    }

    /**
     * Makes the runners match [Store.chain], from the bottom up: each connects through the one below.
     * While the chain has the Mac's traffic, the connections of rules run next to it, each directly.
     */
    private fun sync(): Unit = synchronized(runners) {
        val chain = Store.chain
        val forRules = Store.vault.value.appConnections(apps = false).filter { id -> Store.profile(id)?.let(::supported) == true }.toSet()
        if (forRules.isEmpty()) gaveUp.clear()
        if (chain.isNotEmpty() || forRules.isNotEmpty()) host.openWayOut()
        // One that moves into the chain has to start again, to go through the connection below it.
        runners.keys.filter { id -> (chain.none { it.id == id } && id !in forRules - gaveUp) || (id in extras && id !in forRules) }.forEach { id ->
            runners.remove(id)?.stop()
            ports.remove(id)
        }
        extras = forRules
        var below = 0
        var belowName: String? = null
        var belowSsh = false
        for (e in chain) {
            val p = Store.profile(e.id) ?: break
            val port = portOf(p)
            runners.getOrPut(e.id) { TunnelRunner(e.id, scope, port, below, e.vpn, belowName, belowSsh, ::onGaveUp) }.start()
            below = port
            belowName = p.displayName
            belowSsh = p.isSsh
        }
        for (id in forRules - gaveUp) {
            val p = Store.profile(id) ?: continue
            runners.getOrPut(id) { TunnelRunner(id, scope, portOf(p), viaPort = 0, vpn = false, onGiveUp = ::onGaveUp) }.start()
        }
        if (runners.isEmpty()) host.closeWayOut()
    }

    private fun portOf(p: Profile): Int = ports.getOrPut(p.id) { if (p.proxyPort in 1..65535) p.proxyPort else freePort() }

    /** [id] hit an error only the user can fix. It left the chain, and so did everything on top of it. */
    private fun onGaveUp(id: String) = act {
        synchronized(runners) {
            runners.remove(id)
            ports.remove(id)
        }
        if (id in extras) gaveUp += id
        sync()
    }

    /** Connects again at once after another network, or after the Mac slept. */
    private suspend fun watchNetwork() {
        var before = addresses()
        var at = System.currentTimeMillis()
        while (true) {
            delay(LOOK_MS)
            val now = addresses()
            val slept = System.currentTimeMillis() - at > LOOK_MS * 5
            at = System.currentTimeMillis()
            host.checkVpn()
            if (now.isNotEmpty() && (now != before || slept) && runners.isNotEmpty()) {
                LogBus.i(null, if (slept) "This Mac was asleep, reconnecting" else "Network changed, reconnecting")
                host.openWayOut()
                runners.values.forEach { it.kick() }
            }
            if (now.isNotEmpty()) before = now
        }
    }

    private fun addresses(): Set<String> = runCatching {
        NetworkInterface.networkInterfaces().filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
            .flatMap { it.inetAddresses() }.filter { it is java.net.Inet4Address && !it.isLinkLocalAddress }
            .map { it.hostAddress }.toList().toSet()
    }.getOrDefault(emptySet())

    companion object {
        private const val LOOK_MS = 4_000L
        const val UNSUPPORTED = "Tunely for the Mac runs V2Ray, SSH and Keyhan connections so far"

        /** The others carry IP packets, which need a part of Tunely that is not built for the Mac yet. */
        fun supported(p: Profile): Boolean = p.isXray || p.isSsh || p.isKeyhan
    }
}
