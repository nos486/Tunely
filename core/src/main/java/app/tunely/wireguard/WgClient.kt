package app.tunely.wireguard

import app.tunely.tunnel.BadPacketException
import app.tunely.tunnel.Datagrams
import app.tunely.tunnel.Dialer
import app.tunely.tunnel.PacketClient
import app.tunely.tunnel.PacketPipe
import app.tunely.tunnel.TunnelAddress
import app.tunely.tunnel.VpnConfigException
import app.tunely.tunnel.getShort
import java.io.IOException
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * A client for WireGuard, and for AmneziaWG, which is WireGuard in disguise. There is no sign-in: a
 * "handshake" of two messages agrees on keys, and is repeated every two minutes while there is traffic.
 */
class WgClient(
    private val config: WgConfig,
    private val dialer: Dialer,
    /** False when the connection below carries TCP only. */
    private val udpWorks: Boolean = true,
    private val log: (String) -> Unit = {},
) : PacketClient {
    @Volatile private var closed = false
    @Volatile private var udp: Datagrams? = null
    @Volatile private var pipe: PacketPipe? = null
    @Volatile private var failure: Exception? = null
    private val threads = mutableListOf<Thread>()

    /** Guards the handshake and changes of keys. */
    private val lock = Object()
    @Volatile private var keys: Noise.Keys? = null
    /** Still good for what the server sent before it had the new ones. */
    @Volatile private var oldKeys: Noise.Keys? = null

    private val publicKey = Noise.publicKey(config.privateKey)
    private var handshake: Handshake? = null
    private var firstTryAt = 0L
    private var lastTryAt = 0L
    private var cookie: ByteArray? = null
    private var cookieAt = 0L

    @Volatile private var sentAt = 0L
    @Volatile private var heardAt = 0L
    /** When data went out that nothing has come back for, or 0. */
    @Volatile private var waitingSince = 0L
    /** When data came in that nothing has gone out after, or 0. */
    @Volatile private var owedSince = 0L

    private class Handshake(val index: Int, val ephemeral: ByteArray, val hash: ByteArray, val chain: ByteArray, val mac1: ByteArray)

    override fun connect(): TunnelAddress {
        if (!udpWorks) throw VpnConfigException("WireGuard uses UDP, which can't go through SSH. Put a V2Ray connection below it instead")
        val u = dialer.udp(config.host, config.port, TIMEOUT_MS)
        udp = u
        if (closed) u.close()
        u.timeoutMs = TICK_MS
        log("Trying ${config.host}:${config.port}" + if (config.disguise.active) " with AmneziaWG" else "")
        synchronized(lock) { begin(now()) }
        launch("receive") { receive(u) }
        synchronized(lock) {
            while (keys == null) {
                failure?.let { throw it }
                if (closed) throw IOException("Closed")
                lock.wait(1000)
            }
        }
        return TunnelAddress(config.address, config.dns, config.mtu)
    }

    // ---- The handshake ----

    /** Sends the first message. */
    private fun begin(t: Long) {
        if (handshake == null) firstTryAt = t
        lastTryAt = t
        val ephemeral = Noise.privateKey()
        val public = Noise.publicKey(ephemeral)
        var hash = Noise.hash(START_HASH, config.serverKey)
        var chain = Noise.derive(START_CHAIN, public, 1)[0]
        hash = Noise.hash(hash, public)
        val (c1, k1) = Noise.derive(chain, Noise.agree(ephemeral, config.serverKey), 2)
        val sealedKey = Noise.seal(k1, publicKey, hash)
        hash = Noise.hash(hash, sealedKey)
        val (c2, k2) = Noise.derive(c1, Noise.agree(config.privateKey, config.serverKey), 2)
        chain = c2
        val sealedTime = Noise.seal(k2, time(), hash)
        hash = Noise.hash(hash, sealedTime)

        val index = Random.nextInt()
        val m = message(config.disguise.types[0], INIT_SIZE).putInt(index).put(public).put(sealedKey).put(sealedTime)
        val body = m.array()
        val mac1 = Noise.mac(Noise.hash(LABEL_MAC, config.serverKey), body.copyOf(INIT_SIZE - 32))
        m.put(mac1)
        cookie?.takeIf { t - cookieAt < COOKIE_MS }?.let { m.put(Noise.mac(it, body.copyOf(INIT_SIZE - 16))) }
        handshake = Handshake(index, ephemeral, hash, chain, mac1)
        val d = config.disguise
        repeat(d.junkCount) { out(Noise.random(if (d.junkMax > d.junkMin) Random.nextInt(d.junkMin, d.junkMax + 1) else d.junkMin.coerceAtLeast(1))) }
        out(Noise.random(d.initPadding) + body)
    }

    /** An empty message with its kind, and the reserved bytes. */
    private fun message(type: Int, size: Int): ByteBuffer {
        val b = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(type)
        if (type in 1..4) config.reserved.copyInto(b.array(), 1)
        return b
    }

    private fun time(): ByteArray {
        val ms = System.currentTimeMillis()
        return ByteBuffer.allocate(12).putLong(0x400000000000000AL + ms / 1000).putInt((ms % 1000 * 1_000_000).toInt()).array()
    }

    private fun out(m: ByteArray) {
        val u = udp ?: return
        val b = ByteArray(u.headroom + m.size)
        m.copyInto(b, u.headroom)
        try {
            u.send(b, u.headroom, m.size)
        } catch (e: IOException) {
            // Repeated in a moment, like a lost one.
        }
    }

    /** The server's half of the handshake. */
    private fun answer(m: ByteBuffer) {
        val h = handshake ?: return
        val b = m.array()
        val theirs = m.getInt(4)
        if (m.getInt(8) != h.index) return
        if (!Noise.same(Noise.mac(Noise.hash(LABEL_MAC, publicKey), b.copyOf(RESPONSE_SIZE - 32)), b.copyOfRange(RESPONSE_SIZE - 32, RESPONSE_SIZE - 16))) return
        val public = b.copyOfRange(12, 44)
        var hash = Noise.hash(h.hash, public)
        var chain = Noise.derive(h.chain, public, 1)[0]
        chain = Noise.derive(chain, Noise.agree(h.ephemeral, public), 1)[0]
        chain = Noise.derive(chain, Noise.agree(config.privateKey, public), 1)[0]
        val (c, mix, k) = Noise.derive(chain, config.presharedKey, 3)
        hash = Noise.hash(hash, mix)
        Noise.open(k, b.copyOfRange(44, 60), hash)
        val (send, receive) = Noise.derive(c, ByteArray(0), 2)
        val first = keys == null
        oldKeys = keys
        keys = Noise.Keys(h.index, theirs, send, receive, now())
        handshake = null
        waitingSince = 0
        if (first) log("Connected")
        // The server sends nothing with the new keys until it has seen them used.
        sendData(ByteArray(0))
        lock.notifyAll()
    }

    /** A busy server wants proof that we are at the address we send from. */
    private fun cookie(m: ByteBuffer) {
        val h = handshake ?: return
        if (m.getInt(4) != h.index) return
        val b = m.array()
        cookie = Noise.openX(Noise.hash(LABEL_COOKIE, config.serverKey), b.copyOfRange(32, 64), h.mac1, b.copyOfRange(8, 32))
        cookieAt = now()
    }

    // ---- Packets ----

    private fun receive(u: Datagrams) {
        val buf = ByteArray(4096)
        var ticked = 0L
        while (!closed) {
            val r = try {
                u.receive(buf)
            } catch (_: SocketTimeoutException) {
                null
            } catch (e: PortUnreachableException) {
                // Could be a server that is just starting. The handshake's own limit decides.
                Thread.sleep(200)
                null
            }
            if (r != null) try {
                packet(buf, r.first, r.last - r.first + 1)
            } catch (_: BadPacketException) {
            }
            val t = now()
            if (t - ticked >= TICK_MS) {
                ticked = t
                synchronized(lock) { tick(t) }
            }
            failure?.let { throw it }
        }
    }

    private fun packet(b: ByteArray, at: Int, n: Int) {
        val d = config.disguise
        fun type(from: Int): Int {
            val v = ByteBuffer.wrap(b, from, 4).order(ByteOrder.LITTLE_ENDIAN).int
            // The other three bytes are zero, or the reserved ones.
            return if (d.types == PLAIN_TYPES) v and 0xFF else v
        }
        fun part(from: Int, size: Int) = ByteBuffer.wrap(b.copyOfRange(from, from + size)).order(ByteOrder.LITTLE_ENDIAN)
        if (n == RESPONSE_SIZE + d.responsePadding && type(at + d.responsePadding) == d.types[1]) {
            return synchronized(lock) { answer(part(at + d.responsePadding, RESPONSE_SIZE)) }
        }
        if (n == COOKIE_SIZE && type(at) == d.types[2]) return synchronized(lock) { cookie(part(at, COOKIE_SIZE)) }
        if (n < DATA_HEAD + 16 || type(at) != d.types[3]) return
        val head = ByteBuffer.wrap(b, at, DATA_HEAD).order(ByteOrder.LITTLE_ENDIAN)
        val index = head.getInt(at + 4)
        val k = listOfNotNull(keys, oldKeys).firstOrNull { it.ownIndex == index } ?: return
        val t = now()
        if (t - k.made > REJECT_MS) return
        k.open(b, at + DATA_HEAD, n - DATA_HEAD, head.getLong(at + 8))
        heardAt = t
        waitingSince = 0
        // An empty one is only a sign of life.
        if (n == DATA_HEAD + 16) return
        if (owedSince == 0L) owedSince = t
        val from = at + DATA_HEAD
        val length = b.getShort(from + 2)
        if (b[from].toInt() and 0xF0 == 0x40 && length in 20..n - DATA_HEAD - 16) pipe?.write(b, from, length)
    }

    /** Encrypts what is at [at], with room before and after it, and sends it. */
    private fun sendData(u: Datagrams, b: ByteArray, at: Int, length: Int) {
        val k = keys ?: return
        // To a multiple of 16, as the size of a packet could tell something.
        val padded = (length + 15) / 16 * 16
        b.fill(0, at + length, at + padded)
        val counter = k.seal(b, at, padded)
        val from = at - DATA_HEAD
        val head = ByteBuffer.wrap(b, from, DATA_HEAD).order(ByteOrder.LITTLE_ENDIAN)
        head.putInt(config.disguise.types[3])
        if (config.disguise.types == PLAIN_TYPES) config.reserved.copyInto(b, from + 1)
        head.putInt(k.theirIndex).putLong(counter)
        val t = now()
        sentAt = t
        owedSince = 0
        if (length > 0 && waitingSince == 0L) waitingSince = t
        try {
            u.send(b, from, DATA_HEAD + padded + 16)
        } catch (e: IOException) {
            // A full buffer or a moment without network. Whether it lasts shows elsewhere.
        }
    }

    private fun sendData(data: ByteArray) {
        val u = udp ?: return
        val at = u.headroom + DATA_HEAD
        val b = ByteArray(at + data.size + 32)
        data.copyInto(b, at)
        sendData(u, b, at, data.size)
    }

    /** Every quarter of a second at first, every two once connected: everything that happens by the clock. */
    private fun tick(t: Long) {
        val k = keys
        if (handshake != null) {
            if (t - firstTryAt > (if (k == null) CONNECT_MS else GIVE_UP_MS)) {
                return fail(IOException(
                    if (k == null) "The server doesn't answer. Its address or one of the keys may be wrong, or the network blocks WireGuard"
                    else "The server stopped answering",
                ))
            }
            // At first quicker than WireGuard's five seconds, since someone is waiting.
            if (t - lastTryAt > if (k == null) 2000 else 5000) begin(t)
            return
        }
        if (k == null) return
        val silent = waitingSince != 0L && t - waitingSince > SILENCE_MS
        val old = t - k.made > RENEW_MS && t - sentAt < RENEW_MS || k.sent > MAX_PACKETS
        if (silent || old) return begin(t)
        if (owedSince != 0L && t - owedSince > PASSIVE_MS) return sendData(ByteArray(0))
        if (config.keepalive > 0 && t - sentAt > config.keepalive * 1000L) sendData(ByteArray(0))
    }

    override fun start(pipe: PacketPipe) {
        this.pipe = pipe
        val u = udp!!
        // Nothing that is still due by the clock needs it closer.
        u.timeoutMs = UP_TICK_MS
        launch("send") {
            val at = u.headroom + DATA_HEAD
            val buf = ByteArray(at + 2048 + 32)
            while (!closed) {
                val n = pipe.read(buf, at, PacketPipe.LONG_MS)
                if (n < 0) return@launch
                if (n == 0) continue
                val k = keys ?: continue
                if (now() - k.made > REJECT_MS) {
                    // Too old to use. Asks for new ones and waits for them a little, so that this packet still goes out.
                    synchronized(lock) {
                        if (handshake == null) begin(now())
                        if (keys === k) lock.wait(1500)
                    }
                    if (keys === k) continue
                }
                sendData(u, buf, at, n)
            }
        }
    }

    private fun fail(e: Exception) {
        if (failure == null) failure = e
        lock.notifyAll()
    }

    private fun launch(name: String, body: () -> Unit) {
        synchronized(threads) {
            if (closed) return
            threads += thread(isDaemon = true, name = "wireguard-$name") {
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
        closed = true
        runCatching { udp?.close() }
        synchronized(lock) { lock.notifyAll() }
        val all = synchronized(threads) { threads.toList() }
        all.forEach { if (it !== Thread.currentThread()) runCatching { it.join(3000) } }
    }

    private companion object {
        const val TIMEOUT_MS = 15_000
        const val CONNECT_MS = 20_000L
        const val TICK_MS = 250
        const val UP_TICK_MS = 2000

        /** WireGuard's own times: new keys after two minutes, no use of keys after three. */
        const val RENEW_MS = 120_000L
        const val REJECT_MS = 180_000L
        const val SILENCE_MS = 15_000L
        const val PASSIVE_MS = 10_000L
        const val GIVE_UP_MS = 30_000L
        const val COOKIE_MS = 120_000L
        const val MAX_PACKETS = 1_000_000_000L

        const val INIT_SIZE = 148
        const val RESPONSE_SIZE = 92
        const val COOKIE_SIZE = 64
        const val DATA_HEAD = 16
        val PLAIN_TYPES = listOf(1, 2, 3, 4)

        val START_CHAIN = Noise.hash("Noise_IKpsk2_25519_ChaChaPoly_BLAKE2s".toByteArray())
        val START_HASH = Noise.hash(START_CHAIN, "WireGuard v1 zx2c4 Jason@zx2c4.com".toByteArray())
        val LABEL_MAC = "mac1----".toByteArray()
        val LABEL_COOKIE = "cookie--".toByteArray()

        fun now(): Long = System.nanoTime() / 1_000_000
    }
}
