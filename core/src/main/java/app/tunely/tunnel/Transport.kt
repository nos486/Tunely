package app.tunely.tunnel

import app.tunely.data.Net
import app.tunely.vpn.Socks5Client
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/** Opens the sockets of a tunnel: directly, or through the connection below it in the chain. */
class Dialer(
    /** The SOCKS5 proxy on 127.0.0.1 to go through, or 0 to connect directly. */
    viaSocksPort: Int = 0,
    /** Finds the address of a server that is reached directly. */
    private val resolve: (String) -> InetAddress = InetAddress::getByName,
    /** Finds the address of a server for the proxy to reach, or gives the name back to leave that to the proxy. */
    private val lookup: (String) -> String = { it },
) {
    private val via = if (viaSocksPort > 0) viaSocksPort else Net.outside

    fun tcp(host: String, port: Int, timeoutMs: Int): Socket {
        val s = if (via > 0) {
            Socks5Client.connect(via, lookup(host), port, timeoutMs)
        } else {
            val to = InetSocketAddress(resolve(host), port)
            Socket().also { s ->
                try {
                    s.connect(to, timeoutMs)
                } catch (e: Exception) {
                    runCatching { s.close() }
                    throw e
                }
            }
        }
        s.tcpNoDelay = true
        s.soTimeout = 0
        return s
    }

    fun udp(host: String, port: Int, timeoutMs: Int): Datagrams =
        if (via > 0) SocksDatagrams(via, lookup(host), port, timeoutMs)
        else DirectDatagrams(resolve(host), port)
}

/** A UDP conversation with one server. One thread receives; any may send. */
interface Datagrams : Closeable {
    /** Room to leave in front of the data given to [send]. */
    val headroom: Int

    /** The same after the data. */
    val tailroom: Int get() = 0

    /** Sends [length] bytes at [offset] of [buf], where offset is at least [headroom]. Bytes before it may be overwritten. */
    fun send(buf: ByteArray, offset: Int, length: Int)

    /** How long [receive] waits before it throws a [java.net.SocketTimeoutException], or 0 for as long as it takes. */
    var timeoutMs: Int

    /** Waits for a datagram and returns its position in [buf], or null when it wasn't one of the server's. */
    fun receive(buf: ByteArray): IntRange?
}

private class DirectDatagrams(address: InetAddress, port: Int) : Datagrams {
    private val socket = DatagramSocket().apply {
        connect(address, port)
        runCatching { receiveBufferSize = 1 shl 20 }
    }
    override val headroom = 0
    override var timeoutMs: Int
        get() = socket.soTimeout
        set(v) {
            socket.soTimeout = v
        }
    override fun send(buf: ByteArray, offset: Int, length: Int) = socket.send(DatagramPacket(buf, offset, length))
    override fun receive(buf: ByteArray): IntRange? {
        val p = DatagramPacket(buf, buf.size)
        socket.receive(p)
        return 0 until p.length
    }
    override fun close() = socket.close()
}

/** UDP through a SOCKS5 proxy on 127.0.0.1. The association lives as long as its TCP connection. */
private class SocksDatagrams(socksPort: Int, host: String, port: Int, timeoutMs: Int) : Datagrams {
    private val control = Socket()
    private val socket = DatagramSocket()
    private val header: ByteArray

    init {
        val target = ByteArrayOutputStream()
        target.write(byteArrayOf(0, 0, 0))
        if (Socks5Client.isIpLiteral(host)) {
            val a = InetAddress.getByName(host).address
            target.write(if (a.size == 4) 1 else 4)
            target.write(a)
        } else {
            val name = host.toByteArray(Charsets.US_ASCII)
            target.write(3)
            target.write(name.size)
            target.write(name)
        }
        target.write(port shr 8)
        target.write(port and 0xFF)
        header = target.toByteArray()
        try {
            control.connect(InetSocketAddress(Socks5Client.LOCALHOST, socksPort), timeoutMs)
            control.soTimeout = timeoutMs
            val out = control.getOutputStream()
            val din = DataInputStream(control.getInputStream())
            out.write(byteArrayOf(5, 1, 0))
            if (din.readUnsignedByte() != 5 || din.readUnsignedByte() != 0) throw IOException("The connection below wants a login")
            out.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
            din.readUnsignedByte()
            if (din.readUnsignedByte() != 0) throw IOException("The connection below carries no UDP")
            din.readUnsignedByte()
            val skip = when (din.readUnsignedByte()) {
                1 -> 4
                4 -> 16
                3 -> din.readUnsignedByte()
                else -> throw IOException("Bad proxy reply")
            }
            din.readFully(ByteArray(skip))
            val relay = din.readUnsignedShort()
            control.soTimeout = 0
            // Every proxy in the chain listens on 127.0.0.1, whatever address it names.
            socket.connect(Socks5Client.LOCALHOST, relay)
            runCatching { socket.receiveBufferSize = 1 shl 20 }
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    override val headroom get() = header.size
    override var timeoutMs: Int
        get() = socket.soTimeout
        set(v) {
            socket.soTimeout = v
        }

    override fun send(buf: ByteArray, offset: Int, length: Int) {
        header.copyInto(buf, offset - header.size)
        socket.send(DatagramPacket(buf, offset - header.size, header.size + length))
    }

    override fun receive(buf: ByteArray): IntRange? {
        val p = DatagramPacket(buf, buf.size)
        socket.receive(p)
        val n = p.length
        if (n < 10 || buf[2].toInt() != 0) return null
        val head = when (buf[3].toInt()) {
            1 -> 10
            4 -> 22
            3 -> 7 + (buf[4].toInt() and 0xFF)
            else -> return null
        }
        return if (n > head) head until n else null
    }

    override fun close() {
        runCatching { control.close() }
        socket.close()
    }
}

/** Whole packets to and from a server, over UDP or TCP. One thread receives; any may send. */
interface PacketTransport : Closeable {
    val headroom: Int
    fun send(buf: ByteArray, offset: Int, length: Int)

    /** The next packet's position in [buf], or null for something to skip. Throws when the connection is over. */
    fun receive(buf: ByteArray): IntRange?
}

class UdpTransport(private val udp: Datagrams) : PacketTransport {
    override val headroom get() = udp.headroom
    override fun send(buf: ByteArray, offset: Int, length: Int) = udp.send(buf, offset, length)
    override fun receive(buf: ByteArray): IntRange? = udp.receive(buf)
    override fun close() = udp.close()
}

/** Packets on a TCP stream, each after its length in two bytes (OpenVPN's framing). */
class FramedTcpTransport(private val socket: Socket) : PacketTransport {
    private val input: InputStream = socket.getInputStream().buffered(1 shl 16)
    private val output: OutputStream = socket.getOutputStream()
    private val din = DataInputStream(input)
    override val headroom = 2

    override fun send(buf: ByteArray, offset: Int, length: Int) {
        buf[offset - 2] = (length shr 8).toByte()
        buf[offset - 1] = length.toByte()
        synchronized(output) { output.write(buf, offset - 2, length + 2) }
    }

    override fun receive(buf: ByteArray): IntRange? {
        val n = din.readUnsignedShort()
        if (n > buf.size) throw IOException("The server sent something that isn't OpenVPN")
        din.readFully(buf, 0, n)
        return if (n > 0) 0 until n else null
    }

    override fun close() = socket.close()
}
