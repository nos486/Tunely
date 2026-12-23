package app.tunely.ssh

import app.tunely.data.Net

import com.jcraft.jsch.SocketFactory
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/** Bytes sent and received on one SSH connection, as they go over the network. */
class TrafficCounter {
    private val _sent = AtomicLong()
    private val _received = AtomicLong()
    val sent: Long get() = _sent.get()
    val received: Long get() = _received.get()

    fun addSent(n: Long) { if (n > 0) _sent.addAndGet(n) }
    fun addReceived(n: Long) { if (n > 0) _received.addAndGet(n) }
}

/**
 * Opens the TCP socket to the first hop and counts every byte through it. All traffic of the
 * tunnel (jump hosts, forwards, VPN) rides on that one socket, so this is the connection's total.
 */
class CountingSocketFactory(
    private val counter: TrafficCounter,
    private val timeoutMs: Int,
) : SocketFactory {
    override fun createSocket(host: String, port: Int): Socket {
        val s = Socket()
        try {
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(Net.resolve(host), port), timeoutMs)
        } catch (e: Exception) {
            runCatching { s.close() }
            throw e
        }
        return s
    }

    override fun getInputStream(socket: Socket): InputStream = object : FilterInputStream(socket.getInputStream()) {
        override fun read(): Int = super.read().also { if (it >= 0) counter.addReceived(1) }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            super.read(b, off, len).also { counter.addReceived(it.toLong()) }
    }

    override fun getOutputStream(socket: Socket): OutputStream = object : FilterOutputStream(socket.getOutputStream()) {
        override fun write(b: Int) {
            out.write(b)
            counter.addSent(1)
        }
        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            counter.addSent(len.toLong())
        }
    }
}

/** 0 B, 812 B, 4.2 KB, 13 MB, 1.07 GB */
fun formatBytes(bytes: Long): String {
    val b = bytes.coerceAtLeast(0)
    if (b < 1024) return "$b B"
    val units = listOf("KB", "MB", "GB", "TB")
    var v = b / 1024.0
    var i = 0
    while (v >= 1024 && i < units.lastIndex) {
        v /= 1024
        i++
    }
    val text = when {
        v < 10 -> String.format(Locale.US, "%.1f", v)
        v < 100 && i >= 1 -> String.format(Locale.US, "%.1f", v)
        else -> String.format(Locale.US, "%.0f", v)
    }
    return "$text ${units[i]}"
}
