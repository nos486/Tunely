package app.tunely

import app.tunely.data.AppRoutes
import app.tunely.data.ChainEntry
import app.tunely.data.DnsRoute
import app.tunely.data.DnsSettings
import app.tunely.data.Kind
import app.tunely.data.Net
import app.tunely.data.NetCopy
import app.tunely.data.NetPin
import app.tunely.data.OwnRule
import app.tunely.data.Profile
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.data.Vault
import app.tunely.data.Wall
import app.tunely.service.OnNet
import app.tunely.service.Phase
import app.tunely.service.TunnelHub
import app.tunely.service.TunnelStatus
import app.tunely.ssh.Socks5
import app.tunely.tunnel.Dialer
import app.tunely.vpn.DnsFront
import app.tunely.vpn.NetExit
import app.tunely.vpn.NetProxy
import app.tunely.vpn.Socks5Client
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Apps and connections that may only use Wi-Fi, or only mobile data. */
class NetPinTest {
    private val loopback = InetAddress.getByName("127.0.0.1")

    @After fun clear() {
        Net.pinned = { -1 }
        Net.current = NetPin.ANY
        setVault(Vault())
        listOf("a", "b", NetCopy.key("a", NetPin.MOBILE)).forEach { id -> TunnelHub.update(id) { TunnelStatus() } }
    }

    private val a = Profile(id = "a", kind = Kind.XRAY)
    private val b = Profile(id = "b", kind = Kind.SSH)
    private fun vault(routes: AppRoutes, vararg profiles: Profile = arrayOf(a, b)) =
        Vault(profiles = profiles.toList(), siteRules = emptyMap(), chain = listOf(ChainEntry("a", vpn = true)), appRoutes = routes)

    @Test
    fun aDirectAppOnOneNetworkIsTakenIntoTheVpn() {
        val r = AppRoutes(mapOf("bank" to AppRoutes.DIRECT, "game" to AppRoutes.DIRECT)).withNet("bank", NetPin.WIFI)
        assertTrue(r.splits)
        assertFalse("bank" in r.outside(localDirect = false))
        assertTrue("game" in r.outside(localDirect = false))
        assertTrue("bank" in r.copy(othersDirect = true).inside)
        assertFalse(r.withNet("bank", NetPin.ANY).splits)
        // The car can't be reached from inside, whatever is asked for.
        assertFalse(AppRoutes().withNet(AppRoutes.ANDROID_AUTO, NetPin.WIFI).splits)
    }

    @Test
    fun aConnectionRunsASecondTimeOnlyWhileThePhoneIsOnTheOtherNetwork() {
        val v = vault(AppRoutes().withNet("chat", NetPin.MOBILE))
        assertEquals(listOf(NetCopy(listOf("a"), NetPin.MOBILE)), v.copies(NetPin.WIFI))
        assertEquals(emptyList<NetCopy>(), v.copies(NetPin.MOBILE))
        assertEquals(emptyList<NetCopy>(), v.copies(NetPin.ANY))
        assertEquals(emptyList<NetCopy>(), v.copy(chain = emptyList()).copies(NetPin.WIFI))
        // All of the way to it.
        val chained = v.copy(chain = listOf(ChainEntry("b"), ChainEntry("a", vpn = true)))
        assertEquals(listOf(NetCopy(listOf("b", "a"), NetPin.MOBILE)), chained.copies(NetPin.WIFI))
    }

    @Test
    fun nothingRunsTwiceForNoReason() {
        val mobile = AppRoutes().withNet("chat", NetPin.MOBILE)
        assertEquals(emptyList<NetCopy>(), vault(mobile, a.copy(net = NetPin.WIFI)).copies(NetPin.WIFI))
        assertEquals(emptyList<NetCopy>(), vault(mobile, a.copy(net = NetPin.MOBILE)).copies(NetPin.WIFI))
        // Its server would end the first one.
        assertEquals(emptyList<NetCopy>(), vault(mobile, a.copy(kind = Kind.WIREGUARD)).copies(NetPin.WIFI))
        assertEquals(emptyList<NetCopy>(), vault(mobile.assign(AppRoutes.DIRECT, listOf("chat"))).copies(NetPin.WIFI))
        assertEquals(emptyList<NetCopy>(), vault(mobile.assign(AppRoutes.BLOCK, listOf("chat"))).copies(NetPin.WIFI))
        assertEquals(listOf(NetCopy(listOf("b"), NetPin.MOBILE)), vault(mobile.assign("b", listOf("chat"))).copies(NetPin.WIFI))
    }

