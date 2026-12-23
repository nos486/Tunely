package app.tunely

import app.tunely.data.AppRoutes
import app.tunely.data.ChainEntry
import app.tunely.data.Profile
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.data.Vault
import app.tunely.geo.GeoRules
import app.tunely.service.Phase
import app.tunely.service.TunnelHub
import app.tunely.service.TunnelStatus
import app.tunely.ssh.Socks5
import app.tunely.vpn.DnsFront
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

class SiteRulesTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val loopback = InetAddress.getByName("127.0.0.1")

    @After
    fun reset() = setVault(Vault())

    @Test
    fun iranIsDirectUntilTheUserChangesIt() {
        assertEquals(mapOf("ir" to AppRoutes.DIRECT), Vault().rules)
        // Saved before there were rules, with the old switch on or off.
        assertEquals(SiteRules.DEFAULT, json.decodeFromString(Vault.serializer(), """{"bypassIran":true}""").rules)
        val off = json.decodeFromString(Vault.serializer(), """{"bypassIran":false}""")
        assertTrue(off.rules.isEmpty())
        assertEquals(mapOf("s-google" to "a"), off.withRule("s-google", "a").rules)
        // Removing the last rule leaves none; Iran doesn't come back.
        assertTrue(Vault().withRule("ir", null).rules.isEmpty())
        assertEquals(setOf("ir", "tr"), Vault().withRule("tr", SiteRules.VPN).rules.keys)
    }

    @Test
    fun aRulesConnectionRunsNextToTheVpn() {
        val v = Vault(profiles = listOf(Profile(id = "a"), Profile(id = "b"), Profile(id = "c")), appRoutes = AppRoutes(mapOf("x" to "b")))
            .withRule("s-google", "a").withRule("s-youtube", "b").withRule("s-x", SiteRules.VPN).withRule("s-ai", "deleted")
        assertEquals(emptyList<String>(), v.appConnections())
        val on = v.copy(chain = listOf(ChainEntry("c", true)))
        assertEquals(listOf("b", "a"), on.appConnections())
        // Before Android 10 apps can't have connections, but rules can.
        assertEquals(listOf("a", "b"), on.appConnections(apps = false))
    }

    @Test
    fun everyRuleHasANameAndKeysAreUnique() {
        val keys = SiteRules.SERVICES.map { it.key } + SiteRules.countries
        assertEquals(keys.size, keys.toSet().size)
        assertTrue(SiteRules.SERVICES.none { SiteRules.isCountry(it.key) })
        assertEquals("Germany", SiteRules.name("de"))
        assertEquals("uk", SiteRules.tld("gb"))
        assertNull(SiteRules.tld("io"))
    }

    @Test
    fun servicesWinOverCountriesAndNarrowOnesOverWide() {
        lists()
        setVault(Vault().withRule("s-google", "a").withRule("s-youtube", AppRoutes.DIRECT).withRule("us", "b").withRule("tr", "c"))
        assertEquals("a", GeoRules.targetOf("mail.GOOGLE.com."))
        assertEquals(AppRoutes.DIRECT, GeoRules.targetOf("www.youtube.com"))
        assertEquals("a", GeoRules.targetOf("r1---sn-x.googlevideo.com"))
        assertEquals("a", GeoRules.targetOf("8.8.8.8"))
        assertEquals("b", GeoRules.targetOf("8.8.4.4"))
        assertEquals("c", GeoRules.targetOf("trt.com.tr"))
        assertNull(GeoRules.targetOf("notgoogle.com"))
        assertNull(GeoRules.targetOf("9.9.9.9"))
        assertNull(GeoRules.targetOf("2001:db8::1"))
    }

    @Test
    fun theFrontFollowsTheRules() {
        lists()
        proxy("main").use { main ->
            proxy("google").use { google ->
                setVault(
                    Vault(profiles = listOf(Profile(id = "a"), Profile(id = "down")))
                        .withRule("s-google", "a").withRule("s-youtube", SiteRules.VPN).withRule("tr", "down"),
                )
                TunnelHub.update("a") { TunnelStatus(phase = Phase.CONNECTED, proxyPort = google.localPort) }
                TunnelHub.update("down") { TunnelStatus(phase = Phase.ERROR, proxyPort = google.localPort) }
                val front = DnsFront(main.localPort).start()
                try {
                    assertEquals(0 to "google", connect(front, "www.google.com"))
                    assertEquals(0 to "main", connect(front, "youtube.com"))
                    assertEquals(0 to "main", connect(front, "example.com"))
                    // Its connection is down: refused, not sent through the VPN's.
                    assertEquals(1 to "", connect(front, "trt.com.tr"))
                } finally {
                    front.close()
                }
            }
        }
    }

    @Test
    fun oneUdpSocketReachesSeveralConnections() {
        lists()
        proxy("main").use { main ->
            proxy("google").use { google ->
                setVault(Vault(profiles = listOf(Profile(id = "a"))).withRule("s-google", "a"))
                TunnelHub.update("a") { TunnelStatus(phase = Phase.CONNECTED, proxyPort = google.localPort) }
                val front = DnsFront(main.localPort).start()
                try {
                    Socket(loopback, front.port).use { control ->
                        control.soTimeout = 5_000
                        val input = DataInputStream(control.getInputStream())
                        control.getOutputStream().write(byteArrayOf(5, 1, 0))
                        input.readFully(ByteArray(2))
                        control.getOutputStream().write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
                        val reply = ByteArray(10).also { input.readFully(it) }
                        val relay = InetSocketAddress(loopback, ((reply[8].toInt() and 0xFF) shl 8) or (reply[9].toInt() and 0xFF))
                        DatagramSocket(0, loopback).use { udp ->
                            udp.soTimeout = 5_000
                            fun ask(ip: ByteArray): String {
                                val d = byteArrayOf(0, 0, 0, 1) + ip + byteArrayOf(1, 0xBB.toByte(), 1)
                                udp.send(DatagramPacket(d, d.size, relay))
                                val p = DatagramPacket(ByteArray(100), 100).also { udp.receive(it) }
                                return String(p.data, 10, p.length - 10)
                            }
                            assertEquals("main", ask(byteArrayOf(9, 9, 9, 9)))
                            assertEquals("google", ask(byteArrayOf(8, 8, 8, 8)))
                            assertEquals("main", ask(byteArrayOf(9, 9, 9, 9)))
                        }
                    }
                } finally {
                    front.close()
                }
            }
        }
    }

    private fun lists() {
        GeoRules.put("s-google", listOf("8.8.8.0/24"), listOf("domain:google.com", "domain:youtube.com", "domain:x.com", "regexp:^r[0-9]+---.*\\.googlevideo\\.com$"), 1)
        GeoRules.put("s-youtube", emptyList(), listOf("domain:youtube.com"), 1)
        GeoRules.put("us", listOf("8.0.0.0/8"), emptyList(), 1)
        GeoRules.put("tr", listOf("5.2.80.0/21"), emptyList(), 1)
    }

    private fun setVault(v: Vault) {
        val f = Store::class.java.getDeclaredField("_vault").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (f.get(Store) as MutableStateFlow<Vault>).value = v
    }

    /** Asks the front for [host]:443; returns the reply code and what the proxy behind it said. */
    private fun connect(front: DnsFront, host: String): Pair<Int, String> = Socket(loopback, front.port).use { s ->
        s.soTimeout = 5_000
        val input = DataInputStream(s.getInputStream())
        s.getOutputStream().write(byteArrayOf(5, 1, 0))
        assertArrayEquals(byteArrayOf(5, 0), ByteArray(2).also { input.readFully(it) })
        s.getOutputStream().write(byteArrayOf(5, 1, 0, 3, host.length.toByte()) + host.toByteArray() + byteArrayOf(1, 0xBB.toByte()))
        val reply = ByteArray(10).also { input.readFully(it) }
        reply[1].toInt() to if (reply[1].toInt() == 0) String(input.readBytes()) else ""
    }

    /** A SOCKS5 proxy that answers every connection and datagram with [name]. */
    private fun proxy(name: String): ServerSocket {
        val server = ServerSocket(0, 10, loopback)
        thread(isDaemon = true) {
            while (true) {
                val s = try { server.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) { runCatching { s.use { serve(it, name) } } }
            }
        }
        return server
    }

    private fun serve(s: Socket, name: String) {
        val input = DataInputStream(s.getInputStream())
        val out = s.getOutputStream()
        input.readFully(ByteArray(3))
        out.write(byteArrayOf(5, 0))
        val head = ByteArray(4).also { input.readFully(it) }
        val len = if (head[3].toInt() == 3) input.readUnsignedByte() else 4
        input.readFully(ByteArray(len + 2))
        if (head[1].toInt() == 1) {
            Socks5.replySuccess(out)
            out.write(name.toByteArray())
            return
        }
        DatagramSocket(0, loopback).use { udp ->
            val p = udp.localPort
            out.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, (p shr 8).toByte(), p.toByte()))
            thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        val d = DatagramPacket(ByteArray(100), 100).also { udp.receive(it) }
                        val answer = d.data.copyOf(10) + name.toByteArray()
                        udp.send(DatagramPacket(answer, answer.size, d.socketAddress))
                    }
                }
            }
            input.read()
        }
    }
}
