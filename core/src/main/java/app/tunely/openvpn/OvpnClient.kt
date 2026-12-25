package app.tunely.openvpn

import app.tunely.tunnel.BadPacketException
import app.tunely.tunnel.ReplayWindow
import app.tunely.tunnel.getInt
import app.tunely.tunnel.putInt
import app.tunely.tunnel.Dialer
import app.tunely.tunnel.FramedTcpTransport
import app.tunely.tunnel.PacketClient
import app.tunely.tunnel.PacketPipe
import app.tunely.tunnel.PacketTransport
import app.tunely.tunnel.TunnelAddress
import app.tunely.tunnel.UdpTransport
import app.tunely.tunnel.VpnConfigException
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.util.TreeMap
import kotlin.concurrent.thread

/**
 * An OpenVPN client (TLS mode, "tun"), written against the protocol as OpenVPN 2.4 to 2.6 speak it.
 *
 * Two channels share one connection. The control channel is TLS cut into numbered packets that are
 * repeated until acknowledged; the sign-in, the settings the server pushes and fresh keys go
 * through it. The data channel carries IP packets sealed with those keys.
 */
class OvpnClient(
    private val config: OvpnConfig,
    private val username: String,
    private val password: String,
    passphrase: String,
    private val dialer: Dialer,
    /** False when the connection below carries TCP only. */
    private val udpWorks: Boolean = true,
    private val log: (String) -> Unit = {},
) : PacketClient {
    /** Made on first use: a damaged certificate or a missing password is a sign-in problem like others. */
    private val tls by lazy { OvpnTls(config, passphrase) }
    @Volatile private var session: Session? = null
    @Volatile private var closed = false

    override fun connect(): TunnelAddress {
        if (config.needsLogin && username.isEmpty()) throw VpnConfigException("This server needs a username and password")
        val usable = config.remotes.filter { it.tcp || udpWorks }
        if (usable.isEmpty()) throw VpnConfigException("This file uses UDP, which can't go through SSH. Put a V2Ray connection below it instead, or use a file with \"proto tcp\"")
        var problem: Exception? = null
        for (remote in if (config.randomOrder) usable.shuffled() else usable) {
            if (closed) throw IOException("Closed")
            log("Trying ${remote.host}:${remote.port} over ${if (remote.tcp) "TCP" else "UDP"}")
            val s = try {
                Session(remote)
            } catch (e: Exception) {
                if (e is VpnConfigException) throw e
                log("${remote.host}:${remote.port}: ${e.message ?: e.javaClass.simpleName}")
                problem = e
                continue
            }
            session = s
            if (closed) s.close()
            try {
                return s.connect()
            } catch (e: Exception) {
                s.close()
                if (e is VpnConfigException || e is InterruptedException) throw e
                log("${remote.host}:${remote.port}: ${e.message ?: e.javaClass.simpleName}")
                problem = e
            }
        }
        throw problem ?: IOException("No server answered")
    }

    override fun start(pipe: PacketPipe) = session!!.carry(pipe)
    override fun isAlive(): Boolean = session?.alive == true
    override val problem: String? get() = session?.failure?.message
    override val ended: Boolean get() = session?.failure is VpnConfigException

    override fun close() {
        closed = true
        session?.close()
    }

    /** One connection to one server. */
    private inner class Session(private val remote: OvpnRemote) {
        private val transport: PacketTransport =
            if (remote.tcp) FramedTcpTransport(dialer.tcp(remote.host, remote.port, DIAL_TIMEOUT_MS))
            else UdpTransport(dialer.udp(remote.host, remote.port, DIAL_TIMEOUT_MS))

        /** Guards everything about the control channel. Notified when something waits for the timer. */
        private val lock = Object()
        private val wrap = ControlWrap.of(config)
        private val ourId = ByteArray(8).also(random::nextBytes)
        private var serverId: ByteArray? = null
        private var repeatClientKey = false
        private var key = KeyState(0)
        private var oldKey: KeyState? = null

        /** What the server pushed, once complete. */
        private var settings: Settings? = null
        private val pushed = mutableListOf<String>()
        private var token = ""

        @Volatile var failure: Exception? = null
            private set
        @Volatile private var closing = false
        val alive: Boolean get() = failure == null && !closing

        private val threads = mutableListOf<Thread>()

        fun connect(): TunnelAddress {
            synchronized(lock) {
                key.send(if (wrap.trailer != null) HARD_RESET_CLIENT_V3 else HARD_RESET_CLIENT_V2, ByteArray(0))
            }
            launch("receive") { receiveLoop() }
            launch("timer") { timerLoop() }
            synchronized(lock) {
                while (settings == null) {
                    failure?.let { throw it }
                    if (closing) throw IOException("Closed")
                    lock.wait(1000)
                }
                return settings!!.address
            }
        }

        private fun launch(name: String, body: () -> Unit) {
            synchronized(threads) {
                if (closing) return
                threads += thread(isDaemon = true, name = "openvpn-$name") {
                    try {
                        body()
                    } catch (e: Exception) {
                        fail(e)
                    }
                }
            }
        }

        private fun fail(e: Exception) {
            synchronized(lock) {
                if (failure == null && !closing) failure = readable(e)
                lock.notifyAll()
            }
            transport.close()
        }

        private fun readable(e: Exception): Exception {
            if (e is VpnConfigException) return e
            var t: Throwable? = e
            while (t != null) {
                // Ours say what is wrong; the platform's name the check that failed.
                if (t is CertificateException) return VpnConfigException("The server's certificate was not accepted: ${t.message}")
                t = t.cause
            }
            if (e is javax.net.ssl.SSLException) return IOException("TLS with the server failed: ${e.message}", e)
            if (e is java.net.PortUnreachableException) return IOException("Nothing answers on UDP port ${remote.port} of the server", e)
            if (e is java.io.EOFException || e is java.net.SocketException) return IOException("The server closed the connection", e)
            return e
        }

        fun close() {
            val waitFor = synchronized(lock) {
                if (!closing) {
                    closing = true
                    lock.notifyAll()
                    // Tells the server at once; over UDP it would keep us signed in until a timeout.
                    if (!remote.tcp && failure == null && sending != null) runCatching { sendSmall(EXIT) }
                }
                synchronized(threads) { threads.toList() }
            }
            transport.close()
            waitFor.forEach { if (it !== Thread.currentThread()) runCatching { it.join(3000) } }
        }

        // ---- Control packets ----

        private inner class Outgoing(val op: Int, val payload: ByteArray) {
            var sentAt = 0L
            var tries = 0
        }

        /** One key's life: resets are exchanged, TLS starts, both sides send random bytes, the key is made. */
        private inner class KeyState(val id: Int) {
            private var nextSend = 0
            private val unacked = TreeMap<Int, Outgoing>()
            private val queue = ArrayDeque<Outgoing>()
            private var nextReceive = 0
            private val early = HashMap<Int, ByteArray>()
            private val acks = ArrayDeque<Int>()
            val began = now()
            private val secrets = ByteArray(48 + 32 + 32).also(random::nextBytes)
            private var tlsStarted = false
            private var secretsSent = false
            private var keys: Array<DirectionKeys>? = null
            private val text = ByteArrayOutputStream()
            var askedAt = 0L
            val made: Boolean get() = keys != null

            private val pump = TlsPump(tls.engine(), { data ->
                for (at in data.indices step CHUNK) queue += Outgoing(CONTROL, data.copyOfRange(at, minOf(at + CHUNK, data.size)))
            }, ::message)

            fun send(op: Int, payload: ByteArray) {
                queue += Outgoing(op, payload)
                flush()
            }

            /** Sends what the window allows, repeats what is due, and acknowledges what came. */
            fun flush() {
                while (queue.isNotEmpty() && (unacked.isEmpty() || nextSend < unacked.firstKey() + WINDOW)) {
                    unacked[nextSend++] = queue.removeFirst()
                }
                val t = now()
                for ((n, p) in unacked) {
                    if (p.tries > 0 && t - p.sentAt < repeatAfter(p.tries)) continue
                    p.sentAt = t
                    p.tries++
                    transmit(p.op, n, p.payload)
                }
                while (acks.isNotEmpty()) transmit(ACK, null, ByteArray(0))
            }

            fun wantsTimer(): Boolean = unacked.isNotEmpty()

            private fun repeatAfter(tries: Int): Long = minOf(1000L shl (tries - 1).coerceAtMost(3), 8000L)

            private fun transmit(op: Int, number: Int?, payload: ByteArray) {
                // The server's session id must be known to acknowledge anything.
                val sid = serverId
                val confirmed = if (sid == null) emptyList() else List(minOf(acks.size, 4)) { acks.removeFirst() }
                val again = number == 1 && id == 0 && repeatClientKey && op == CONTROL
                val out = ByteArrayOutputStream(payload.size + 64)
                val d = DataOutputStream(out)
                d.writeByte((if (again) CONTROL_WKC else op) shl 3 or id)
                d.write(ourId)
                d.writeByte(confirmed.size)
                confirmed.forEach(d::writeInt)
                if (confirmed.isNotEmpty()) d.write(sid!!)
                if (number != null) d.writeInt(number)
                d.write(payload)
                var packet = wrap.seal(out.toByteArray())
                if (again || op == HARD_RESET_CLIENT_V3) packet += wrap.trailer!!
                val buf = ByteArray(transport.headroom + packet.size)
                packet.copyInto(buf, transport.headroom)
                transport.send(buf, transport.headroom, packet.size)
            }

            /** A packet for this key: [acked] numbers the server has, and maybe a numbered [payload]. */
            fun received(acked: List<Int>, number: Int?, payload: ByteArray) {
                acked.forEach { unacked.remove(it) }
                if (number != null) {
                    val ahead = number - nextReceive
                    if (ahead < 0) acks += number // a repeat: our answer was lost
                    if (ahead in 0 until RECEIVE_WINDOW) {
                        acks += number
                        early[number] = payload
                        while (true) {
                            val next = early.remove(nextReceive) ?: break
                            if (nextReceive++ == 0) reset(next) else pump.received(next)
                        }
                    }
                }
                advance()
                flush()
            }

            /** The server's reset, always its packet 0. */
            private fun reset(extra: ByteArray) {
                // Settings as type (2), length (2), value. The server may want the client key again.
                var i = 0
                while (i + 4 <= extra.size) {
                    val type = extra[i].toInt() and 0xFF shl 8 or (extra[i + 1].toInt() and 0xFF)
                    val n = extra[i + 2].toInt() and 0xFF shl 8 or (extra[i + 3].toInt() and 0xFF)
                    if (type == 1 && n == 2 && i + 6 <= extra.size && extra[i + 5].toInt() and 1 == 1) repeatClientKey = wrap.trailer != null
                    i += 4 + n
                }
                tlsStarted = true
                pump.start()
            }

            private fun advance() {
                if (tlsStarted && pump.ready && !secretsSent) {
                    secretsSent = true
                    pump.write(secretsMessage())
                }
            }

            private fun secretsMessage(): ByteArray {
                val out = ByteArrayOutputStream()
                val d = DataOutputStream(out)
                fun string(s: String) {
                    val b = s.toByteArray()
                    d.writeShort(b.size + 1)
                    d.write(b)
                    d.writeByte(0)
                }
                d.writeInt(0)
                d.writeByte(2) // the key method
                d.write(secrets)
                string(options())
                if (config.needsLogin) {
                    string(username)
                    string(token.ifEmpty { password })
                } else {
                    d.writeShort(0)
                    d.writeShort(0)
                }
                string(
                    listOf(
                        "IV_VER=2.6.0", "IV_PLAT=android", "IV_GUI_VER=Tunely", "IV_PROTO=6", "IV_NCP=2",
                        "IV_CIPHERS=${config.dataCiphers.joinToString(":")}", "IV_LZO_STUB=1", "IV_COMP_STUB=1", "IV_COMP_STUBv2=1",
                        "IV_TCPNL=1", "IV_MTU=1500",
                    ).joinToString("\n", postfix = "\n"),
                )
                return out.toByteArray()
            }

            /** Our settings in short, which servers compare with theirs. A difference is only a warning. */
            private fun options(): String {
                val c = config.fallbackCipher
                val bits = Regex("\\d{3}").find(c)?.value ?: if (c == "CHACHA20-POLY1305") "256" else "128"
                val proto = if (remote.tcp) "TCPv4_CLIENT" else "UDPv4"
                val lzo = if (config.compression == OvpnConfig.Compression.LZO) ",comp-lzo" else ""
                val auth = if (c.endsWith("GCM") || c.endsWith("POLY1305")) "[null-digest]" else config.auth
                val direction = if (config.wrap == OvpnConfig.Wrap.TLS_AUTH && config.keyDirection >= 0) ",keydir ${config.keyDirection}" else ""
                val tlsAuth = if (config.wrap == OvpnConfig.Wrap.TLS_AUTH) ",tls-auth" else ""
                return "V4,dev-type tun,link-mtu 1500,tun-mtu ${config.mtu},proto $proto$lzo$direction,cipher $c,auth $auth,keysize $bits$tlsAuth,key-method 2,tls-client"
            }

            /** One message inside TLS: the server's random bytes first, then text. */
            private fun message(data: ByteArray) {
                if (keys == null) {
                    if (data.size < 5 + 64 || data.getInt(0) != 0 || data[4].toInt() and 15 != 2) throw IOException("The server answered with something that isn't OpenVPN")
                    makeKeys(data.copyOfRange(5, 37), data.copyOfRange(37, 69))
                    return
                }
                for (b in data) {
                    if (b.toInt() != 0) {
                        text.write(b.toInt())
                        if (text.size() > MAX_TEXT) throw IOException("The server's settings are too long")
                    } else if (text.size() > 0) {
                        val line = text.toString("UTF-8")
                        text.reset()
                        command(line)
                    }
                }
            }

            private fun makeKeys(random1: ByteArray, random2: ByteArray) {
                val ours1 = secrets.copyOfRange(48, 80)
                val ours2 = secrets.copyOfRange(80, 112)
                val master = prf(secrets.copyOf(48), "OpenVPN master secret", ours1 + random1, 48)
                val all = prf(master, "OpenVPN key expansion", ours2 + random2 + ourId + serverId!!, 256)
                secrets.fill(0)
                keys = Array(2) { n -> DirectionKeys(all.copyOfRange(n * 128, n * 128 + 64), all.copyOfRange(n * 128 + 64, n * 128 + 128)) }
                settings?.let { use(it) }
                if (settings == null) ask()
            }

            /** Asks for the settings; again every few seconds, because the sign-in may take a while. */
            fun ask() {
                askedAt = now()
                pump.write("PUSH_REQUEST\u0000".toByteArray())
            }

            /** Starts using this key for data. */
            fun use(s: Settings) {
                val k = keys ?: return
                val digest = Digest.of(config.auth) ?: Digest.SHA1
                receiving[id] = DataKey(id, DataCipher.create(s.cipher, digest, k[1]))
                sending = DataKey(id, DataCipher.create(s.cipher, digest, k[0]))
            }

            fun end() = pump.close()
        }

        private fun control(packet: ByteArray) {
            val op = packet[0].toInt() and 0xFF shr 3
            val id = packet[0].toInt() and 7
            val plain = wrap.open(packet)
            val sid = plain.copyOfRange(1, 9)
            val d = DataInputStream(plain.inputStream(9, plain.size - 9))
            val acked = List(d.readUnsignedByte()) { d.readInt() }
            if (acked.isNotEmpty() && !ByteArray(8).also(d::readFully).contentEquals(ourId)) return
            val number = if (op == ACK) null else d.readInt()
            val payload = if (op == ACK) ByteArray(0) else d.readBytes()

            synchronized(lock) {
                if (serverId == null) {
                    if (op != HARD_RESET_SERVER_V2 || number != 0) return
                    serverId = sid
                }
                if (!serverId.contentEquals(sid)) return
                if (op == SOFT_RESET && id != key.id && id != oldKey?.id && settings != null) renew(id)
                val state = if (id == key.id) key else oldKey?.takeIf { it.id == id } ?: return
                state.received(acked, number, payload)
                lock.notifyAll()
            }
        }

        /** Starts a new key next to the current one, which stays in use until the new one is ready. */
        private fun renew(id: Int) {
            if (!key.made) return
            oldKey?.end()
            oldKey = key
            key = KeyState(id)
            key.send(SOFT_RESET, ByteArray(0))
        }

        // ---- What the server says ----

        private fun command(line: String) {
            when {
                line.startsWith("PUSH_REPLY") -> if (settings == null) pushReply(line.substringAfter(',', ""))
                line.startsWith("AUTH_FAILED") -> {
                    val reason = line.substringAfter(',', "").trim()
                    if (reason.startsWith("TEMP")) throw IOException("The server can't sign anyone in right now")
                    // The password itself was fine before; only the pass for this session ran out.
                    if (token.isNotEmpty()) throw IOException("The server ended the session. Signing in again")
                    if (reason.startsWith("CRV1:")) throw VpnConfigException("This server asks for a one-time code, which Tunely doesn't support for OpenVPN yet")
                    throw VpnConfigException("Login failed: check the username and password" + if (reason.isEmpty()) "" else " ($reason)")
                }
                line.startsWith("RESTART") || line.startsWith("HALT") -> throw IOException("The server ended the connection" + line.substringAfter(',', "").let { if (it.isEmpty()) "" else " (${it.take(100)})" })
                line.startsWith("AUTH_PENDING") -> log("The server is waiting for the sign-in to be approved")
                line.startsWith("INFO") -> log("Server: ${line.take(200)}")
            }
        }

        private fun pushReply(options: String) {
            val items = options.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            pushed += items.filterNot { it.startsWith("push-continuation") }
            if (items.any { it == "push-continuation 2" }) return // more to come

            val lines = pushed.map { OvpnConfig.words(it) }.filter { it.isNotEmpty() }
            fun args(name: String): List<String>? = lines.lastOrNull { it[0] == name }?.drop(1)
            fun int(name: String): Int? = args(name)?.firstOrNull()?.toIntOrNull()

            val ip = args("ifconfig")?.firstOrNull() ?: throw IOException("The server gave this phone no address")
            val dns = lines.mapNotNull { l ->
                when {
                    l[0] == "dhcp-option" && l.getOrNull(1) == "DNS" -> l.getOrNull(2)
                    l[0] == "dns" && l.getOrNull(1) == "server" && l.getOrNull(3) == "address" -> l.getOrNull(4)
                    else -> null
                }
            }.filter { IPV4.matches(it) }
            val cipher = args("cipher")?.firstOrNull() ?: config.fallbackCipher
            if (!DataCipher.supported(cipher)) throw VpnConfigException("The server wants the cipher $cipher, which Tunely doesn't support")
            args("auth-token")?.firstOrNull()?.let { token = it }
            val keepalive = args("keepalive")?.mapNotNull { it.toIntOrNull() }.orEmpty()
            val s = Settings(
                address = TunnelAddress(ip, dns.ifEmpty { config.dns.filter { IPV4.matches(it) } }.distinct(), int("tun-mtu") ?: config.mtu),
                cipher = cipher,
                peerId = int("peer-id") ?: -1,
                compression = OvpnConfig.compression(args("compress"), args("comp-lzo") != null) ?: config.compression,
                pingMs = (int("ping") ?: keepalive.getOrNull(0) ?: config.pingSeconds) * 1000L,
                restartMs = (int("ping-restart") ?: keepalive.getOrNull(1) ?: config.pingRestartSeconds) * 1000L,
            )
            framing = s.compression
            peerId = s.peerId
            settings = s
            key.use(s)
            heardAt = now()
            log("Signed in, cipher $cipher")
        }

        // ---- Data packets ----

        @Volatile private var pipe: PacketPipe? = null
        @Volatile private var framing = config.compression
        @Volatile private var peerId = -1
        @Volatile private var sending: DataKey? = null
        private val receiving = java.util.concurrent.atomic.AtomicReferenceArray<DataKey?>(8)
        private operator fun <T> java.util.concurrent.atomic.AtomicReferenceArray<T>.set(i: Int, v: T) = this.lazySet(i, v)
        private val sendLock = Any()
        @Volatile private var heardAt = now()
        @Volatile private var saidAt = now()
        private var dropped = 0

        fun carry(p: PacketPipe) {
            pipe = p
            launch("send") {
                val buf = ByteArray(DATA_AT + 2048 + 128)
                while (alive) {
                    val n = p.read(buf, DATA_AT, PacketPipe.LONG_MS)
                    if (n < 0) return@launch
                    if (n > 0) sendData(buf, DATA_AT, n)
                }
            }
        }

        private fun sendSmall(data: ByteArray) {
            val buf = ByteArray(DATA_AT + data.size + 128)
            data.copyInto(buf, DATA_AT)
            sendData(buf, DATA_AT, data.size)
        }

        /** Sends [length] bytes at [at] of [buf], which has room around them. */
        private fun sendData(buf: ByteArray, at: Int, length: Int) {
            var from = at
            var n = length
            when (framing) {
                OvpnConfig.Compression.LZO -> { buf[--from] = NOT_COMPRESSED; n++ }
                OvpnConfig.Compression.SWAP -> { buf[from + n] = buf[from]; buf[from] = NOT_COMPRESSED_SWAP; n++ }
                // Only data starting with this byte would need a mark, and no IPv4 packet does.
                OvpnConfig.Compression.V2, OvpnConfig.Compression.NONE -> {}
            }
            synchronized(sendLock) {
                val k = sending ?: return
                val peer = peerId
                val head = if (peer >= 0) 4 else 1
                val start = from - k.cipher.before - head
                if (peer >= 0) buf.putInt(start, (DATA_V2 shl 3 or k.id shl 24) or (peer and 0xFFFFFF)) else buf[start] = (DATA_V1 shl 3 or k.id).toByte()
                val sealed = k.cipher.seal(buf, from, n, if (peer >= 0) 4 else 0, ++k.sent)
                k.bytes += sealed
                try {
                    transport.send(buf, start, head + sealed)
                } catch (e: IOException) {
                    // UDP reports trouble of the moment here, such as a network that is just changing.
                    if (remote.tcp) throw e
                }
            }
            saidAt = now()
        }

        private val unpacked = ByteArray(1 shl 16)

        private fun data(buf: ByteArray, at: Int, length: Int) {
            val op = buf[at].toInt() and 0xFF shr 3
            val k = receiving.get(buf[at].toInt() and 7) ?: return
            val head = if (op == DATA_V2) 4 else 1
            if (length <= head) return
            val plain = k.cipher.open(buf, at + head, length - head, if (op == DATA_V2) 4 else 0)
            if (!k.window.accept(k.cipher.lastId)) throw BadPacketException("repeated data packet")
            heardAt = now()

            var out = buf
            var from = plain.first
            var n = plain.last - plain.first + 1
            var mark: Byte = 0
            when (framing) {
                OvpnConfig.Compression.NONE -> {}
                OvpnConfig.Compression.LZO -> { mark = buf[from++]; n-- }
                OvpnConfig.Compression.SWAP -> { mark = buf[from]; buf[from] = buf[from + --n] }
                OvpnConfig.Compression.V2 -> if (buf[from] == V2_MARK && n > 2) {
                    mark = if (buf[from + 1].toInt() == 1) LZ4 else 0
                    from += 2
                    n -= 2
                }
            }
            if (mark == LZO || mark == LZ4) {
                n = if (mark == LZO) Decompress.lzo1x(buf, from, from + n, unpacked, 0) else Decompress.lz4(buf, from, from + n, unpacked, 0)
                out = unpacked
                from = 0
            }
            if (n <= 0) return
            if (n == PING.size && PING.indices.all { out[from + it] == PING[it] }) return
            if (out[from].toInt() and 0xF0 == 0x40 && n <= 2048) pipe?.write(out, from, n)
        }

        private fun receiveLoop() {
            val buf = ByteArray(1 shl 16)
            while (!closing) {
                val r = transport.receive(buf) ?: continue
                val length = r.last - r.first + 1
                val op = buf[r.first].toInt() and 0xFF shr 3
                try {
                    if (op == DATA_V1 || op == DATA_V2) data(buf, r.first, length)
                    else if (length >= 10) control(buf.copyOfRange(r.first, r.first + length))
                } catch (e: BadPacketException) {
                    if (dropped++ == 0) log("Dropped a ${e.message}")
                } catch (e: java.io.EOFException) {
                    if (dropped++ == 0) log("Dropped a packet cut short")
                }
            }
        }

        /** Repeats what got lost, keeps the connection open, notices when it is dead, renews the key. */
        private fun timerLoop() {
            val began = now()
            while (alive) {
                val ping = synchronized(lock) {
                    lock.wait(if (key.wantsTimer()) 250 else 1000)
                    if (!alive) return
                    val t = now()
                    val s = settings
                    key.flush()
                    if (s == null) {
                        if (serverId == null && t - began > ANSWER_TIMEOUT_MS) throw IOException("The server didn't answer")
                        if (t - began > SIGN_IN_TIMEOUT_MS) throw IOException("The sign-in took too long")
                        if (key.made && t - key.askedAt > ASK_AGAIN_MS) {
                            key.ask()
                            key.flush()
                        }
                        return@synchronized false
                    }
                    if (s.restartMs > 0 && t - heardAt > s.restartMs) throw IOException("The server has been silent for ${s.restartMs / 1000} s")
                    if (!key.made) {
                        if (t - key.began > SIGN_IN_TIMEOUT_MS) throw IOException("The server didn't agree on a new key")
                    } else if (due(s, t)) {
                        renew(key.id % 7 + 1)
                    }
                    s.pingMs > 0 && t - saidAt >= s.pingMs
                }
                if (ping) sendSmall(PING)
            }
        }

        private fun due(s: Settings, t: Long): Boolean {
            val k = sending ?: return false
            return (config.renegotiateSeconds > 0 && t - key.began > config.renegotiateSeconds * 1000L) ||
                k.sent.toLong() and 0xFFFFFFFFL > 0xF0000000L ||
                (DataCipher.smallBlocks(s.cipher) && k.bytes > SMALL_BLOCK_BYTES)
        }
    }

    private class DataKey(val id: Int, val cipher: DataCipher) {
        val window = ReplayWindow()
        @Volatile var sent = 0
        @Volatile var bytes = 0L
    }

    private class Settings(
        val address: TunnelAddress,
        val cipher: String,
        /** Our number on the server, so it knows us when the phone's address changes; -1 if it gives none. */
        val peerId: Int,
        val compression: OvpnConfig.Compression,
        val pingMs: Long,
        val restartMs: Long,
    )

    private companion object {
        val random = SecureRandom()
        val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")

        const val SOFT_RESET = 3
        const val CONTROL = 4
        const val ACK = 5
        const val DATA_V1 = 6
        const val HARD_RESET_CLIENT_V2 = 7
        const val HARD_RESET_SERVER_V2 = 8
        const val DATA_V2 = 9
        const val HARD_RESET_CLIENT_V3 = 10
        const val CONTROL_WKC = 11

        /** TLS bytes per control packet, so that it fits any network with its headers. */
        const val CHUNK = 1100
        const val WINDOW = 4
        const val RECEIVE_WINDOW = 12
        const val MAX_TEXT = 1 shl 18

        /** Where data starts in a buffer for sending: room for every header, a SOCKS one included. */
        const val DATA_AT = 400

        const val DIAL_TIMEOUT_MS = 15_000
        const val ANSWER_TIMEOUT_MS = 15_000L
        const val SIGN_IN_TIMEOUT_MS = 60_000L
        const val ASK_AGAIN_MS = 5_000L
        const val SMALL_BLOCK_BYTES = 64L shl 20

        const val LZO: Byte = 0x66
        const val LZ4: Byte = 0x69
        const val NOT_COMPRESSED: Byte = 0xFA.toByte()
        const val NOT_COMPRESSED_SWAP: Byte = 0xFB.toByte()
        const val V2_MARK: Byte = 0x50

        private fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

        val PING = bytes(0x2a, 0x18, 0x7b, 0xf3, 0x64, 0x1e, 0xb4, 0xcb, 0x07, 0xed, 0x2d, 0x0a, 0x98, 0x1f, 0xc7, 0x48)

        /** "I'm leaving", for UDP. */
        val EXIT = bytes(0x28, 0x7f, 0x34, 0x6b, 0xd4, 0xef, 0x7a, 0x81, 0x2d, 0x56, 0xb8, 0xd3, 0xaf, 0xc5, 0x45, 0x9c, 6)

        fun now(): Long = System.nanoTime() / 1_000_000
    }
}
