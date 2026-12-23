package app.tunely.vpn

import app.tunely.data.DnsRoute
import app.tunely.data.Net
import app.tunely.data.Store
import app.tunely.geo.IranRules
import app.tunely.service.TunnelHub
import app.tunely.service.TunnelStatus
import app.tunely.ssh.Socks5
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * A SOCKS5 proxy on 127.0.0.1 that sits between the VPN engine and the connection's own proxy on
 * [upstreamPort], used when the global DNS server is on. DNS (anything to port 53, UDP or TCP) is
 * answered by [DnsResolver]; everything else is passed to the upstream proxy unchanged.
 *
 * UDP: hev asks for UDP ASSOCIATE; its datagrams come to a relay socket here. DNS ones are answered
 * here, the rest go to the upstream proxy's own UDP relay (Xray has one; Tunely's SSH proxy doesn't,
 * so with SSH other UDP is dropped, as it is without this front).
 *
 * With [route], each connection can go to a different upstream proxy (on Android, AppRouter picks it). What goes to
 * a Keyhan connection is passed on as it is, DNS included ([keyhanAt]).
 */
class DnsFront(
    private val upstreamPort: Int,
    /** Picks the proxy for the client on a given port when apps have connections of their own; 0 refuses it. */
    private val route: ((clientPort: Int) -> Int)? = null,
) {
    /** 127.0.0.1: hev and the proxies behind us use IPv4 loopback. */
    private val loopback: InetAddress = Socks5Client.LOCALHOST
    private val server = ServerSocket(0, 128, loopback)
    @Volatile private var running = true
    private val dnsPool = Executors.newCachedThreadPool { r -> Thread(r, "dns-answer").apply { isDaemon = true } }

    val port: Int get() = server.localPort

    private companion object {
        val STAND_IN_DNS: ByteArray = InetAddress.getByName(VpnConfig.DNS_V4).address

        /**
         * The Keyhan connection behind the proxy on [port], or null if it is another kind. Keyhan
         * leads to a company network: everything its apps ask for goes there, with its own DNS, and
         * none of it takes the shortcuts for Iran, the local network or Tunely's DNS server.
         */
        fun keyhanAt(port: Int): TunnelStatus? =
            Store.keyhan?.let { TunnelHub.get(it.id) }?.takeIf { port > 0 && it.proxyPort == port }
    }

    fun start(): DnsFront {
        thread(name = "dns-front", isDaemon = true) {
            while (running) {
                val client = try { server.accept() } catch (_: IOException) { break }
                thread(isDaemon = true, name = "dns-front-conn") { handle(client) }
            }
        }
        return this
    }

    fun close() {
        running = false
        runCatching { server.close() }
        dnsPool.shutdownNow()
    }

    private class Request(val cmd: Int, val raw: ByteArray, val port: Int, val ipv6: Boolean, val host: String)

    /** DNS is answered here (not by the far end) only when a DNS route of our own is chosen. */
    private val ownDns: Boolean get() = Store.effectiveDns().route != DnsRoute.REMOTE

    /** Iran goes straight out of the phone. */
    private val bypass: Boolean get() = IranRules.enabled

    /** Private addresses go to the local network; they only come here while Keyhan uses the VPN. */
    private fun isLocal(host: String): Boolean =
        Store.vault.value.bypassLan && Socks5Client.isIpLiteral(host) && !Net.isIpv6Literal(host) &&
            VpnConfig.isPrivate(InetAddress.getByName(host).address)

    /** [req] with the VPN's stand-in DNS server replaced by Keyhan's own. */
    private fun toKeyhanDns(req: Request, dns: String): Request {
        val a = InetAddress.getByName(dns).address
        return Request(req.cmd, byteArrayOf(5, 1, 0, 1) + a + byteArrayOf(0, 53), 53, false, dns)
    }

    /** Connects to the target from the phone itself (Tunely is outside the VPN) and joins the streams. */
    private fun direct(client: Socket, req: Request, out: OutputStream) {
        val s = Socket()
        try {
            s.connect(InetSocketAddress(Net.resolve(req.host), req.port), 10_000)
            s.tcpNoDelay = true
        } catch (e: Exception) {
            runCatching { Socks5.reply(out, 5) }
            runCatching { s.close(); client.close() }
            return
        }
        Socks5.replySuccess(out)
        thread(isDaemon = true, name = "dns-front-direct") {
            Socks5.pump(s.getInputStream(), out)
            runCatching { client.shutdownOutput() }
            runCatching { s.close(); client.close() }
        }
        Socks5.pump(client.getInputStream(), s.getOutputStream())
        runCatching { s.shutdownOutput() }
    }

    private fun handle(client: Socket) {
        try {
            client.tcpNoDelay = true
            val input = DataInputStream(client.getInputStream())
            val out = client.getOutputStream()
            // Greeting: we only offer "no login", like the proxies behind us.
            if (input.readUnsignedByte() != 5) return client.close()
            input.readFully(ByteArray(input.readUnsignedByte()))
            out.write(byteArrayOf(5, 0))
            out.flush()
            val req = readRequest(input) ?: return client.close()
            val up = route?.invoke(client.port) ?: upstreamPort
            val keyhan = keyhanAt(up)
            when {
                req.cmd == 1 && req.ipv6 && !Net.ipv6 -> {
                    // IPv6 is off: refuse at once, so the app falls back to IPv4.
                    Socks5.reply(out, 2)
                    client.close()
                }
                req.cmd == 1 && keyhan != null -> {
                    val dns = keyhan.dns.firstOrNull()
                    when {
                        req.port != 53 || req.host != VpnConfig.DNS_V4 -> passThrough(client, req, up)
                        dns != null -> passThrough(client, toKeyhanDns(req, dns), up)
                        else -> tcpDns(client, input, out)
                    }
                }
                req.cmd == 1 && req.port == 53 && ownDns -> tcpDns(client, input, out)
                req.cmd == 1 && ((up != 0 && isLocal(req.host)) || bypass && IranRules.matchesHost(req.host)) -> direct(client, req, out)
                req.cmd == 1 -> passThrough(client, req, up)
                req.cmd == 3 -> if (up == 0) refuse(client, out) else UdpRelay(client, input, out, up, keyhan).run()
                else -> {
                    Socks5.reply(out, 7)
                    client.close()
                }
            }
        } catch (_: Exception) {
            runCatching { client.close() }
        }
    }

    private fun refuse(client: Socket, out: OutputStream) {
        runCatching { Socks5.reply(out, 1) }
        runCatching { client.close() }
    }

    private fun readRequest(input: DataInputStream): Request? {
        val buf = ByteArrayOutputStream()
        val head = ByteArray(4).also { input.readFully(it) }
        if (head[0].toInt() != 5) return null
        buf.write(head)
        val addrLen = when (head[3].toInt()) {
            1 -> 4
            4 -> 16
            3 -> input.readUnsignedByte().also { buf.write(it) }
            else -> return null
        }
        val rest = ByteArray(addrLen + 2).also { input.readFully(it) }
        buf.write(rest)
        val port = ((rest[addrLen].toInt() and 0xFF) shl 8) or (rest[addrLen + 1].toInt() and 0xFF)
        val host = when (head[3].toInt()) {
            3 -> String(rest, 0, addrLen, Charsets.US_ASCII)
            else -> InetAddress.getByAddress(rest.copyOf(addrLen)).hostAddress ?: ""
        }
        return Request(head[1].toInt(), buf.toByteArray(), port, head[3].toInt() == 4, host)
    }

    /** DNS over TCP to any address: length-prefixed messages, answered here. */
    private fun tcpDns(client: Socket, input: DataInputStream, out: OutputStream) {
        Socks5.replySuccess(out)
        try {
            while (true) {
                val len = input.readUnsignedShort()
                val q = ByteArray(len).also { input.readFully(it) }
                val a = DnsResolver.answer(q)
                synchronized(out) {
                    out.write(byteArrayOf((a.size shr 8).toByte(), a.size.toByte()))
                    out.write(a)
                    out.flush()
                }
            }
        } catch (_: IOException) {
        } finally {
            runCatching { client.close() }
        }
    }

    /** Opens the same request on the upstream proxy and joins the two streams; its reply goes to the client. */
    private fun passThrough(client: Socket, req: Request, upstreamPort: Int) {
        if (upstreamPort == 0) return refuse(client, client.getOutputStream())
        val up = Socket()
        try {
            up.connect(InetSocketAddress(loopback, upstreamPort), 5_000)
            up.tcpNoDelay = true
            val uin = DataInputStream(up.getInputStream())
            val uout = up.getOutputStream()
            uout.write(byteArrayOf(5, 1, 0))
            uout.flush()
            if (uin.readUnsignedByte() != 5 || uin.readUnsignedByte() != 0) throw IOException("upstream refused")
            uout.write(req.raw)
            uout.flush()
        } catch (e: Exception) {
            runCatching { Socks5.reply(client.getOutputStream(), 1) }
            runCatching { up.close() }
            runCatching { client.close() }
            return
        }
        val cin = client.getInputStream()
        val cout = client.getOutputStream()
        thread(isDaemon = true, name = "dns-front-up") {
            Socks5.pump(up.getInputStream(), cout)
            runCatching { client.shutdownOutput() }
            runCatching { up.close(); client.close() }
        }
        Socks5.pump(cin, up.getOutputStream())
        runCatching { up.shutdownOutput() }
    }

    /** One UDP ASSOCIATE: lives as long as hev keeps its TCP control connection open. */
    private inner class UdpRelay(
        private val control: Socket,
        private val input: InputStream,
        private val out: OutputStream,
        private val upstreamPort: Int,
        private val keyhan: TunnelStatus?,
    ) {
        private val local = DatagramSocket(InetSocketAddress(loopback, 0))
        @Volatile private var clientAddr: SocketAddress? = null
        private var upControl: Socket? = null
        private var upUdp: DatagramSocket? = null
        private var upRelay: SocketAddress? = null
        private var upFailed = false
        @Volatile private var closed = false
        /** Keyhan's DNS server, which answers what apps send to the VPN's stand-in one. */
        private val keyhanDns: ByteArray? = keyhan?.dns?.firstOrNull()?.let { InetAddress.getByName(it).address }

        fun run() {
            val p = local.localPort
            val a = loopback.address
            out.write(byteArrayOf(5, 0, 0, 1, a[0], a[1], a[2], a[3], (p shr 8).toByte(), p.toByte()))
            out.flush()
            thread(isDaemon = true, name = "dns-front-udp") { readClient() }
            try {
                // The association ends when hev closes the control connection.
                while (input.read() >= 0) { /* nothing is sent on it */ }
            } catch (_: IOException) {
            }
            close()
        }

        private fun readClient() {
            val buf = ByteArray(65_535)
            try {
                while (!closed) {
                    val pkt = DatagramPacket(buf, buf.size)
                    local.receive(pkt)
                    if (clientAddr == null) clientAddr = pkt.socketAddress
                    val n = pkt.length
                    if (n < 10 || buf[2].toInt() != 0) continue // fragments are not supported
                    val headerLen = when (buf[3].toInt()) {
                        1 -> 10
                        4 -> if (Net.ipv6) 22 else continue // IPv6 off: dropped
                        3 -> 7 + (buf[4].toInt() and 0xFF)
                        else -> continue
                    }
                    if (n <= headerLen) continue
                    val dstPort = ((buf[headerLen - 2].toInt() and 0xFF) shl 8) or (buf[headerLen - 1].toInt() and 0xFF)
                    val target = if (keyhan == null) directTarget(buf, headerLen, dstPort) else null
                    val toStandIn = dstPort == 53 && buf[3].toInt() == 1 && buf.copyOfRange(4, 8).contentEquals(STAND_IN_DNS)
                    if (keyhanDns != null && toStandIn) {
                        keyhanDns.copyInto(buf, 4)
                        forward(buf.copyOf(n))
                    } else if (dstPort == 53 && (if (keyhan != null) toStandIn else ownDns)) {
                        val header = buf.copyOfRange(0, headerLen)
                        val query = buf.copyOfRange(headerLen, n)
                        val to = pkt.socketAddress
                        dnsPool.execute {
                            val answer = DnsResolver.answer(query)
                            if (answer.isNotEmpty()) send(header + answer, to)
                        }
                    } else if (target != null) {
                        sendDirect(target, buf.copyOfRange(headerLen, n))
                    } else {
                        forward(buf.copyOf(n))
                    }
                }
            } catch (_: Exception) {
            }
            close()
        }

        /** Where to send this datagram directly, when it is for Iran; null to send it through the chain. */
        private fun directTarget(buf: ByteArray, headerLen: Int, port: Int): InetSocketAddress? {
            return when (buf[3].toInt()) {
                1 -> {
                    val ip = buf.copyOfRange(4, 8)
                    val local = VpnConfig.isPrivate(ip) && Store.vault.value.bypassLan
                    if (local || bypass && IranRules.matchesIp(ip)) InetSocketAddress(InetAddress.getByAddress(ip), port) else null
                }
                3 -> {
                    val name = String(buf, 5, buf[4].toInt() and 0xFF, Charsets.US_ASCII)
                    if (bypass && IranRules.matchesDomain(name)) runCatching { InetSocketAddress(Net.resolve(name), port) }.getOrNull() else null
                }
                else -> null
            }
        }

        private var directUdp: DatagramSocket? = null

        /** Sends [payload] from the phone itself; answers come back to the client with their source in the header. */
        @Synchronized
        private fun sendDirect(to: InetSocketAddress, payload: ByteArray) {
            if (closed) return
            val sock = directUdp ?: DatagramSocket().also { s ->
                directUdp = s
                thread(isDaemon = true, name = "dns-front-udp-direct") {
                    val buf = ByteArray(65_535)
                    try {
                        while (!closed) {
                            val pkt = DatagramPacket(buf, buf.size)
                            s.receive(pkt)
                            val from = pkt.address.address
                            if (from.size != 4) continue
                            val c = clientAddr ?: continue
                            val p = pkt.port
                            val head = byteArrayOf(0, 0, 0, 1, from[0], from[1], from[2], from[3], (p shr 8).toByte(), p.toByte())
                            send(head + buf.copyOf(pkt.length), c)
                        }
                    } catch (_: Exception) {
                    }
                }
            }
            runCatching { sock.send(DatagramPacket(payload, payload.size, to)) }
        }

        private fun send(data: ByteArray, to: SocketAddress) {
            runCatching { local.send(DatagramPacket(data, data.size, to)) }
        }

        /** Sends a datagram, header and all, to the upstream proxy's UDP relay; sets that up the first time. */
        @Synchronized
        private fun forward(data: ByteArray) {
            if (upFailed || closed) return
            if (upUdp == null) {
                try {
                    openUpstream()
                } catch (_: Exception) {
                    upFailed = true
                    return
                }
            }
            runCatching { upUdp?.send(DatagramPacket(data, data.size, upRelay)) }
        }

        private fun openUpstream() {
            val s = Socket()
            s.connect(InetSocketAddress(loopback, upstreamPort), 5_000)
            s.soTimeout = 5_000
            val din = DataInputStream(s.getInputStream())
            val o = s.getOutputStream()
            o.write(byteArrayOf(5, 1, 0))
            o.flush()
            if (din.readUnsignedByte() != 5 || din.readUnsignedByte() != 0) { s.close(); throw IOException("refused") }
            o.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
            o.flush()
            din.readUnsignedByte()
            val rep = din.readUnsignedByte()
            din.readUnsignedByte()
            val addr = when (din.readUnsignedByte()) {
                1 -> ByteArray(4).also { din.readFully(it) }
                4 -> ByteArray(16).also { din.readFully(it) }
                else -> { s.close(); throw IOException("bad reply") }
            }
            val port = din.readUnsignedShort()
            if (rep != 0) { s.close(); throw IOException("UDP refused") }
            val host = InetAddress.getByAddress(addr).let { if (it.isAnyLocalAddress) loopback else it }
            s.soTimeout = 0
            val udp = DatagramSocket(InetSocketAddress(loopback, 0))
            upControl = s
            upUdp = udp
            upRelay = InetSocketAddress(host, port)
            thread(isDaemon = true, name = "dns-front-udp-up") {
                val buf = ByteArray(65_535)
                try {
                    while (!closed) {
                        val pkt = DatagramPacket(buf, buf.size)
                        udp.receive(pkt)
                        val to = clientAddr ?: continue
                        // The app asked the stand-in DNS server, so that is who has to answer.
                        if (keyhanDns != null && pkt.length > 10 && buf[3].toInt() == 1 && buf[8].toInt() == 0 && buf[9].toInt() == 53 &&
                            buf.copyOfRange(4, 8).contentEquals(keyhanDns)
                        ) STAND_IN_DNS.copyInto(buf, 4)
                        send(buf.copyOf(pkt.length), to)
                    }
                } catch (_: Exception) {
                }
            }
            thread(isDaemon = true, name = "dns-front-udp-ctl") {
                try {
                    while (s.getInputStream().read() >= 0) { /* upstream holds the association */ }
                } catch (_: IOException) {
                }
                close()
            }
        }

        fun close() {
            if (closed) return
            closed = true
            runCatching { local.close() }
            runCatching { upUdp?.close() }
            runCatching { directUdp?.close() }
            runCatching { upControl?.close() }
            runCatching { control.close() }
        }
    }
}
