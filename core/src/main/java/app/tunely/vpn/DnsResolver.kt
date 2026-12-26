package app.tunely.vpn

import app.tunely.Host
import app.tunely.data.AppRoutes
import app.tunely.data.DnsRoute
import app.tunely.data.DnsSettings
import app.tunely.data.LogBus
import app.tunely.data.Net
import app.tunely.data.Store
import app.tunely.geo.AdBlock
import app.tunely.geo.GeoRules
import app.tunely.geo.OwnRules
import app.tunely.service.TunnelHub
import app.tunely.tunnel.Dialer
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.ArrayDeque
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * One DNS server from [DnsSettings.servers]. [parse] reads the forms the settings screen accepts:
 * `1.1.1.1`, `1.1.1.1:53`, `udp://1.1.1.1`, `tcp://1.1.1.1`, `https://host/dns-query`, `tls://host[:853]`.
 */
sealed class DnsUpstream(val host: String, val port: Int) {
    class Plain(host: String, port: Int, val tcpOnly: Boolean) : DnsUpstream(host, port)
    class Doh(host: String, port: Int, val path: String) : DnsUpstream(host, port)
    class Dot(host: String, port: Int) : DnsUpstream(host, port)

    val label: String
        get() = when (this) {
            is Plain -> (if (tcpOnly) "tcp://" else "") + hostPort(53)
            is Doh -> "https://" + hostPort(443) + path
            is Dot -> "tls://" + hostPort(853)
        }

    private fun hostPort(default: Int): String {
        val h = if (host.contains(':')) "[$host]" else host
        return if (port == default) h else "$h:$port"
    }

    companion object {
        /** Null if [spec] is not a DNS server Tunely can use. */
        fun parse(spec: String): DnsUpstream? {
            val s = spec.trim()
            if (s.isEmpty()) return null
            val scheme = s.substringBefore("://", "").lowercase()
            val rest = if (scheme.isEmpty()) s else s.substringAfter("://")
            return when (scheme) {
                "", "udp", "tcp" -> hostAndPort(rest, 53)?.let { (h, p) -> Plain(h, p, scheme == "tcp") }
                "tls" -> hostAndPort(rest.substringBefore('/'), 853)?.let { (h, p) -> Dot(h, p) }
                "https" -> {
                    val uri = runCatching { URI(s) }.getOrNull() ?: return null
                    val h = uri.host?.trim('[', ']')?.takeIf { it.isNotEmpty() } ?: return null
                    val p = if (uri.port in 1..65535) uri.port else 443
                    val path = (uri.rawPath?.ifEmpty { null } ?: "/dns-query") +
                        (uri.rawQuery?.let { "?$it" } ?: "")
                    Doh(h, p, path)
                }
                else -> null
            }
        }

        /** "host", "host:port", "[v6]:port" or a bare IPv6 address. */
        private fun hostAndPort(text: String, default: Int): Pair<String, Int>? {
            val t = text.trim().trimEnd('/')
            if (t.isEmpty() || t.any { it.isWhitespace() }) return null
            return when {
                t.startsWith("[") -> {
                    val h = t.substringAfter('[').substringBefore(']')
                    val p = t.substringAfter("]", "").removePrefix(":")
                    if (h.isEmpty()) null else h to (if (p.isEmpty()) default else p.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null)
                }
                t.count { it == ':' } > 1 -> t to default
                t.contains(':') -> {
                    val p = t.substringAfter(':').toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                    t.substringBefore(':') to p
                }
                else -> t to default
            }
        }
    }
}

/**
 * The global DNS server. While a connection runs as VPN and [DnsSettings.route] isn't
 * [DnsRoute.REMOTE], every DNS question from apps comes here (through [DnsFront]); it is asked of
 * the user's servers (plain, DoH or DoT) along the chosen route, and answers are cached for their TTL.
 */
object DnsResolver {
    const val TIMEOUT_MS = 5_000
    private const val MAX_CACHE = 4_000
    private const val IDLE_MS = 20_000L

    private class Cached(val answer: ByteArray, val expiresAt: Long)

