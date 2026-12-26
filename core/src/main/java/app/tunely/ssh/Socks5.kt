package app.tunely.ssh

import app.tunely.Background
import app.tunely.data.LogBus
import app.tunely.data.Net
import app.tunely.data.Profile
import app.tunely.data.Store
import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.ChannelForwardedTCPIP
import com.jcraft.jsch.ForwardedTCPIPDaemon
import com.jcraft.jsch.Session
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/** Minimal SOCKS5 server side: no auth, CONNECT only. */
object Socks5 {
    data class Request(val host: String, val port: Int)

    /** Reads the greeting and CONNECT request. Returns null (after replying) if unsupported. */
    fun handshake(input: InputStream, out: OutputStream): Request? {
        val din = DataInputStream(input)
        if (din.readUnsignedByte() != 5) return null
        val n = din.readUnsignedByte()
        val methods = ByteArray(n)
        din.readFully(methods)
        if (!methods.contains(0.toByte())) {
            out.write(byteArrayOf(5, 0xFF.toByte()))
            out.flush()
            return null
        }
        out.write(byteArrayOf(5, 0))
        out.flush()

        if (din.readUnsignedByte() != 5) return null
        val cmd = din.readUnsignedByte()
        din.readUnsignedByte() // reserved
        val host = when (din.readUnsignedByte()) {
            1 -> ByteArray(4).also { din.readFully(it) }.let { InetAddress.getByAddress(it).hostAddress ?: "" }
            3 -> ByteArray(din.readUnsignedByte()).also { din.readFully(it) }.let { String(it, Charsets.US_ASCII) }
            4 -> ByteArray(16).also { din.readFully(it) }.let { InetAddress.getByAddress(it).hostAddress ?: "" }
            else -> { reply(out, 8); return null }
        }
        val port = din.readUnsignedShort()
        if (cmd != 1) {
            reply(out, 7)
            return null
        }
        return Request(host, port)
    }

    fun replySuccess(out: OutputStream) = reply(out, 0)

    fun reply(out: OutputStream, code: Int) {
        out.write(byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))
        out.flush()
    }

    /** Copies until the end. [tap] is shown what passes: a buffer, and how much of it counts. */
    fun pump(from: InputStream, to: OutputStream, tap: ((ByteArray, Int) -> Unit)? = null) {
        val buf = ByteArray(16 * 1024)
        try {
            while (true) {
                val n = from.read(buf)
                if (n < 0) break
                tap?.invoke(buf, n)
                to.write(buf, 0, n)
                to.flush()
            }
        } catch (_: IOException) {
        }
    }
}

/**
 * -D: SOCKS5 on the phone; each connection becomes a direct-tcpip channel through the server.
 * [sessionFor] gives the session to use at the time of each connection, or null while there is none
 * (the VPN keeps one server across reconnects and swaps the session behind it).
 */
