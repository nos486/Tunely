package app.tunely

import app.tunely.data.AppRoutes
import app.tunely.data.ChainEntry
import app.tunely.data.KeyhanLogin
import app.tunely.data.KeyhanServer
import app.tunely.data.Kind
import app.tunely.data.Profile
import app.tunely.data.ShareLinks
import app.tunely.data.Store
import app.tunely.data.Vault
import app.tunely.keyhan.CrashGuard
import app.tunely.keyhan.KeyhanMode
import app.tunely.keyhan.KeyhanPrompt
import app.tunely.service.TunnelHub
import app.tunely.service.TunnelStatus
import app.tunely.ui.formatDeviceId
import app.tunely.ui.isVersion
import app.tunely.ui.parseDeviceId
import app.tunely.vpn.DnsFront
import app.tunely.vpn.VpnConfig
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class KeyhanTest {
    private val v2ray = Profile(id = "v", kind = Kind.XRAY, name = "V", xrayLink = "vless://x")
    private val keyhan = Profile(
        id = "k", kind = Kind.KEYHAN, password = "secret",
        keyhan = KeyhanLogin(fileName = "me.usf", params = "cGFyYW1z", servers = listOf(KeyhanServer("vpn.example", 1))),
    )
    private val both = Vault(profiles = listOf(v2ray, keyhan))

    @After
    fun reset() {
        setVault(Vault())
        TunnelHub.update("k") { TunnelStatus() }
    }

    @Test
    fun modeFollowsTheOtherConnections() {
        fun mode(v: Vault) = KeyhanMode.of(v, "k")
        val vpn = both.copy(chain = listOf(ChainEntry("v", vpn = true)))
        val withApp = vpn.copy(appRoutes = AppRoutes(mapOf("com.work" to "k")))
        assertEquals(KeyhanMode.READY, mode(both))
        assertEquals(KeyhanMode.RUNNING, mode(both.copy(chain = listOf(ChainEntry("k", vpn = true)))))
        assertEquals(KeyhanMode.BLOCKED, mode(both.copy(chain = listOf(ChainEntry("v")))))
        assertEquals(KeyhanMode.NEEDS_APPS, mode(vpn))
        assertEquals(KeyhanMode.FOR_APPS, mode(withApp))
        assertEquals(KeyhanMode.PAUSED, mode(withApp.copy(paused = setOf("k"))))
    }

    @Test
    fun runsNextToTheVpnUnlessPaused() {
        val v = both.copy(chain = listOf(ChainEntry("v", vpn = true)), appRoutes = AppRoutes(mapOf("com.work" to "k")))
        assertEquals(listOf("k"), v.appConnections())
        assertTrue(v.keyhanInVpn)
        assertEquals(emptyList<String>(), v.copy(paused = setOf("k")).appConnections())
        assertFalse(v.copy(appRoutes = AppRoutes()).keyhanInVpn)
        assertFalse(v.copy(chain = listOf(ChainEntry("v"))).keyhanInVpn)
    }

    @Test
    fun offUntilTurnedOn() {
        assertFalse(Vault().keyhanOn)
        assertEquals(listOf(v2ray), both.shownProfiles)
        assertEquals(listOf(v2ray, keyhan), both.withKeyhan(true).shownProfiles)
    }

    @Test
    fun whileOffNothingStartsIt() {
        setVault(both.copy(profiles = listOf(keyhan)))
        assertFalse(Store.push("k", vpn = true))
        assertEquals(emptyList<ChainEntry>(), Store.tileChain())
        assertEquals(emptyList<ChainEntry>(), Store.chain)
    }

    @Test
    fun turningItOffStopsItAndFreesItsApps() {
        val on = both.copy(
            keyhanOn = true,
            profiles = listOf(v2ray.copy(active = true), keyhan),
            chain = listOf(ChainEntry("v", vpn = true)),
            lastChain = listOf(ChainEntry("v", vpn = true)),
            appRoutes = AppRoutes(mapOf("com.work" to "k", "com.chat" to "v")),
            paused = setOf("k"),
        )
        val off = on.withKeyhan(false)
        assertEquals(on.copy(keyhanOn = false, appRoutes = AppRoutes(mapOf("com.chat" to "v")), paused = emptySet()), off)
        assertFalse(off.keyhanInVpn)

        val whole = on.copy(
            profiles = listOf(v2ray, keyhan.copy(active = true)),
            chain = listOf(ChainEntry("k", vpn = true)),
            lastChain = listOf(ChainEntry("k", vpn = true)),
        ).withKeyhan(false)
        assertEquals(emptyList<ChainEntry>(), whole.chain)
        assertEquals(emptyList<ChainEntry>(), whole.lastChain)
        assertEquals(listOf(v2ray, keyhan), whole.profiles) // the licence is still there
    }

    @Test
    fun licenceIsNeverExported() {
        val text = ShareLinks.encodeAll(listOf(v2ray, keyhan))
        assertEquals(1, text.lines().size)
        assertEquals("V", ShareLinks.decode(text).name)
    }

    @Test
    fun privateAddresses() {
        fun private(ip: String) = VpnConfig.isPrivate(InetAddress.getByName(ip).address)
        listOf("10.0.0.1", "172.16.0.1", "172.31.255.1", "192.168.1.1").forEach { assertTrue(it, private(it)) }
        listOf("9.9.9.9", "172.15.0.1", "172.32.0.1", "192.169.0.1", "198.18.0.2", "::1").forEach { assertFalse(it, private(it)) }
    }

    @Test
    fun offersOnlyTheMethodsTheServerAllows() {
        assertEquals(listOf(8), KeyhanPrompt.Method("k", 8 or 16) {}.choices.map { it.first })
    }

    @Test
    fun deviceIdRoundTripsAndRejectsJunk() {
        listOf(0L, 1L, -1L, 255L, 0x0123456789abcdefL, Long.MIN_VALUE, Long.MAX_VALUE).forEach {
            assertEquals(it, parseDeviceId(formatDeviceId(it)))
        }
        assertEquals(0xffL, parseDeviceId("0xFF"))
        assertEquals(null, parseDeviceId(""))
        assertEquals(null, parseDeviceId("xyz"))
        assertEquals(null, parseDeviceId("1".repeat(17)))
    }

    @Test
    fun clientVersionParsesWithDefaultFallback() {
        assertArrayEquals(intArrayOf(6, 11, 1, 44903), KeyhanLogin().versionParts())
        assertArrayEquals(intArrayOf(1, 2, 3, 4), KeyhanLogin(clientVersion = "1.2.3.4").versionParts())
        // Malformed values fall back to the default rather than crashing the sign-in.
        assertArrayEquals(intArrayOf(6, 11, 1, 44903), KeyhanLogin(clientVersion = "1.2.3").versionParts())
        assertArrayEquals(intArrayOf(6, 11, 1, 44903), KeyhanLogin(clientVersion = "x.y.z.w").versionParts())
        assertTrue(isVersion("6.11.1.44903"))
        assertFalse(isVersion("1.2.3"))
        assertFalse(isVersion("1.2.3.-4"))
        assertFalse(isVersion(""))
    }

    @Test
    fun fileUserIdAndPortSurviveOverridesSoDefaultCanRestoreThem() {
        val imported = KeyhanLogin(userId = 42, clientPort = 1234)
        assertEquals(42L, imported.fileUserId)
        assertEquals(1234, imported.fileClientPort)
        // Overriding the live values in Advanced settings leaves the file's in place for "Default".
        val edited = imported.copy(userId = 99, clientPort = 5)
        assertEquals(42L, edited.fileUserId)
        assertEquals(1234, edited.fileClientPort)
    }

    @Test
    fun aCrashLeavesKeyhanOffOnce() {
        val f = java.io.File.createTempFile("keyhan", null).apply { delete() }
        fun guard(crash: Boolean?) = CrashGuard(f) { crash }
        assertFalse(guard(true).tripped()) // Keyhan wasn't running
        guard(null).signingIn()
        assertTrue(guard(null).tripped())
        assertFalse(guard(null).tripped())
        guard(null).connected()
        assertFalse(guard(null).tripped()) // could have been anything
        guard(null).connected()
        assertTrue(guard(true).tripped())
        guard(null).signingIn()
        assertFalse(guard(false).tripped())
        guard(null).connected()
        guard(null).finished()
        assertFalse(guard(true).tripped())
    }

    @Test
    fun mergingServersKeepsUserChoicesAndRefreshesFromTheServer() {
        val have = listOf(
            KeyhanServer("10.14.39.232", 1, "Biling-1", enabled = false), // user turned off, server renames it
            KeyhanServer("my.manual", 99, "Mine"),                         // added by hand, server never names it
        )
        val fromServer = listOf(
            KeyhanServer("10.14.39.232", 7, "Trust-Master"),
            KeyhanServer("10.14.39.233", 8, "Trust-Slave"), // new address
        )
        val merged = app.tunely.keyhan.mergeServers(have, fromServer)
        // Known address: server's id and name win, the user's off choice stays.
        assertEquals(KeyhanServer("10.14.39.232", 7, "Trust-Master", enabled = false), merged[0])
        // Hand-added server the list no longer names is kept.
        assertEquals(KeyhanServer("my.manual", 99, "Mine"), merged[1])
        // A brand-new address is added, enabled.
        assertEquals(KeyhanServer("10.14.39.233", 8, "Trust-Slave"), merged[2])
        assertEquals(3, merged.size)
        // With nothing from the server, the list is left exactly as it is.
        assertEquals(have, app.tunely.keyhan.mergeServers(have, emptyList()))
    }

    @Test
    fun keyhanAppsStayInTheVpnNextToTheAppsKeptOutside() {
        val r = AppRoutes(mapOf("com.work" to "k", AppRoutes.ANDROID_AUTO to "k", "com.android.bips" to "k"), othersDirect = true)
        assertEquals(setOf("com.work", "com.android.bips"), r.inside)
        val outside = r.outside(localDirect = true)
        assertTrue(AppRoutes.ANDROID_AUTO in outside)
        assertFalse("com.work" in outside || "com.android.bips" in outside)
    }

    // ---- What the VPN's front does with a Keyhan app's traffic ----

    @Test
    fun tcpGoesToKeyhanUnchangedAndDnsToItsServer() {
        FakeProxy().use { proxy ->
            useKeyhan(proxy.port)
            val front = DnsFront(proxy.port).start()
            try {
                assertArrayEquals(byteArrayOf(10, 1, 2, 3, 0, 80), tcp(front.port, byteArrayOf(10, 1, 2, 3, 0, 80), proxy))
                assertArrayEquals(byteArrayOf(10, 9, 9, 9, 0, 53), tcp(front.port, STAND_IN + byteArrayOf(0, 53), proxy))
                assertArrayEquals(byteArrayOf(8, 8, 8, 8, 0, 53), tcp(front.port, byteArrayOf(8, 8, 8, 8, 0, 53), proxy))
            } finally {
                front.close()
            }
        }
    }

    @Test
    fun udpDnsGoesToKeyhansServerAndComesBackFromTheOneAsked() {
        FakeProxy().use { proxy ->
            useKeyhan(proxy.port)
            val front = DnsFront(proxy.port).start()
            try {
                Socket(LOOPBACK, front.port).use { control ->
                    control.soTimeout = 5_000
                    val input = DataInputStream(control.getInputStream())
                    control.getOutputStream().write(byteArrayOf(5, 1, 0))
                    input.readFully(ByteArray(2))
                    control.getOutputStream().write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
                    val reply = ByteArray(10).also { input.readFully(it) }
                    val relay = ((reply[8].toInt() and 0xFF) shl 8) or (reply[9].toInt() and 0xFF)
                    DatagramSocket(0, LOOPBACK).use { app ->
                        app.soTimeout = 5_000
                        val sent = byteArrayOf(0, 0, 0, 1) + STAND_IN + byteArrayOf(0, 53, 42)
                        app.send(DatagramPacket(sent, sent.size, LOOPBACK, relay))
                        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 10, 9, 9, 9, 0, 53, 42), proxy.seen.poll(5, TimeUnit.SECONDS))
                        val back = DatagramPacket(ByteArray(100), 100).also { app.receive(it) }
                        assertArrayEquals(sent, back.data.copyOf(back.length))
                    }
                }
            } finally {
                front.close()
            }
        }
    }

    private fun useKeyhan(port: Int) {
        setVault(both.copy(bypassIran = false))
        TunnelHub.update("k") { TunnelStatus(proxyPort = port, dns = listOf("10.9.9.9")) }
    }

    /** Opens [target] (address and port) through the front; returns what the proxy behind it was asked for. */
    private fun tcp(front: Int, target: ByteArray, proxy: FakeProxy): ByteArray? = Socket(LOOPBACK, front).use { s ->
        s.getOutputStream().write(byteArrayOf(5, 1, 0))
        DataInputStream(s.getInputStream()).readFully(ByteArray(2))
        s.getOutputStream().write(byteArrayOf(5, 1, 0, 1) + target)
        proxy.seen.poll(5, TimeUnit.SECONDS)
    }

    private fun setVault(v: Vault) {
        val f = Store::class.java.getDeclaredField("_vault").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (f.get(Store) as MutableStateFlow<Vault>).value = v
    }

    /** A SOCKS5 proxy that notes what it is asked for, and echoes datagrams. */
    private class FakeProxy : AutoCloseable {
        private val server = ServerSocket(0, 10, LOOPBACK)
        private val udp = DatagramSocket(0, LOOPBACK)
        val port: Int = server.localPort
        val seen = LinkedBlockingQueue<ByteArray>()

        init {
            thread(isDaemon = true) {
                runCatching {
                    while (true) server.accept().let { s -> thread(isDaemon = true) { runCatching { serve(s) } } }
                }
            }
            thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        val p = DatagramPacket(ByteArray(2000), 2000).also { udp.receive(it) }
                        seen += p.data.copyOf(p.length)
                        udp.send(p)
                    }
                }
            }
        }

        private fun serve(s: Socket) {
            val input = DataInputStream(s.getInputStream())
            input.readFully(ByteArray(3))
            s.getOutputStream().write(byteArrayOf(5, 0))
            val request = ByteArray(10).also { input.readFully(it) }
            if (request[1].toInt() == 1) seen += request.copyOfRange(4, 10)
            val p = udp.localPort
            s.getOutputStream().write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, (p shr 8).toByte(), p.toByte()))
            input.read()
        }

        override fun close() {
            server.close()
            udp.close()
        }
    }

    private companion object {
        val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")
        val STAND_IN: ByteArray = InetAddress.getByName(VpnConfig.DNS_V4).address
    }
}
