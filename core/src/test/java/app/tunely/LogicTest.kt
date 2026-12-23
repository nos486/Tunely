package app.tunely

import app.tunely.data.Forward
import app.tunely.data.ForwardType
import app.tunely.service.Backoff
import app.tunely.ssh.CountingSocketFactory
import app.tunely.ssh.Socks5
import app.tunely.ssh.TrafficCounter
import app.tunely.ssh.formatBytes
import app.tunely.vpn.VpnConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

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

    @Test
    fun vpnConfigWithoutMappedDnsWhenTheGlobalDnsServerIsOn() {
        val y = VpnConfig.yaml(41234, mapDns = false)
        assertTrue(y.contains("  port: 41234\n  address: 127.0.0.1\n  udp: 'udp'\nmisc:"))
        assertTrue(!y.contains("mapdns"))
        assertTrue(y.lines().none { it.startsWith("|") })
    }

    @Test
    fun bytesAreFormattedShort() {
        assertEquals("0 B", formatBytes(0))
        assertEquals("812 B", formatBytes(812))
        assertEquals("1.0 KB", formatBytes(1024))
        assertEquals("4.2 KB", formatBytes(4300))
        assertEquals("512 KB", formatBytes(512 * 1024))
        assertEquals("13.0 MB", formatBytes(13L * 1024 * 1024))
        assertEquals("250 MB", formatBytes(250L * 1024 * 1024))
        assertEquals("1.5 GB", formatBytes(1536L * 1024 * 1024))
    }

    @Test
    fun countingSocketCountsBothWays() {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val echo = thread {
            server.accept().use { c ->
                val buf = ByteArray(100)
                val n = c.getInputStream().read(buf)
                c.getOutputStream().write(buf, 0, n)
                c.getOutputStream().write(buf, 0, n)
                c.getOutputStream().flush()
            }
        }
        val counter = TrafficCounter()
        val f = CountingSocketFactory(counter, 5_000)
        f.createSocket("127.0.0.1", server.localPort).use { s ->
            f.getOutputStream(s).apply { write(ByteArray(10)); flush() }
            val input = f.getInputStream(s)
            var got = 0
            val buf = ByteArray(100)
            while (got < 20) {
                val n = input.read(buf)
                if (n < 0) break
                got += n
            }
        }
        echo.join()
        server.close()
        assertEquals(10L, counter.sent)
        assertEquals(20L, counter.received)
    }

    @Test
    fun vpnRoutesLeaveTheLocalNetworkOut() {
        val routes = VpnConfig.routesExcluding(VpnConfig.LOCAL_V4)
        fun covered(ip: String): Boolean {
            val v = ip.split('.').fold(0L) { a, x -> (a shl 8) or x.toLong() }
            return routes.count { (a, p) ->
                val base = a.split('.').fold(0L) { acc, x -> (acc shl 8) or x.toLong() }
                v >= base && v < base + (1L shl (32 - p))
            } == 1 // exactly one route: no gaps, no overlaps
        }
        listOf("8.8.8.8", "1.1.1.1", "9.255.255.255", "11.0.0.0", "172.15.255.255", "172.32.0.0", "192.167.255.255",
            "192.169.0.0", "100.64.0.1", "198.18.0.2", "223.255.255.255").forEach { assertTrue(it, covered(it)) }
        listOf("10.0.0.1", "10.255.255.255", "172.16.0.1", "172.31.255.255", "192.168.1.1", "169.254.1.1", "224.0.0.251", "239.255.255.250", "255.255.255.255")
            .forEach { assertTrue(it, !covered(it)) }
        val total = routes.sumOf { (_, p) -> 1L shl (32 - p) }
        assertEquals((1L shl 32) - (1L shl 24) - (1L shl 20) - (1L shl 16) - (1L shl 16) - (1L shl 29), total)

        val v6 = VpnConfig.routesExcludingV6(VpnConfig.LOCAL_V6)
        assertTrue(v6.contains("0::" to 1))
        assertTrue(v6.none { (a, _) -> a.startsWith("fe8") || a.startsWith("fd") || a.startsWith("ff") })
    }
}