    @Test
    fun neitherChoiceIsBrokenForTheOther() {
        TunnelHub.update("a") { TunnelStatus(phase = Phase.CONNECTED, proxyPort = 1001) }
        TunnelHub.update(NetCopy.key("a", NetPin.MOBILE)) { TunnelStatus(phase = Phase.CONNECTED, proxyPort = 1002) }
        setVault(vault(AppRoutes()))
        Net.current = NetPin.WIFI
        assertEquals(1001, OnNet.portOf("a", NetPin.ANY))
        assertEquals(1001, OnNet.portOf("a", NetPin.WIFI))
        assertEquals(1002, OnNet.portOf("a", NetPin.MOBILE))
        Net.current = NetPin.MOBILE
        assertEquals(1001, OnNet.portOf("a", NetPin.MOBILE))
        assertEquals(0, OnNet.portOf("a", NetPin.WIFI))
        setVault(vault(AppRoutes(), a.copy(net = NetPin.WIFI)))
        assertEquals(1001, OnNet.portOf("a", NetPin.WIFI))
        assertEquals(0, OnNet.portOf("a", NetPin.MOBILE))
    }

    @Test
    fun withoutAVpnTheFirewallOnlyTakesInWhoIsOnTheWrongNetwork() {
        val r = AppRoutes(mapOf("game" to AppRoutes.BLOCK)).withNet("tube", NetPin.WIFI).withNet("chat", NetPin.MOBILE).withNet("game", NetPin.WIFI)
        assertEquals(Wall(setOf("game", "chat"), allBut = false, mobile = setOf("chat")), r.wall(NetPin.WIFI))
        assertEquals(Wall(setOf("game", "tube"), allBut = false), r.wall(NetPin.MOBILE))
        val only = r.assign(AppRoutes.DIRECT, listOf("tube", "mail")).copy(othersBlocked = true)
        assertEquals(Wall(setOf("tube", "mail", AppRoutes.ANDROID_AUTO), allBut = true), only.wall(NetPin.WIFI))
        assertEquals(Wall(setOf("mail", AppRoutes.ANDROID_AUTO), allBut = true), only.wall(NetPin.MOBILE))
        // Nothing to do on this network, but somebody has to notice when it changes.
        val wifi = AppRoutes().withNet("tube", NetPin.WIFI)
        assertEquals(null, wifi.wall(NetPin.WIFI))
        assertTrue(wifi.guards)
        assertEquals("1 app blocked, 1 app only on Wi-Fi, 1 app only on mobile data", r.firewallSummary)
    }

    @Test
    fun anAppThatMayOnlyUseTheVpnNeverGoesDirect() {
        val proxy = says("vpn")
        setVault(Vault(siteRules = emptyMap(), restDirect = true, ownRules = listOf(
            OwnRule(id = "1", sites = listOf("7.7.7.7"), target = AppRoutes.DIRECT), OwnRule(id = "2", sites = listOf("8.8.8.8"), target = AppRoutes.BLOCK),
        )))
        var way = DnsFront.Route(proxy.localPort, app = SiteRules.VPN, only = true)
        // Without a VPN for the others, and with one.
        for (usual in listOf(0, proxy.localPort)) {
            val front = DnsFront(usual) { way }.start()
            try {
                way = DnsFront.Route(proxy.localPort, app = SiteRules.VPN, only = true)
                assertEquals("vpn", ask(front.port, "7.7.7.7"))
                assertEquals("vpn", ask(front.port, "9.9.9.9"))
                assertEquals("refused", ask(front.port, "8.8.8.8"))
                // On one network only, nothing else says that it was chosen.
                way = DnsFront.Route(proxy.localPort, NetPin.WIFI, only = true)
                assertEquals("vpn", ask(front.port, "9.9.9.9"))
                // Its connection is down.
                way = DnsFront.Route(0, app = SiteRules.VPN, only = true)
                assertEquals("refused", ask(front.port, "7.7.7.7"))
                assertEquals("refused", ask(front.port, "9.9.9.9"))
            } finally {
                front.close()
            }
        }
        proxy.close()
    }

