package app.tunely.ipsec

import app.tunely.tunnel.BadPacketException
import app.tunely.tunnel.Bytes
import app.tunely.tunnel.VpnConfigException
import app.tunely.tunnel.getByte
import app.tunely.tunnel.getInt
import app.tunely.tunnel.getShort
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The client's side of IKEv1 (RFC 2409) with a pre-shared key, for L2TP: main mode, then quick mode
 * for the keys of an ESP tunnel in transport mode, always inside UDP (RFC 3947) as an app can't send
 * ESP itself. The server may start a quick mode of its own later on, when its keys get old.
 *
 * Driven from outside by one thread, with [receive] and [tick].
 */
internal class Ike1(
    psk: String,
    /** The server's address, if known. */
    private val serverIp: ByteArray?,
    private val now: () -> Long,
    /** Sends a message, to port 4500 if the flag is set, else to port 500. */
    private val send: (ByteArray, Boolean) -> Unit,
    /** New keys for ESP: from the server and to it. */
    private val onKeys: (Esp, Esp) -> Unit,
    /** The server is done with the keys we send with that have this number. */
    private val onDelete: (Int) -> Unit,
    private val log: (String) -> Unit,
) {
    private val psk = psk.toByteArray()

    /** An address of ours, as it could be behind a NAT. The server only repeats it. */
    private val ownIp = byteArrayOf(192.toByte(), 168.toByte(), (RANDOM.nextInt(200) + 20).toByte(), (RANDOM.nextInt(250) + 2).toByte())

    private inner class PhaseOne {
        val cookie = ByteArray(8).also { RANDOM.nextBytes(it) }
        var theirCookie = ByteArray(8)
        val nonce = nonce()
        val offer = offer()
        var hash = ""
        var suite: Suite? = null
        var dh: Dh? = null
        var theirPublic = ByteArray(0)
        var skeyid = ByteArray(0)
        var skeyidD = ByteArray(0)
        var skeyidA = ByteArray(0)
        var key = ByteArray(0)
        var iv = ByteArray(0)
        /** What we wait for: message 2, 4 or 6, or 0 when it is done. */
        var step = 2
        val prf get() = "Hmac$hash"
        val since = now()
        var renewAt = Long.MAX_VALUE
    }

    /** One quick mode, by its message number. */
    private inner class QuickMode(val id: Int, var iv: ByteArray, val ours: Boolean) {
        val nonce = nonce()
        val spi = RANDOM.nextInt() or 0x01000000 and 0x7FFFFFFF
        var theirNonce = ByteArray(0)
        var theirSpi = 0
        var suite: Suite? = null
        var shared = ByteArray(0)
        var done = false
        val since = now()
    }

    private var phase: PhaseOne? = null
    /** Being made to replace [phase], which goes on working until then. */
    private var next: PhaseOne? = null
    private val quick = LinkedHashMap<Int, QuickMode>()

    /** The last message that needs an answer. */
    private var pending: ByteArray? = null
    private var pendingFloated = false
    private var sentAt = 0L
    private var tries = 0

    private var lastIn = ByteArray(0)
    private var lastOut: Pair<ByteArray, Boolean>? = null

    var failure: Exception? = null
        private set
    /** ESP can start. */
    var ready = false
        private set

    fun start() = beginPhaseOne()

    private fun beginPhaseOne() {
        val p = PhaseOne()
        next = p
        // Once the server is known to be there on port 4500, there is no going back to 500.
        val payloads = listOf(Payload(SA, p.offer), Payload(VENDOR, NAT_T), Payload(VENDOR, DPD))
        ask(message(p, MAIN, 0, payloads), floated = phase != null)
    }

    private fun ask(m: ByteArray, floated: Boolean) {
        pending = m
        pendingFloated = floated
        sentAt = now()
        tries = 1
        out(m, floated)
    }

    private fun out(m: ByteArray, floated: Boolean) {
        lastOut = m to floated
        send(m, floated)
    }

    private fun answered() {
        pending = null
    }

    fun tick() {
        val t = now()
        quick.values.removeAll { t - it.since > 60_000 }
        phase?.let { if (next == null && t > it.renewAt) beginPhaseOne() }
        val m = pending ?: return
        if (t - sentAt < 1000L * (1 shl (tries - 1).coerceAtMost(2))) return
        if (tries >= MAX_TRIES) {
            fail(IOException(when {
                ready -> "The server stopped answering"
                next?.step == 6 -> WRONG_KEY
                next?.step == 2 -> "The server doesn't answer IPsec (UDP port 500)"
                else -> "The server stopped answering during the IPsec sign-in. The network may block UDP port 4500"
            }))
            return
        }
        tries++
        sentAt = t
        send(m, pendingFloated)
    }

    /** Asks for new ESP keys, such as when the ones in use get old. */
    fun renewKeys() {
        val p = phase ?: return
        if (quick.values.any { it.ours && !it.done }) return
        beginQuickMode(p)
    }

    /** Tells the server that we leave, so it doesn't hold the old connection against the next one. */
    fun stop(spi: Int?) {
        val p = phase ?: return
        if (spi != null) inform(p, Payload(DELETE, Bytes().int(1).byte(ESP).byte(4).short(1).int(spi).done()))
        inform(p, Payload(DELETE, Bytes().int(1).byte(ISAKMP).byte(16).short(1).add(p.cookie).add(p.theirCookie).done()))
    }

    // ---- Messages ----

    private fun message(p: PhaseOne, exchange: Int, id: Int, payloads: List<Payload>): ByteArray {
        val body = join(payloads)
        return ikeHeader(p.cookie, p.theirCookie, payloads.first().type, VERSION, exchange, 0, id, body.size) + body
    }

    /** Encrypts too. Returns the message and what the next one in this exchange starts from. */
    private fun sealed(p: PhaseOne, exchange: Int, id: Int, iv: ByteArray, payloads: List<Payload>): Pair<ByteArray, ByteArray> {
        val suite = p.suite!!
        val body = join(payloads)
        val block = suite.cipher.block
        val data = crypt(p, Cipher.ENCRYPT_MODE, iv, body.copyOf((body.size + block - 1) / block * block))
        val m = ikeHeader(p.cookie, p.theirCookie, payloads.first().type, VERSION, exchange, ENCRYPTED, id, data.size) + data
        return m to data.copyOfRange(data.size - block, data.size)
    }

    private fun crypt(p: PhaseOne, mode: Int, iv: ByteArray, data: ByteArray): ByteArray = p.suite!!.cipher.let { c ->
        Cipher.getInstance(c.jca).run {
            init(mode, SecretKeySpec(p.key, c.key), IvParameterSpec(iv))
            doFinal(data)
        }
    }

    private fun inform(p: PhaseOne, payload: Payload) {
        val id = messageId()
        val hash = mac(p.prf, p.skeyidA, int4(id), join(listOf(payload)))
        send(sealed(p, INFO, id, firstIv(p, id), listOf(Payload(HASH, hash), payload)).first, true)
    }

    private fun firstIv(p: PhaseOne, id: Int): ByteArray = digest(p, p.iv, int4(id)).copyOf(p.suite!!.cipher.block)

    private fun digest(p: PhaseOne, vararg parts: ByteArray): ByteArray = MessageDigest.getInstance(p.hash.replace("SHA", "SHA-")).run {
        parts.forEach { update(it) }
        digest()
    }

    /** Handles an IKE message. Damaged and unknown ones are dropped. */
    fun receive(b: ByteArray, at: Int, length: Int) {
        if (failure != null) return
        val h = IkeHeader.parse(b, at, length) ?: return
        val raw = b.copyOfRange(at, at + h.length)
        if (raw.contentEquals(lastIn)) {
            // It didn't get our answer.
            lastOut?.let { send(it.first, it.second) }
            return
        }
        val p = listOfNotNull(next, phase).firstOrNull { it.cookie.contentEquals(h.initiatorSpi) } ?: return
        if (p.step != 2 && !p.theirCookie.contentEquals(h.responderSpi)) return
        try {
            when (h.exchange) {
                MAIN -> if (p.step != 0) {
                    main(p, h, raw)
                    lastIn = raw
                }
                QUICK -> if (p.step == 0) {
                    quick(p, h, raw)
                    lastIn = raw
                }
                INFO -> info(p, h, raw)
            }
        } catch (e: VpnConfigException) {
            fail(e)
        } catch (e: BadPacketException) {
            log("IPsec: dropped ${e.message}")
        } catch (e: Exception) {
            log("IPsec: a message could not be read (${e.javaClass.simpleName}: ${e.message})")
        }
    }

    // ---- Phase one: who we are ----

    /** Every combination of what we know, best first. The server picks one. */
    private fun offer(): ByteArray {
        val transforms = mutableListOf<ByteArray>()
        for ((cipher, bits) in listOf(7 to 256, 7 to 128, 5 to 0)) for (hash in listOf(4, 2)) for (group in listOf(14, 19, 5, 2)) {
            transforms += Bytes().apply {
                attribute(1, cipher)
                if (bits > 0) attribute(14, bits)
                attribute(2, hash).attribute(3, 1).attribute(4, group).attribute(11, 1).attribute(12, PHASE_ONE_SECONDS)
            }.done()
        }
        return proposal(ISAKMP, ByteArray(0), 1, transforms)
    }

    private fun Bytes.attribute(type: Int, value: Int) = short(0x8000 or type).short(value)

    /** The body of an SA payload with one proposal. */
    private fun proposal(protocol: Int, spi: ByteArray, id: Int, transforms: List<ByteArray>, ids: List<Int>? = null): ByteArray {
        val t = Bytes()
        transforms.forEachIndexed { i, a ->
            t.byte(if (i == transforms.lastIndex) 0 else 3).byte(0).short(8 + a.size).byte(i + 1).byte(ids?.get(i) ?: id).short(0).add(a)
        }
        val body = t.done()
        return Bytes().int(1).int(1).byte(0).byte(0).short(8 + spi.size + body.size).byte(1).byte(protocol).byte(spi.size).byte(transforms.size)
            .add(spi).add(body).done()
    }

    private class Transform(val number: Int, val id: Int, val attributes: Map<Int, Int>, val raw: ByteArray)
    private class Proposal(val number: Int, val protocol: Int, val spi: ByteArray, val transforms: List<Transform>)

    private fun proposals(sa: ByteArray): List<Proposal> {
        if (sa.size < 8) throw BadPacketException("a damaged IKE message")
        val list = mutableListOf<Proposal>()
        for (p in split(PROPOSAL, sa, 8)) {
            val b = p.body
            val spiSize = b.getByte(2)
            val from = 4 + spiSize
            list += Proposal(b.getByte(0), b.getByte(1), b.copyOfRange(4, from), split(TRANSFORM, b, from).map { t ->
                val attributes = HashMap<Int, Int>()
                var i = 4
                while (i + 4 <= t.body.size) {
                    val type = t.body.getShort(i)
                    val v = t.body.getShort(i + 2)
                    if (type and 0x8000 != 0) {
                        attributes[type and 0x7FFF] = v
                        i += 4
                    } else {
                        if (v == 4 && i + 8 <= t.body.size) attributes[type] = t.body.getInt(i + 4)
                        i += 4 + v
                    }
                }
                Transform(t.body.getByte(0), t.body.getByte(1), attributes, t.body)
            })
        }
        return list
    }

    private fun main(p: PhaseOne, h: IkeHeader, raw: ByteArray) {
        val encrypted = h.flags and ENCRYPTED != 0
        if (encrypted != (p.step == 6)) return
        when (p.step) {
            2 -> {
                val payloads = split(h.next, raw, IkeHeader.SIZE)
                val sa = payloads.firstOrNull { it.type == SA } ?: throw BadPacketException("an IKE message without a choice")
                val a = proposals(sa.body).firstOrNull()?.transforms?.firstOrNull()?.attributes ?: throw BadPacketException("an IKE message without a choice")
                p.suite = Suite(
                    when (a[1]) {
                        7 -> Encryption.AES_CBC
                        5 -> Encryption.TRIPLE_DES
                        else -> throw VpnConfigException("The server chose an IPsec encryption that Tunely doesn't have")
                    },
                    if (a[1] == 5) 24 else (a[14] ?: 128) / 8,
                    if (a[2] == 4) Integrity.SHA256 else Integrity.SHA1,
                )
                p.hash = if (a[2] == 4) "SHA256" else "SHA1"
                p.dh = Dh.of(a[4] ?: 2) ?: throw VpnConfigException("The server chose an IPsec key exchange that Tunely doesn't have")
                if (payloads.none { it.type == VENDOR && it.body.contentEquals(NAT_T) }) {
                    throw VpnConfigException("This server doesn't do IPsec over UDP (NAT traversal), and an app can't connect without it")
                }
                val seconds = a[12]?.takeIf { it > 0 } ?: PHASE_ONE_SECONDS
                p.renewAt = now() + seconds * 850L
                p.theirCookie = h.responderSpi
                p.step = 4
                // Our own address is made to look wrong, which makes the server put everything in UDP.
                val theirs = serverIp?.let { digest(p, p.cookie, p.theirCookie, it, byteArrayOf(1, 0xF4.toByte())) } ?: ByteArray(digest(p).size).also { RANDOM.nextBytes(it) }
                val ours = ByteArray(theirs.size).also { RANDOM.nextBytes(it) }
                ask(message(p, MAIN, 0, listOf(Payload(KE, p.dh!!.public), Payload(NONCE, p.nonce), Payload(NAT_D, theirs), Payload(NAT_D, ours))), phase != null)
            }
            4 -> {
                val payloads = split(h.next, raw, IkeHeader.SIZE)
                p.theirPublic = payloads.firstOrNull { it.type == KE }?.body ?: throw BadPacketException("an IKE message without a key")
                val theirNonce = payloads.firstOrNull { it.type == NONCE }?.body ?: throw BadPacketException("an IKE message without a key")
                val dh = p.dh!!
                val shared = dh.secret(p.theirPublic)
                val suite = p.suite!!
                p.skeyid = mac(p.prf, psk, p.nonce, theirNonce)
                p.skeyidD = mac(p.prf, p.skeyid, shared, p.cookie, p.theirCookie, byteArrayOf(0))
                p.skeyidA = mac(p.prf, p.skeyid, p.skeyidD, shared, p.cookie, p.theirCookie, byteArrayOf(1))
                val e = mac(p.prf, p.skeyid, p.skeyidA, shared, p.cookie, p.theirCookie, byteArrayOf(2))
                p.key = if (e.size >= suite.keyBytes) e.copyOf(suite.keyBytes) else {
                    var k = mac(p.prf, e, byteArrayOf(0))
                    var all = k
                    while (all.size < suite.keyBytes) {
                        k = mac(p.prf, e, k)
                        all += k
                    }
                    all.copyOf(suite.keyBytes)
                }
                p.iv = digest(p, dh.public, p.theirPublic).copyOf(suite.cipher.block)
                val id = Bytes().byte(1).byte(0).short(0).add(ownIp).done()
                val hash = mac(p.prf, p.skeyid, dh.public, p.theirPublic, p.cookie, p.theirCookie, p.offer, id)
                val (m, iv) = sealed(p, MAIN, 0, p.iv, listOf(Payload(ID, id), Payload(HASH, hash)))
                p.iv = iv
                p.step = 6
                ask(m, true)
            }
            6 -> {
                val (payloads, iv) = unseal(p, h, raw, p.iv)
                val id = payloads.firstOrNull { it.type == ID } ?: throw BadPacketException("an answer without a name")
                val hash = payloads.firstOrNull { it.type == HASH } ?: throw BadPacketException("an answer without proof")
                val expected = mac(p.prf, p.skeyid, p.theirPublic, p.dh!!.public, p.theirCookie, p.cookie, p.offer, id.body)
                if (!MessageDigest.isEqual(expected, hash.body)) throw VpnConfigException("The server doesn't know the pre-shared key")
                p.iv = iv
                p.step = 0
                answered()
                if (phase != null) log("IPsec: signed in again")
                phase = p
                next = null
                if (!ready) {
                    log("IPsec: signed in, ${p.suite} and group ${p.dh!!.group}")
                    beginQuickMode(p)
                }
            }
        }
    }

    private fun unseal(p: PhaseOne, h: IkeHeader, raw: ByteArray, iv: ByteArray): Pair<List<Payload>, ByteArray> {
        val data = raw.copyOfRange(IkeHeader.SIZE, raw.size)
        val block = p.suite!!.cipher.block
        if (h.flags and ENCRYPTED == 0 || data.isEmpty() || data.size % block != 0) throw BadPacketException("an IKE message that isn't encrypted")
        return split(h.next, crypt(p, Cipher.DECRYPT_MODE, iv, data)) to data.copyOfRange(data.size - block, data.size)
    }

    // ---- Phase two: keys for ESP ----

    private fun attributes(suite: Suite): ByteArray = Bytes().apply {
        attribute(1, 1).attribute(2, PHASE_TWO_SECONDS).attribute(4, UDP_TRANSPORT)
        attribute(5, when (suite.integrity) {
            Integrity.SHA256 -> 5
            Integrity.SHA1 -> 2
            else -> 1
        })
        if (suite.cipher == Encryption.AES_CBC) attribute(6, suite.keyBytes * 8)
    }.done()

    private fun beginQuickMode(p: PhaseOne) {
        val id = messageId()
        val q = QuickMode(id, firstIv(p, id), ours = true)
        quick[id] = q
        val sa = proposal(ESP, int4(q.spi), 0, ESP_SUITES.map(::attributes), ESP_SUITES.map { if (it.cipher == Encryption.AES_CBC) 12 else 3 })
        val rest = listOf(Payload(SA, sa), Payload(NONCE, q.nonce), Payload(ID, udp(ownIp)), Payload(ID, udp(serverIp ?: ByteArray(4))))
        val hash = mac(p.prf, p.skeyidA, int4(id), join(rest))
        val (m, iv) = sealed(p, QUICK, id, q.iv, listOf(Payload(HASH, hash)) + rest)
        q.iv = iv
        ask(m, true)
    }

    /** "UDP port 1701 at this address". */
    private fun udp(ip: ByteArray): ByteArray = Bytes().byte(1).byte(17).short(L2TP_PORT).add(ip).done()

    private fun quick(p: PhaseOne, h: IkeHeader, raw: ByteArray) {
        val q = quick[h.messageId] ?: QuickMode(h.messageId, firstIv(p, h.messageId), ours = false)
        if (q.done) return
        val (payloads, iv) = unseal(p, h, raw, q.iv)
        val hash = payloads.firstOrNull()?.takeIf { it.type == HASH }?.body ?: throw BadPacketException("an IKE message without proof")
        val rest = join(payloads.drop(1))
        val expected = when {
            q.ours -> mac(p.prf, p.skeyidA, int4(q.id), q.nonce, rest)
            q.theirSpi == 0 -> mac(p.prf, p.skeyidA, int4(q.id), rest)
            else -> mac(p.prf, p.skeyidA, byteArrayOf(0), int4(q.id), q.theirNonce, q.nonce)
        }
        if (!MessageDigest.isEqual(expected, hash)) throw BadPacketException("a forged IKE message")
        q.iv = iv
        if (!q.ours && q.theirSpi != 0) {
            // The server has our half: its question is settled.
            q.done = true
            return use(p, q)
        }
        val sa = payloads.firstOrNull { it.type == SA } ?: throw BadPacketException("an IKE message without a choice")
        q.theirNonce = payloads.firstOrNull { it.type == NONCE }?.body ?: throw BadPacketException("an IKE message without a nonce")
        val offered = proposals(sa.body).filter { it.protocol == ESP && it.spi.size == 4 }
        val (choice, transform) = offered.firstNotNullOfOrNull { o -> o.transforms.firstOrNull { suite(it) != null && it.attributes[4] in TRANSPORT }?.let { o to it } }
            ?: throw BadPacketException("a request for keys that Tunely doesn't have")
        q.suite = suite(transform)
        q.theirSpi = choice.spi.getInt(0)
        if (q.ours) {
            val (m, last) = sealed(p, QUICK, q.id, q.iv, listOf(Payload(HASH, mac(p.prf, p.skeyidA, byteArrayOf(0), int4(q.id), q.nonce, q.theirNonce))))
            q.iv = last
            q.done = true
            answered()
            out(m, true)
            return use(p, q)
        }
        // The server renews the keys. It gets its own words back, with our half.
        quick[q.id] = q
        val body = Bytes().int(1).int(1).byte(0).byte(0).short(12 + 4 + transform.raw.size).byte(choice.number).byte(ESP).byte(4).byte(1)
            .int(q.spi).byte(0).byte(0).short(4 + transform.raw.size).add(transform.raw).done()
        val answer = mutableListOf(Payload(SA, body), Payload(NONCE, q.nonce))
        payloads.firstOrNull { it.type == KE }?.let {
            val dh = Dh.of(transform.attributes[3] ?: 0) ?: throw BadPacketException("a request for keys that Tunely doesn't have")
            q.shared = dh.secret(it.body)
            answer += Payload(KE, dh.public)
        }
        answer += payloads.filter { it.type == ID }
        val (m, last) = sealed(p, QUICK, q.id, q.iv, listOf(Payload(HASH, mac(p.prf, p.skeyidA, int4(q.id), q.theirNonce, join(answer)))) + answer)
        q.iv = last
        out(m, true)
    }

    private fun suite(t: Transform): Suite? {
        val integrity = when (t.attributes[5]) {
            1 -> Integrity.MD5
            2 -> Integrity.SHA1
            5 -> Integrity.SHA256
            else -> return null
        }
        return when (t.id) {
            3 -> Suite(Encryption.TRIPLE_DES, 24, integrity)
            12 -> Suite(Encryption.AES_CBC, (t.attributes[6] ?: 128) / 8, integrity)
            else -> null
        }
    }

    private fun use(p: PhaseOne, q: QuickMode) {
        fun esp(spi: Int): Esp {
            val suite = q.suite!!
            val size = suite.cipherSecret + suite.integritySecret
            val seed = concat(q.shared, byteArrayOf(ESP.toByte()), int4(spi), if (q.ours) q.nonce else q.theirNonce, if (q.ours) q.theirNonce else q.nonce)
            var k = mac(p.prf, p.skeyidD, seed)
            var all = k
            while (all.size < size) {
                k = mac(p.prf, p.skeyidD, k, seed)
                all += k
            }
            return Esp(spi, suite, all)
        }
        log(if (ready) "IPsec: new keys" else "IPsec: tunnel ready, ${q.suite}")
        ready = true
        onKeys(esp(q.spi), esp(q.theirSpi))
    }

    // ---- Everything else the server says ----

    private fun info(p: PhaseOne, h: IkeHeader, raw: ByteArray) {
        if (h.flags and ENCRYPTED == 0) {
            // Anyone could have sent this, so it is only believed while there is nothing to lose.
            if (p.step == 0 || phase != null) return
            val n = split(h.next, raw, IkeHeader.SIZE).firstOrNull { it.type == NOTIFY }?.body?.takeIf { it.size >= 8 } ?: return
            when (val code = n.getShort(6)) {
                14 -> throw VpnConfigException("The server accepts none of the IPsec encryptions that Tunely offers")
                in 1..30 -> if (p.step == 6) fail(IOException(WRONG_KEY)) else log("IPsec: the server answered with error $code")
            }
            return
        }
        if (p.skeyidA.isEmpty()) return
        val (payloads, _) = unseal(p, h, raw, firstIv(p, h.messageId))
        val hash = payloads.firstOrNull()?.takeIf { it.type == HASH }?.body ?: throw BadPacketException("an IKE message without proof")
        val rest = payloads.drop(1)
        if (!MessageDigest.isEqual(mac(p.prf, p.skeyidA, int4(h.messageId), join(rest)), hash)) throw BadPacketException("a forged IKE message")
        for (x in rest) when (x.type) {
            NOTIFY -> {
                if (x.body.size < 8) continue
                val from = 8 + x.body.getByte(5)
                when (val code = x.body.getShort(6)) {
                    ARE_YOU_THERE -> inform(p, Payload(NOTIFY, Bytes().int(1).byte(ISAKMP).byte(16).short(HERE_I_AM).add(p.cookie).add(p.theirCookie).add(x.body.copyOfRange(from, x.body.size)).done()))
                    14, 18 -> if (!ready) fail(VpnConfigException("The server accepts the pre-shared key, but not the tunnel (error $code)"))
                    in 1..30 -> log("IPsec: the server answered with error $code")
                }
            }
            DELETE -> {
                if (x.body.size < 8) continue
                val size = x.body.getByte(5)
                if (x.body.getByte(4) == ESP && size == 4) {
                    for (i in 0 until x.body.getShort(6)) if (12 + i * 4 <= x.body.size) onDelete(x.body.getInt(8 + i * 4))
                } else if (p === phase && next == null) {
                    if (!ready) fail(IOException("The server ended the IPsec sign-in")) else beginPhaseOne()
                }
            }
        }
    }

    private fun fail(e: Exception) {
        if (failure == null) failure = e
        pending = null
    }

    private fun nonce() = ByteArray(32).also { RANDOM.nextBytes(it) }
    private fun messageId(): Int {
        while (true) RANDOM.nextInt().let { if (it != 0 && it !in quick) return it }
    }

    private companion object {
        val RANDOM = SecureRandom()
        const val MAX_TRIES = 6
        const val WRONG_KEY = "The server didn't accept the pre-shared key, so the key is probably wrong"
        const val L2TP_PORT = 1701
        const val VERSION = 0x10
        const val ENCRYPTED = 1
        const val PHASE_ONE_SECONDS = 28_800
        const val PHASE_TWO_SECONDS = 3_600

        const val MAIN = 2
        const val INFO = 5
        const val QUICK = 32

        const val SA = 1
        const val PROPOSAL = 2
        const val TRANSFORM = 3
        const val KE = 4
        const val ID = 5
        const val HASH = 8
        const val NONCE = 10
        const val NOTIFY = 11
        const val DELETE = 12
        const val VENDOR = 13
        const val NAT_D = 20

        const val ISAKMP = 1
        const val ESP = 3

        const val ARE_YOU_THERE = 36136
        const val HERE_I_AM = 36137

        /** Transport mode inside UDP, by the standard's number, its drafts', and plainly. */
        const val UDP_TRANSPORT = 4
        val TRANSPORT = listOf(UDP_TRANSPORT, 61444, 2)

        val ESP_SUITES = listOf(
            Suite(Encryption.AES_CBC, 32, Integrity.SHA256), Suite(Encryption.AES_CBC, 32, Integrity.SHA1),
            Suite(Encryption.AES_CBC, 16, Integrity.SHA256), Suite(Encryption.AES_CBC, 16, Integrity.SHA1),
            Suite(Encryption.TRIPLE_DES, 24, Integrity.SHA1), Suite(Encryption.TRIPLE_DES, 24, Integrity.MD5),
        )

        private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        /** "I know RFC 3947" and "I answer whether I am still there". */
        val NAT_T = bytes("4a131c81070358455c5728f20e95452f")
        val DPD = bytes("afcad71368a1f1c96b8696fc77570100")
    }
}
