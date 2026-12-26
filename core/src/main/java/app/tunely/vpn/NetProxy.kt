package app.tunely.vpn

import app.tunely.Background
import app.tunely.data.Net
import app.tunely.ssh.Socks5
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.PortUnreachableException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** One network of the device, which sockets can be tied to. */
interface NetExit {
    /** Waits until the network is there, for a moment at most, and throws if it isn't. Each call that returns needs a [release]. */
    fun acquire()
    fun release()

    /** Ties a new socket to the network. Throws if there is none, so nothing ever leaves over another. */
    fun bind(socket: Socket)
    fun bind(socket: DatagramSocket)

    /** The addresses of a name, asked over this network. */
    fun lookup(host: String): Array<InetAddress>
}

/**
 * A SOCKS5 proxy on 127.0.0.1, for TCP and UDP, whose connections leave over [exit] only. Every kind of
 * connection can already go through such a proxy, so this is all it takes to keep one to Wi-Fi or mobile data.
 */
class NetProxy(private val exit: NetExit) {
    private val loopback: InetAddress = Socks5Client.LOCALHOST
    private val server = ServerSocket(0, 128, loopback)
    private val open: MutableSet<Closeable> = ConcurrentHashMap.newKeySet()

    val port: Int get() = server.localPort

    fun start(): NetProxy {
        Background.serve(server, "net-proxy", handle = ::handle)
        return this
    }

    /** Ends everything that is open: its network is gone, and most sockets would only find out after minutes. */
    fun drop() = open.toList().forEach { runCatching { it.close() } }

    fun close() {
        runCatching { server.close() }
        drop()
    }

    private fun handle(client: Socket) {
        open += client
        try {
            client.tcpNoDelay = true
            val input = DataInputStream(client.getInputStream())
            val out = client.getOutputStream()
            if (input.readUnsignedByte() != 5) return
            input.readFully(ByteArray(input.readUnsignedByte()))
            out.write(byteArrayOf(5, 0))
            if (input.readUnsignedByte() != 5) return
            val cmd = input.readUnsignedByte()
            input.readUnsignedByte()
            val host = readHost(input, input.readUnsignedByte()) ?: return Socks5.reply(out, 8)
            val port = input.readUnsignedShort()
            if (cmd != 1 && cmd != 3) return Socks5.reply(out, 7)
            try {
                exit.acquire()
            } catch (_: IOException) {
                // "Network unreachable"
                return Socks5.reply(out, 3)
            }
            try {
                if (cmd == 1) tcp(client, input, out, host, port) else udp(client, input, out)
            } finally {
                exit.release()
            }
        } catch (_: Exception) {
        } finally {
            open -= client
            runCatching { client.close() }
        }
    }

    private fun readHost(input: DataInputStream, type: Int): String? = when (type) {
        1 -> InetAddress.getByAddress(ByteArray(4).also { input.readFully(it) }).hostAddress
        3 -> String(ByteArray(input.readUnsignedByte()).also { input.readFully(it) }, Charsets.US_ASCII)
        4 -> InetAddress.getByAddress(ByteArray(16).also { input.readFully(it) }).hostAddress
        else -> null
    }

    /** The same choice as [Net.resolve] makes. */
    private fun resolve(host: String): InetAddress {
        if (Net.blocked(host)) throw UnknownHostException("$host is an IPv6 address, and IPv6 is off in Settings")
        if (Socks5Client.isIpLiteral(host)) return InetAddress.getByName(host)
        val all = exit.lookup(host)
        return all.firstOrNull { it is Inet4Address } ?: all.firstOrNull()?.takeIf { Net.ipv6 } ?: throw UnknownHostException("$host has no address to use")
    }

