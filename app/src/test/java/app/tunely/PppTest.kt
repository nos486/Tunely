package app.tunely

import app.tunely.ipsec.Dh
import app.tunely.ipsec.Encryption
import app.tunely.ipsec.Esp
import app.tunely.ipsec.Integrity
import app.tunely.ipsec.Suite
import app.tunely.ppp.MsChap
import app.tunely.ppp.Ppp
import app.tunely.sstp.SstpClient
import app.tunely.tunnel.BadPacketException
import app.tunely.tunnel.Bytes
import app.tunely.tunnel.Dialer
import app.tunely.tunnel.PacketPipe
import app.tunely.tunnel.ServerTrust
import app.tunely.tunnel.UntrustedServerException
import app.tunely.tunnel.VpnConfigException
import app.tunely.tunnel.getByte
import app.tunely.tunnel.getShort
import app.tunely.tunnel.hmac
import app.tunely.tunnel.httpLine
import app.tunely.tunnel.putShort
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.concurrent.thread

/** The parts under L2TP and SSTP: PPP, its sign-in, and IPsec's packets. */
class PppTest {
    private fun bytes(hex: String) = hex.filter { it != ' ' }.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun answersLikeTheStandardsExamples() {
        // RFC 2759, 9.2, and RFC 3079, 3.5.3.
        val a = MsChap.answer("User", "clientPass", bytes("5B5D7C7D7B3F2F3E3C2C602132262628"), bytes("21402324255E262A28295F2B3A337C7E"))
        assertArrayEquals(bytes("82309ECD8D708B5EA08FAA3981CD83544233114A3D85D6DF"), a.response)
        assertEquals("S=407A5589115FD0D6209F510FE9C04566932CDA56", a.expected)
        assertArrayEquals(bytes("8B7CDC149B993A1BA118CB153F56DCCB"), a.key(server = true, sending = true))
        assertArrayEquals(a.key(server = true, sending = true), a.key(server = false, sending = false))
        assertArrayEquals(a.key(server = true, sending = false), a.key(server = false, sending = true))
    }

    /** The other end of a PPP link, for user "ali" with password "secret". */
    private class Server(private val way: String, private val firstWay: String = way, private val send: (ByteArray) -> Unit) {
        val challenge = ByteArray(16) { (it * 7).toByte() }
        var keys = ByteArray(32)
        var asked = way
        var over = false

        private fun frame(protocol: Int, code: Int, id: Int, data: ByteArray) =
            send(Bytes().short(0xFF03).short(protocol).byte(code).byte(id).short(4 + data.size).add(data).done())

        private fun ask(way: String) {
            asked = way
            val auth = when (way) {
                "pap" -> byteArrayOf(3, 4, 0xC0.toByte(), 0x23)
                "md5" -> byteArrayOf(3, 5, 0xC2.toByte(), 0x23, 5)
                "eap" -> byteArrayOf(3, 4, 0xC2.toByte(), 0x27)
                else -> byteArrayOf(3, 5, 0xC2.toByte(), 0x23, 0x81.toByte())
            }
            frame(0xC021, 1, 9, byteArrayOf(1, 4, 5, 0x78) + auth + byteArrayOf(5, 6, 1, 2, 3, 4))
        }

        private fun accept(ok: Boolean, protocol: Int, id: Int, message: String) {
            frame(protocol, (if (protocol == 0xC023) 2 else 3) + if (ok) 0 else 1, id, (if (protocol == 0xC023) byteArrayOf(0) else ByteArray(0)) + message.toByteArray())
            if (ok) frame(0x8021, 1, 1, byteArrayOf(2, 6, 0, 0x2D, 1, 1, 3, 6, 10, 0, 0, 1))
        }

