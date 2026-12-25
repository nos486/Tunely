package app.tunely.ikev2

import app.tunely.ipsec.Dh
import app.tunely.ipsec.Esp
import app.tunely.ipsec.IkeHeader
import app.tunely.ipsec.Payload
import app.tunely.ipsec.concat
import app.tunely.ipsec.ikeHeader
import app.tunely.ipsec.int4
import app.tunely.ipsec.join
import app.tunely.ipsec.mac
import app.tunely.ipsec.split
import app.tunely.tunnel.BadPacketException
import app.tunely.tunnel.Bytes
import app.tunely.tunnel.Datagrams
import app.tunely.tunnel.Dialer
import app.tunely.tunnel.PacketClient
import app.tunely.tunnel.PacketPipe
import app.tunely.tunnel.ServerTrust
import app.tunely.tunnel.TunnelAddress
import app.tunely.tunnel.VpnConfigException
import app.tunely.tunnel.getByte
import app.tunely.tunnel.getInt
import app.tunely.tunnel.getShort
import app.tunely.vpn.Socks5Client
import java.io.IOException
import java.net.InetAddress
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread

/**
 * A client for IKEv2/IPsec (RFC 7296). Signs in with a username and password (EAP) to a server that
 * shows a certificate, or with a pre-shared key. Everything goes inside UDP, port 500 and then 4500,
 * as an app can't send ESP itself.
 */