    private val cache = object : LinkedHashMap<String, Cached>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Cached>?) = size > MAX_CACHE
    }

    /** Open DoH/DoT/TCP connections, kept for a while so each question doesn't pay for a new handshake. */
    private class Conn(val key: String, val socket: Socket) {
        val input = BufferedInputStream(socket.getInputStream())
        val output = BufferedOutputStream(socket.getOutputStream())
        var lastUsed = System.currentTimeMillis()
        fun close() = runCatching { socket.close() }
    }

    private val idle = HashMap<String, ArrayDeque<Conn>>()
    @Volatile private var lastWarnAt = 0L

    /** Thrown when the chosen route has nothing to go through (for example, nothing is running). */
    class NoRoute(message: String) : IOException(message)

    /**
     * Encrypted public servers, by IP so the server at the other end needn't resolve their names.
     * Port 53 is often hijacked on the way (it is in Iran); DoH and DoT can't be.
     */
    private val outsideServers = listOf("https://1.1.1.1/dns-query", "tls://8.8.8.8", "https://9.9.9.9/dns-query")
        .mapNotNull { DnsUpstream.parse(it) }

    /** An address of the site [name], as the DNS server [server] knows it, asked through the proxy on 127.0.0.1:[socksPort]. */
    fun lookupAt(server: String, name: String, socksPort: Int): String? {
        val s = DnsUpstream.parse(server) ?: return null
        return DnsWire.addresses(ask(s, DnsWire.query(name, DnsWire.TYPE_A, 0x5455), socksPort)).firstOrNull { ':' !in it }
    }

    /**
     * Looks up [name] through the SOCKS5 proxy on 127.0.0.1:[socksPort], asking public encrypted
     * DNS servers rather than the one the far end uses (which may lie, as Iranian resolvers do for
     * blocked names). Returns an IPv4 address (IPv6 only if there is none and IPv6 is on) and the
     * server that answered.
     */
    fun lookupThrough(name: String, socksPort: Int): Pair<String, String> {
        var last: Exception? = null
        for (s in outsideServers) {
            try {
                val types = if (Net.ipv6) listOf(DnsWire.TYPE_A, DnsWire.TYPE_AAAA) else listOf(DnsWire.TYPE_A)
                for (type in types) {
                    val answer = ask(s, DnsWire.query(name, type, 0x5454), socksPort)
                    if (DnsWire.rcode(answer) == DnsWire.RCODE_NXDOMAIN) throw IOException("$name does not exist")
                    val ip = DnsWire.addresses(answer).firstOrNull { (':' in it) == (type == DnsWire.TYPE_AAAA) }
                    if (ip != null) return ip to s.label
                }
                throw IOException("$name has no address")
            } catch (e: Exception) {
                last = e
            }
        }
        throw IOException(last?.message ?: last?.javaClass?.simpleName, last)
    }

    fun clearCache() {
        synchronized(cache) { cache.clear() }
        synchronized(idle) {
            idle.values.forEach { q -> q.forEach { it.close() } }
            idle.clear()
        }
    }

    val cacheSize: Int get() = synchronized(cache) { cache.size }

    /**
     * Answers [query] (a DNS message). Never throws: a failure becomes a SERVFAIL answer. [connected]: a
     * connection has the VPN. Without [ipv6], apps are told no IPv6 addresses.
     */
    fun answer(query: ByteArray, connected: Boolean = true, ipv6: Boolean = Net.ipv6): ByteArray = try {
        val name = DnsWire.questionName(query)
        if (AdBlock.on && name == AdBlock.CANARY) DnsWire.reply(query, DnsWire.RCODE_NXDOMAIN)
        else if (name != null && AdBlock.stops(name)) DnsWire.refusal(query)
        else (if (connected) fromPhone(query) ?: resolve(query, Store.effectiveDns(), useCache = true, ipv6).first else alone(query, ipv6)).also {
            GeoRules.learn(query, it)
            OwnRules.learn(query, it)
        }
    } catch (e: Exception) {
        val now = System.currentTimeMillis()
        if (now - lastWarnAt > 60_000) {
            lastWarnAt = now
            LogBus.w(null, "DNS: ${e.message ?: e.javaClass.simpleName}")
        }
        DnsWire.servfail(query)
    }

    /** The answer while no connection has the VPN: from the user's servers if they want that, else as if Tunely weren't there. */
    private fun alone(query: ByteArray, ipv6: Boolean): ByteArray {
        val dns = Store.vault.value.dns
        if (dns.alone) return fromPhone(query) ?: resolve(query, dns.copy(route = DnsRoute.DIRECT), useCache = true, ipv6).first
        return DnsWire.withId(Host.current.systemDns(query) ?: throw IOException("this system can't be asked"), DnsWire.id(query))
    }

    /**
     * The answer of the phone's own network, for a site that a rule sends direct. Many Iranian sites have
     * DNS servers that answer only inside Iran, or say something else outside. Null for all other
     * sites, and when there is no answer or a made-up one; then it is asked as the settings say.
     */
    private fun fromPhone(query: ByteArray): ByteArray? {
        val type = DnsWire.questionType(query)
        // On a Mac, the VPN takes Tunely's own questions as well.
        if (Net.outside > 0 || type != DnsWire.TYPE_A && !(type == DnsWire.TYPE_AAAA && Net.ipv6)) return null
        val name = DnsWire.questionName(query) ?: return null
        if ((OwnRules.now.ofName(name) ?: GeoRules.targetOf(name)) != AppRoutes.DIRECT) return null
        val found = runCatching { InetAddress.getAllByName(name) }.getOrNull() ?: return null
        // Blocked sites are given a private address in Iran.
        if (found.any { it.isSiteLocalAddress || it.isLoopbackAddress || it.isAnyLocalAddress }) return null
        val fit = found.map { it.address }.filter { (it.size == 4) == (type == DnsWire.TYPE_A) }.take(8)
        return if (fit.isEmpty()) null else DnsWire.answer(query, fit, 60)
    }

    /**
     * Asks the servers in [settings] in order until one answers. Returns the answer and the server
     * that gave it ("cache" when it came from the cache). Throws if none answered.
     */
    fun resolve(query: ByteArray, settings: DnsSettings, useCache: Boolean, ipv6: Boolean = Net.ipv6): Pair<ByteArray, String> {
        val id = DnsWire.id(query)
        // IPv6 off: no IPv6 addresses, so apps use IPv4 right away.
        if (!ipv6 && DnsWire.questionType(query) == DnsWire.TYPE_AAAA) return DnsWire.reply(query, DnsWire.RCODE_OK) to "IPv6 off"
        // What one way says need not be true on another: some networks make answers up.
        val key = DnsWire.questionKey(query)?.let { "${settings.route} $it" }
        if (useCache && settings.cache && key != null) {
            val hit = synchronized(cache) { cache[key] }
            if (hit != null && hit.expiresAt > System.currentTimeMillis()) return DnsWire.withId(hit.answer, id) to "cache"
        }
        val socksPort = socksPortFor(settings.route)
        val servers = settings.servers.mapNotNull { DnsUpstream.parse(it) }
        if (servers.isEmpty()) throw IOException("No DNS server is set. Add one under Settings → DNS server")
        var last: Exception? = null
        for (s in servers) {
            try {
                val answer = DnsWire.withId(ask(s, query, socksPort), id)
                if (settings.cache && key != null) store(key, answer)
                return answer to s.label
            } catch (e: Exception) {
                last = e
            }
        }
        throw IOException("${servers.last().label}: ${last?.message ?: last?.javaClass?.simpleName}", last)
    }

    private fun store(key: String, answer: ByteArray) {
        val rc = DnsWire.rcode(answer)
        if (rc != DnsWire.RCODE_OK && rc != DnsWire.RCODE_NXDOMAIN) return
        val ttl = (DnsWire.minTtl(answer) ?: 60L).coerceIn(10L, 3_600L)
        synchronized(cache) { cache[key] = Cached(answer, System.currentTimeMillis() + ttl * 1000) }
    }

    /**
     * The local SOCKS5 port that [route] goes through, or 0 for direct.
     * TUNNEL: the top of the running chain (the VPN connection). FIRST_HOP: the first connection.
     */
    fun socksPortFor(route: DnsRoute): Int {
        val chain = Store.chain
        val entry = when (route) {
            DnsRoute.DIRECT, DnsRoute.REMOTE -> return 0
            DnsRoute.TUNNEL -> chain.lastOrNull()
            DnsRoute.FIRST_HOP -> chain.firstOrNull()
        } ?: throw NoRoute("No connection is running, so DNS has no tunnel to go through")
        val port = TunnelHub.get(entry.id)?.proxyPort ?: 0
        if (port <= 0) throw NoRoute("${Store.profile(entry.id)?.displayName ?: "The connection"} has no proxy yet")
        return port
    }

    private fun ask(s: DnsUpstream, query: ByteArray, socksPort: Int): ByteArray = when (s) {
        is DnsUpstream.Plain ->
            if (s.tcpOnly || socksPort > 0) streamed(s, query, socksPort, tls = false)
            else udp(s, query).let { if (DnsWire.truncated(it)) streamed(s, query, 0, tls = false) else it }
        is DnsUpstream.Dot -> streamed(s, query, socksPort, tls = true)
        is DnsUpstream.Doh -> doh(s, query, socksPort)
    }

    private fun udp(s: DnsUpstream, query: ByteArray): ByteArray {
        if (Net.outside > 0) return Dialer(Net.outside).udp(s.host, s.port, TIMEOUT_MS).use { d ->
            val framed = ByteArray(d.headroom) + query
            d.timeoutMs = TIMEOUT_MS
            d.send(framed, d.headroom, query.size)
            val buf = ByteArray(4096)
            val deadline = System.currentTimeMillis() + TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                val at = d.receive(buf) ?: continue
                val answer = buf.copyOfRange(at.first, at.last + 1)
                if (answer.size >= 12 && DnsWire.id(answer) == DnsWire.id(query)) return@use answer
            }
            throw IOException("no answer")
        }
        DatagramSocket().use { sock ->
            sock.soTimeout = TIMEOUT_MS
            sock.connect(InetSocketAddress(Net.resolve(s.host), s.port))
            sock.send(DatagramPacket(query, query.size))
            val buf = ByteArray(4096)
            val deadline = System.currentTimeMillis() + TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                val p = DatagramPacket(buf, buf.size)
                sock.receive(p)
                if (p.length >= 12 && DnsWire.id(buf) == DnsWire.id(query)) return buf.copyOf(p.length)
            }
            throw IOException("no answer")
        }
    }

    /** DNS over TCP or TLS: each message has a 2-byte length in front (RFC 7766, RFC 7858). */
    private fun streamed(s: DnsUpstream, query: ByteArray, socksPort: Int, tls: Boolean): ByteArray =
        withConn(s, socksPort, tls) { c ->
            c.output.write(query.size shr 8)
            c.output.write(query.size and 0xFF)
            c.output.write(query)
            c.output.flush()
            val din = DataInputStream(c.input)
            val len = din.readUnsignedShort()
            ByteArray(len).also { din.readFully(it) } to true
        }

    /** DNS over HTTPS (RFC 8484), POST with HTTP/1.1 keep-alive. */
    private fun doh(s: DnsUpstream.Doh, query: ByteArray, socksPort: Int): ByteArray {
        val body = DnsWire.withId(query, 0) // id 0 is what DoH servers cache best
        return withConn(s, socksPort, tls = true) { c ->
            val hostHeader = (if (s.host.contains(':')) "[${s.host}]" else s.host) + if (s.port == 443) "" else ":${s.port}"
            val head = "POST ${s.path} HTTP/1.1\r\n" +
                "Host: $hostHeader\r\n" +
                "User-Agent: Tunely\r\n" +
                "Accept: application/dns-message\r\n" +
                "Content-Type: application/dns-message\r\n" +
                "Content-Length: ${body.size}\r\n\r\n"
            c.output.write(head.toByteArray(Charsets.US_ASCII))
            c.output.write(body)
            c.output.flush()
            val status = readLine(c.input) ?: throw IOException("connection closed")
            val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("not an HTTP answer")
            var length = -1
            var chunked = false
            var keep = !status.startsWith("HTTP/1.0")
            while (true) {
                val line = readLine(c.input) ?: throw IOException("connection closed")
                if (line.isEmpty()) break
                val name = line.substringBefore(':').trim().lowercase()
                val value = line.substringAfter(':', "").trim()
                when (name) {
                    "content-length" -> length = value.toIntOrNull() ?: -1
                    "transfer-encoding" -> chunked = value.contains("chunked", ignoreCase = true)
                    "connection" -> keep = !value.equals("close", ignoreCase = true)
                }
            }
            val data = when {
                chunked -> readChunked(c.input)
                length >= 0 -> ByteArray(length).also { DataInputStream(c.input).readFully(it) }
                else -> { keep = false; c.input.readBytes() }
            }
            if (code != 200) throw IOException("HTTP $code from ${s.host}")
            if (data.size < 12) throw IOException("empty answer from ${s.host}")
            data to keep
        }
    }

    /**
     * Runs [exchange] on a kept connection to [s], or a new one. A kept connection that fails is
     * dropped and the question is asked once more on a fresh one. [exchange] returns the result
     * and whether the connection can be kept.
     */
    private fun withConn(s: DnsUpstream, socksPort: Int, tls: Boolean, exchange: (Conn) -> Pair<ByteArray, Boolean>): ByteArray {
        val key = "${s.label}|$socksPort"
        val reused = take(key)
        if (reused != null) {
            try {
                return finish(reused, exchange(reused))
            } catch (_: IOException) {
                reused.close()
            }
        }
        val c = Conn(key, open(s.host, s.port, socksPort, tls))
        try {
            return finish(c, exchange(c))
        } catch (e: Exception) {
            c.close()
            throw e
        }
    }

    private fun finish(c: Conn, result: Pair<ByteArray, Boolean>): ByteArray {
        if (result.second) give(c) else c.close()
        return result.first
    }

    private fun take(key: String): Conn? = synchronized(idle) {
        val q = idle[key] ?: return null
        val now = System.currentTimeMillis()
        while (q.isNotEmpty()) {
            val c = q.pollLast()!!
            if (now - c.lastUsed < IDLE_MS && !c.socket.isClosed) return c
            c.close()
        }
        null
    }

    private fun give(c: Conn) = synchronized(idle) {
        c.lastUsed = System.currentTimeMillis()
        val q = idle.getOrPut(c.key) { ArrayDeque() }
        if (q.size >= 4) c.close() else q.addLast(c)
    }

    /** A TCP (optionally TLS) connection to [host]:[port], directly or through the SOCKS5 proxy on [socksPort]. */
    fun open(host: String, port: Int, socksPort: Int, tls: Boolean): Socket {
        val raw = if (socksPort > 0) Socks5Client.connect(socksPort, host, port, TIMEOUT_MS)
        else Net.connect(host, port, TIMEOUT_MS)
        raw.soTimeout = TIMEOUT_MS
        raw.tcpNoDelay = true
        if (!tls) return raw
        try {
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, port, true) as SSLSocket
            ssl.sslParameters = ssl.sslParameters.apply {
                // Check the certificate is for [host], as a browser would.
                endpointIdentificationAlgorithm = "HTTPS"
                if (!Socks5Client.isIpLiteral(host)) serverNames = listOf(SNIHostName(host))
            }
            ssl.soTimeout = TIMEOUT_MS
            ssl.startHandshake()
            return ssl
        } catch (e: Exception) {
            runCatching { raw.close() }
            throw e
        }
    }

    fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length > 8192) throw IOException("HTTP header too long")
            sb.append(b.toChar())
        }
    }

    fun readChunked(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val din = DataInputStream(input)
        while (true) {
            val size = readLine(input)?.substringBefore(';')?.trim()?.toIntOrNull(16) ?: throw IOException("bad chunk")
            if (size == 0) {
                while (!readLine(input).isNullOrEmpty()) { /* trailers */ }
                return out.toByteArray()
            }
            out.write(ByteArray(size).also { din.readFully(it) })
            readLine(input)
        }
    }
}