        fun receive(f: ByteArray) {
            val protocol = f.getShort(2)
            val code = f.getByte(4)
            val id = f.getByte(5)
            val data = f.copyOfRange(8, f.size)
            when (protocol) {
                0xC021 -> when (code) {
                    1 -> {
                        frame(0xC021, 2, id, data)
                        ask(firstWay)
                    }
                    2 -> if (asked != "pap") frame(0xC223, 1, 4, byteArrayOf(16) + challenge + "srv".toByteArray())
                    3 -> ask(way)
                    5 -> over = true
                }
                0xC023 -> accept(String(data) == "\u0003ali\u0006secret", 0xC023, id, "")
                0xC223 -> {
                    assertEquals("ali", String(data, 1 + data[0], data.size - 1 - data[0]))
                    if (asked == "md5") {
                        val right = MessageDigest.getInstance("MD5").digest(byteArrayOf(4) + "secret".toByteArray() + challenge)
                        accept(right.contentEquals(data.copyOfRange(1, 17)), 0xC223, id, "")
                    } else {
                        val a = MsChap.answer("ali", "secret", challenge, data.copyOfRange(1, 17))
                        keys = a.key(server = true, sending = false) + a.key(server = true, sending = true)
                        val ok = a.response.contentEquals(data.copyOfRange(25, 49))
                        accept(ok, 0xC223, id, if (ok) "${a.expected} M=welcome" else "E=691 R=0 V=3")
                    }
                }
                0x8021 -> when (code) {
                    1 -> if (data[2].toInt() == 0) frame(0x8021, 3, id, bytesOf(3, 6, 10, 0, 0, 7, 129, 6, 10, 0, 0, 53, 131, 6, 10, 0, 0, 53)) else frame(0x8021, 2, id, data)
                    // Van Jacobson compression, which we don't have. Without it, then.
                    4 -> frame(0x8021, 1, 2, bytesOf(3, 6, 10, 0, 0, 1))
                }
            }
        }

        private fun bytesOf(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    }

    private fun talk(way: String, firstWay: String = way, password: String = "secret"): Ppp {
        val toServer = ArrayDeque<ByteArray>()
        val toClient = ArrayDeque<ByteArray>()
        val ppp = Ppp("ali", password, 1400, { toServer += it })
        val server = Server(way, firstWay) { toClient += it }
        ppp.start(0)
        while (toServer.isNotEmpty() || toClient.isNotEmpty()) {
            toServer.removeFirstOrNull()?.let(server::receive)
            toClient.removeFirstOrNull()?.let { assertEquals(-1, ppp.receive(it, 0, it.size, 0)) }
        }
        return ppp
    }

    @Test
    fun signsInEveryWayItKnows() {
        for ((way, first) in listOf("pap" to "pap", "md5" to "md5", "mschap" to "mschap", "mschap" to "eap")) {
            val ppp = talk(way, first)
            assertNull(way, ppp.failure)
            val a = ppp.address!!
            assertEquals("10.0.0.7", a.ip)
            assertEquals(listOf("10.0.0.53"), a.dns)
            assertTrue(talk(way, first, "wrong").failure is VpnConfigException)
        }
    }

    @Test
    fun noticesAServerThatIsGone() {
        val ppp = talk("mschap")
        for (t in 0L..60_000L step 500) ppp.tick(t)
        assertTrue(ppp.failure!!.message!!.startsWith("The server has been silent"))
    }

    @Test
    fun survivesNonsense() {
        val random = kotlin.random.Random(1)
        repeat(20_000) {
            val ppp = Ppp("ali", "secret", 1400, {})
            ppp.start(0)
            val f = random.nextBytes(random.nextInt(40))
            if (f.size > 4 && random.nextBoolean()) f.putShort(0, listOf(0xC021, 0x8021, 0xC223, 0xC023, 0x21).random(random))
            if (f.size > 6 && random.nextBoolean()) f.putShort(4, f.size - 2)
            ppp.receive(f, 0, f.size, 0)
        }
    }

    @Test
    fun espGivesBackWhatWentIn() {
        val suites = listOf(
            Suite(Encryption.AES_CBC, 32, Integrity.SHA256), Suite(Encryption.AES_CBC, 16, Integrity.SHA1),
            Suite(Encryption.TRIPLE_DES, 24, Integrity.MD5), Suite(Encryption.AES_GCM, 32, Integrity.SHA256), Suite(Encryption.AES_CBC, 32, Integrity.SHA512),
        )
        for (suite in suites) {
            val secret = ByteArray(suite.cipherSecret + suite.integritySecret) { (it * 3 + 1).toByte() }
            val out = Esp(0x12345678, suite, secret)
            val back = Esp(0x12345678, suite, secret)
            for (n in listOf(1, 2, 13, 14, 15, 16, 20, 1400)) {
                val b = ByteArray(40 + n + Esp.TAILROOM)
                for (i in 0 until n) b[40 + i] = i.toByte()
                val length = out.seal(b, 40, n, 17)
                val at = 40 - out.headroom
                val copy = b.copyOf()
                val r = back.open(b, at, length)
                assertEquals(40 until 40 + n, r)
                assertEquals(17, back.kind)
                for (i in 0 until n) assertEquals(i.toByte(), b[40 + i])
                // Again, and changed: neither gets through.
                assertThrows(BadPacketException::class.java) { back.open(copy.copyOf(), at, length) }
                copy[at + length - 1] = (copy[at + length - 1] + 1).toByte()
                assertThrows(BadPacketException::class.java) { back.open(copy, at, length) }
            }
        }
    }

