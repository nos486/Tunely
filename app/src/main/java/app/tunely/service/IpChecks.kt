package app.tunely.service

import android.content.Context
import app.tunely.data.ExitIp
import app.tunely.data.Kind
import app.tunely.data.LogBus
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.geo.IranRules
import app.tunely.tunnel.vpnLink
import app.tunely.ssh.LocalSocksServer
import app.tunely.ssh.TunnelSession
import app.tunely.xray.XrayEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.IOException

/**
 * "Check IP": finds the address and country each saved connection's traffic comes out of, a few at
 * a time. A connection that is up is asked through its own proxy; the others are connected just
 * for this, directly from the phone, and closed again. The answers are saved ([Store.putExitIp])
 * and stay on the home screen until the next check.
 */
object IpChecks {
    private const val PARALLEL = 4
    private const val READ_TIMEOUT_MS = 10_000

    /**
     * Tried in order. The first needs no name lookup, but it is Cloudflare's own address, which
     * servers running on Cloudflare can't reach; the others cover those.
     */
    private val services = listOf("https://1.1.1.1/cdn-cgi/trace", "https://api.country.is/", "https://ipwho.is/")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Ids of the connections still being checked. */
    private val _checking = MutableStateFlow<Set<String>>(emptySet())
    val checking: StateFlow<Set<String>> = _checking

    /** Why the last check of a connection failed, by id. Its last known address is kept. */
    private val _errors = MutableStateFlow<Map<String, String>>(emptyMap())
    val errors: StateFlow<Map<String, String>> = _errors

    fun runAll(ctx: Context) {
        // Keyhan is not signed in to just for this: that may need a code from the user.
        val list = Store.profiles.filter { !it.isKeyhan || TunnelHub.get(it.id)?.phase == Phase.CONNECTED }
        if (list.isEmpty() || !_checking.compareAndSet(emptySet(), list.map { it.id }.toSet())) return
        val app = ctx.applicationContext
        _errors.value = emptyMap()
        val gate = Semaphore(PARALLEL)
        list.forEach { p ->
            scope.launch {
                gate.withPermit {
                    try {
                        val found = check(app, p)
                        Store.putExitIp(p, found)
                        LogBus.ok(p, "Exit IP ${found.ip} ${found.country}")
                    } catch (e: Throwable) {
                        val msg = TunnelRunner.friendly(e)
                        _errors.update { it + (p.id to msg) }
                        LogBus.w(p, "IP check failed: $msg")
                    } finally {
                        _checking.update { it - p.id }
                    }
                }
            }
        }
    }

    private fun check(ctx: Context, p: Profile): ExitIp {
        val st = TunnelHub.get(p.id)
        if (st?.phase == Phase.CONNECTED && st.proxyPort > 0) return ask(st.proxyPort)
        return when (p.kind) {
            Kind.XRAY -> checkXray(ctx, p)
            Kind.SSH -> checkSsh(p)
            Kind.OPENVPN, Kind.ANYCONNECT, Kind.L2TP, Kind.SSTP, Kind.WIREGUARD, Kind.IKEV2 -> checkVpn(p)
            Kind.KEYHAN -> throw IOException("Connect it first")
        }
    }

    private fun checkXray(ctx: Context, p: Profile): ExitIp {
        val port = XrayEngine.freePort()
        val link = XrayLink(ctx, p, port)
        return try {
            link.connect()
            if (link.latencyMs < 0) throw IOException(link.lastProbeError?.take(160) ?: "No answer through the server")
            ask(port)
        } finally {
            link.close()
        }
    }

    private fun checkVpn(p: Profile): ExitIp {
        val port = XrayEngine.freePort()
        val link = vpnLink(p, port)
        return try {
            link.connect()
            ask(port)
        } finally {
            link.close()
        }
    }

    private fun checkSsh(p: Profile): ExitIp {
        val chain = Store.chainFor(p) ?: throw IOException("A jump host was deleted")
        val session = TunnelSession(p, chain)
        val proxy = LocalSocksServer("127.0.0.1", 0, p) { session.target }
        return try {
            session.connect()
            proxy.start()
            ask(proxy.localPort)
        } finally {
            proxy.close()
            session.close()
        }
    }

    /** Asks the services through the SOCKS5 proxy on [socksPort] until one answers. */
    private fun ask(socksPort: Int): ExitIp {
        var last: Exception? = null
        for (url in services) {
            try {
                val body = IranRules.get(url, socksPort, readTimeoutMs = READ_TIMEOUT_MS).decodeToString()
                return ExitIp.parse(body, System.currentTimeMillis()) ?: throw IOException("No address in the answer")
            } catch (e: Exception) {
                last = e
            }
        }
        throw IOException("Could not find the IP: ${last?.message ?: last?.javaClass?.simpleName}", last)
    }
}
