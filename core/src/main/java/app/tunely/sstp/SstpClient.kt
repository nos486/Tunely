package app.tunely.sstp

import app.tunely.ppp.Ppp
import app.tunely.tunnel.Bytes
import app.tunely.tunnel.Dialer
import app.tunely.tunnel.PacketClient
import app.tunely.tunnel.PacketPipe
import app.tunely.tunnel.ServerTrust
import app.tunely.tunnel.TunnelAddress
import app.tunely.tunnel.VpnConfigException
import app.tunely.tunnel.getByte
import app.tunely.tunnel.getShort
import app.tunely.tunnel.hmac
import app.tunely.tunnel.httpLine
import app.tunely.tunnel.putShort
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/**
 * A client for SSTP (MS-SSTP), Microsoft's VPN over HTTPS: a TLS connection that carries PPP. Being
 * one TCP connection, it works over anything below it.
 */
class SstpClient(
    private val host: String,
    private val port: Int,
    username: String,
    password: String,
    /** The certificate the user accepted, or empty. */
    private val pin: String,
    private val dialer: Dialer,
    private val log: (String) -> Unit = {},
) : PacketClient {
    @Volatile private var closed = false
    @Volatile private var socket: SSLSocket? = null
    @Volatile private var pipe: PacketPipe? = null
    private lateinit var input: DataInputStream
    private lateinit var output: OutputStream
    private val threads = mutableListOf<Thread>()

    /** Guards [ppp], [failure] and [binding]. */
    private val lock = Object()
    private val sending = Any()
    @Volatile private var failure: Exception? = null

    /** The server's question that ties the sign-in to this TLS connection: which hash, and a nonce. */
    private var binding: ByteArray? = null

    private val ppp = Ppp(username, password, MRU, ::sendFrame, ::signedIn, log)

    override fun connect(): TunnelAddress {
        val s = ServerTrust.secure(dialer.tcp(host, port, TIMEOUT_MS), host, port, pin, TIMEOUT_MS)
        socket = s
        if (closed) s.close()
        s.soTimeout = TIMEOUT_MS
        input = DataInputStream(s.inputStream.buffered(1 shl 16))
        output = s.outputStream
        askForSstp()
        // "Connect", for PPP.
        control(CONNECT, Bytes().byte(0).byte(1).short(6).short(1).done())
        s.soTimeout = 0
        launch("receive") { receive() }
        launch("watch") { watch() }
        val until = now() + CONNECT_MS
        synchronized(lock) {
            while (true) {
                failure?.let { throw it }
                ppp.address?.let { return it }
                val left = until - now()
                if (left <= 0) throw IOException("The server took too long to answer")
                lock.wait(left)
            }
        }
    }

    private fun askForSstp() {
        val name = (if (':' in host) "[$host]" else host) + if (port == 443) "" else ":$port"
        output.write(
            ("SSTP_DUPLEX_POST $PATH HTTP/1.1\r\nHost: $name\r\nSSTPCORRELATIONID: {${UUID.randomUUID().toString().uppercase()}}\r\n" +
                "Content-Length: 18446744073709551615\r\n\r\n").toByteArray(),
        )
        output.flush()
        val status = input.httpLine()
        val code = status.split(' ').getOrNull(1)?.toIntOrNull()
        while (input.httpLine().isNotEmpty()) Unit
        when (code) {
            200 -> Unit
            null -> throw IOException("This doesn't look like an SSTP server")
            else -> throw VpnConfigException("There is no SSTP server at this address (it answered $code)")
        }
    }

    // ---- Packets ----

    private fun write(b: ByteArray, at: Int, length: Int) = synchronized(sending) { output.write(b, at, length) }

    private fun head(b: ByteArray, at: Int, control: Boolean, length: Int) {
        b[at] = VERSION
        b[at + 1] = if (control) 1 else 0
        b.putShort(at + 2, length)
    }

    /** Sends a message about the connection, with its attributes already put together. */
    private fun control(type: Int, attributes: ByteArray = ByteArray(0)) {
        val b = ByteArray(8 + attributes.size)
        head(b, 0, true, b.size)
        b.putShort(4, type)
        b.putShort(6, if (attributes.isEmpty()) 0 else 1)
        attributes.copyInto(b, 8)
        write(b, 0, b.size)
    }

    private fun sendFrame(f: ByteArray) {
        val b = ByteArray(HEAD + f.size)
        head(b, 0, false, b.size)
        f.copyInto(b, HEAD)
        write(b, 0, b.size)
    }

    private fun receive() {
        val head = ByteArray(HEAD)
        val buf = ByteArray(1 shl 12)
        while (!closed) {
            input.readFully(head)
            val n = (head.getShort(2) and 0xFFF) - HEAD
            if (head[0] != VERSION || n < 0) throw IOException("The server sent something that isn't SSTP")
            input.readFully(buf, 0, n)
            if (head.getByte(1) and 1 == 1) {
                control(buf, n)
                continue
            }
            val ip: Int
            synchronized(lock) {
                ip = ppp.receive(buf, 0, n, now())
                if (ip < 0) {
                    ppp.failure?.let { fail(it) }
                    if (ppp.address != null) lock.notifyAll()
                }
            }
            failure?.let { throw it }
            if (ip >= 0) pipe?.write(buf, ip, n - ip)
        }
    }

    private fun control(b: ByteArray, length: Int) {
        if (length < 4) return
        synchronized(lock) { ppp.heard(now()) }
        when (b.getShort(0)) {
            CONNECT_ACK -> {
                if (length < 4 + 4 + 36 || b.getByte(5) != CRYPTO_BINDING_REQUEST) throw IOException("The server sent something that isn't SSTP")
                synchronized(lock) {
                    if (binding != null) return
                    binding = b.copyOfRange(11, 44)
                    ppp.start(now())
                }
            }
            CONNECT_NAK -> throw IOException("The server refused the connection")
            ABORT -> throw IOException("The server broke off the connection")
            DISCONNECT -> {
                runCatching { control(DISCONNECT_ACK) }
                throw synchronized(lock) { ppp.failure } ?: IOException("The server ended the connection")
            }
            ECHO -> control(ECHO_REPLY)
        }
    }

    /**
     * Proves that whoever signed in is also at the end of this TLS connection, not passing on
     * someone else's sign-in. The keys come from MS-CHAPv2; other ways to sign in have none.
     */
    private fun signedIn() {
        val asked = binding ?: return
        val sha256 = asked.getByte(0) and 2 != 0
        val mac = if (sha256) "HmacSHA256" else "HmacSHA1"
        val size = if (sha256) 32 else 20
        val certificate = socket!!.session.peerCertificates[0].encoded
        val keys = ppp.signIn?.let { it.key(server = false, sending = true) + it.key(server = false, sending = false) } ?: ByteArray(32)
        val m = Bytes().byte(VERSION.toInt()).byte(1).short(112).short(CONNECTED).short(1)
            .byte(0).byte(CRYPTO_BINDING).short(104).byte(0).byte(0).byte(0).byte(if (sha256) 2 else 1)
            .add(asked.copyOfRange(1, 33))
            .add(MessageDigest.getInstance(if (sha256) "SHA-256" else "SHA-1").digest(certificate).copyOf(32))
            .add(ByteArray(32)).done()
        val key = hmac(mac, keys).run {
            update("SSTP inner method derived CMK".toByteArray())
            // Its own size, low byte first, and "the first block".
            doFinal(byteArrayOf(size.toByte(), 0, 1))
        }
        hmac(mac, key).doFinal(m).copyInto(m, m.size - 32)
        write(m, 0, m.size)
    }

    private fun watch() {
        while (!closed && failure == null) {
            synchronized(lock) {
                lock.wait(if (pipe == null) 500 else 2000)
                if (closed) return
                ppp.tick(now())
                ppp.failure?.let { fail(it) }
            }
        }
        // Ends the wait of the thread that reads.
        if (failure != null) runCatching { socket?.close() }
    }

    override fun start(pipe: PacketPipe) {
        this.pipe = pipe
        launch("send") {
            val at = HEAD + Ppp.HEAD
            val buf = ByteArray(at + 2048)
            Ppp.ipHeader(buf, HEAD)
            while (!closed) {
                val n = pipe.read(buf, at, PacketPipe.LONG_MS)
                if (n < 0) return@launch
                if (n == 0) continue
                head(buf, 0, false, at + n)
                write(buf, 0, at + n)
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
            threads += thread(isDaemon = true, name = "sstp-$name") {
                try {
                    body()
                } catch (e: Exception) {
                    if (!closed) synchronized(lock) {
                        fail(if (e is java.io.EOFException || e is java.net.SocketException || e is javax.net.ssl.SSLException) IOException("The server closed the connection", e) else e)
                    }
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
        val s = socket
        if (first && s != null) {
            // Says goodbye, unless the connection is stuck.
            val bye = thread(isDaemon = true, name = "sstp-bye") { runCatching { control(DISCONNECT) } }
            bye.join(300)
        }
        runCatching { s?.close() }
        synchronized(lock) { lock.notifyAll() }
        val all = synchronized(threads) { threads.toList() }
        all.forEach { if (it !== Thread.currentThread()) runCatching { it.join(3000) } }
    }

    private companion object {
        const val PATH = "/sra_{BA195980-CD49-458b-9E23-C84EE0ADCD75}/"
        const val TIMEOUT_MS = 20_000
        const val CONNECT_MS = 45_000L
        const val MRU = 1400
        const val HEAD = 4
        const val VERSION: Byte = 0x10

        const val CONNECT = 1
        const val CONNECT_ACK = 2
        const val CONNECT_NAK = 3
        const val CONNECTED = 4
        const val ABORT = 5
        const val DISCONNECT = 6
        const val DISCONNECT_ACK = 7
        const val ECHO = 8
        const val ECHO_REPLY = 9

        const val CRYPTO_BINDING = 3
        const val CRYPTO_BINDING_REQUEST = 4

        fun now(): Long = System.nanoTime() / 1_000_000
    }
}
