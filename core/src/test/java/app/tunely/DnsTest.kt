package app.tunely

import app.tunely.vpn.DnsUpstream
import app.tunely.vpn.DnsWire
import app.tunely.vpn.Socks5Client
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsTest {
    @Test
    fun queryAndQuestionKey() {
        val q = DnsWire.query("Example.COM.", DnsWire.TYPE_A, 0x1234)
        assertEquals(0x1234, DnsWire.id(q))
        assertEquals("example.com.|1|1", DnsWire.questionKey(q))
        assertEquals(0xBEEF, DnsWire.id(DnsWire.withId(q, 0xBEEF)))
        assertNull(DnsWire.questionKey(ByteArray(5)))
    }

    @Test
    fun servfailKeepsIdAndQuestion() {
        val q = DnsWire.query("a.b", DnsWire.TYPE_AAAA, 7)
        val r = DnsWire.servfail(q)
        assertEquals(7, DnsWire.id(r))
        assertEquals(DnsWire.RCODE_SERVFAIL, DnsWire.rcode(r))
        assertEquals(q.size, r.size)
        assertEquals("a.b.|28|1", DnsWire.questionKey(r))
        assertTrue(r[2].toInt() and 0x80 != 0)
    }

    @Test
    fun readsAnswersAndTtl() {
        val q = DnsWire.query("x.org", DnsWire.TYPE_A, 1)
        val answer = q.copyOf().also {
            it[2] = 0x81.toByte(); it[3] = 0x80.toByte(); it[7] = 2
        } + byteArrayOf(
            0xC0.toByte(), 12, 0, 1, 0, 1, 0, 0, 0, 120, 0, 4, 10, 0, 0, 1,
            0xC0.toByte(), 12, 0, 1, 0, 1, 0, 0, 0, 30, 0, 4, 10, 0, 0, 2,
        )
        assertEquals(listOf("10.0.0.1", "10.0.0.2"), DnsWire.addresses(answer))
        assertEquals(30L, DnsWire.minTtl(answer))
        assertNull(DnsWire.minTtl(q))
    }

    @Test
    fun parsesServerForms() {
        fun p(s: String) = DnsUpstream.parse(s)
        assertTrue(p("1.1.1.1") is DnsUpstream.Plain)
        assertEquals(5353, p("1.1.1.1:5353")!!.port)
        assertTrue((p("tcp://9.9.9.9") as DnsUpstream.Plain).tcpOnly)
        val doh = p("https://dns.google/dns-query") as DnsUpstream.Doh
        assertEquals("dns.google", doh.host)
        assertEquals(443, doh.port)
        assertEquals("/dns-query", doh.path)
        assertEquals("/q?a=1", (p("https://x.y:8443/q?a=1") as DnsUpstream.Doh).path)
        assertEquals("/dns-query", (p("https://x.y") as DnsUpstream.Doh).path)
        val dot = p("tls://dns.google") as DnsUpstream.Dot
        assertEquals(853, dot.port)
        assertEquals("2606:4700::1111", p("tls://[2606:4700::1111]:853")!!.host)
        assertEquals("tls://dns.google", dot.label)
        assertNull(p("ftp://x"))
        assertNull(p("bad host"))
        assertNull(p("1.1.1.1:99999"))
        assertNull(p(""))
    }

    @Test
    fun localProxiesAreReachedOnIpv4Loopback() {
        // Android's getLoopbackAddress() is ::1; Tunely's proxies listen on 127.0.0.1 only.
        assertEquals("127.0.0.1", Socks5Client.LOCALHOST.hostAddress)
    }

    @Test
    fun emptyAnswerForAaaa() {
        val q = DnsWire.query("v6.example", DnsWire.TYPE_AAAA, 9)
        assertEquals(DnsWire.TYPE_AAAA, DnsWire.questionType(q))
        val r = DnsWire.reply(q, DnsWire.RCODE_OK)
        assertEquals(9, DnsWire.id(r))
        assertEquals(DnsWire.RCODE_OK, DnsWire.rcode(r))
        assertTrue(DnsWire.addresses(r).isEmpty())
    }
}
