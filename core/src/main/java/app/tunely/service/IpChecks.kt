package app.tunely.service

import app.tunely.data.ExitIp
import app.tunely.data.Kind
import app.tunely.data.LogBus
import app.tunely.data.Net
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.data.Vault
import app.tunely.geo.GeoRules
import app.tunely.tunnel.vpnLink
import app.tunely.ssh.LocalSocksServer
import app.tunely.ssh.TunnelSession
import app.tunely.xray.freePort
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
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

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
     * servers running on Cloudflare can't reach, and which is often blocked in Iran; the others
     * cover those. The last one tells only the address.
     */
    private val services = listOf(
        "https://1.1.1.1/cdn-cgi/trace", "https://api.country.is/", "https://ipwho.is/",
        "https://www.cloudflare.com/cdn-cgi/trace", "https://api.ipify.org/?format=json",
    )

    /** A small page on a server in Iran, for connections that reach nothing abroad. */
    private const val IRANIAN_PAGE = "https://www.aparat.com/robots.txt"

    /** How many connections that aren't up [due] names at once, and how often it names the same one. */
    private const val DOWN_AT_ONCE = 12
    private const val DOWN_TRIES = 2

    /** How long an answer from before a reconnect is still good. */
    private const val FRESH_MS = 10 * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Ids of the connections still being checked. */
    private val _checking = MutableStateFlow<Set<String>>(emptySet())
    val checking: StateFlow<Set<String>> = _checking

    /** Why the last check of a connection failed, by id. Its last known address is kept. */
    private val _errors = MutableStateFlow<Map<String, String>>(emptyMap())
    val errors: StateFlow<Map<String, String>> = _errors

    /** Allows [PARALLEL] checks at a time, over all calls. */
    private val gate = Semaphore(PARALLEL)

    /** How often [keepUp] has checked a connection that wasn't up, by its server. */
    private val tries = ConcurrentHashMap<String, Int>()

    /**
     * The connections whose flag is missing or may be out of date: each one that is up (not only
     * the one with the phone's traffic) once per connection, and the V2Ray ones that never had
     * an answer. The other kinds wait until they are up: many servers allow one session per user,
     * so signing in just for this could end one on another device.
     */
    internal fun due(vault: Vault, status: Map<String, TunnelStatus>, now: Long, tries: Map<String, Int>): List<Profile> {
        val (up, down) = vault.profiles.partition { p -> status[p.id].let { it != null && it.phase == Phase.CONNECTED && it.proxyPort > 0 } }
        val stale = up.filter { p ->
            val exit = vault.exitIps[p.id]
            exit == null || exit.at < status.getValue(p.id).since && (exit.flag.isEmpty() || now - exit.at > FRESH_MS)
        }
        val unknown = down.filter { p ->
            p.isXray && p.id !in vault.running && vault.exitIps[p.id] == null && (tries[p.exitKey] ?: 0) < DOWN_TRIES
        }
        return stale + unknown.take(DOWN_AT_ONCE)
    }

    /** Checks what is [due], without a word if it fails. */
    fun keepUp() {
        val status = TunnelHub.status.value
        val list = due(Store.vault.value, status, System.currentTimeMillis(), tries).filter { it.id !in _checking.value }
        list.forEach { p -> if (status[p.id]?.phase != Phase.CONNECTED) tries.merge(p.exitKey, 1, Int::plus) }
        runFor(list, quiet = true)
    }

    fun runAll() {
        // Keyhan is not signed in to just for this: that may need a code from the user.
        runFor(Store.profiles.filter { !it.isKeyhan || TunnelHub.get(it.id)?.phase == Phase.CONNECTED })
    }

    /** Checks the saved connections in [list], except those being checked already. A [quiet] one keeps a failure to the log. */
    fun runFor(list: List<Profile>, quiet: Boolean = false) {
        var mine = emptyList<Profile>()
        _checking.update { now ->
            mine = list.filter { it.id !in now }
            now + mine.map { it.id }
        }
        _errors.update { it - mine.map { p -> p.id }.toSet() }
        mine.forEach { p ->
            scope.launch {
                gate.withPermit {
                    try {
                        val found = check(p)
                        Store.putExitIp(p, found)
                        LogBus.ok(p, "Exit IP ${found.ip} ${found.country}")
                    } catch (e: Throwable) {
                        val msg = TunnelRunner.friendly(e)
                        if (!quiet) _errors.update { it + (p.id to msg) }
                        LogBus.w(p, "IP check failed: $msg")
                    } finally {
                        _checking.update { it - p.id }
                    }
                }
            }
        }
    }

    private fun check(p: Profile): ExitIp {
        val st = TunnelHub.get(p.id)
        if (st?.phase == Phase.CONNECTED && st.proxyPort > 0) return ask(p, st.proxyPort)
        return when (p.kind) {
            Kind.XRAY -> checkXray(p)
            Kind.SSH -> checkSsh(p)
            Kind.OPENVPN, Kind.ANYCONNECT, Kind.L2TP, Kind.SSTP, Kind.WIREGUARD, Kind.IKEV2 -> checkVpn(p)
            Kind.KEYHAN -> throw IOException("Connect it first")
        }
    }

    private fun checkXray(p: Profile): ExitIp {
        val port = freePort()
        val link = XrayLink(p, port, Net.below(p))
        return try {
            link.connect()
            if (link.latencyMs < 0) throw IOException(link.lastProbeError?.take(160) ?: "No answer through the server")
            ask(p, port)
        } finally {
            link.close()
        }
    }

    private fun checkVpn(p: Profile): ExitIp {
        val port = freePort()
        val link = vpnLink(p, port, Net.below(p))
        return try {
            link.connect()
            ask(p, port)
        } finally {
            link.close()
        }
    }

    private fun checkSsh(p: Profile): ExitIp {
        val chain = Store.chainFor(p) ?: throw IOException("A jump host was deleted")
        val session = TunnelSession(p, chain, Net.below(p))
        val proxy = LocalSocksServer("127.0.0.1", 0, p) { session.target }
        return try {
            session.connect()
            proxy.start()
            ask(p, proxy.localPort)
        } finally {
            proxy.close()
            session.close()
        }
    }

    /** Asks the services through [p]'s SOCKS5 proxy on [socksPort] until one knows the country. */
    private fun ask(p: Profile, socksPort: Int): ExitIp {
        var last: Exception? = null
        var found: ExitIp? = null
        for (url in services) {
            try {
                val body = GeoRules.get(url, socksPort, readTimeoutMs = READ_TIMEOUT_MS).decodeToString()
                val exit = ExitIp.parse(body, System.currentTimeMillis()) ?: throw IOException("No address in the answer")
                val known = if (exit.country.isEmpty() && GeoRules.inIran(exit.ip)) exit.copy(country = IRAN) else exit
                if (known.flag.isNotEmpty()) return known
                if (found == null) found = known
            } catch (e: Exception) {
                last = e
            }
        }
        return found ?: insideIran(p, socksPort) ?: throw IOException("Could not find the IP: ${last?.message ?: last?.javaClass?.simpleName}", last)
    }

    private const val IRAN = "IR"

    /**
     * For a server in Iran that lets nothing through to abroad, where all the services are: when
     * it does reach a site in Iran, it comes out there, at its own address as far as can be told.
     */
    private fun insideIran(p: Profile, socksPort: Int): ExitIp? = runCatching {
        val server = InetAddress.getByName(p.host).hostAddress ?: return null
        if (p.host.isEmpty() || !GeoRules.inIran(server)) return null
        GeoRules.get(IRANIAN_PAGE, socksPort, readTimeoutMs = READ_TIMEOUT_MS)
        ExitIp(server, IRAN, System.currentTimeMillis())
    }.getOrNull()
}
