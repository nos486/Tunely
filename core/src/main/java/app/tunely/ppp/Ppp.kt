package app.tunely.ppp

import app.tunely.tunnel.Bytes
import app.tunely.tunnel.TunnelAddress
import app.tunely.tunnel.VpnConfigException
import app.tunely.tunnel.getByte
import app.tunely.tunnel.getShort
import app.tunely.tunnel.putInt
import app.tunely.tunnel.putShort
import java.io.IOException
import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * The client's end of a PPP link (RFC 1661), which L2TP and SSTP carry: agrees on how to sign in,
 * signs in, and is given an address. IPv4 only, without compression.
 *
 * Not thread safe: whoever owns it calls [receive] and [tick] under one lock.
 */
class Ppp(
    private val username: String,
    private val password: String,
    /** The largest packet we want to be sent. */
    private val mru: Int,
    /** Sends a frame. */
    private val send: (ByteArray) -> Unit,
    /** The server has accepted the password; the address comes next. */
    private val onSignedIn: () -> Unit = {},
    private val log: (String) -> Unit = {},
) {
    /** Set once packets can flow. */
    var address: TunnelAddress? = null
        private set

    /** Why the link is over, or null while it isn't. */
    var failure: Exception? = null
        private set

    /** After a sign-in with MS-CHAPv2. SSTP ties its TLS connection to these keys. */
    var signIn: MsChap.Answer? = null
        private set

    private var peerMru = mru
    private var authenticated = false
    private var askedForSignIn = false
    private var challenge: ByteArray? = null
    private var lastPap: ByteArray? = null
    private var heardAt = 0L
    private var pinged = 0

    private val magic = RANDOM.nextInt()
    private var ip = ByteArray(4)
    private var dns1: ByteArray? = ByteArray(4)
    private var dns2: ByteArray? = ByteArray(4)
    private var askMru = true
    private var askMagic = true

    /** One of the two negotiations, for the link and for the address. Each side asks until the other agrees. */
    private inner class Negotiation(val protocol: Int, val options: () -> ByteArray) {
        var id = 0
        var agreed = false
        var agreedToPeer = false
        var sentAt = 0L
        var tries = 0
        val open get() = agreed && agreedToPeer

        fun ask(now: Long) {
            id = id + 1 and 0xFF
            sentAt = now
            control(protocol, REQUEST, id, options())
        }

        fun tick(now: Long) {
            // A server may need a moment before it listens, so the first repeats come soon.
            if (agreed || sentAt == 0L || now - sentAt < if (tries < 3) SOON_MS else RETRY_MS) return
            if (++tries > MAX_TRIES) fail(IOException("The server stopped answering while connecting"))
            else ask(now)
        }
    }

    private val lcp = Negotiation(LCP) {
        Bytes().apply {
            if (askMru) byte(1).byte(4).short(mru)
            if (askMagic) byte(5).byte(6).int(magic)
        }.done()
    }
    private val ipcp = Negotiation(IPCP) {
        Bytes().apply {
            byte(3).byte(6).add(ip)
            dns1?.let { byte(129).byte(6).add(it) }
            dns2?.let { byte(131).byte(6).add(it) }
        }.done()
    }

    fun start(now: Long) {
        heardAt = now
        lcp.ask(now)
    }

    /** Call about once a second: repeats what got no answer, and checks that the server is still there. */
    fun tick(now: Long) {
        if (failure != null) return
        lcp.tick(now)
        ipcp.tick(now)
        if (lcp.open && !authenticated && now - heardAt > SIGN_IN_MS) return fail(IOException("The server never answered the sign-in"))
        if (address == null || now - heardAt < PING_MS + pinged * PING_AGAIN_MS) return
        if (pinged >= MAX_PINGS) return fail(IOException("The server has been silent for ${(now - heardAt) / 1000} s"))
        pinged++
        control(LCP, ECHO, pinged, ByteArray(4).also { it.putInt(0, magic) })
    }

    /** Any sign of life outside PPP, such as an answer of the protocol below. */
    fun heard(now: Long) {
        heardAt = now
        pinged = 0
    }

    /** Says goodbye. */
    fun stop() {
        if (failure == null) control(LCP, TERMINATE, 1, ByteArray(0))
    }

    /** Handles a frame. If it holds an IP packet, returns where that starts, otherwise -1. */
    fun receive(b: ByteArray, offset: Int, length: Int, now: Long): Int {
        var i = offset
        val end = offset + length
        if (end - i >= 2 && b.getByte(i) == 0xFF && b.getByte(i + 1) == 3) i += 2
        if (end - i < 2) return -1
        val protocol = if (b.getByte(i) and 1 == 1) b.getByte(i++) else b.getShort(i).also { i += 2 }
        heard(now)
        if (protocol == IP) return if (address != null && end - i >= 20) i else -1
        if (failure != null) return -1
        if (end - i < 4) return -1
        val code = b.getByte(i)
        val id = b.getByte(i + 1)
        val size = b.getShort(i + 2)
        if (size < 4 || i + size > end) return -1
        val data = b.copyOfRange(i + 4, i + size)
        when (protocol) {
            LCP -> lcp(code, id, data, now)
            IPCP -> ipcp(code, id, data, now)
            CHAP -> chap(code, id, data, now)
            PAP -> pap(code, data, now)
            // Compression, encryption, IPv6 and the like: we don't speak it.
            else -> if (lcp.open) control(LCP, PROTOCOL_REJECT, id, Bytes().short(protocol).add(b.copyOfRange(i, i + size)).done())
        }
        return -1
    }

    // ---- The link ----

    private fun lcp(code: Int, id: Int, data: ByteArray, now: Long) {
        when (code) {
            REQUEST -> {
                val options = options(data) ?: return
                val refused = options.filter { it.type !in KNOWN_LCP }
                val auth = options.firstOrNull { it.type == 3 }
                val wanted = auth?.value
                when {
                    refused.isNotEmpty() -> control(LCP, REJECT, id, refused.joined())
                    wanted != null && !canSignIn(wanted) -> {
                        log("The server suggests a way to sign in that Tunely doesn't have (${wanted.hex()}). Asking for MS-CHAPv2")
                        control(LCP, NAK, id, byteArrayOf(3, 5, 0xC2.toByte(), 0x23, 0x81.toByte()))
                    }
                    else -> {
                        options.firstOrNull { it.type == 1 && it.value.size == 2 }?.let { peerMru = it.value.getShort(0) }
                        askedForSignIn = wanted != null
                        way = wanted ?: ByteArray(0)
                        lcp.agreedToPeer = true
                        control(LCP, ACK, id, data)
                        // A new request in a running link starts everything over.
                        if (address != null) return fail(IOException("The server restarted the link"))
                        linkOpen(now)
                    }
                }
            }
            ACK -> if (id == lcp.id && !lcp.agreed) {
                lcp.agreed = true
                linkOpen(now)
            }
            NAK, REJECT -> if (id == lcp.id && !lcp.agreed) {
                options(data)?.forEach {
                    if (it.type == 1) askMru = false
                    if (it.type == 5) askMagic = false
                }
                if (++lcp.tries > MAX_TRIES) fail(IOException("Could not agree with the server on a link")) else lcp.ask(now)
            }
            TERMINATE -> {
                control(LCP, TERMINATE_ACK, id, ByteArray(0))
                val why = data.decodeToString().filter { it in ' '..'~' }.take(100)
                fail(IOException("The server ended the connection" + if (why.isBlank()) "" else " ($why)"))
            }
            ECHO -> if (lcp.open) control(LCP, ECHO_REPLY, id, ByteArray(4).also { it.putInt(0, magic) } + data.drop(4))
            PROTOCOL_REJECT -> if (data.size >= 2 && data.getShort(0) == IPCP) fail(VpnConfigException("The server carries no IPv4"))
        }
    }

    private var way = ByteArray(0)

    private fun canSignIn(auth: ByteArray): Boolean =
        auth.size >= 2 && (auth.getShort(0) == PAP || auth.size == 3 && auth.getShort(0) == CHAP && auth.getByte(2) in listOf(MD5, MSCHAP2))

    private fun linkOpen(now: Long) {
        if (!lcp.open || authenticated) return
        if (!askedForSignIn) return signedIn(now)
        if (way.getShort(0) == PAP) {
            log("Signing in with PAP")
            needPassword()
            if (failure != null) return
            val u = username.toByteArray()
            val p = password.toByteArray()
            lastPap = Bytes().byte(u.size).add(u).byte(p.size).add(p).done().also { control(PAP, 1, 1, it) }
        } else log("Signing in with ${if (way.getByte(2) == MD5) "CHAP" else "MS-CHAPv2"}")
    }

    private fun needPassword() {
        if (username.isEmpty()) fail(VpnConfigException("This server needs a username and password"))
        else if (username.toByteArray().size > 255 || password.toByteArray().size > 255) fail(VpnConfigException("The username or password is too long"))
    }

    private fun pap(code: Int, data: ByteArray, now: Long) {
        if (lastPap == null || authenticated) return
        if (code == 2) signedIn(now) else if (code == 3) refused(data.drop(1).toByteArray().decodeToString())
    }

    private fun chap(code: Int, id: Int, data: ByteArray, now: Long) {
        when (code) {
            1 -> {
                val n = data.firstOrNull()?.toInt()?.and(0xFF) ?: return
                if (!askedForSignIn || way.size != 3 || data.size < 1 + n) return
                needPassword()
                if (failure != null) return
                val theirs = data.copyOfRange(1, 1 + n)
                val value = if (way.getByte(2) == MD5) {
                    // Some servers repeat this now and then during the connection.
                    MessageDigest.getInstance("MD5").run {
                        update(id.toByte())
                        update(password.toByteArray())
                        digest(theirs)
                    }
                } else {
                    if (n != 16) return fail(IOException("The server's sign-in question is damaged"))
                    val same = challenge?.takeIf { it.copyOf(16).contentEquals(theirs) }
                    val ours = same?.copyOfRange(16, 32) ?: ByteArray(16).also { RANDOM.nextBytes(it) }
                    challenge = theirs + ours
                    val answer = MsChap.answer(username, password, theirs, ours)
                    signIn = answer
                    ours + ByteArray(8) + answer.response + 0
                }
                control(CHAP, 2, id, Bytes().byte(value.size).add(value).add(username.toByteArray()).done())
            }
            3 -> {
                val proof = signIn?.expected
                if (way.size == 3 && way.getByte(2) == MSCHAP2) {
                    if (proof == null) return
                    if (!data.decodeToString().contains(proof, ignoreCase = true)) {
                        return fail(VpnConfigException("The server doesn't know your password, so it may not be the real one"))
                    }
                }
                if (!authenticated) signedIn(now)
            }
            4 -> refused(data.decodeToString())
        }
    }

    private fun refused(message: String) {
        val why = when (Regex("E=(\\d+)").find(message)?.groupValues?.get(1)) {
            "646" -> "not allowed at this hour"
            "647" -> "the account is disabled"
            "648" -> "the password has expired"
            "649" -> "the account may not dial in"
            else -> message.filter { it in ' '..'~' }.takeIf { it.isNotBlank() && "E=" !in it }?.take(100)
        }
        fail(VpnConfigException("Login failed: check the username and password" + if (why == null) "" else " ($why)"))
    }

    private fun signedIn(now: Long) {
        authenticated = true
        onSignedIn()
        ipcp.ask(now)
    }

    // ---- The address ----

    private fun ipcp(code: Int, id: Int, data: ByteArray, now: Long) {
        // Some servers start on this just before their last word on the sign-in.
        if (!lcp.open) return
        when (code) {
            REQUEST -> {
                val options = options(data) ?: return
                val refused = options.filter { it.type != 3 || it.value.size != 4 }
                if (refused.isNotEmpty()) return control(IPCP, REJECT, id, refused.joined())
                ipcp.agreedToPeer = true
                control(IPCP, ACK, id, data)
                addressAgreed()
            }
            ACK -> if (id == ipcp.id && !ipcp.agreed) {
                if (ip.all { it.toInt() == 0 }) return fail(IOException("The server gave this phone no address"))
                ipcp.agreed = true
                addressAgreed()
            }
            NAK -> if (id == ipcp.id && !ipcp.agreed) {
                options(data)?.filter { it.value.size == 4 }?.forEach {
                    if (it.type == 3) ip = it.value
                    if (it.type == 129 && dns1 != null) dns1 = it.value
                    if (it.type == 131 && dns2 != null) dns2 = it.value
                }
                again(now)
            }
            REJECT -> if (id == ipcp.id && !ipcp.agreed) {
                options(data)?.forEach {
                    if (it.type == 3) return fail(IOException("The server gave this phone no address"))
                    if (it.type == 129) dns1 = null
                    if (it.type == 131) dns2 = null
                }
                again(now)
            }
            TERMINATE -> {
                control(IPCP, TERMINATE_ACK, id, ByteArray(0))
                fail(IOException("The server ended the connection"))
            }
        }
    }

    private fun again(now: Long) {
        if (++ipcp.tries > MAX_TRIES) fail(IOException("Could not agree with the server on an address")) else ipcp.ask(now)
    }

    private fun addressAgreed() {
        if (!ipcp.open || address != null) return
        val dns = listOfNotNull(dns1, dns2).filter { d -> d.any { it.toInt() != 0 } }.map(::text).distinct()
        address = TunnelAddress(text(ip), dns, peerMru.coerceIn(576, mru))
    }

    private fun text(ip: ByteArray): String = InetAddress.getByAddress(ip).hostAddress!!

    // ---- Frames ----

    private class Option(val type: Int, val value: ByteArray)

    private fun options(data: ByteArray): List<Option>? {
        val list = mutableListOf<Option>()
        var i = 0
        while (i < data.size) {
            if (i + 2 > data.size) return null
            val n = data.getByte(i + 1)
            if (n < 2 || i + n > data.size) return null
            list += Option(data.getByte(i), data.copyOfRange(i + 2, i + n))
            i += n
        }
        return list
    }

    private fun List<Option>.joined(): ByteArray = Bytes().also { b -> forEach { b.byte(it.type).byte(it.value.size + 2).add(it.value) } }.done()

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    private fun control(protocol: Int, code: Int, id: Int, data: ByteArray) {
        val f = ByteArray(HEAD + 4 + data.size)
        header(f, 0, protocol)
        f[HEAD] = code.toByte()
        f[HEAD + 1] = id.toByte()
        f.putShort(HEAD + 2, 4 + data.size)
        data.copyInto(f, HEAD + 4)
        send(f)
    }

    private fun fail(e: Exception) {
        if (failure == null) failure = e
    }

    companion object {
        /** Room to leave in front of an IP packet for [ipHeader]. */
        const val HEAD = 4

        /** Makes the frame of an IP packet, in the [HEAD] bytes at [at]. */
        fun ipHeader(b: ByteArray, at: Int) = header(b, at, IP)

        private fun header(b: ByteArray, at: Int, protocol: Int) {
            b[at] = 0xFF.toByte()
            b[at + 1] = 3
            b.putShort(at + 2, protocol)
        }

        private val RANDOM = SecureRandom()
        private const val SOON_MS = 1000L
        private const val RETRY_MS = 3000L
        private const val MAX_TRIES = 12
        private const val SIGN_IN_MS = 30_000L
        private const val PING_MS = 20_000L
        private const val PING_AGAIN_MS = 5_000L
        private const val MAX_PINGS = 4

        private const val IP = 0x0021
        private const val IPCP = 0x8021
        private const val LCP = 0xC021
        private const val PAP = 0xC023
        private const val CHAP = 0xC223
        private const val MD5 = 5
        private const val MSCHAP2 = 0x81

        private const val REQUEST = 1
        private const val ACK = 2
        private const val NAK = 3
        private const val REJECT = 4
        private const val TERMINATE = 5
        private const val TERMINATE_ACK = 6
        private const val PROTOCOL_REJECT = 8
        private const val ECHO = 9
        private const val ECHO_REPLY = 10

        /** MRU, character map, sign-in, magic number, and two ways to shorten headers, which [receive] reads. */
        private val KNOWN_LCP = listOf(1, 2, 3, 5, 7, 8)
    }
}