    @Test
    fun bothSidesOfAKeyExchangeAgree() {
        for (group in listOf(2, 5, 14, 15, 19, 20)) {
            val a = Dh.of(group)!!
            val b = Dh.of(group)!!
            assertArrayEquals("group $group", a.secret(b.public), b.secret(a.public))
            assertThrows(IllegalArgumentException::class.java) { a.secret(ByteArray(a.public.size)) }
        }
        assertNull(Dh.of(99))
    }

    // ---- SSTP, against a small server ----

    private val store = KeyStore.getInstance("PKCS12").apply {
        load(Base64.getMimeDecoder().decode("""
        MIID1gIBAzCCA4AGCSqGSIb3DQEHAaCCA3EEggNtMIIDaTCCASAGCSqGSIb3DQEHAaCCAREEggENMIIBCTCCAQUGCyqGSIb3DQEMCgECoIG9MI
        G6MGYGCSqGSIb3DQEFDTBZMDgGCSqGSIb3DQEFDDArBBTubhNe1jkfHumuINmcsN6TtpgWkQICJxACASAwDAYIKoZIhvcNAgkFADAdBglghkgB
        ZQMEASoEEDD5VyfvNuWQRMwAq9JDBtQEUMBq8Tb22F+nOxR5EI+StyWEa6dmvXWav9gOYO2mg38Kzm0b2hl81GPRtsF9e+EhTIyAT3GC+1wxKf
        MdXSlgRGllcJc0rF+2ghmMy5TiFLvBMTYwEQYJKoZIhvcNAQkUMQQeAgBhMCEGCSqGSIb3DQEJFTEUBBJUaW1lIDE3OTc5NDk1NTUzODIwggJB
        BgkqhkiG9w0BBwagggIyMIICLgIBADCCAicGCSqGSIb3DQEHATBmBgkqhkiG9w0BBQ0wWTA4BgkqhkiG9w0BBQwwKwQUiUXqYg8vPGj5jrQlw8
        KfkotGwoICAicQAgEgMAwGCCqGSIb3DQIJBQAwHQYJYIZIAWUDBAEqBBD9TkXYw1V0wbc7zGufwiU3gIIBsBNz0s2Qq2r/oxUrzlz1u4c/inPE
        DlXcosYwqQ5BXqsKVusheITplIMJGJiwOJrQCzP77Tzeqe9Sz7C8kEZCTw5sAToz+Hc9UaulOUQlc+gUi/9P08ezWcRmRbg0bNtwfhnqfHhCaN
        Gj++94FydFLMKldXdYgAWqZgvIqMuthNgVBhYzS9dsVkb6620l1BXJorNAe+2Pu1Po1U0AvFbD6nUPsI+P1clF3wu54aoPaA/6VJT9Ga9/0vHy
        EzeKEAQmxwR3MO2ciXOfPaUcN3+6Lqyyq+f8Xqgn1fVPC8jwurymEkhXCNGfP61ZUzErhPLo0qn31UxDaOP0SQHV9W/VUBJpaHlfdp/hjU/I/B
        CP5gJEzX8lRoNSpd9LZMZ7LHrJXjAnFAx5l/N5c3A4yULtOM8u9KsB9bwp2SDIDnvlL8VQu7j7eLdGFu95Sro2y97xXuOBZFBbenToDSMWtC98
        QSuhLXKKuPi1hjgz32SGJNL704G71Job3hEREeSoZZagvypRjG86cGtXmX+s0RdCVyA1xZYAE8KUL/TH3+45sydjyJh6t0bpSlO1b97yRE6P/T
        BNMDEwDQYJYIZIAWUDBAIBBQAEICtmRVOs0Zq0hgdBwv81TUcicZ9bg/jAMmeKDgk6RiheBBRbpXqMwIcaXluq7wYgFfvsWqueDgICJxA=
        """.trim()).inputStream(), "testtest".toCharArray())
    }

