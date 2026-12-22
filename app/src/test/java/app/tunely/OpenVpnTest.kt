package app.tunely

import app.tunely.openvpn.BadPacketException
import app.tunely.openvpn.DataCipher
import app.tunely.openvpn.Decompress
import app.tunely.openvpn.Digest
import app.tunely.openvpn.DirectionKeys
import app.tunely.openvpn.OvpnConfig
import app.tunely.openvpn.OvpnRemote
import app.tunely.openvpn.ReplayWindow
import app.tunely.tunnel.VpnConfigException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import kotlin.random.Random

class OpenVpnTest {
    private val ca = "<ca>\n-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n</ca>\n"

    @Test
    fun readsAnOrdinaryFile() {
        val text = """
            # a comment
            client
            dev tun
            proto udp
            remote vpn.example.com 1195
            remote vpn.example.com 443 tcp-client ; the other way in
            remote-cert-tls server
            verify-x509-name "my server" name
            auth SHA256
            cipher AES-256-CBC
            auth-user-pass
            key-direction 1
            reneg-sec 0
        """.trimIndent() + "\n" + ca + "<tls-auth>\nabc\n</tls-auth>\n"
        assertTrue(OvpnConfig.looksLikeConfig(text))
        val c = OvpnConfig.parse(text)
        assertEquals(listOf(OvpnRemote("vpn.example.com", 1195, false), OvpnRemote("vpn.example.com", 443, true)), c.remotes)
        assertEquals("my server" to "name", c.verifyName)
        assertTrue(c.checkServerUsage && c.needsLogin)
        assertEquals(OvpnConfig.Wrap.TLS_AUTH, c.wrap)
        assertEquals(1, c.keyDirection)
        assertEquals("AES-256-CBC", c.fallbackCipher)
        assertEquals(OvpnConfig.DEFAULT_CIPHERS + "AES-256-CBC", c.dataCiphers)
        assertEquals(0, c.renegotiateSeconds)
        assertEquals(OvpnConfig.Compression.NONE, c.compression)
    }

    @Test
    fun readsConnectionBlocksAndInlineLogin() {
        val c = OvpnConfig.parse(
            "client\r\nproto tcp\r\nport 99\r\n<connection>\r\nremote a.example\r\n</connection>\r\n" +
                "<connection>\r\nremote b.example 5\r\nproto udp\r\n</connection>\r\ncomp-lzo no\r\n" +
                "<auth-user-pass>\r\nali\r\nsecret\r\n</auth-user-pass>\r\n" + ca,
        )
        assertEquals(listOf(OvpnRemote("a.example", 99, true), OvpnRemote("b.example", 5, false)), c.remotes)
        assertEquals("ali", c.username)
        assertEquals("secret", c.password)
        assertEquals(OvpnConfig.Compression.LZO, c.compression)
    }

    @Test
    fun bringsInFilesThatAreNamed() {
        val text = "client\nremote h 1194\nca keys/ca.crt\ntls-auth \"C:\\\\vpn\\\\ta.key\" 1\nauth-user-pass login.txt\n"
        assertEquals(listOf("ca.crt", "ta.key"), OvpnConfig.missingFiles(text).map(OvpnConfig::baseName))
        assertThrows(VpnConfigException::class.java) { OvpnConfig.parse(text) }
        val whole = OvpnConfig.inline(text, mapOf("ca.crt" to "CA\n".toByteArray(), "ta.key" to "TA".toByteArray(), "x.ovpn" to ByteArray(0)))
        assertTrue(OvpnConfig.missingFiles(whole).isEmpty())
        val c = OvpnConfig.parse(whole)
        assertEquals("CA\n", c.ca)
        assertEquals("TA\n", c.wrapKey)
        assertEquals(1, c.keyDirection)
        assertTrue(c.needsLogin)
    }

    @Test
    fun saysWhatItCannotDo() {
        fun problem(text: String) = assertThrows(VpnConfigException::class.java) { OvpnConfig.parse(text) }.message!!
        assertTrue("tap" in problem("client\ndev tap0\nremote h\n$ca"))
        assertTrue("static key" in problem("dev tun\nremote h\n<secret>\nx\n</secret>\n"))
        assertTrue("server certificate" in problem("client\nremote h\n"))
        assertTrue("names no server" in problem("client\n$ca"))
        assertFalse(OvpnConfig.looksLikeConfig("vless://u@h:443\nhello"))
    }

    @Test
    fun everyCipherOpensWhatItSealed() {
        for (name in listOf("AES-128-GCM", "AES-256-GCM", "CHACHA20-POLY1305", "AES-256-CBC", "BF-CBC")) for (head in listOf(0, 4)) {
            val keys = DirectionKeys(Random.nextBytes(64), Random.nextBytes(64))
            val out = DataCipher.create(name, Digest.SHA256, keys)
            val into = DataCipher.create(name, Digest.SHA256, keys)
            for (size in listOf(1, 16, 100, 1400)) {
                val data = Random.nextBytes(size)
                val buf = ByteArray(2000)
                val at = 200
                data.copyInto(buf, at)
                val n = out.seal(buf, at, size, head, size)
                val start = at - out.before
                val damaged = buf.copyOf().also { it[start + n - 1] = (it[start + n - 1] + 1).toByte() }
                val r = into.open(buf, start, n, head)
                assertArrayEquals("$name $size", data, buf.copyOfRange(r.first, r.last + 1))
                assertEquals(size, into.lastId)
                assertThrows(BadPacketException::class.java) { into.open(damaged, start, n, head) }
            }
        }
    }

