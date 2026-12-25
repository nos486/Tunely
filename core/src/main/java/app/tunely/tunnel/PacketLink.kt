package app.tunely.tunnel

import app.tunely.data.LogBus
import app.tunely.data.Profile
import app.tunely.service.ForwardStatus
import app.tunely.service.Link
import app.tunely.vpn.VpnUpstream
import java.io.IOException

/** A problem only the user can fix: trying again by itself won't help. */
open class VpnConfigException(message: String) : Exception(message)

/** What the server gave this phone for use inside the tunnel. */
data class TunnelAddress(val ip: String, val dns: List<String>, val mtu: Int)

/** The tunnel's side of the proxy: whole IP packets. */
interface PacketPipe {
    /** Waits up to [timeoutMs] for a packet to send. Returns its length, 0 if none came, -1 when closed. */
    fun read(buf: ByteArray, offset: Int, timeoutMs: Int): Int
    fun write(buf: ByteArray, offset: Int, length: Int)

    companion object {
        /** For who has nothing else to do than to wait for a packet: closing the pipe ends the wait at once. */
        const val LONG_MS = 60_000
    }
}

/** A client for a VPN protocol that carries IP packets. */
interface PacketClient {
    /** Signs in to the server. Blocks; throws on failure, [VpnConfigException] if trying again is no use. */
    fun connect(): TunnelAddress

    /** Carries packets between the server and [pipe], on threads of its own, until [close]. */
    fun start(pipe: PacketPipe)

    fun isAlive(): Boolean

    /** Once not alive: why, or null. */
    val problem: String? get() = null

    /** Once not alive: this must not reconnect by itself. */
    val ended: Boolean get() = false

    /** Safe to call at any time, from any thread, more than once. */
    fun close()
}

/**
 * A VPN protocol that carries IP packets, as a connection like the others: [Netstack] turns its
 * packets into a SOCKS5 proxy on [socksPort].
 */
class PacketLink(
    private val profile: Profile,
    private val socksPort: Int,
    /** Makes the client for one connection. May throw [VpnConfigException]. */
    private val newClient: () -> PacketClient,
) : Link {
    private val lock = Any()
    @Volatile private var client: PacketClient? = null
    private var pair: LongArray? = null
    private var netstack = 0
    @Volatile private var closed = false
    @Volatile private var up = false

    override fun connect() {
        val client = newClient()
        this.client = client
        if (closed) throw IOException("Closed")
        val address = client.connect()
        synchronized(lock) {
            if (closed) throw IOException("Closed")
            val p = Netstack.pair() ?: throw IOException("Could not create the packet sockets")
            pair = p
            // Never the phone's own DNS: names must not leave outside the tunnel.
            val dns = address.dns.ifEmpty { FALLBACK_DNS }
            val id = Netstack.start(p[1].toInt(), address.ip, address.mtu.coerceIn(576, MAX_MTU), socksPort, dns.toTypedArray(), emptyArray())
            if (id < 0) throw IOException("Port $socksPort on this phone is in use, so the proxy can't start (error ${-id})")
            netstack = id
            client.start(FdPipe(p[0].toInt()))
            up = true
        }
        LogBus.i(profile, "Address ${address.ip}, DNS ${address.dns.joinToString(", ").ifEmpty { "not given, using ${FALLBACK_DNS.joinToString(", ")}" }}")
    }

    override fun startForwards(): Map<String, ForwardStatus> = emptyMap()
    override fun retryFailed(current: Map<String, ForwardStatus>) = current

    private var reported = false

    override fun isAlive(): Boolean {
        val client = client
        if (closed || !up || client == null) return false
        if (client.isAlive()) return true
        if (!reported) client.problem?.takeIf { !client.ended }?.let { LogBus.w(profile, it) }
        reported = true
        return false
    }

    override val endReason: String? get() = client?.takeIf { it.ended }?.let { it.problem ?: "The server ended the connection" }

    private var lastStats = longArrayOf(0, 0)

    private fun stats(): LongArray = synchronized(lock) {
        if (netstack != 0) Netstack.stats(netstack)?.let { lastStats = it }
        lastStats
    }

    override val sent: Long get() = stats()[0]
    override val received: Long get() = stats()[1]

    override fun vpnUpstream(): VpnUpstream = VpnUpstream.Socks(socksPort)

    override fun close() {
        closed = true
        up = false
        val fd = synchronized(lock) {
            if (netstack != 0) Netstack.stats(netstack)?.let { lastStats = it }
            if (netstack != 0) Netstack.stop(netstack)
            netstack = 0
            pair.also { pair = null }
        }
        if (fd != null) Netstack.shutdown(fd[0].toInt())
        // Returns once its threads are done with the pipe, so the socket can go.
        client?.close()
        fd?.let {
            Netstack.release(it[1].toInt(), 0)
            Netstack.release(it[0].toInt(), 0)
        }
    }

    private class FdPipe(private val fd: Int) : PacketPipe {
        override fun read(buf: ByteArray, offset: Int, timeoutMs: Int): Int = Netstack.read(fd, buf, offset, timeoutMs)
        override fun write(buf: ByteArray, offset: Int, length: Int) = Netstack.write(fd, buf, offset, length)
    }

    private companion object {
        val FALLBACK_DNS = listOf("1.1.1.1", "8.8.8.8")

        /** Leaves room for the protocol's own headers in a 1500-byte packet on the network. */
        const val MAX_MTU = 1400
    }
}
