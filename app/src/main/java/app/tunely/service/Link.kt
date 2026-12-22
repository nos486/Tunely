package app.tunely.service

import android.content.Context
import app.tunely.data.LogBus
import app.tunely.data.Profile
import app.tunely.vpn.VpnUpstream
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
    /** Once [isAlive] is false: why this must not reconnect by itself, or null if it may. */
    val endReason: String? get() = null
    /** Where the VPN should send apps' traffic while this link is up. */
    fun vpnUpstream(): VpnUpstream?
    fun close()
}

/**
 * A V2Ray profile: Xray-core with a SOCKS5 inbound on [socksPort], which is also this connection's
 * proxy for the next connection in the chain. The port stays the same across reconnects, so the
 * VPN and the connections on top keep pointing at it.
 *
 * With [viaSocksPort], Xray reaches the V2Ray server through that SOCKS5 proxy on 127.0.0.1: the
 * connection below this one in the chain (an SSH tunnel or another V2Ray), so the V2Ray server only
 * has to be reachable from there.
 *
 * Xray has no session that can drop, so a background probe measures the real delay every 30 s;
 * three failures in a row count as a lost connection and the runner restarts the core.
 */
class XrayLink(
    ctx: Context,
    private val profile: Profile,
    socksPort: Int,
    private val viaSocksPort: Int = 0,
    /** Dial the server at this address instead of by name (see [XraySession.start]). */
    private val serverIp: String? = null,
    private val onLatency: (Long) -> Unit = {},
) : Link {
    private val xray = XraySession(ctx, profile, socksPort)
    @Volatile private var failures = 0
    @Volatile private var closed = false
    @Volatile override var latencyMs: Long = -1
        private set
    /** Why the last probe failed, or null if it answered. */
    @Volatile var lastProbeError: String? = null
        private set

    override fun connect() {
        xray.start(listOf(profile), viaSocksPort, serverIp)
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

    override fun isAlive(): Boolean = !closed && xray.isRunning() && failures < 3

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
    }
}