/** The client side of SOCKS5 CONNECT, for reaching a DNS server through a connection's proxy. */
object Socks5Client {
    /**
     * 127.0.0.1, where every proxy in Tunely listens. Not [InetAddress.getLoopbackAddress]: on
     * Android that is ::1, where nothing listens.
     */
    val LOCALHOST: InetAddress = InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1))

    private val ipv4 = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

    fun isIpLiteral(host: String): Boolean = ipv4.matches(host) || host.contains(':')

    fun connect(socksPort: Int, host: String, port: Int, timeoutMs: Int): Socket {
        val s = Socket()
        try {
            s.connect(InetSocketAddress(LOCALHOST, socksPort), timeoutMs)
            s.soTimeout = timeoutMs
            val out = s.getOutputStream()
            val din = DataInputStream(s.getInputStream())
            out.write(byteArrayOf(5, 1, 0))
            out.flush()
            if (din.readUnsignedByte() != 5 || din.readUnsignedByte() != 0) throw IOException("the proxy wants a login")
            val req = ByteArrayOutputStream()
            req.write(byteArrayOf(5, 1, 0))
            when {
                ipv4.matches(host) -> { req.write(1); req.write(InetAddress.getByName(host).address) }
                host.contains(':') -> { req.write(4); req.write(InetAddress.getByName(host).address) }
                else -> {
                    val b = host.toByteArray(Charsets.US_ASCII)
                    req.write(3); req.write(b.size); req.write(b)
                }
            }
            req.write(port shr 8); req.write(port and 0xFF)
            out.write(req.toByteArray())
            out.flush()
            din.readUnsignedByte()
            val rep = din.readUnsignedByte()
            din.readUnsignedByte()
            val skip = when (din.readUnsignedByte()) {
                1 -> 4
                4 -> 16
                3 -> din.readUnsignedByte()
                else -> throw IOException("bad proxy reply")
            }
            din.readFully(ByteArray(skip + 2))
            if (rep != 0) throw IOException("the tunnel could not reach $host:$port (SOCKS error $rep)")
            return s
        } catch (e: Exception) {
            runCatching { s.close() }
            throw e
        }
    }
}