    @Test
    fun connectsOverSstp() {
        val context = SSLContext.getInstance("TLS").apply {
            init(KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, "testtest".toCharArray()) }.keyManagers, null, null)
        }
        val certificate = store.getCertificate("a") as X509Certificate
        val pin = ServerTrust.fingerprint(certificate)
        val problems = LinkedBlockingQueue<Throwable>()
        val bound = LinkedBlockingQueue<Boolean>()
        context.serverSocketFactory.createServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { listener ->
            thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        val s = listener.accept()
                        thread(isDaemon = true) { runCatching { s.use { serve(it, certificate, bound) } }.onFailure { if (it is AssertionError) problems += it } }
                    }
                }
            }
            fun client(password: String, pin: String) = SstpClient("127.0.0.1", listener.localPort, "ali", password, pin, Dialer())

            val stranger = client("secret", "")
            assertEquals(pin, assertThrows(UntrustedServerException::class.java) { stranger.connect() }.fingerprint)
            stranger.close()

            val wrong = client("wrong", pin)
            assertThrows(VpnConfigException::class.java) { wrong.connect() }
            wrong.close()

            val right = client("secret", pin)
            assertEquals("10.0.0.7", right.connect().ip)
            assertTrue("the sign-in is tied to the TLS connection", bound.poll(5, TimeUnit.SECONDS)!!)
            val packet = ByteArray(100) { if (it == 0) 0x45 else it.toByte() }
            val out = LinkedBlockingQueue(listOf(packet))
            val back = LinkedBlockingQueue<ByteArray>()
            right.start(object : PacketPipe {
                override fun read(buf: ByteArray, offset: Int, timeoutMs: Int): Int {
                    val p = out.poll(50, TimeUnit.MILLISECONDS) ?: return 0
                    p.copyInto(buf, offset)
                    return p.size
                }

                override fun write(buf: ByteArray, offset: Int, length: Int) {
                    back += buf.copyOfRange(offset, offset + length)
                }
            })
            assertArrayEquals(packet, back.poll(5, TimeUnit.SECONDS))
            assertTrue(right.isAlive())
            right.close()
            assertFalse(right.isAlive())
        }
        problems.poll()?.let { throw it }
    }

    private fun serve(s: java.net.Socket, certificate: X509Certificate, bound: LinkedBlockingQueue<Boolean>) {
        val input = DataInputStream(s.getInputStream())
        val out = s.getOutputStream()
        assertTrue(input.httpLine().startsWith("SSTP_DUPLEX_POST /sra_{BA195980-CD49-458b-9E23-C84EE0ADCD75}/ HTTP/1.1"))
        while (input.httpLine().isNotEmpty()) Unit
        out.write("HTTP/1.1 200 OK\r\nContent-Length: 18446744073709551615\r\n\r\n".toByteArray())
        val nonce = ByteArray(32) { (it + 100).toByte() }
        val server = Server("mschap") { out.write(Bytes().short(0x1000).short(4 + it.size).add(it).done()) }
        while (true) {
            val head = ByteArray(4).also(input::readFully)
            val body = ByteArray(head.getShort(2) - 4).also(input::readFully)
            if (head[1].toInt() == 0) {
                if (body.getShort(2) == 0x21) out.write(head + body) else server.receive(body)
                continue
            }
            when (body.getShort(0)) {
                1 -> {
                    assertArrayEquals(bytes("0001 0001 0001 0006 0001"), body)
                    out.write(Bytes().short(0x1001).short(48).short(2).short(1).byte(0).byte(4).short(40).int(3).add(nonce).done())
                }
                4 -> {
                    val m = head + body
                    assertEquals(112, m.size)
                    assertEquals(2, m.getByte(15))
                    assertArrayEquals(nonce, m.copyOfRange(16, 48))
                    assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(certificate.encoded), m.copyOfRange(48, 80))
                    val key = hmac("HmacSHA256", server.keys).doFinal("SSTP inner method derived CMK".toByteArray() + byteArrayOf(32, 0, 1))
                    val expected = hmac("HmacSHA256", key).doFinal(m.copyOf(80) + ByteArray(32))
                    bound += expected.contentEquals(m.copyOfRange(80, 112))
                }
                6 -> return
            }
        }
    }
}
