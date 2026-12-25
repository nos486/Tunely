package app.tunely.l2tp

import app.tunely.ipsec.IpsecDatagrams
import app.tunely.ppp.Ppp
import app.tunely.tunnel.Bytes
import app.tunely.tunnel.Datagrams
import app.tunely.tunnel.Dialer
import app.tunely.tunnel.PacketClient
import app.tunely.tunnel.PacketPipe
import app.tunely.tunnel.TunnelAddress
import app.tunely.tunnel.VpnConfigException
import app.tunely.tunnel.getShort
import app.tunely.tunnel.putShort
import java.io.IOException
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * A client for L2TP (RFC 2661): a small protocol with acknowledged messages that opens a tunnel and
 * one call in it, which carries PPP. With a pre-shared key it runs inside IPsec, without one it is
 * not encrypted at all.
 */
class L2tpClient(
    private val host: String,
    private val username: String,
    private val password: String,
    /** The IPsec pre-shared key, or empty for plain L2TP. */
    private val psk: String,
    private val dialer: Dialer,
    /** False when the connection below carries TCP only. */
    private val udpWorks: Boolean = true,
    private val log: (String) -> Unit = {},
) : PacketClient {
    @Volatile private var closed = false
    @Volatile private var udp: Datagrams? = null
    @Volatile private var pipe: PacketPipe? = null
    private val threads = mutableListOf<Thread>()

    /** Guards everything below, and [ppp]. */
    private val lock = Object()
    private val ownTunnel = 1 + RANDOM.nextInt(0xFFFF)
    private val ownCall = 1 + RANDOM.nextInt(0xFFFF)
    @Volatile private var theirTunnel = 0
    @Volatile private var theirCall = 0
    private var nextSend = 0
    private var nextReceive = 0
    /** Sent and not acknowledged, oldest first, with their numbers. */
    private val unanswered = ArrayDeque<Pair<Int, ByteArray>>()
    private var sentAt = 0L
    private var tries = 0
    private var answered = false
    @Volatile private var failure: Exception? = null

    private val ppp = Ppp(username, password, MRU, ::sendFrame, log = log)

    override fun connect(): TunnelAddress {
        if (!udpWorks) throw VpnConfigException("L2TP uses UDP, which can't go through SSH. Put a V2Ray connection below it instead")
        val u = if (psk.isEmpty()) {
            log("Without a pre-shared key, L2TP is not encrypted")
            dialer.udp(host, 1701, TIMEOUT_MS)
        } else {
            IpsecDatagrams(dialer, host, psk, log).also {
                udp = it
                if (closed) it.close()
                it.connect()
            }
        }
        udp = u
        if (closed) u.close()
        u.timeoutMs = TICK_MS
        synchronized(lock) {
            tell(START_REQUEST) {
                avp(2, byteArrayOf(1, 0))
                avp(3, byteArrayOf(0, 0, 0, 3))
                avp(4, byteArrayOf(0, 0, 0, 0))
                avp(7, "android".toByteArray())
                avp(9, ownTunnel)
                avp(10, 8)
            }
        }
        launch("receive") { receive(u) }
        val until = now() + CONNECT_MS
        synchronized(lock) {
            while (true) {
                failure?.let { throw it }
                ppp.address?.let { return it.copy(mtu = it.mtu.coerceAtMost(MRU)) }
                val left = until - now()
                if (left <= 0) throw IOException("The server took too long to answer")
                lock.wait(left)
            }
        }
    }

    private fun receive(u: Datagrams) {
        val buf = ByteArray(4096)
        var ticked = 0L
        while (!closed) {
            val r = try {
                u.receive(buf)
            } catch (_: SocketTimeoutException) {
                null
            } catch (e: PortUnreachableException) {
                throw IOException("There is no L2TP server at this address, or it only answers with a pre-shared key", e)
            }
            if (r != null) packet(buf, r.first, r.last - r.first + 1)
            val t = now()
            if (t - ticked >= TICK_MS / 2) {
                ticked = t
                synchronized(lock) { tick(t) }
            }
            failure?.let { throw it }
        }
    }

    // ---- Packets ----

    private fun packet(b: ByteArray, at: Int, length: Int) {
        if (length < 6) return
        val flags = b.getShort(at)
        if (flags and 0xF != 2) return
        var i = at + 2
        var end = at + length
        if (flags and LENGTH != 0) {
            val n = b.getShort(i)
            if (n > length) return
            end = at + n
            i += 2
        }
        if (end - i < 4) return
        val tunnel = b.getShort(i)
        val call = b.getShort(i + 2)
        i += 4
        if (tunnel != ownTunnel) return
        var ns = 0
        var nr = 0
        if (flags and SEQUENCE != 0) {
            if (end - i < 4) return
            ns = b.getShort(i)
            nr = b.getShort(i + 2)
            i += 4
        }
        if (flags and CONTROL != 0) {
            synchronized(lock) { control(b, i, end, ns, nr) }
            return
        }
        if (flags and OFFSET != 0) {
            if (end - i < 2) return
            i += 2 + b.getShort(i)
        }
        if (call != ownCall || end <= i) return
        val ip: Int
        synchronized(lock) {
            ip = ppp.receive(b, i, end - i, now())
            if (ip < 0) pppChanged()
        }
        if (ip >= 0) pipe?.write(b, ip, end - ip)
    }

    private fun pppChanged() {
        ppp.failure?.let { fail(it) }
        if (ppp.address != null) lock.notifyAll()
    }

    /** Sends a PPP frame that isn't data. */
    private fun sendFrame(f: ByteArray) {
        val u = udp ?: return
        val at = u.headroom + HEAD
        val b = ByteArray(at + f.size + u.tailroom)
        f.copyInto(b, at)
        carry(u, b, at, f.size)
    }

    /** Puts the header in front of the frame at [at] and sends it. */
    private fun carry(u: Datagrams, b: ByteArray, at: Int, length: Int) {
        b.putShort(at - 6, 2)
        b.putShort(at - 4, theirTunnel)
        b.putShort(at - 2, theirCall)
        u.send(b, at - HEAD, HEAD + length)
    }

    override fun start(pipe: PacketPipe) {
        this.pipe = pipe
        val u = udp!!
        launch("send") {
            val at = u.headroom + HEAD
            val buf = ByteArray(at + Ppp.HEAD + 2048 + u.tailroom)
            while (!closed) {
                val n = pipe.read(buf, at + Ppp.HEAD, PacketPipe.LONG_MS)
                if (n < 0) return@launch
                if (n == 0) continue
                Ppp.ipHeader(buf, at)
                try {
                    carry(u, buf, at, Ppp.HEAD + n)
                } catch (e: IOException) {
                    // A full buffer or a moment without network. Whether it lasts shows elsewhere.
                    if (closed) return@launch
                }
            }
        }
    }

    // ---- The conversation about the tunnel ----

    private fun Bytes.avp(type: Int, value: ByteArray, required: Boolean = true) =
        short((if (required) 0x8000 else 0) or (6 + value.size)).short(0).short(type).add(value)

    private fun Bytes.avp(type: Int, value: Int) = avp(type, byteArrayOf((value shr 8).toByte(), value.toByte()))

    /** Sends a message, again and again until it is acknowledged. */
    private fun tell(type: Int, call: Int = 0, fill: Bytes.() -> Unit) {
        val body = Bytes().avp(0, type).apply(fill).done()
        val m = Bytes().short(CONTROL_FLAGS).short(12 + body.size).short(theirTunnel).short(call).short(nextSend).short(nextReceive).add(body).done()
        unanswered.addLast(nextSend to m)
        nextSend = nextSend + 1 and 0xFFFF
        if (unanswered.size == 1) {
            sentAt = now()
            tries = 1
        }
        out(m)
    }

    private fun out(m: ByteArray) {
        val u = udp ?: return
        // What has come in may have changed since this was made.
        m.putShort(10, nextReceive)
        val b = ByteArray(u.headroom + m.size + u.tailroom)
        m.copyInto(b, u.headroom)
        try {
            u.send(b, u.headroom, m.size)
        } catch (e: IOException) {
            if (!closed && !answered) fail(e)
        }
    }

    private fun acknowledge() = out(Bytes().short(CONTROL_FLAGS).short(12).short(theirTunnel).short(0).short(nextSend).short(0).done())

    private fun tick(t: Long) {
        ppp.tick(t)
        ppp.failure?.let { fail(it) }
        val (_, m) = unanswered.firstOrNull() ?: return
        if (t - sentAt < 1000L * (1 shl (tries - 1).coerceAtMost(3))) return
        if (tries++ >= MAX_TRIES) {
            fail(IOException(if (answered) "The server stopped answering" else "The server doesn't answer L2TP"))
            return
        }
        sentAt = t
        out(m)
    }

    private fun control(b: ByteArray, from: Int, end: Int, ns: Int, nr: Int) {
        // "nr" is the next one the server expects, so it has all before that.
        while (unanswered.isNotEmpty() && (nr - unanswered.first().first - 1 and 0xFFFF) < 0x8000) {
            unanswered.removeFirst()
            sentAt = now()
            tries = 1
        }
        answered = true
        ppp.heard(now())
        if (end <= from) return
        if (ns != nextReceive) {
            if ((nextReceive - ns and 0xFFFF) < 0x8000) acknowledge()
            return
        }
        nextReceive = nextReceive + 1 and 0xFFFF
        val avps = HashMap<Int, ByteArray>()
        var i = from
        while (i + 6 <= end) {
            val n = b.getShort(i) and 0x3FF
            if (n < 6 || i + n > end) break
            if (b.getShort(i) and 0x4000 != 0) return fail(VpnConfigException("The server wants an L2TP tunnel secret, which Tunely doesn't support"))
            if (b.getShort(i + 2) == 0) avps[b.getShort(i + 4)] = b.copyOfRange(i + 6, i + n)
            i += n
        }
        fun number(type: Int) = avps[type]?.takeIf { it.size >= 2 }?.getShort(0) ?: 0
        when (number(0)) {
            START_REPLY -> if (theirTunnel == 0) {
                if (avps.containsKey(11)) return fail(VpnConfigException("The server wants an L2TP tunnel secret, which Tunely doesn't support"))
                theirTunnel = number(9)
                tell(START_CONNECTED) {}
                tell(CALL_REQUEST) {
                    avp(14, ownCall)
                    avp(15, byteArrayOf(0, 0, 0, 1))
                    avp(18, byteArrayOf(0, 0, 0, 0))
                }
                return
            }
            CALL_REPLY -> if (theirCall == 0) {
                theirCall = number(14)
                tell(CALL_CONNECTED, theirCall) {
                    avp(24, byteArrayOf(5, 0xF5.toByte(), 0xE1.toByte(), 0))
                    avp(19, byteArrayOf(0, 0, 0, 1))
                }
                ppp.start(now())
                return
            }
            STOP, CALL_END -> {
                acknowledge()
                val r = avps[1] ?: ByteArray(0)
                val message = if (r.size > 4) r.copyOfRange(4, r.size).decodeToString().filter { it in ' '..'~' }.take(100) else ""
                val code = if (r.size >= 2) r.getShort(0) else 0
                // PPP often has said why just before.
                fail(ppp.failure ?: IOException("The server ended the L2TP connection (" + message.ifBlank { "reason $code" } + ")"))
                return
            }
        }
        // Everything else, such as "hello", only wants to be acknowledged.
        acknowledge()
    }

    private fun fail(e: Exception) {
        if (failure == null) failure = e
        lock.notifyAll()
    }

    private fun launch(name: String, body: () -> Unit) {
        synchronized(threads) {
            if (closed) return
            threads += thread(isDaemon = true, name = "l2tp-$name") {
                try {
                    body()
                } catch (e: Exception) {
                    if (!closed) synchronized(lock) { fail(e) }
                }
            }
        }
    }

    override fun isAlive(): Boolean = !closed && failure == null
    override val problem: String? get() = failure?.message
    override val ended: Boolean get() = failure is VpnConfigException

    override fun close() {
        val first = !closed
        closed = true
        if (first && theirTunnel != 0) runCatching {
            // Servers may allow one connection per user, so they should know that this one is over.
            synchronized(lock) {
                ppp.stop()
                if (theirCall != 0) tell(CALL_END, theirCall) {
                    avp(1, 3)
                    avp(14, ownCall)
                }
                tell(STOP) {
                    avp(9, ownTunnel)
                    avp(1, 1)
                }
            }
        }
        runCatching { udp?.close() }
        synchronized(lock) { lock.notifyAll() }
        val all = synchronized(threads) { threads.toList() }
        all.forEach { if (it !== Thread.currentThread()) runCatching { it.join(3000) } }
    }

    private companion object {
        val RANDOM = SecureRandom()
        const val TIMEOUT_MS = 15_000
        const val CONNECT_MS = 45_000L
        const val TICK_MS = 1000
        const val MAX_TRIES = 5

        /** Leaves room for ESP, UDP, L2TP and PPP in a packet of 1500 bytes, and for mobile networks' own. */
        const val MRU = 1360
        const val HEAD = 6

        const val CONTROL = 0x8000
        const val LENGTH = 0x4000
        const val SEQUENCE = 0x0800
        const val OFFSET = 0x0200
        const val CONTROL_FLAGS = CONTROL or LENGTH or SEQUENCE or 2

        const val START_REQUEST = 1
        const val START_REPLY = 2
        const val START_CONNECTED = 3
        const val STOP = 4
        const val CALL_REQUEST = 10
        const val CALL_REPLY = 11
        const val CALL_CONNECTED = 12
        const val CALL_END = 14

        fun now(): Long = System.nanoTime() / 1_000_000
    }
}
