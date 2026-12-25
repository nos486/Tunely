package app.tunely.service

import app.tunely.Attention
import app.tunely.data.LogBus
import app.tunely.data.Profile
import app.tunely.vpn.VpnUpstream
import app.tunely.xray.XrayLinks
import app.tunely.xray.XraySession
import java.util.concurrent.ConcurrentHashMap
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
    /** Called now and then with whether the device is unused. A link may then say less often that it is there. */
    fun rest(resting: Boolean) {}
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
 * Xray has no session that can drop, so a background probe measures the real delay; three failures in
 * a row count as a lost connection and the runner restarts the core. Each probe is a whole HTTPS request,
 * which keeps a phone's radio on for many seconds, so [ProbeRule] leaves out those that would tell nothing new.
 */
class XrayLink(
    private val profile: Profile,
    socksPort: Int,
    private val viaSocksPort: Int = 0,
    /** Dial the server at this address instead of by name (see [XraySession.start]). */
    private val serverIp: String? = null,
    /** Real delay through the server, in ms. Throws if it did not answer. */
    private val measure: (XraySession) -> Long = XraySession::measure,
    private val onLatency: (Long) -> Unit = {},
) : Link {
    private val xray = XraySession(profile, socksPort, ::dialFailed)
    private val canShare = runCatching { XrayLinks.parse(profile.xrayLink).canShare }.getOrDefault(false)
    /** When new connections to the server failed lately. */
    private val dialsFailed = ArrayDeque<Long>()
    /** Whether programs sharing connections was tried on this link. */
    private var triedSharing = false
    /** Xray is being started another way: not running for a moment is no loss. */
    @Volatile private var changing = false
    @Volatile private var failures = 0
    @Volatile private var closed = false
    @Volatile override var latencyMs: Long = -1
        private set
    /** Why the last probe failed, or null if it answered. */
    @Volatile var lastProbeError: String? = null
        private set

    override fun connect() {
        val share = canShare && profile.xrayLink in sharing
        synchronized(dialsFailed) { triedSharing = share }
        xray.start(listOf(profile), viaSocksPort, serverIp, share)
        // The first probe tells the user right away whether the server answers.
        probe()
        thread(isDaemon = true, name = "xray-probe-${profile.id}") {
            while (!closed) {
                try {
                    Thread.sleep(if (failures > 0) 10_000 else 30_000)
                } catch (_: InterruptedException) {
                    break
                }
                if (!closed && !changing && due()) probe()
            }
        }
    }

    private val rule = ProbeRule()

    private fun due(): Boolean {
        count()
        return rule.due(System.nanoTime() / 1_000_000, xray.sent, xray.received, failures > 0 || Attention.watched.value, Attention.screenOn)
    }

    private fun probe() {
        try {
            val ms = measure(xray)
            if (failures > 0) LogBus.ok(profile, "Server answers again ($ms ms)")
            failures = 0
            latencyMs = ms
            lastProbeError = null
            onLatency(ms)
        } catch (e: Exception) {
            if (closed || changing) return
            failures++
            // Perhaps the server does not know sharing any more.
            if (failures >= 3) sharing -= profile.xrayLink
            latencyMs = -1
            lastProbeError = e.message ?: e.javaClass.simpleName
            onLatency(-1)
            LogBus.w(profile, "No answer through the server (${failures}/3): ${e.message?.take(200)}")
        }
    }

    /**
     * Each connection of each program is a new one to the server. Some networks and servers stop
     * answering those when there are many, which a whole computer makes in no time: the few that work
     * keep the probe happy while most programs get nothing. Sharing needs only a few.
     */
    private fun dialFailed() {
        if (!canShare || closed) return
        synchronized(dialsFailed) {
            val now = System.currentTimeMillis()
            dialsFailed += now
            while (now - dialsFailed.first() > MANY_WITHIN_MS) dialsFailed.removeFirst()
            if (triedSharing || dialsFailed.size < MANY) return
            triedSharing = true
        }
        thread(isDaemon = true, name = "xray-share-${profile.id}") { share() }
    }

    private fun share() {
        LogBus.w(profile, "The server or the network turns many new connections away. Trying with a few that programs share")
        changing = true
        try {
            xray.pause()
            xray.start(listOf(profile), viaSocksPort, serverIp, share = true)
            repeat(SHARE_TRIES) {
                if (closed) return
                val ms = runCatching { measure(xray) }.getOrNull() ?: return@repeat
                sharing += profile.xrayLink
                failures = 0
                latencyMs = ms
                onLatency(ms)
                LogBus.ok(profile, "Programs now share a few connections to the server ($ms ms)")
                return
            }
            if (closed) return
            LogBus.w(profile, "The server does not answer that way either, back to one connection for each")
            xray.pause()
            xray.start(listOf(profile), viaSocksPort, serverIp)
        } catch (e: Exception) {
            // Not running now, so TunnelRunner connects again.
            if (!closed) LogBus.w(profile, "Xray did not start again: ${e.message}")
        } finally {
            changing = false
        }
    }

    override fun startForwards(): Map<String, ForwardStatus> = emptyMap()
    override fun retryFailed(current: Map<String, ForwardStatus>) = current

    override fun isAlive(): Boolean = !closed && (changing || xray.isRunning() && failures < 3)

    override val sent: Long
        get() {
            count()
            return xray.sent
        }
    override val received: Long get() = xray.received

    /** From the probe's thread and the runner's. */
    @Synchronized
    private fun count() = xray.pollTraffic()

    override fun vpnUpstream(): VpnUpstream = VpnUpstream.Socks(xray.socksPort)

    override fun close() {
        closed = true
        xray.close()
    }

    private companion object {
        /** This many failed connections within this time are not chance. */
        const val MANY = 6
        const val MANY_WITHIN_MS = 30_000L
        const val SHARE_TRIES = 3

        /** The links for which sharing helped, until Tunely ends. */
        val sharing: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }
}