    @Test
    fun theFirewallSendsAnAppOverItsNetworkWithoutAConnection() {
        val mobile = says("mobile")
        // Our own DNS servers would be asked through a connection, and there is none.
        setVault(Vault(dns = DnsSettings(DnsRoute.TUNNEL)))
        Net.pinned = { if (it == NetPin.MOBILE) mobile.localPort else -1 }
        var way = DnsFront.Route(0, NetPin.MOBILE, AppRoutes.DIRECT)
        val front = DnsFront(0) { way }.start()
        try {
            assertEquals("mobile", ask(front.port, "7.7.7.7"))
            assertEquals("mobile", ask(front.port, "7.7.7.7", port = 53))
            way = DnsFront.Route(DnsFront.BLOCKED)
            assertEquals("refused", ask(front.port, "7.7.7.7"))
            way = DnsFront.Route(0, NetPin.WIFI, AppRoutes.DIRECT)
            assertEquals("refused", ask(front.port, "7.7.7.7"))
        } finally {
            front.close(); mobile.close()
        }
        val exit = Exit()
        val proxy = NetProxy(exit).start()
        val echo = DatagramSocket(0, loopback)
        thread(isDaemon = true) {
            runCatching {
                val p = DatagramPacket(ByteArray(2_000), 2_000)
                echo.receive(p)
                echo.send(DatagramPacket("got it".toByteArray(), 6, p.socketAddress))
            }
        }
        Net.pinned = { proxy.port }
        way = DnsFront.Route(0, NetPin.MOBILE, AppRoutes.DIRECT)
        val udp = DnsFront(0) { way }.start()
        try {
            Dialer(udp.port).udp("here.example", echo.localPort, 5_000).use { d ->
                d.timeoutMs = 5_000
                d.send(ByteArray(d.headroom) + "hi".toByteArray(), d.headroom, 2)
                val buf = ByteArray(2_000)
                val at = d.receive(buf)!!
                assertEquals("got it", String(buf, at.first, at.last - at.first + 1))
            }
        } finally {
            udp.close(); proxy.close(); echo.close()
        }
    }

    @Test
    fun aRuleDoesNotTakeAnAppOffItsNetwork() {
        val vpn = says("vpn")
        val wifi = says("wifi")
        setVault(vault(AppRoutes()).copy(siteRules = null, bypassIran = true))
        Net.pinned = { if (it == NetPin.WIFI) wifi.localPort else -1 }
        var way = DnsFront.Route(vpn.localPort, NetPin.WIFI, AppRoutes.DIRECT)
        val front = DnsFront(vpn.localPort) { way }.start()
        try {
            assertEquals("wifi", ask(front.port, "7.7.7.7"))
            // Direct by a rule or because no rule is about it: still over the only network it may use.
            way = DnsFront.Route(vpn.localPort, NetPin.WIFI)
            assertEquals("vpn", ask(front.port, "7.7.7.7"))
            setVault(vault(AppRoutes()).copy(restDirect = true))
            assertEquals("wifi", ask(front.port, "7.7.7.7"))
            way = DnsFront.Route(vpn.localPort, NetPin.WIFI, SiteRules.VPN)
            assertEquals("vpn", ask(front.port, "7.7.7.7"))
            // There is no such network: refused, and not sent another way.
            way = DnsFront.Route(vpn.localPort, NetPin.MOBILE, AppRoutes.DIRECT)
            assertEquals("refused", ask(front.port, "7.7.7.7"))
            way = DnsFront.Route(0, NetPin.MOBILE)
            assertEquals("refused", ask(front.port, "7.7.7.7", port = 80))
        } finally {
            front.close(); vpn.close(); wifi.close()
        }
    }

    private inner class Exit(@Volatile var there: Boolean = true) : NetExit {
        val users = AtomicInteger()
        val bound = AtomicInteger()
        override fun acquire() {
            if (!there) throw IOException("gone")
            users.incrementAndGet()
        }
        override fun release() { users.decrementAndGet() }
        override fun bind(socket: Socket) { bound.incrementAndGet() }
        override fun bind(socket: DatagramSocket) { bound.incrementAndGet() }
        override fun lookup(host: String): Array<InetAddress> = if (host == "here.example") arrayOf(loopback) else throw java.net.UnknownHostException(host)
    }

