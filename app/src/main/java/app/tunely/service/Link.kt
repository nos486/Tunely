package app.tunely.service

import android.content.Context
import app.tunely.data.LogBus
import app.tunely.data.Profile
import app.tunely.vpn.VpnUpstream
import app.tunely.ssh.LocalSocksServer
import app.tunely.ssh.TunnelSession
import app.tunely.xray.XrayConfigException
import app.tunely.xray.XraySession
import kotlin.concurrent.thread

/** One connection attempt for a profile, whatever its kind. [TunnelRunner] keeps it up. */
interface Link {
    /** Connect. Blocks; throws on failure. */
    fun connect()
    fun startForwards(): Map<String, ForwardStatus>
    fun retryFailed(current: Map<String, ForwardStatus>): Map<String, ForwardStatus>
    fun isAlive(): Boolean
    /** Bytes sent and received on this connection so far. */
    val sent: Long
    val received: Long
    /** Last measured delay through the connection in ms, or -1. */
    val latencyMs: Long get() = -1
    /** Where the VPN should send apps' traffic while this link is up. */
    fun vpnUpstream(): VpnUpstream?
    fun close()
}

/**
 * A V2Ray profile: Xray-core with a SOCKS5 inbound on [socksPort]. The port is chosen once per
 * runner, so the VPN keeps pointing at it across reconnects.
 *
 * [chain] is the whole route from [app.tunely.data.Store.chainFor], ending with [profile]. When it
 * starts with SSH servers (V2Ray over SSH), Tunely connects SSH first, opens a private SOCKS5 proxy
 * on 127.0.0.1 whose connections are SSH channels, and Xray reaches the V2Ray server through it.
 * The V2Ray server then only has to be reachable from the SSH server. The rest of the route
 * (V2Ray over V2Ray) is chained inside Xray.
 *
 * Xray has no session that can drop, so a background probe measures the real delay every 30 s;
 * three failures in a row count as a lost connection and the runner restarts everything.
 */
class XrayLink(
    ctx: Context,
    private val profile: Profile,
    private val chain: List<Profile>,
    socksPort: Int,
    private val onHop: (Int) -> Unit = {},
    private val onLatency: (Long) -> Unit = {},
) : Link {
    private val xray = XraySession(ctx, profile, socksPort)
    private var ssh: TunnelSession? = null
    private var sshSocks: LocalSocksServer? = null
    @Volatile private var failures = 0
    @Volatile private var closed = false
    @Volatile override var latencyMs: Long = -1
        private set
    /** Why the last probe failed, or null if it answered. */
    @Volatile var lastProbeError: String? = null
        private set

    override fun connect() {
        val sshCount = chain.indexOfLast { !it.isXray } + 1
        val sshPart = chain.take(sshCount)
        val xrayPart = chain.drop(sshCount)
        if (sshPart.any { it.isXray }) {
            throw XrayConfigException("An SSH server can't come after a V2Ray connection in a route yet")
        }
        var viaPort = 0
        if (sshPart.isNotEmpty()) {
            // Logged and host-key-checked as this profile, so a changed key brings this connection back.
            val s = TunnelSession(profile, sshPart, onHop)
            ssh = s
            s.connect()
            if (closed) throw IllegalStateException("Cancelled")
            val srv = LocalSocksServer("127.0.0.1", 0, profile) { s.target }
            srv.start()
            sshSocks = srv
            viaPort = srv.localPort
        }
        xray.start(xrayPart, viaPort)
        onHop(chain.size)
        // The first probe tells the user right away whether the server answers.
        probe()
        thread(isDaemon = true, name = "xray-probe-${profile.id}") {
            while (!closed) {
                try {
                    Thread.sleep(if (failures > 0) 10_000 else 30_000)
                } catch (_: InterruptedException) {
                    break
                }
                if (!closed) probe()
            }
        }
    }

    private fun probe() {
        try {
            val ms = xray.measure()
            if (failures > 0) LogBus.ok(profile, "Server answers again ($ms ms)")
            failures = 0
            latencyMs = ms
            lastProbeError = null
            onLatency(ms)
        } catch (e: Exception) {
            if (closed) return
            failures++
            latencyMs = -1
            lastProbeError = e.message ?: e.javaClass.simpleName
            onLatency(-1)
            LogBus.w(profile, "No answer through the server (${failures}/3): ${e.message?.take(200)}")
        }
    }

    override fun startForwards(): Map<String, ForwardStatus> = emptyMap()
    override fun retryFailed(current: Map<String, ForwardStatus>) = current

    override fun isAlive(): Boolean =
        !closed && xray.isRunning() && failures < 3 && (ssh?.isAlive() ?: true)

    override val sent: Long
        get() {
            xray.pollTraffic()
            return xray.sent
        }
    override val received: Long get() = xray.received

    override fun vpnUpstream(): VpnUpstream = VpnUpstream.Socks(xray.socksPort)

    override fun close() {
        closed = true
        xray.close()
        sshSocks?.let { runCatching { it.close() } }
        sshSocks = null
        ssh?.close()
        ssh = null
    }
}
