package app.tunely

import app.tunely.data.Forward
import app.tunely.data.ForwardType
import app.tunely.service.Backoff
import app.tunely.ssh.Socks5
import app.tunely.vpn.VpnConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class LogicTest {
    @Test
    fun backoffGrowsThenCaps() {
        assertEquals(2_000L, Backoff.delayFor(1))
        assertEquals(8_000L, Backoff.delayFor(3))
        assertEquals(30_000L, Backoff.delayFor(5))
        assertEquals(60_000L, Backoff.delayFor(6))
        assertEquals(60_000L, Backoff.delayFor(50))
    }

    @Test
    fun socksParsesDomainConnect() {
        val host = "example.com".toByteArray()
        val req = byteArrayOf(5, 1, 0) + byteArrayOf(5, 1, 0, 3, host.size.toByte()) + host + byteArrayOf(0x01, 0xBB.toByte())
        val out = ByteArrayOutputStream()
        val r = Socks5.handshake(ByteArrayInputStream(req), out)
        assertEquals(Socks5.Request("example.com", 443), r)
        assertEquals(listOf<Byte>(5, 0), out.toByteArray().toList())
    }

    @Test
    fun socksRejectsAuthOnlyClients() {
        val out = ByteArrayOutputStream()
        val r = Socks5.handshake(ByteArrayInputStream(byteArrayOf(5, 1, 2)), out)
        assertNull(r)
        assertEquals(listOf<Byte>(5, 0xFF.toByte()), out.toByteArray().toList())
    }

    @Test
    fun forwardLabels() {
        val f = Forward(type = ForwardType.REMOTE, bindHost = "0.0.0.0", bindPort = 8080, targetHost = "127.0.0.1", targetPort = 8080)
        assertEquals("R 0.0.0.0:8080 → 127.0.0.1:8080", f.label())
        assertEquals("SOCKS srv :1080", f.copy(type = ForwardType.REMOTE_SOCKS, bindPort = 1080).chip())
    }

    @Test
    fun vpnConfigPointsAtLocalSocksAndMapsDns() {
        val y = VpnConfig.yaml(41234)
        assertTrue(y.contains("  port: 41234\n  address: 127.0.0.1"))
        assertTrue(y.contains("mapdns:\n  address: ${VpnConfig.DNS_V4}\n  port: 53"))
        assertTrue(y.lines().none { it.startsWith("|") })
    }
}