    @Test
    fun theProxyCarriesTcpOverItsNetworkOnly() {
        val exit = Exit()
        val proxy = NetProxy(exit).start()
        val site = ServerSocket(0, 10, loopback)
        thread(isDaemon = true) {
            while (true) {
                val s = try { site.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) {
                    s.use {
                        // Answers once everything was said, so both sides have to end on their own.
                        val said = it.getInputStream().readBytes()
                        it.getOutputStream().write(said.reversedArray())
                    }
                }
            }
        }
        try {
            val big = ByteArray(300_000) { (it % 251).toByte() }
            Socks5Client.connect(proxy.port, "here.example", site.localPort, 5_000).use { s ->
                s.soTimeout = 10_000
                assertEquals(1, exit.users.get())
                s.getOutputStream().write(big)
                s.shutdownOutput()
                assertTrue(big.reversedArray().contentEquals(s.getInputStream().readBytes()))
            }
            assertEquals(1, exit.bound.get())
            until { exit.users.get() == 0 }
            assertTrue(runCatching { Socks5Client.connect(proxy.port, "nowhere.example", 80, 5_000).close() }.isFailure)
            until { exit.users.get() == 0 }
            exit.there = false
            assertTrue(runCatching { Socks5Client.connect(proxy.port, "here.example", site.localPort, 5_000).close() }.isFailure)
            assertEquals(0, exit.users.get())
        } finally {
            proxy.close(); site.close()
        }
    }

    @Test
    fun theProxyCarriesUdpAndEndsItWithTheNetwork() {
        val exit = Exit()
        val proxy = NetProxy(exit).start()
        val echo = DatagramSocket(0, loopback)
        thread(isDaemon = true) {
            val buf = ByteArray(2_000)
            try {
                while (true) {
                    val p = DatagramPacket(buf, buf.size)
                    echo.receive(p)
                    echo.send(DatagramPacket("got ".toByteArray() + buf.copyOf(p.length), p.length + 4, p.socketAddress))
                }
            } catch (_: Exception) {
            }
        }
        try {
            for (host in listOf("127.0.0.1", "here.example")) Dialer(proxy.port).udp(host, echo.localPort, 5_000).use { d ->
                d.timeoutMs = 5_000
                val room = d.headroom
                for (word in listOf("one", "two")) {
                    d.send(ByteArray(room) + word.toByteArray(), room, word.length)
                    val buf = ByteArray(2_000)
                    val at = d.receive(buf)!!
                    assertEquals("got $word", String(buf, at.first, at.last - at.first + 1))
                }
            }
            until { exit.users.get() == 0 }
            val open = Dialer(proxy.port).udp("127.0.0.1", echo.localPort, 5_000)
            until { exit.users.get() == 1 }
            proxy.drop()
            until { exit.users.get() == 0 }
            open.close()
        } finally {
            proxy.close(); echo.close()
        }
    }

    private fun until(done: () -> Boolean) {
        repeat(200) { if (done()) return else Thread.sleep(20) }
        assertTrue("did not happen in time", done())
    }

    /** A SOCKS proxy that answers every connection with [name]. */
    private fun says(name: String): ServerSocket {
        val ss = ServerSocket(0, 10, loopback)
        thread(isDaemon = true) {
            while (true) {
                val s = try { ss.accept() } catch (_: Exception) { break }
                runCatching {
                    s.use {
                        Socks5.handshake(it.getInputStream(), it.getOutputStream())
                        Socks5.replySuccess(it.getOutputStream())
                        it.getOutputStream().write(name.toByteArray())
                    }
                }
            }
        }
        return ss
    }

    private fun ask(proxy: Int, host: String, port: Int = 8443): String = Socket().use { s ->
        s.soTimeout = 10_000
        s.connect(InetSocketAddress(loopback, proxy))
        val input = DataInputStream(s.getInputStream())
        s.getOutputStream().write(byteArrayOf(5, 1, 0))
        input.readFully(ByteArray(2))
        s.getOutputStream().write(byteArrayOf(5, 1, 0, 1) + InetAddress.getByName(host).address + byteArrayOf((port shr 8).toByte(), port.toByte()))
        val reply = ByteArray(10).also { input.readFully(it) }
        if (reply[1].toInt() == 0) String(input.readBytes()) else "refused"
    }

    private fun setVault(v: Vault) {
        val f = Store::class.java.getDeclaredField("_vault").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (f.get(Store) as MutableStateFlow<Vault>).value = v
    }
}