class Ike2Client(
    private val host: String,
    private val username: String,
    private val password: String,
    /** The pre-shared key, or empty to sign in with the password. */
    private val psk: String,
    /** The name the server goes by, or empty to take the one it gives. */
    private val serverId: String,
    /** The certificate the user accepted, or empty. */
    private val pin: String,
    private val dialer: Dialer,
    /** False when the connection below carries TCP only. */
    private val udpWorks: Boolean = true,
    private val log: (String) -> Unit = {},
) : PacketClient {
    @Volatile private var closed = false
    @Volatile private var port500: Datagrams? = null
    @Volatile private var port4500: Datagrams? = null
    @Volatile private var pipe: PacketPipe? = null
    @Volatile private var failure: Exception? = null
    private val threads = mutableListOf<Thread>()

    private var sa: IkeSa? = null
    /** Replaced by [sa], but the server may still say something with it. */
    private var oldSa: IkeSa? = null
    @Volatile private var toServer: Esp? = null
    private val fromServer = ConcurrentHashMap<Int, Esp>()

    /** Our question that waits for its answer. One at a time. */
    private class Request(val sa: IkeSa?, val id: Int, val message: ByteArray, val handle: (List<Payload>) -> Unit)
    private var request: Request? = null
    private var sentAt = 0L
    private var tries = 0
    private val waiting = ConcurrentLinkedQueue<() -> Unit>()

    /** The answer to the server's last question, in case it got lost. */
    private var lastAnswer: Pair<Int, ByteArray>? = null
    private val fragments = HashMap<Int, ByteArray>()
    private var fragmentsOf = -1

    @Volatile private var heardAt = 0L
    @Volatile private var spokeAt = 0L
    private var renewAt = Long.MAX_VALUE
    private var renewing = false

    override fun connect(): TunnelAddress {
        if (!udpWorks) throw VpnConfigException("IKEv2 uses UDP, which can't go through SSH. Put a V2Ray connection below it instead")
        if (username.isEmpty() && psk.isEmpty()) throw VpnConfigException("This server needs a username and password")
        port500 = dialer.udp(host, 500, TIMEOUT_MS)
        port4500 = dialer.udp(host, 4500, TIMEOUT_MS)
        if (closed) closeSockets()
        heardAt = now()
        var address: TunnelAddress? = null
        hello(14, ByteArray(0)) { address = it }
        val buf = ByteArray(1 shl 16)
        val until = now() + CONNECT_MS
        while (true) {
            address?.let { return it }
            if (now() > until) throw IOException("The server took too long to answer")
            step(buf, 250)
        }
    }

    // ---- Sending and receiving ----

    private fun out(m: ByteArray, to4500: Boolean) {
        val u = (if (to4500) port4500 else port500) ?: return
        // On port 4500, four zeros where ESP has its number.
        val at = u.headroom + if (to4500) 4 else 0
        val b = ByteArray(at + m.size)
        m.copyInto(b, at)
        spokeAt = now()
        try {
            u.send(b, u.headroom, b.size - u.headroom)
        } catch (e: IOException) {
            // Repeated in a moment, like a lost one.
        }
    }

    private fun ask(sa: IkeSa?, id: Int, m: ByteArray, handle: (List<Payload>) -> Unit) {
        request = Request(sa, id, m, handle)
        sentAt = now()
        tries = 1
        out(m, sa != null)
    }

    /** Asks something under the keys we have. Waits for its turn if another question is open. */
    private fun ask(exchange: Int, payloads: List<Payload>, handle: (List<Payload>) -> Unit) {
        if (request != null) {
            waiting += { ask(exchange, payloads, handle) }
            return
        }
        val s = sa ?: return
        val id = s.nextSend++
        ask(s, id, s.seal(exchange, false, id, payloads), handle)
    }

    /** Waits for one datagram, handles it, and does what is due by the clock. */
    private fun step(buf: ByteArray, timeoutMs: Int) {
        failure?.let { throw it }
        val on4500 = sa != null
        val u = (if (on4500) port4500 else port500)!!
        u.timeoutMs = timeoutMs
        val r = try {
            u.receive(buf)
        } catch (_: SocketTimeoutException) {
            null
        } catch (e: PortUnreachableException) {
            throw IOException("The server doesn't answer IKEv2 (UDP port ${if (on4500) 4500 else 500})", e)
        }
        if (r != null) try {
            val n = r.last - r.first + 1
            when {
                !on4500 -> ike(buf.copyOfRange(r.first, r.last + 1))
                n < 8 -> Unit
                buf.getInt(r.first) == 0 -> ike(buf.copyOfRange(r.first + 4, r.last + 1))
                else -> packet(buf, r.first, n)
            }
        } catch (_: BadPacketException) {
        } catch (e: IndexOutOfBoundsException) {
            log("IKEv2: a message could not be read")
        } catch (e: IllegalArgumentException) {
            log("IKEv2: a message could not be read (${e.message})")
        }
        val t = now()
        if (t - tickedAt >= 250) {
            tickedAt = t
            tick(t)
        }
    }

    private var tickedAt = 0L

    private fun packet(b: ByteArray, at: Int, n: Int) {
        val esp = fromServer[b.getInt(at)] ?: return
        val r = esp.open(b, at, n)
        heardAt = now()
        val size = r.last - r.first + 1
        if (esp.kind == IPV4 && size >= 20) pipe?.write(b, r.first, b.getShort(r.first + 2).coerceIn(20, size))
    }

    private fun tick(t: Long) {
        request?.let { q ->
            if (t - sentAt < 1000L * (1 shl (tries - 1).coerceAtMost(3))) return@let
            if (tries >= MAX_TRIES) throw IOException(
                if (sa == null) "The server doesn't answer IKEv2 (UDP port 500)"
                else if (toServer == null) "The server stopped answering during the sign-in. The network may block UDP port 4500"
                else "The server stopped answering",
            )
            tries++
            sentAt = t
            out(q.message, q.sa != null)
        }
        if (toServer == null) return
        if (request == null) {
            val next = waiting.poll()
            if (next != null) next()
            else if (t - heardAt > SILENCE_MS) ask(INFORMATIONAL, listOf()) {}
            else if (t > renewAt && !renewing) renew(0)
        }
        // Keeps the way back open in a NAT.
        if (t - spokeAt > KEEPALIVE_MS) {
            spokeAt = t
            port4500?.let { u -> runCatching { u.send(ByteArray(u.headroom + 1) { -1 }, u.headroom, 1) } }
        }
    }

    private fun ike(m: ByteArray) {
        val h = IkeHeader.parse(m, 0, m.size) ?: return
        val raw = if (h.length == m.size) m else m.copyOf(h.length)
        val answer = h.flags and IkeSa.ANSWER != 0
        if (h.exchange == SA_INIT) {
            val q = request ?: return
            if (q.sa != null || !answer || !h.initiatorSpi.contentEquals(q.message.copyOf(8))) return
            firstAnswer = raw
            request = null
            return q.handle(split(h.next, raw, IkeHeader.SIZE))
        }
        val s = listOfNotNull(sa, oldSa).firstOrNull { it.initiatorSpi.contentEquals(h.initiatorSpi) && it.responderSpi.contentEquals(h.responderSpi) } ?: return
        if (h.flags and IkeSa.FROM_INITIATOR != 0 == s.weBegan) return
        if (answer) {
            val q = request?.takeIf { it.sa === s && it.id == h.messageId } ?: return
            val payloads = decrypt(s, h, raw) ?: return
            heardAt = now()
            request = null
            q.handle(payloads)
            if (request == null) waiting.poll()?.invoke()
            return
        }
        lastAnswer?.takeIf { h.messageId == it.first && s === lastAnswerOf }?.let {
            return out(it.second, true)
        }
        if (h.messageId != s.nextReceive) return
        val payloads = decrypt(s, h, raw) ?: return
        heardAt = now()
        s.nextReceive++
        val reply = s.seal(h.exchange, true, h.messageId, asked(s, h.exchange, payloads))
        lastAnswer = h.messageId to reply
        lastAnswerOf = s
        out(reply, true)
        after?.invoke()
        after = null
    }

    private var lastAnswerOf: IkeSa? = null
    /** What to do once the answer is on its way. */
    private var after: (() -> Unit)? = null

    /** The payloads of a message, or null while parts of it are missing (RFC 7383). */
    private fun decrypt(s: IkeSa, h: IkeHeader, raw: ByteArray): List<Payload>? {
        // Only the encrypted payload counts; it is the last.
        var type = h.next
        var at = IkeHeader.SIZE
        while (type != IkeSa.ENCRYPTED && type != IkeSa.FRAGMENT) {
            if (type == 0 || at + 4 > raw.size) throw BadPacketException("an IKE message that isn't encrypted")
            type = raw.getByte(at)
            at += raw.getShort(at + 2).coerceAtLeast(4)
        }
        val next = raw.getByte(at)
        if (type == IkeSa.ENCRYPTED) return split(next, s.open(raw, at + 4))
        val number = raw.getShort(at + 4)
        val total = raw.getShort(at + 6)
        if (number !in 1..total || total > 64) throw BadPacketException("a damaged IKE message")
        val part = s.open(raw, at + 8)
        if (fragmentsOf != h.messageId) {
            fragments.clear()
            fragmentsOf = h.messageId
        }
        if (number == 1) firstOfFragments = next
        fragments[number] = part
        if (fragments.size < total) return null
        val all = concat(*(1..total).map { fragments[it] ?: return null }.toTypedArray())
        fragments.clear()
        fragmentsOf = -1
        return split(firstOfFragments, all)
    }

    private var firstOfFragments = 0

    // ---- The first exchange: keys ----

    private var firstQuestion = ByteArray(0)
    private var firstAnswer = ByteArray(0)

    private fun hello(group: Int, cookie: ByteArray, tried: Int = 0, spi: ByteArray = random(8), nonce: ByteArray = random(32), kept: Dh? = null, done: (TunnelAddress) -> Unit) {
        if (tried > 5) throw IOException("The server never got to the sign-in")
        val dh = kept ?: Dh.of(group)!!
        // Addresses that can't be right: the server then believes in a NAT and puts everything in UDP.
        val payloads = mutableListOf(
            Payload(SA, Proposals.ike()), Payload(KE, Bytes().short(group).short(0).add(dh.public).done()), Payload(NONCE, nonce),
            notify(NAT_SOURCE, random(20)), notify(NAT_DESTINATION, natHash(spi)), notify(FRAGMENTATION), notify(SIGNATURE_HASHES, byteArrayOf(0, 2, 0, 3, 0, 4)),
        )
        if (cookie.isNotEmpty()) payloads.add(0, notify(COOKIE, cookie))
        val body = join(payloads)
        firstQuestion = ikeHeader(spi, ByteArray(8), payloads[0].type, 0x20, SA_INIT, IkeSa.FROM_INITIATOR, 0, body.size) + body
        ask(null, 0, firstQuestion) { answer ->
            for (n in answer.filter { it.type == NOTIFY }) when (n.code) {
                COOKIE -> return@ask hello(group, n.data, tried + 1, spi, nonce, dh, done)
                WRONG_GROUP -> {
                    val other = n.data.takeIf { it.size >= 2 }?.getShort(0)?.takeIf { it in Proposals.GROUPS && it != group }
                        ?: throw VpnConfigException("The server wants a key exchange that Tunely doesn't have")
                    return@ask hello(other, cookie, tried + 1, spi, nonce, null, done)
                }
                NO_PROPOSAL -> throw VpnConfigException("The server accepts none of the IKEv2 encryptions that Tunely offers")
                in 1..16383 -> throw IOException("The server refused the connection (error ${n.code})")
            }
            val choice = Proposals.choose(answer.need(SA), Proposals.IKE, group) ?: throw VpnConfigException("The server chose an encryption that Tunely doesn't have")
            val ke = answer.need(KE)
            if (ke.getShort(0) != group) throw BadPacketException("a key of another group")
            val theirNonce = answer.need(NONCE)
            val nonces = nonce + theirNonce
            val responder = firstAnswer.copyOfRange(8, 16)
            sa = IkeSa(choice, spi, responder, true, mac(choice.prf, nonces, dh.secret(ke.copyOfRange(4, ke.size))), nonces).also { it.nextSend = 1 }
            log("IKEv2: ${choice.suite}, group ${choice.group}")
            signIn(nonce, theirNonce, done)
        }
    }

    private fun natHash(spi: ByteArray): ByteArray =
        if (Socks5Client.isIpLiteral(host)) MessageDigest.getInstance("SHA-1").digest(concat(spi, ByteArray(8), InetAddress.getByName(host).address, byteArrayOf(1, 0xF4.toByte())))
        else random(20)

    // ---- The second: who we are, and the first tunnel ----

    private fun signIn(ourNonce: ByteArray, theirNonce: ByteArray, done: (TunnelAddress) -> Unit) {
        val s = sa!!
        val prf = s.choice.prf
        fun name(text: String): ByteArray = when {
            Socks5Client.isIpLiteral(text) -> InetAddress.getByName(text).address.let { byteArrayOf(if (it.size == 4) 1 else 5, 0, 0, 0) + it }
            '@' in text -> byteArrayOf(3, 0, 0, 0) + text.toByteArray()
            else -> byteArrayOf(2, 0, 0, 0) + text.toByteArray()
        }
        val ourName = name(username.ifEmpty { "android" })
        fun ourProof(secret: ByteArray) = mac(prf, mac(prf, secret, KEY_PAD), firstQuestion, theirNonce, mac(prf, s.ourProof, ourName))

        val spi = newSpi()
        val payloads = mutableListOf(Payload(ID_OURS, ourName), notify(INITIAL_CONTACT))
        if (serverId.isNotEmpty()) payloads += Payload(ID_THEIRS, name(serverId))
        if (psk.isNotEmpty()) payloads += Payload(AUTH, byteArrayOf(2, 0, 0, 0) + ourProof(psk.toByteArray()))
        // "Any authority": servers may show their certificate only when asked.
        else payloads += Payload(CERT_REQUEST, byteArrayOf(4))
        payloads += Payload(CONFIG, byteArrayOf(1, 0, 0, 0, 0, 1, 0, 0, 0, 3, 0, 0))
        payloads += Payload(SA, Proposals.esp(int4(spi)))
        payloads += Payload(TS_OURS, EVERYTHING)
        payloads += Payload(TS_THEIRS, EVERYTHING)

        val eap = Eap(username, password)
        var theirName: ByteArray? = null
        var trusted = false

        fun finish(answer: List<Payload>) {
            if (!trusted) throw IOException("The server never proved who it is")
            answer.trouble()?.let { code ->
                throw when (code) {
                    NO_PROPOSAL -> VpnConfigException("The server accepts none of the ESP encryptions that Tunely offers")
                    36, 37 -> IOException("The server has no address for this phone")
                    38 -> VpnConfigException("The server doesn't let this phone send everything through it")
                    else -> IOException("The server refused the tunnel (error $code)")
                }
            }
            val config = answer.need(CONFIG)
            var ip: String? = null
            val dns = mutableListOf<String>()
            var i = 4
            while (i + 4 <= config.size) {
                val n = config.getShort(i + 2)
                if (i + 4 + n > config.size) break
                val value = config.copyOfRange(i + 4, i + 4 + n)
                if (n >= 4) when (config.getShort(i) and 0x7FFF) {
                    1 -> ip = InetAddress.getByAddress(value.copyOf(4)).hostAddress
                    3 -> dns += InetAddress.getByAddress(value.copyOf(4)).hostAddress!!
                }
                i += 4 + n
            }
            use(answer.need(SA), spi, ourNonce + theirNonce, ByteArray(0), true)
            log("IKEv2: signed in, tunnel with ${toServer!!.suite}")
            done(TunnelAddress(ip ?: throw IOException("The server gave this phone no address"), dns.distinct(), MTU))
        }

        fun handle(answer: List<Payload>) {
            when (val code = answer.trouble()) {
                null -> Unit
                24 -> throw VpnConfigException(
                    when {
                        psk.isNotEmpty() -> "The server refused the pre-shared key or the name"
                        trusted -> "Login failed: check the username and password"
                        else -> "The server refused the sign-in before the password. Check the server ID"
                    },
                )
                in listOf(NO_PROPOSAL, 36, 37, 38) -> if (answer.none { it.type == AUTH }) throw IOException("The server refused the tunnel (error $code)")
                else -> throw IOException("The server refused the sign-in (error $code)")
            }
            answer.firstOrNull { it.type == ID_THEIRS }?.let { theirName = it.body }
            val auth = answer.firstOrNull { it.type == AUTH }?.body
            if (auth != null) {
                val id = theirName ?: throw BadPacketException("a proof without a name")
                val signed = concat(firstAnswer, ourNonce, mac(prf, s.theirProof, id))
                val proof = auth.copyOfRange(4, auth.size)
                if (auth.getByte(0) == 2) {
                    // The pre-shared key's, or after the sign-in, what only a server that knows the password has.
                    val secret = if (psk.isNotEmpty()) psk.toByteArray() else eap.secret?.takeIf { trusted } ?: throw IOException("The server never proved who it is")
                    if (!MessageDigest.isEqual(mac(prf, mac(prf, secret, KEY_PAD), signed), proof)) {
                        throw VpnConfigException(if (psk.isNotEmpty()) "The server doesn't know the pre-shared key" else "The server could not prove who it is")
                    }
                    trusted = true
                    return finish(answer)
                }
                if (psk.isNotEmpty()) throw VpnConfigException("This server shows a certificate instead of using the pre-shared key. Leave the key empty and sign in with the password")
                check(answer, id, auth.getByte(0), proof, signed)
                trusted = true
            }
            val question = answer.firstOrNull { it.type == EAP }?.body ?: throw IOException("The server doesn't offer a sign-in with a password")
            // The password's proof goes only to a server that has shown who it is.
            if (!trusted) throw IOException("The server asked for the password without showing who it is")
            val reply = eap.answer(question)
            if (reply != null) ask(AUTHENTICATE, listOf(Payload(EAP, reply)), ::handle)
            else {
                val secret = eap.secret ?: s.ourProof
                ask(AUTHENTICATE, listOf(Payload(AUTH, byteArrayOf(2, 0, 0, 0) + ourProof(secret))), ::handle)
            }
        }
        ask(AUTHENTICATE, payloads, ::handle)
    }

    /** Whether the server has the key of its certificate, and the certificate is one to trust. */
    private fun check(answer: List<Payload>, id: ByteArray, method: Int, proof: ByteArray, signed: ByteArray) {
        val factory = CertificateFactory.getInstance("X.509")
        val chain = answer.filter { it.type == CERT && it.body.size > 1 && it.body.getByte(0) == 4 }.map {
            factory.generateCertificate(it.body.inputStream(1, it.body.size - 1)) as X509Certificate
        }
        if (chain.isEmpty()) throw VpnConfigException("The server shows no certificate, so it can't be verified. It may want a pre-shared key")
        if (!signedBy(chain[0].publicKey, method, proof, signed)) throw VpnConfigException("The server could not prove that its certificate is its own")
        // The name to look for: what the user said, or else where we connected to.
        val name = serverId.takeIf { it.isNotEmpty() && '@' !in it && '=' !in it } ?: host
        ServerTrust.verify(chain.toTypedArray(), if (chain[0].publicKey.algorithm == "RSA") "RSA" else "ECDHE_ECDSA", name, pin)
    }

    // ---- Tunnels ----

    private fun newSpi(): Int {
        while (true) RANDOM.nextInt().let { if (it ushr 8 != 0 && !fromServer.containsKey(it)) return it }
    }

    /** Starts using the tunnel that [sa] settles, with our number [spi]. */
    private fun use(sa: ByteArray, spi: Int, nonces: ByteArray, shared: ByteArray, weAsked: Boolean) {
        val s = this.sa!!
        val choice = Proposals.choose(sa, Proposals.ESP) ?: throw VpnConfigException("The server chose an encryption that Tunely doesn't have")
        if (choice.spi.size != 4) throw BadPacketException("a damaged IKE message")
        val size = choice.suite.cipherSecret + choice.suite.integritySecret
        val all = prfPlus(s.choice.prf, s.forKeys, shared + nonces, size * 2)
        val first = all.copyOf(size)
        val second = all.copyOfRange(size, size * 2)
        fromServer[spi] = Esp(spi, choice.suite, if (weAsked) second else first)
        toServer = Esp(choice.spi.getInt(0), choice.suite, if (weAsked) first else second)
        renewAt = now() + RENEW_MS
    }

    /** New keys for the tunnel, before the server calls the old ones too old. */
    private fun renew(group: Int) {
        val old = fromServer.values.minByOrNull { it.age } ?: return
        renewing = true
        val spi = newSpi()
        val nonce = random(32)
        val dh = if (group == 0) null else Dh.of(group)
        val payloads = listOfNotNull(
            Payload(NOTIFY, Bytes().byte(Proposals.ESP).byte(4).short(REKEY).int(old.spi).done()),
            Payload(SA, Proposals.esp(int4(spi), group)), Payload(NONCE, nonce),
            dh?.let { Payload(KE, Bytes().short(group).short(0).add(it.public).done()) },
            Payload(TS_OURS, EVERYTHING), Payload(TS_THEIRS, EVERYTHING),
        )
        ask(NEW_CHILD, payloads) { answer ->
            renewing = false
            // Tried again in a while if it fails; until then the old keys do.
            renewAt = now() + RENEW_AGAIN_MS
            when (val code = answer.trouble()) {
                null -> {
                    val ke = answer.firstOrNull { it.type == KE }?.body
                    val shared = if (dh != null && ke != null) dh.secret(ke.copyOfRange(4, ke.size)) else ByteArray(0)
                    use(answer.need(SA), spi, nonce + answer.need(NONCE), shared, true)
                    log("IKEv2: new keys")
                    ask(INFORMATIONAL, listOf(Payload(DELETE, Bytes().byte(Proposals.ESP).byte(4).short(1).int(old.spi).done()))) { fromServer.remove(old.spi) }
                }
                NO_PROPOSAL -> if (group == 0) renew(sa!!.choice.group)
                WRONG_GROUP -> answer.first { it.type == NOTIFY && it.code == code }.data.takeIf { it.size >= 2 }?.getShort(0)?.let { if (it != group && it in Proposals.GROUPS) renew(it) }
                else -> log("IKEv2: the server gave no new keys (error $code)")
            }
        }
    }

    // ---- What the server asks ----

    private fun asked(s: IkeSa, exchange: Int, payloads: List<Payload>): List<Payload> {
        if (exchange == NEW_CHILD) {
            return try {
                val sa = payloads.need(SA)
                if (split(2, sa).firstOrNull()?.body?.getByte(1) == Proposals.IKE) newIkeKeys(s, payloads) else newTunnelKeys(payloads)
            } catch (e: Exception) {
                log("IKEv2: the server asked for new keys that could not be made (${e.message})")
                listOf(notify(NO_PROPOSAL))
            }
        }
        val answer = mutableListOf<Payload>()
        for (d in payloads.filter { it.type == DELETE && it.body.size >= 4 }) {
            if (d.body.getByte(0) == Proposals.IKE) {
                if (s === oldSa) oldSa = null
                else after = { throw IOException("The server ended the connection") }
                continue
            }
            val gone = (0 until d.body.getShort(2)).filter { 8 + it * 4 <= d.body.size }.map { d.body.getInt(4 + it * 4) }
            // The server names the number that we send with; ours of the same tunnel goes too.
            if (toServer?.spi in gone) after = { throw IOException("The server ended the tunnel") }
            val ours = gone.mapNotNull { pairs.remove(it) }
            ours.forEach { fromServer.remove(it) }
            if (ours.isNotEmpty()) answer += Payload(DELETE, Bytes().byte(Proposals.ESP).byte(4).short(ours.size).also { b -> ours.forEach { b.int(it) } }.done())
        }
        return answer
    }

    /** Which of our numbers belongs to which of the server's, for tunnels it has replaced. */
    private val pairs = HashMap<Int, Int>()

    private fun answerTo(payloads: List<Payload>, protocol: Int, spi: ByteArray): Triple<Choice, List<Payload>, ByteArray> {
        val choice = Proposals.choose(payloads.need(SA), protocol) ?: throw IOException("no encryption in common")
        val nonce = random(32)
        val answer = mutableListOf(Payload(SA, Proposals.proposal(choice.number, protocol, spi, choice.transforms, true)), Payload(NONCE, nonce))
        var shared = ByteArray(0)
        if (choice.group != 0) {
            val ke = payloads.need(KE)
            if (ke.getShort(0) != choice.group) throw IOException("a key of another group")
            val dh = Dh.of(choice.group)!!
            shared = dh.secret(ke.copyOfRange(4, ke.size))
            answer += Payload(KE, Bytes().short(choice.group).short(0).add(dh.public).done())
        }
        return Triple(choice, answer, shared)
    }

    private fun newTunnelKeys(payloads: List<Payload>): List<Payload> {
        if (payloads.none { it.type == NOTIFY && it.code == REKEY }) return listOf(notify(NO_MORE_TUNNELS))
        val spi = newSpi()
        val (_, answer, shared) = answerTo(payloads, Proposals.ESP, int4(spi))
        val before = toServer
        val beforeOurs = fromServer.values.minByOrNull { it.age }?.spi
        val nonces = payloads.need(NONCE) + answer.first { it.type == NONCE }.body
        // The server's own numbers are in its proposal, not in our answer.
        val theirs = Proposals.choose(payloads.need(SA), Proposals.ESP)!!
        use(Proposals.proposal(1, Proposals.ESP, theirs.spi, theirs.transforms, true), spi, nonces, shared, false)
        if (before != null && beforeOurs != null) pairs[before.spi] = beforeOurs
        log("IKEv2: new keys")
        return answer + payloads.filter { it.type == TS_OURS || it.type == TS_THEIRS }
    }

    private fun newIkeKeys(s: IkeSa, payloads: List<Payload>): List<Payload> {
        val spi = random(8)
        val (choice, answer, shared) = answerTo(payloads, Proposals.IKE, spi)
        val nonces = payloads.need(NONCE) + answer.first { it.type == NONCE }.body
        val new = IkeSa(choice, choice.spi, spi, false, mac(s.choice.prf, s.forKeys, shared, nonces), nonces)
        after = {
            oldSa = s
            sa = new
            log("IKEv2: new keys for IKE")
        }
        return answer
    }

    // ---- The connection ----

    override fun start(pipe: PacketPipe) {
        this.pipe = pipe
        launch("receive") {
            val buf = ByteArray(1 shl 16)
            while (!closed) step(buf, 1000)
        }
        val u = port4500!!
        launch("send") {
            val at = u.headroom + 24
            val buf = ByteArray(at + 2048 + Esp.TAILROOM)
            while (!closed) {
                val n = pipe.read(buf, at, PacketPipe.LONG_MS)
                if (n < 0) return@launch
                if (n == 0) continue
                val esp = toServer ?: continue
                val size = esp.seal(buf, at, n, IPV4)
                spokeAt = now()
                try {
                    u.send(buf, at - esp.headroom, size)
                } catch (e: IOException) {
                    // A full buffer or a moment without network. Whether it lasts shows elsewhere.
                    if (closed) return@launch
                }
            }
        }
    }

    private fun launch(name: String, body: () -> Unit) {
        synchronized(threads) {
            if (closed) return
            threads += thread(isDaemon = true, name = "ikev2-$name") {
                try {
                    body()
                } catch (e: Exception) {
                    if (!closed && failure == null) failure = e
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
        val all = synchronized(threads) { threads.toList() }
        if (first) runCatching {
            // Frees the address on the server, which may allow one connection per user.
            sa?.takeIf { toServer != null }?.let { out(it.seal(INFORMATIONAL, false, it.nextSend, listOf(Payload(DELETE, byteArrayOf(1, 0, 0, 0)))), true) }
        }
        closeSockets()
        all.forEach { if (it !== Thread.currentThread()) runCatching { it.join(3000) } }
    }

    private fun closeSockets() {
        runCatching { port500?.close() }
        runCatching { port4500?.close() }
    }

    // ---- Small things ----

    private fun notify(type: Int, data: ByteArray = ByteArray(0)) = Payload(NOTIFY, Bytes().byte(0).byte(0).short(type).add(data).done())

    private val Payload.code: Int get() = if (body.size >= 4) body.getShort(2) else 0
    private val Payload.data: ByteArray get() = body.copyOfRange((4 + body.getByte(1)).coerceAtMost(body.size), body.size)
    private fun List<Payload>.need(type: Int): ByteArray = firstOrNull { it.type == type }?.body ?: throw BadPacketException("an IKE message without part $type")

    /** The error in an answer, if there is one. */
    private fun List<Payload>.trouble(): Int? = firstOrNull { it.type == NOTIFY && it.code in 1..16383 }?.code

    private companion object {
        val RANDOM = SecureRandom()
        fun random(n: Int) = ByteArray(n).also { RANDOM.nextBytes(it) }
        fun now(): Long = System.nanoTime() / 1_000_000

        const val TIMEOUT_MS = 15_000
        const val CONNECT_MS = 60_000L
        const val MAX_TRIES = 6
        const val MTU = 1360
        const val SILENCE_MS = 30_000L
        const val KEEPALIVE_MS = 20_000L
        const val RENEW_MS = 2_700_000L
        const val RENEW_AGAIN_MS = 300_000L
        const val IPV4 = 4

        const val SA_INIT = 34
        const val AUTHENTICATE = 35
        const val NEW_CHILD = 36
        const val INFORMATIONAL = 37

        const val SA = 33
        const val KE = 34
        const val ID_OURS = 35
        const val ID_THEIRS = 36
        const val CERT = 37
        const val CERT_REQUEST = 38
        const val AUTH = 39
        const val NONCE = 40
        const val NOTIFY = 41
        const val DELETE = 42
        const val TS_OURS = 44
        const val TS_THEIRS = 45
        const val CONFIG = 47
        const val EAP = 48

        const val NO_PROPOSAL = 14
        const val WRONG_GROUP = 17
        const val NO_MORE_TUNNELS = 35
        const val INITIAL_CONTACT = 16384
        const val NAT_SOURCE = 16388
        const val NAT_DESTINATION = 16389
        const val COOKIE = 16390
        const val REKEY = 16393
        const val FRAGMENTATION = 16430
        const val SIGNATURE_HASHES = 16431

        val KEY_PAD = "Key Pad for IKEv2".toByteArray()
        /** Every IPv4 address, protocol and port. */
        val EVERYTHING = byteArrayOf(1, 0, 0, 0, 7, 0, 0, 16, 0, 0, -1, -1, 0, 0, 0, 0, -1, -1, -1, -1)
    }
}
