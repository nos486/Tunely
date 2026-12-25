package app.tunely.xray

import app.tunely.Host
import app.tunely.XrayCore
import app.tunely.data.LogBus
import app.tunely.data.Net
import app.tunely.data.Profile
import java.net.ServerSocket

/** A link the user must fix before Tunely can connect. Not retried. */
class XrayConfigException(message: String) : Exception(message)

private const val PROBE_URL = "https://www.gstatic.com/generate_204"

/** What Xray says when a new connection to the server fails. */
private val NOT_REACHED = listOf("failed to dial to ", "failed to find an available destination")

/** A free TCP port on 127.0.0.1, for a connection's proxy. */
fun freePort(): Int = ServerSocket(0).use { it.localPort }

/**
 * One running Xray instance for a V2Ray profile: a SOCKS5 proxy (TCP and UDP) on
 * 127.0.0.1:[socksPort] whose traffic leaves through the profile's server.
 */
class XraySession(
    private val profile: Profile,
    val socksPort: Int,
    /** A new connection to the server failed. Called from Xray's threads, once for each. */
    private val onDialFailed: () -> Unit = {},
) {
    @Volatile private var core: XrayCore? = null
    @Volatile private var closed = false

    var sent = 0L
        private set
    var received = 0L
        private set

    /**
     * Starts the core for [route]: V2Ray profiles in order, the last being [profile]. With
     * [viaSocksPort], the first one connects through that local SOCKS5 proxy (the connection below in the chain).
     * With [firstHopIp], the first server is dialed at that address instead of by name.
     * With [share], programs share a few connections to the server.
     * Throws [XrayConfigException] for a link that can't work as written.
     */
    fun start(route: List<Profile>, viaSocksPort: Int = 0, firstHopIp: String? = null, share: Boolean = false) {
        val nodes = route.map { hop ->
            try {
                XrayLinks.parse(hop.xrayLink)
            } catch (e: BadLinkException) {
                throw XrayConfigException("${hop.displayName}: ${e.message ?: "the V2Ray link could not be read"}")
            }
        }.let { n -> if (firstHopIp == null) n else listOf(n[0].dialing(firstHopIp)) + n.drop(1) }
        val config = XrayLinks.config(nodes, socksPort, if (viaSocksPort > 0) viaSocksPort else Net.outside, ipv6 = Net.ipv6, share = share)
        val c = Host.current.xray {
            LogBus.i(profile, "Xray: $it")
            if (NOT_REACHED.any { n -> n in it }) onDialFailed()
        }
        if (closed) throw IllegalStateException("Cancelled")
        c.start(config)
        core = c
        if (closed) {
            c.stop()
            throw IllegalStateException("Cancelled")
        }
        val last = nodes.last()
        val through = buildList {
            if (viaSocksPort > 0) add("the connection below (127.0.0.1:$viaSocksPort)")
            nodes.dropLast(1).forEach { add(it.host) }
        }
        LogBus.ok(
            profile,
            "Xray ${c.version} started: ${last.summary()} to ${last.host}:${last.port}" +
                if (through.isEmpty()) "" else " through ${through.joinToString(" → ")}",
        )
    }

    /** Real delay through the running core, in ms. Throws if the server did not answer. */
    fun measure(): Long {
        val c = core ?: throw IllegalStateException("Not running")
        return c.measure(PROBE_URL)
    }

    /** Adds the bytes since the last call to [sent] and [received]. */
    fun pollTraffic() {
        pollTraffic(core ?: return)
    }

    private fun pollTraffic(c: XrayCore) {
        val (up, down) = runCatching { c.traffic() }.getOrNull() ?: return
        sent += up
        received += down
    }

    /** Stops it, so that [start] can start it another way. */
    fun pause() {
        val c = core ?: return
        core = null
        pollTraffic(c)
        runCatching { c.stop() }
    }

    fun isRunning(): Boolean = !closed && core?.running == true

    fun close() {
        closed = true
        val c = core ?: return
        core = null
        runCatching { c.stop() }
    }
}