class LocalSocksServer(
    private val bindHost: String,
    private val port: Int,
    private val profile: Profile?,
    private val sessionFor: () -> Session?,
) {
    private var server: ServerSocket? = null

    /** The port actually bound, useful when [port] is 0. */
    val localPort: Int get() = server?.localPort ?: port

    fun start() {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(InetAddress.getByName(bindHost), port))
        server = ss
        // Threads of the system: the SSH library holds locks while it waits for the network.
        Background.serve(ss, "socks-${ss.localPort}", Background::systemThread, ::handle)
    }

    private fun handle(client: Socket) {
        var target = ""
        try {
            client.tcpNoDelay = true
            val input = client.getInputStream()
            val out = client.getOutputStream()
            val req = Socks5.handshake(input, out) ?: run { client.close(); return }
            target = "${req.host}:${req.port}"
            if (Net.blocked(req.host)) {
                // IPv6 is off: refuse at once ("not allowed"), so the app falls back to IPv4.
                Socks5.reply(out, 2)
                client.close()
                warn("SOCKS: $target refused because IPv6 is off in Settings")
                return
            }
            val session = sessionFor()
            if (session == null || !session.isConnected) {
                Socks5.reply(out, 1)
                client.close()
                return
            }
            val ch = session.openChannel("direct-tcpip") as ChannelDirectTCPIP
            ch.setHost(req.host)
            ch.setPort(req.port)
            // Answer the client only once the server has opened the connection, so a refusal
            // reaches it as a SOCKS error (and in the log) instead of a connection that just dies.
            // Until then, anything the target sends first (a banner) waits behind the gate.
            val gate = CountDownLatch(1)
            ch.setInputStream(input)
            ch.setOutputStream(GatedOutputStream(out, gate))
            try {
                ch.connect(15_000)
            } catch (e: Exception) {
                runCatching { Socks5.reply(out, 5) }
                client.close()
                warn("SOCKS: the SSH server could not open $target: ${e.message ?: e.javaClass.simpleName}")
                return
            }
            try {
                synchronized(out) { Socks5.replySuccess(out) }
            } catch (e: IOException) {
                ch.disconnect()
                throw e
            } finally {
                // Never leave the gate shut: JSch writes the target's data from its session thread.
                gate.countDown()
            }
        } catch (e: Throwable) {
            warn("SOCKS connection${if (target.isEmpty()) "" else " to $target"} failed: ${e.message ?: e.javaClass.simpleName}")
            try { client.close() } catch (_: IOException) {}
        }
    }

    private var windowStart = 0L
    private var shown = 0
    private var hidden = 0

    /** Logs a failure, at most 5 a minute: a VPN can open many connections at once. */
    @Synchronized
    private fun warn(text: String) {
        val now = System.currentTimeMillis()
        if (now - windowStart > 60_000) {
            if (hidden > 0) LogBus.w(profile, "SOCKS: $hidden more failure(s) in the last minute not shown")
            windowStart = now
            shown = 0
            hidden = 0
        }
        if (shown < 5) {
            shown++
            LogBus.w(profile, text)
        } else {
            hidden++
        }
    }

    fun close() {
        try { server?.close() } catch (_: IOException) {}
    }
}

/** Holds writes until [gate] opens, so the SOCKS reply goes out before any data from the target. */
private class GatedOutputStream(private val out: OutputStream, private val gate: CountDownLatch) : OutputStream() {
    override fun write(b: Int) {
        gate.await()
        synchronized(out) { out.write(b) }
    }
    override fun write(b: ByteArray, off: Int, len: Int) {
        gate.await()
        synchronized(out) { out.write(b, off, len) }
    }
    override fun flush() {
        gate.await()
        synchronized(out) { out.flush() }
    }
    override fun close() = out.close()
}

/**
 * Reverse SOCKS (like `ssh -R 1080`): the server listens, and every connection it accepts arrives here
 * as a forwarded-tcpip channel speaking SOCKS5. We connect to the requested target from the phone.
 * JSch creates this class by name, so it needs a no-argument constructor.
 */
class ReverseSocksDaemon : ForwardedTCPIPDaemon {
    private var channel: ChannelForwardedTCPIP? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private var profileId: String? = null

    override fun setChannel(channel: ChannelForwardedTCPIP?, `in`: InputStream?, out: OutputStream?) {
        this.channel = channel
        this.input = `in`
        this.output = out
    }

    override fun setArg(arg: Array<out Any>?) {
        profileId = arg?.firstOrNull() as? String
    }

    override fun run() {
        val ins = input ?: return
        val out = output ?: return
        var sock: Socket? = null
        try {
            val req = Socks5.handshake(ins, out) ?: return
            val s = try {
                Net.connect(req.host, req.port, 10_000).also { sock = it }
            } catch (e: IOException) {
                Socks5.reply(out, 5)
                LogBus.w(Store.profile(profileId), "Reverse SOCKS: ${req.host}:${req.port} unreachable")
                return
            }
            Socks5.replySuccess(out)
            val back = thread(isDaemon = true) {
                Socks5.pump(s.getInputStream(), out)
                try { channel?.disconnect() } catch (_: Exception) {}
            }
            Socks5.pump(ins, s.getOutputStream())
            try { s.shutdownOutput() } catch (_: IOException) {}
            back.join(60_000)
        } catch (_: Exception) {
        } finally {
            try { sock?.close() } catch (_: IOException) {}
            try { channel?.disconnect() } catch (_: Exception) {}
        }
    }
}
