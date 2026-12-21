package app.tunely.xray

import android.content.Context
import app.tunely.data.LogBus
import app.tunely.data.Net
import app.tunely.data.Profile
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import java.net.ServerSocket

/** A link the user must fix before Tunely can connect. Not retried. */
class XrayConfigException(message: String) : Exception(message)

/** Loads Xray-core (libv2ray, built with gomobile) once per process. */
object XrayEngine {
    const val PROBE_URL = "https://www.gstatic.com/generate_204"

    @Volatile private var ready = false
    @Volatile var loadError: Throwable? = null
        private set

    @Synchronized
    fun init(ctx: Context): Boolean {
        if (ready) return true
        return try {
            go.Seq.setContext(ctx.applicationContext)
            Libv2ray.initCoreEnv(ctx.filesDir.absolutePath, "")
            ready = true
            true
        } catch (e: Throwable) {
            loadError = e
            false
        }
    }

    fun version(): String = runCatching { Libv2ray.checkVersionX() }.getOrDefault("?")

    /** A free TCP port on 127.0.0.1 for Xray's SOCKS inbound. */
    fun freePort(): Int = ServerSocket(0).use { it.localPort }
}

/**
 * One running Xray instance for a V2Ray profile: a SOCKS5 proxy (TCP and UDP) on
 * 127.0.0.1:[socksPort] whose traffic leaves through the profile's server.
 */
class XraySession(
    private val ctx: Context,
    private val profile: Profile,
    val socksPort: Int,
) {
    private var controller: CoreController? = null
    @Volatile private var closed = false

    var sent = 0L
        private set
    var received = 0L
        private set

    /**
     * Starts the core for [route]: V2Ray profiles in order, the last being [profile]. With
     * [viaSocksPort], the first one connects through that local SOCKS5 proxy (the connection below in the chain).
     * With [firstHopIp], the first server is dialed at that address instead of by name.
     * Throws [XrayConfigException] for a link that can't work as written.
     */
    fun start(route: List<Profile>, viaSocksPort: Int = 0, firstHopIp: String? = null) {
        if (!XrayEngine.init(ctx)) {
            throw XrayConfigException("Xray could not load on this phone (${XrayEngine.loadError?.javaClass?.simpleName})")
        }
        val nodes = route.map { hop ->
            try {
                XrayLinks.parse(hop.xrayLink)
            } catch (e: BadLinkException) {
                throw XrayConfigException("${hop.displayName}: ${e.message ?: "the V2Ray link could not be read"}")
            }
        }.let { n -> if (firstHopIp == null) n else listOf(n[0].dialing(firstHopIp)) + n.drop(1) }
        val config = XrayLinks.config(nodes, socksPort, viaSocksPort, ipv6 = Net.ipv6)
        val c = Libv2ray.newCoreController(object : CoreCallbackHandler {
            override fun startup(): Long = 0
            override fun shutdown(): Long = 0
            override fun onEmitStatus(code: Long, message: String?): Long {
                if (!message.isNullOrBlank()) LogBus.i(profile, "Xray: $message")
                return 0
            }
        })
        if (closed) throw IllegalStateException("Cancelled")
        try {
            c.startLoop(config, 0)
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            // Config problems come back as "config error" / "core init failed"; they won't fix themselves.
            if (msg.contains("config", ignoreCase = true) || msg.contains("init failed", ignoreCase = true)) {
                throw XrayConfigException("Xray rejected this config: ${msg.take(300)}")
            }
            throw e
        }
        controller = c
        val last = nodes.last()
        val through = buildList {
            if (viaSocksPort > 0) add("the connection below (127.0.0.1:$viaSocksPort)")
            nodes.dropLast(1).forEach { add(it.host) }
        }
        LogBus.ok(
            profile,
            "Xray ${XrayEngine.version()} started: ${last.summary()} to ${last.host}:${last.port}" +
                if (through.isEmpty()) "" else " through ${through.joinToString(" → ")}",
        )
    }

    /** Real delay through the running core, in ms. Throws if the server did not answer. */
    fun measure(): Long {
        val c = controller ?: throw IllegalStateException("Not running")
        return c.measureDelay(XrayEngine.PROBE_URL)
    }

    /** Adds the bytes since the last call to [sent] and [received]. */
    fun pollTraffic() {
        val c = controller ?: return
        val (up, down) = XrayLinks.parseStats(runCatching { c.queryAllOutboundTrafficStats() }.getOrDefault(""))
        sent += up
        received += down
    }

    fun isRunning(): Boolean = !closed && controller?.isRunning == true

    fun close() {
        closed = true
        val c = controller ?: return
        controller = null
        runCatching { c.stopLoop() }
    }
}
