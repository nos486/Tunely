package app.tunely

import app.tunely.data.SiteRules
import app.tunely.geo.GeoRules
import app.tunely.ssh.Socks5
import app.tunely.vpn.DnsFront
import app.tunely.vpn.DnsWire
import app.tunely.vpn.TlsHello
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import javax.net.ssl.SSLContext
import kotlin.concurrent.thread

class SiteNamesTest {
    private fun hello(name: String): ByteArray {
        val engine = SSLContext.getDefault().createSSLEngine(name, 443).apply { useClientMode = true }
        engine.sslParameters = engine.sslParameters.apply { serverNames = listOf(javax.net.ssl.SNIHostName(name)) }
        val out = ByteBuffer.allocate(engine.session.packetBufferSize)
        engine.wrap(ByteBuffer.allocate(0), out)
        return out.array().copyOf(out.position())
    }

    @Test
    fun readsTheNameInTheFirstMessage() {
        val h = hello("www.shop.ir")
        assertEquals("www.shop.ir", TlsHello.serverName(h))
        for (n in 0 until h.size step 7) TlsHello.serverName(h.copyOf(n)) // never throws
        assertNull(TlsHello.serverName("GET / HTTP/1.1".toByteArray()))
    }

    @Test
    fun writesAnAnswer() {
        val a = DnsWire.answer(DnsWire.query("shop.ir", DnsWire.TYPE_A, 7), listOf(byteArrayOf(5, 6, 7, 8)), 60)
        assertEquals(listOf("5.6.7.8"), DnsWire.addresses(a))
        assertEquals(7, DnsWire.id(a))
        assertEquals(60L, DnsWire.minTtl(a))
    }

    private fun server(answer: (Socket) -> Unit) = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1")).also { ss ->
        thread(isDaemon = true) {
            while (true) {
                val s = try { ss.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) { runCatching { s.use(answer) } }
            }
        }
    }

    /** A browser that looks names up by itself only asks for an address, so the rule goes by the name in the first message. */
    @Test
    fun everySiteUnderIrGoesDirectAlsoByAddress() {
        GeoRules.put(SiteRules.IRAN, emptyList(), emptyList(), 0)
        val site = server { s ->
            val name = TlsHello.serverName(TlsHello.read(s, 3_000))
            s.getOutputStream().write("site $name".toByteArray())
        }
        val proxy = server { s ->
            Socks5.handshake(s.getInputStream(), s.getOutputStream())
            Socks5.replySuccess(s.getOutputStream())
            val name = TlsHello.serverName(TlsHello.read(s, 3_000))
            s.getOutputStream().write("proxy $name".toByteArray())
        }
        val front = DnsFront(proxy.localPort, tlsPort = site.localPort).start()
        fun ask(name: String) = Socket().use { s ->
            s.soTimeout = 5_000
            s.connect(InetSocketAddress("127.0.0.1", front.port))
            val p = site.localPort
            s.getOutputStream().write(byteArrayOf(5, 1, 0) + byteArrayOf(5, 1, 0, 1, 127, 0, 0, 1, (p shr 8).toByte(), p.toByte()))
            DataInputStream(s.getInputStream()).readFully(ByteArray(12))
            s.getOutputStream().write(hello(name))
            String(s.getInputStream().readBytes())
        }
        try {
            assertEquals("site anything-at-all.ir", ask("anything-at-all.ir"))
            // Another site at the same address, as on a CDN, is not taken along.
            assertEquals("proxy example.com", ask("example.com"))
        } finally {
            front.close(); site.close(); proxy.close()
        }
    }
}
