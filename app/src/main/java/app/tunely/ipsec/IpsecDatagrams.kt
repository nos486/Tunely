package app.tunely.ipsec

import app.tunely.tunnel.BadPacketException
import app.tunely.tunnel.Datagrams
import app.tunely.tunnel.Dialer
import app.tunely.tunnel.getInt
import app.tunely.tunnel.getShort
import app.tunely.tunnel.putShort
import app.tunely.vpn.Socks5Client
import java.io.IOException
import java.net.InetAddress
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap

/**
 * The UDP conversation of L2TP (port 1701 on both sides), encrypted: IKEv1 on port 500 and then
 * 4500 agrees on keys, and ESP on port 4500 carries the datagrams.
 */
class IpsecDatagrams(dialer: Dialer, host: String, psk: String, log: (String) -> Unit) : Datagrams {
    private val ike500: Datagrams
    private val all4500: Datagrams

    /** Whether the talk has moved to port 4500, for good. */
    @Volatile private var floated = false
    @Volatile private var toServer: Esp? = null
    private val fromServer = ConcurrentHashMap<Int, Esp>()
    private var askedAt = 0L
    private var tickedAt = 0L
    @Volatile private var sentAt = 0L
    @Volatile private var closed = false

    private val ike = Ike1(
        psk, if (Socks5Client.isIpLiteral(host)) InetAddress.getByName(host).address.takeIf { it.size == 4 } else null, ::now, ::sendIke,
        onKeys = { from, to ->
            fromServer.values.removeAll { it.age > OLD_MS }
            fromServer[from.spi] = from
            toServer = to
        },
        onDelete = { spi -> if (toServer?.spi == spi) askedAt = -RENEW_AGAIN_MS },
        log,
    )

    init {
        ike500 = dialer.udp(host, 500, TIMEOUT_MS)
        all4500 = try {
            dialer.udp(host, 4500, TIMEOUT_MS)
        } catch (e: Exception) {
            ike500.close()
            throw e
        }
    }

    override val headroom = all4500.headroom + MAX_ESP_HEAD + UDP_HEAD
    override val tailroom = Esp.TAILROOM
    override var timeoutMs = 0

    /** Agrees on the first keys. Blocks; throws if that fails. */
    fun connect() {
        ike.start()
        timeoutMs = 500
        val buf = ByteArray(4096)
        while (!ike.ready) {
            try {
                receive(buf)
            } catch (_: SocketTimeoutException) {
            }
        }
    }

    private fun sendIke(m: ByteArray, float: Boolean) {
        if (float) floated = true
        val socket = if (float) all4500 else ike500
        // On port 4500, four zeros where ESP has its number.
        val at = socket.headroom + if (float) 4 else 0
        val b = ByteArray(at + m.size)
        m.copyInto(b, at)
        sentAt = now()
        socket.send(b, socket.headroom, b.size - socket.headroom)
    }

    override fun send(buf: ByteArray, offset: Int, length: Int) {
        val esp = toServer ?: return
        val udp = offset - UDP_HEAD
        buf.putShort(udp, L2TP_PORT)
        buf.putShort(udp + 2, L2TP_PORT)
        buf.putShort(udp + 4, UDP_HEAD + length)
        // No checksum: a NAT on the way would make it wrong, and ESP has a better one.
        buf.putShort(udp + 6, 0)
        // One at a time, so that the numbers leave in order.
        synchronized(esp) {
            val n = esp.seal(buf, udp, UDP_HEAD + length, UDP)
            all4500.send(buf, udp - esp.headroom, n)
        }
        sentAt = now()
    }

    override fun receive(buf: ByteArray): IntRange? {
        val t = now()
        if (t - tickedAt >= 500) {
            tickedAt = t
            tick(t)
        }
        ike.failure?.let { throw it }
        val on4500 = floated
        val socket = if (on4500) all4500 else ike500
        socket.timeoutMs = if (timeoutMs == 0) TICK_MS else timeoutMs.coerceAtMost(TICK_MS)
        val r = try {
            socket.receive(buf)
        } catch (e: PortUnreachableException) {
            throw IOException("The server doesn't answer IPsec (UDP port ${if (on4500) 4500 else 500})", e)
        } ?: return null
        val n = r.last - r.first + 1
        if (!on4500) {
            ike.receive(buf, r.first, n)
            return null
        }
        if (n < 8) return null
        val spi = buf.getInt(r.first)
        if (spi == 0) {
            ike.receive(buf, r.first + 4, n - 4)
            return null
        }
        val esp = fromServer[spi] ?: return null
        val data = try {
            esp.open(buf, r.first, n)
        } catch (_: BadPacketException) {
            return null
        }
        val size = data.last - data.first + 1
        if (esp.kind != UDP || size <= UDP_HEAD) return null
        val length = buf.getShort(data.first + 4)
        return if (length in UDP_HEAD + 1..size) data.first + UDP_HEAD until data.first + length else null
    }

    private fun tick(t: Long) {
        ike.tick()
        val esp = toServer ?: return
        if ((esp.age > RENEW_MS || esp.worn || askedAt < 0) && t - askedAt > RENEW_AGAIN_MS) {
            askedAt = t
            ike.renewKeys()
        }
        // Keeps the way back open in a NAT.
        if (t - sentAt > KEEPALIVE_MS) {
            sentAt = t
            all4500.send(ByteArray(all4500.headroom + 1) { -1 }, all4500.headroom, 1)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { ike.stop(fromServer.values.minByOrNull { it.age }?.spi) }
        runCatching { ike500.close() }
        runCatching { all4500.close() }
    }

    private companion object {
        const val UDP = 17
        const val UDP_HEAD = 8
        const val L2TP_PORT = 1701
        const val MAX_ESP_HEAD = 24
        const val TIMEOUT_MS = 15_000
        const val TICK_MS = 1000
        const val KEEPALIVE_MS = 20_000L
        const val RENEW_MS = 2_700_000L
        const val RENEW_AGAIN_MS = 60_000L
        const val OLD_MS = 7_200_000L

        fun now(): Long = System.nanoTime() / 1_000_000
    }
}