    @Test
    fun repeatsAreRefused() {
        val w = ReplayWindow()
        assertTrue(w.accept(1))
        assertFalse(w.accept(1))
        assertTrue(w.accept(5))
        assertTrue(w.accept(3))
        assertFalse(w.accept(3))
        assertTrue(w.accept(10_000))
        assertFalse(w.accept(5))
        assertTrue(w.accept(9_999))
        assertTrue(w.accept(-1)) // the highest number there is
        assertFalse(w.accept(0))
    }

    @Test
    fun decompresses() {
        val text = "tunely ".toByteArray()
        fun times(b: ByteArray, n: Int) = ByteArray(b.size * n) { b[it % b.size] }
        val data = times(text, 40) + ByteArray(256) { it.toByte() } + times("abc".toByteArray(), 120) + ByteArray(500) +
            ByteArray(300) { (it * it * 7 + it).toByte() } + times(text, 20)
        val out = ByteArray(1 shl 16)
        val lzo = Base64.getDecoder().decode(LZO)
        assertEquals(data.size, Decompress.lzo1x(lzo, 0, lzo.size, out, 0))
        assertArrayEquals(data, out.copyOf(data.size))
        val lz4 = Base64.getDecoder().decode(LZ4)
        assertEquals(data.size, Decompress.lz4(lz4, 0, lz4.size, out, 0))
        assertArrayEquals(data, out.copyOf(data.size))

        // Damaged data must neither crash nor run on.
        val random = Random(1)
        repeat(20_000) {
            for (good in listOf(lzo, lz4)) {
                val bad = good.copyOf(random.nextInt(1, good.size + 1))
                repeat(random.nextInt(1, 6)) { bad[random.nextInt(bad.size)] = random.nextInt().toByte() }
                Decompress.lzo1x(bad, 0, bad.size, out, 0)
                Decompress.lz4(bad, 0, bad.size, out, 0)
            }
        }
    }

    private companion object {
        // Made with liblzo2 (lzo1x_1_15) and liblz4 from the data in the test.
        const val LZO = "BHR1bmVseSAg8BgAAPwAAQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyAhIiMkJSYnKCkqKywtLi8wMTIzNDU2Nzg5Ojs8PT4/QEFCQ0RFRkdISUpLTE1OT1BRUl" +
            "NUVVZXWFlaW1xdXl9gYWJjZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXp7fH1+f4CBgoOEhYaHiImKi4yNjo+QkZKTlJWWl5iZmpucnZ6foKGio6SlpqeoqaqrrK2ur7CxsrO0" +
            "tba3uLm6u7y9vr/AwcLDxMXGx8jJysvMzc7P0NHS09TV1tfY2drb3N3e3+Dh4uPk5ebn6Onq6+zt7u/w8fLz9PX29/j5+vv8/f7/YWJjYWJjYWJjYWJjYWIgADohAAAgAN" +
            "QAAADzCB5CdLQCXshAxlr8rGo2EPju8gQkUo7YMJYKjBy6ZiDovqKUlKK+6CBmuhyMCpYw2I5SJATy7vgQNmqs/FrGQMheArR0Qh4IAAYaPGyq9lC4LrJE5JJOGPDWyszc" +
            "+iZgqP5i1FTifijgpnpcTEpWcJjOEmTEMq440HYq7LyahoCInsL0NILeSMBG2nws6raQeG5yhKTSDliwFooMnDrmoGg+IhQUIj5ooOY6nAyKFrBYDtKkhHJueJC26ix82k" +
            "bASN6CNPTCnoiAhpq87Cp20DiuMsRkEs6YcFZKTFx6puAofuJU1GL+qGAm+tzMytbwGE6S5ESyLrhQ9qpsPBoGAAgeQnS0IAX8AwJ0dW5lbCBTfBoAAW5lbHkgdHVuZWx5" +
            "IHR1bmVseSARAAA="
        const val LZ4 = "f3R1bmVseSAHAP7/9AABAgMEBQYHCAkKCwwNDg8QERITFBUWFxgZGhscHR4fICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj9AQUJDREVGR0hJSktMTU5PUFFSU1" +
            "RVVldYWVpbXF1eX2BhYmNkZWZnaGlqa2xtbm9wcXJzdHV2d3h5ent8fX5/gIGCg4SFhoeIiYqLjI2Oj5CRkpOUlZaXmJmam5ydnp+goaKjpKWmp6ipqqusra6vsLGys7S1" +
            "tre4ubq7vL2+v8DBwsPExcbHyMnKy8zNzs/Q0dLT1NXW19jZ2tvc3d7f4OHi4+Tl5ufo6err7O3u7/Dx8vP09fb3+Pn6+/z9/v9hYmMDAP9THwABAP/i//AIHkJ0tAJeyE" +
            "DGWvysajYQ+O7yBCRSjtgwlgqMHLpmIOi+opSUor7oIGa6HIwKljDYjlIkBPLu+BA2aqz8WsZAyF4CtHRCHggABho8bKr2ULguskTkkk4Y8NbKzNz6JmCo/mLUVOJ+KOCm" +
            "elxMSlZwmM4SZMQyrjjQdirsvJqGgIiewvQ0gt5IwEbafCzqtpB4bnKEpNIOWLAWigycOuagaD4iFBQiPmig5jqcDIoWsFgO0qSEcm54kLbqLHzaRsBI3oI09MKeiICGmr" +
            "zsKnbQOK4yxGQSzphwVkpMXHqm4Ch+4lTUYv6oYCb63MzK1vAYTpLkRLIuuFD2qmw8GgYAARkPmQZ0UG5lbHkg"
    }
}