    private fun tcp(client: Socket, input: DataInputStream, out: OutputStream, host: String, port: Int) {
        val s = Socket()
        open += s
        try {
            try {
                exit.bind(s)
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(resolve(host), port), CONNECT_MS)
            } catch (_: Exception) {
                return Socks5.reply(out, 5)
            }
            Socks5.replySuccess(out)
            val ended = CountDownLatch(1)
            val heard = AtomicLong(System.nanoTime())
            Background.start("net-proxy-back") {
                try {
                    val from = s.getInputStream()
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = from.read(buf)
                        if (n < 0) break
                        heard.set(System.nanoTime())
                        out.write(buf, 0, n)
                    }
                } catch (_: IOException) {
                }
                // Like the other proxies here: when the far side is done, so is the connection.
                runCatching { client.shutdownOutput() }
                runCatching { client.close() }
                ended.countDown()
            }
            Socks5.pump(input, s.getOutputStream())
            runCatching { s.shutdownOutput() }
            // The answer may still be coming. If the far side never ends it, the network must not be kept for that.
            while (!ended.await(QUIET_S, TimeUnit.SECONDS)) if (System.nanoTime() - heard.get() > TimeUnit.SECONDS.toNanos(QUIET_S)) break
        } finally {
            open -= s
            runCatching { s.close() }
        }
    }

    /** One UDP ASSOCIATE, which lasts as long as its TCP connection. */
    private fun udp(control: Socket, input: DataInputStream, out: OutputStream) {
        val local = DatagramSocket(InetSocketAddress(loopback, 0))
        val outer = DatagramSocket()
        open += local
        open += outer
        try {
            exit.bind(outer)
            listOf(local, outer).forEach { runCatching { it.receiveBufferSize = 1 shl 20 } }
            val app = AtomicReference<SocketAddress>()
            Background.start("net-proxy-udp") {
                val names = HashMap<String, InetAddress?>()
                val buf = ByteArray(MAX_DATAGRAM)
                try {
                    while (true) {
                        val p = DatagramPacket(buf, buf.size)
                        local.receive(p)
                        app.set(p.socketAddress)
                        val n = p.length
                        if (n < 10 || buf[2].toInt() != 0) continue // fragments are not supported
                        val head = DataInputStream(buf.inputStream(3, n - 3))
                        // A bad datagram is lost, and not the ones after it.
                        runCatching {
                            val host = readHost(head, head.readUnsignedByte())!!
                            val port = head.readUnsignedShort()
                            val to = names.getOrPut(host) { runCatching { resolve(host) }.getOrNull() } ?: return@runCatching
                            val left = head.available()
                            outer.send(DatagramPacket(buf, n - left, left, to, port))
                        }
                    }
                } catch (_: Exception) {
                }
                runCatching { control.close() }
            }
            Background.start("net-proxy-udp-back") {
                // Room for the header in front, so nothing has to be copied.
                val buf = ByteArray(MAX_DATAGRAM + HEAD)
                try {
                    while (true) {
                        val p = DatagramPacket(buf, HEAD, MAX_DATAGRAM)
                        try {
                            outer.receive(p)
                        } catch (_: PortUnreachableException) {
                            continue
                        }
                        val from = p.address.address
                        val start = HEAD - from.size - 6
                        byteArrayOf(0, 0, 0, if (from.size == 4) 1 else 4).copyInto(buf, start)
                        from.copyInto(buf, start + 4)
                        buf[HEAD - 2] = (p.port shr 8).toByte()
                        buf[HEAD - 1] = p.port.toByte()
                        local.send(DatagramPacket(buf, start, p.length + HEAD - start, app.get() ?: continue))
                    }
                } catch (_: Exception) {
                }
                runCatching { control.close() }
            }
            val a = loopback.address
            val port = local.localPort
            out.write(byteArrayOf(5, 0, 0, 1, a[0], a[1], a[2], a[3], (port shr 8).toByte(), port.toByte()))
            out.flush()
            while (input.read() >= 0) { /* nothing is sent on it */ }
        } finally {
            open -= local
            open -= outer
            local.close()
            outer.close()
        }
    }

    private companion object {
        const val CONNECT_MS = 10_000
        const val QUIET_S = 60L
        const val MAX_DATAGRAM = 16 * 1024
        /** The longest header, with an IPv6 address. */
        const val HEAD = 22
    }
}
