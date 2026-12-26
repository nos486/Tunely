package app.tunely

import app.tunely.data.AppRoutes
import app.tunely.data.ChainEntry
import app.tunely.data.Filter
import app.tunely.data.Filters
import app.tunely.data.NetPin
import app.tunely.data.OwnRule
import app.tunely.data.Profile
import app.tunely.data.Protocol
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.data.Vault
import app.tunely.data.Wall
import app.tunely.service.Phase
import app.tunely.service.TunnelHub
import app.tunely.service.TunnelStatus
import app.tunely.ssh.Socks5
import app.tunely.vpn.DnsFront
import app.tunely.vpn.DnsWire
import app.tunely.vpn.Requests
import app.tunely.vpn.Socks5Client
import java.io.File
import java.lang.reflect.Proxy
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RequestsTest {
    private val loopback: InetAddress = InetAddress.getByName("127.0.0.1")
    private val dir: File = Files.createTempDirectory("requests").toFile()
    private val open = ArrayList<AutoCloseable>()

    @Suppress("UNCHECKED_CAST")
    private fun setVault(v: Vault) {
        val f = Store::class.java.getDeclaredField("_vault").apply { isAccessible = true }
        (f.get(Store) as MutableStateFlow<Vault>).value = v
    }

    @Before
    fun host() {
        Host.current = Proxy.newProxyInstance(Host::class.java.classLoader, arrayOf(Host::class.java)) { _, m, _ -> if (m.name == "getFiles") dir else null } as Host
        Requests.clear()
    }

    @After
    fun reset() {
        Requests.stopDump()
        open.forEach { runCatching { it.close() } }
        setVault(Vault())
        dir.deleteRecursively()
    }

    /** Answers everything with what it got, after "echo ". */
    private fun echo(): ServerSocket = ServerSocket(0, 50, loopback).also { s ->
        open += s
        thread(isDaemon = true) {
            while (!s.isClosed) runCatching {
                val c = s.accept()
                thread(isDaemon = true) {
                    runCatching {
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = c.getInputStream().read(buf)
                            if (n < 0) break
                            c.getOutputStream().write("echo ".toByteArray() + buf.copyOf(n))
                        }
                    }
                    c.close()
                }
            }
        }
    }

    private fun front(route: () -> DnsFront.Route, tls: Int = 443) = DnsFront(0, tlsPort = tls) { route() }.start().also { f -> open += AutoCloseable { f.close() } }

    private fun direct(app: String) = DnsFront.Route(0, app = AppRoutes.DIRECT, pkg = app)

    /** Sends [text] to [host] and returns the answer, or null if it was refused or cut. */
    private fun ask(front: DnsFront, host: String, port: Int, text: ByteArray = "hello".toByteArray()): String? = try {
        Socks5Client.connect(front.port, host, port, 5_000).use { s ->
            s.soTimeout = 5_000
            s.getOutputStream().write(text)
            val buf = ByteArray(64 * 1024)
            val n = s.getInputStream().read(buf)
            if (n < 0) null else String(buf, 0, n, Charsets.ISO_8859_1)
        }
    } catch (_: java.io.IOException) {
        null
    }

    private fun waitFor(what: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!what() && System.currentTimeMillis() < until) Thread.sleep(10)
        assertTrue(what())
    }

    /** The first message of a TLS connection to [name], with only what has to be in it. */
    private fun hello(name: String): ByteArray {
        val n = name.toByteArray()
        val sni = ByteBuffer.allocate(9 + n.size).putShort(0).putShort((n.size + 5).toShort()).putShort((n.size + 3).toShort()).put(0).putShort(n.size.toShort()).put(n).array()
        val body = ByteBuffer.allocate(2 + 32 + 1 + 4 + 2 + 2 + sni.size).putShort(0x303).put(ByteArray(32)).put(0).putShort(2).putShort(0x1301).put(1).put(0).putShort(sni.size.toShort()).put(sni).array()
        return ByteBuffer.allocate(9 + body.size).put(22).putShort(0x301).putShort((body.size + 4).toShort()).putInt((1 shl 24) or body.size).put(body).array()
    }

    @Test
    fun whatPeopleTypeAsADestination() {
        assertEquals(Filter("1.2.3.4"), Filter.parse(" 1.2.3.4 "))
        assertEquals(Filter("1.2.3.4", 443), Filter.parse("1.2.3.4:443"))
        assertEquals(Filter("10.0.0.0/8"), Filter.parse("10.0.0.0/8"))
        assertEquals(Filter("ads.example.com"), Filter.parse("https://Ads.Example.com/"))
        assertEquals(Filter("example.com", 80), Filter.parse("example.com:80"))
        assertEquals(Filter(port = 25), Filter.parse(":25"))
        assertEquals("[2001:db8:0:0:0:0:0:1]:53", Filter.parse("[2001:db8::1]:53")!!.label)
        assertEquals("Port 25", Filter(port = 25).label)
        for (bad in listOf("", ":", ":0", "*:x", "a b", "example.com:99999", "1.2.3", "1.2.3.4:x")) assertNull(bad, Filter.parse(bad))
    }

    @Test
    fun whatAFilterIsAbout() {
        val d = Filters(listOf(Filter("example.com"), Filter("site.org", 80), Filter("5.6.0.0/16"), Filter("9.9.9.9", 53), Filter(port = 25), Filter("2001:db8:0:0:0:0:0:1")))
        assertTrue((d.find("example.com", null, 443) != null))
        assertTrue((d.find("a.b.Example.com", null, 1) != null))
        assertFalse((d.find("notexample.com", null, 443) != null))
        assertTrue((d.find("www.site.org", null, 80) != null))
        assertFalse((d.find("www.site.org", null, 443) != null))
        assertTrue((d.find(null, "5.6.7.8", 443) != null))
        assertFalse((d.find(null, "5.7.7.8", 443) != null))
        assertTrue((d.find(null, "9.9.9.9", 53) != null))
        assertFalse((d.find(null, "9.9.9.9", 443) != null))
        assertTrue((d.find("any.net", "7.7.7.7", 25) != null))
        assertTrue((d.find(null, "2001:db8:0:0:0:0:0:1", 443) != null))
    }

    @Test
    fun onlyWhatIsLookedAtGoesThroughTunely() {
        val none = Vault(power = true)
        assertFalse(none.looks)
        assertFalse(none.records("chat"))
        val v = none.copy(watched = setOf("chat"))
        assertTrue(v.looks)
        assertTrue(v.records("chat"))
        assertFalse(v.records("tube"))
        assertEquals(Wall(setOf("chat"), allBut = false, looked = setOf("chat")), v.wall(NetPin.WIFI))
        assertTrue(v.wall(NetPin.WIFI)!!.carries)
        assertNull(v.copy(power = false).wall(NetPin.WIFI))

        val denied = none.copy(appRoutes = AppRoutes().withFilter("tube", Filter("1.2.3.4")))
        assertEquals(setOf("tube"), denied.looked)
        assertEquals("1 destination blocked", denied.appRoutes.firewallSummary)
        assertEquals(AppRoutes(), denied.appRoutes.withoutFilter("tube", Filter("1.2.3.4")))
        // Without internet at all, there is nothing left to keep it from.
        val blocked = denied.copy(appRoutes = denied.appRoutes.assign(AppRoutes.BLOCK, listOf("tube")))
        assertEquals(Wall(setOf("tube"), allBut = false), blocked.wall(NetPin.WIFI))
        assertEquals(setOf("tube"), blocked.copy(watched = setOf("tube")).wall(NetPin.WIFI)!!.looked)
        // While all others are blocked, those let through stay out of the VPN, but not the watched one.
        val only = v.copy(appRoutes = AppRoutes(mapOf("chat" to AppRoutes.DIRECT, "mail" to AppRoutes.DIRECT), othersBlocked = true))
        assertEquals(Wall(setOf("mail", AppRoutes.ANDROID_AUTO), allBut = true, looked = setOf("chat")), only.wall(NetPin.WIFI))
        assertTrue(none.copy(appRoutes = AppRoutes().withFilter(AppRoutes.EVERY, Filter(port = 25))).records("anything"))
    }

    @Test
    fun aRequestIsNotedAndCanBeBlocked() {
        val site = echo()
        setVault(Vault(power = true, watched = setOf("chat"), siteRules = emptyMap()))
        var app = "chat"
        val front = front({ direct(app) })
        assertEquals("echo hello", ask(front, "127.0.0.1", site.localPort))
        waitFor { Requests.list().single().state == Requests.State.DONE }
        val r = Requests.list("chat").single()
        assertEquals(listOf<Any?>("127.0.0.1", site.localPort, 5L, 10L, null), listOf(r.host, r.port, r.up, r.down, r.why))
        // Nobody looks at this one.
        app = "tube"
        assertEquals("echo hello", ask(front, "127.0.0.1", site.localPort))
        assertEquals(1, Requests.list().size)

        app = "chat"
        val get = "GET /track?id=7 HTTP/1.1\r\nHost: ads.example.com\r\n\r\n".toByteArray()
        assertNotNull(ask(front, "127.0.0.1", site.localPort, get))
        Requests.list().first().let {
            assertEquals("GET /track?id=7", it.says)
            assertEquals("ads.example.com", it.host)
            assertEquals("127.0.0.1", it.ip)
            assertEquals("HTTP", it.protocol)
        }

        val v = Store.vault.value
        setVault(v.copy(appRoutes = AppRoutes().withFilter("chat", Filter("127.0.0.0/8", site.localPort))))
        assertNull(ask(front, "127.0.0.1", site.localPort))
        // By name too: the address it leads to counts.
        assertNull(ask(front, "localhost", site.localPort))
        assertEquals(listOf(Requests.Why.DENIED, Requests.Why.DENIED), Requests.list().take(2).map { it.why })
        val to = Requests.destinations(Requests.list()).associateBy { it.host }
        assertEquals(listOf("127.0.0.1"), to.getValue("localhost").ips)
        assertEquals(2 to 1, to.getValue("127.0.0.1").let { it.requests to it.blocked })
        assertEquals(4L to 2L, Requests.count(1, "chat").let { it.all to it.blocked })
        app = "tube"
        assertEquals("echo hello", ask(front, "127.0.0.1", site.localPort))
    }

    @Test
    fun aSiteIsKnownByWhatItsFirstMessageSays() {
        val site = echo()
        val routes = AppRoutes().withFilter("chat", Filter("bad.example"))
        setVault(Vault(power = true, appRoutes = routes, siteRules = emptyMap()))
        val front = front({ direct("chat") }, tls = site.localPort)
        assertNotNull(ask(front, "127.0.0.1", site.localPort, hello("good.example")))
        assertNull(ask(front, "127.0.0.1", site.localPort, hello("www.bad.example")))
        val (bad, good) = Requests.list()
        assertEquals("good.example", good.host)
        assertEquals("TLS", good.protocol)
        assertEquals("www.bad.example", bad.host)
        assertTrue(bad.blocked)
        // Where the first message says nothing, what a DNS server said about the address does.
        val query = DnsWire.query("cdn.bad.example", DnsWire.TYPE_A, 1)
        Requests.learn(query, DnsWire.answer(query, listOf(loopback.address), 60))
        assertNull(ask(front, "127.0.0.1", site.localPort, ByteArray(20)))
        assertEquals("cdn.bad.example", Requests.list().first().host)
    }

    @Test
    fun whatIsOpenEndsWhenItIsBlocked() {
        val site = echo()
        setVault(Vault(power = true, watched = setOf("chat"), siteRules = emptyMap()))
        val front = front({ direct("chat") })
        Socks5Client.connect(front.port, "127.0.0.1", site.localPort, 5_000).use { s ->
            s.soTimeout = 5_000
            s.getOutputStream().write(1)
            assertEquals('e'.code, s.getInputStream().read())
            Requests.recheck()
            assertEquals(Requests.State.OPEN, Requests.list().single().state)
            setVault(Store.vault.value.let { it.copy(appRoutes = it.appRoutes.withFilter(AppRoutes.EVERY, Filter("127.0.0.1"))) })
            Requests.recheck()
            assertTrue(Requests.list().single().blocked)
            assertTrue(runCatching { while (s.getInputStream().read() >= 0) Unit }.exceptionOrNull() !is java.net.SocketTimeoutException)
        }
    }

    @Test
    fun aBlockedAppIsSeenTrying() {
        setVault(Vault(power = true, watched = setOf("game"), appRoutes = AppRoutes(mapOf("game" to AppRoutes.BLOCK))))
        val front = front({ DnsFront.Route(DnsFront.BLOCKED, pkg = "game") })
        assertNull(ask(front, "ads.example.com", 443))
        assertEquals("ads.example.com" to Requests.Why.APP, Requests.list().single().let { it.host to it.why })
        udp(front) { send ->
            send("7.7.7.7", 443)
            waitFor { Requests.list().let { it.size == 2 && it.first().why == Requests.Why.APP } }
        }
    }

    @Test
    fun aRuleThatBlocksIsSaidAsSuch() {
        setVault(Vault(power = true, watchAll = true, siteRules = emptyMap(), ownRules = listOf(OwnRule(sites = listOf("bad.example"), target = AppRoutes.BLOCK))))
        val none = ServerSocket(0, 1, loopback).use { it.localPort }
        val front = DnsFront(none) { DnsFront.Route(none, pkg = "chat") }.start()
        open += AutoCloseable { front.close() }
        assertNull(ask(front, "bad.example", 80))
        assertNull(ask(front, "good.example", 80))
        assertEquals(listOf(Requests.Why.UNREACHABLE to Requests.State.FAILED, Requests.Why.RULE to Requests.State.BLOCKED), Requests.list().map { it.why to it.state })
    }

    @Test
    fun theNarrowerFilterWins() {
        val own = listOf(
            Filter(), Filter("example.com", target = Filter.ALLOW), Filter("ads.example.com"), Filter("5.6.0.0/16", target = AppRoutes.DIRECT), Filter("5.6.7.8"),
            Filter(port = 53, target = "a"), Filter(port = 53, protocol = Protocol.UDP, target = "b"), Filter("off.org", target = "x", on = false),
        )
        val f = Filters(own, listOf(Filter("example.org", target = Filter.ALLOW), Filter("5.6.7.9")))
        fun at(name: String?, ip: String?, port: Int = 443, tcp: Boolean = true) = f.find(name, ip, port, tcp)?.target
        assertEquals(Filter.ALLOW, at("www.example.com", "5.6.7.8"))
        assertEquals(AppRoutes.BLOCK, at("x.ads.example.com", null))
        assertEquals(AppRoutes.BLOCK, at("off.org", null))
        assertEquals(AppRoutes.DIRECT, at(null, "5.6.1.1"))
        assertEquals(AppRoutes.BLOCK, at(null, "5.6.7.8"))
        // The app's own win over those for all.
        assertEquals(AppRoutes.DIRECT, at(null, "5.6.7.9"))
        assertEquals(AppRoutes.BLOCK, at("example.org", null))
        assertEquals("a", at("any.net", null, 53))
        assertEquals("b", at("any.net", null, 53, tcp = false))
        // What is still to be found out, and only where it can change something.
        assertFalse(f.needsAddress("www.example.com", 443, true))
        assertTrue(f.needsAddress("any.net", 443, true))
        assertTrue(f.needsName("5.6.7.8", 443, true))
        val ports = Filters(listOf(Filter(port = 25)), listOf(Filter("5.6.7.9"), Filter("example.org")))
        assertFalse(ports.needsAddress("any.net", 25, true))
        assertTrue(ports.needsAddress("any.net", 443, true))
        assertFalse(ports.needsAddress("example.org", 443, true))
        assertEquals(listOf("Everything", "UDP port 443", "All TCP", "a.com:80 TCP"), listOf(Filter(), Filter(port = 443, protocol = Protocol.UDP), Filter(protocol = Protocol.TCP), Filter("a.com", 80, Protocol.TCP)).map { it.label })
        assertEquals(Filter(), Filter.parse("*"))
    }

    @Test
    fun aFilterIsKeptWithTheAppsRoutes() {
        val a = Filter("a.com", target = "office")
        val r = AppRoutes().withFilter("chat", a).withFilter("chat", Filter(port = 25)).withFilter("chat", a.copy(target = AppRoutes.BLOCK))
        assertEquals(listOf(Filter("a.com"), Filter(port = 25)), r.filters["chat"])
        // As they were saved before they could do anything but block.
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        assertEquals(mapOf("chat" to listOf(Filter("1.2.3.4", 80))), json.decodeFromString<AppRoutes>("""{"denied":{"chat":[{"site":"1.2.3.4","port":80}]}}""").filters)
        assertEquals(listOf(a.copy(target = SiteRules.VPN, on = false)), AppRoutes().withFilter("chat", a).without("office").filters["chat"])

        // Its connection runs with the VPN. Without the VPN, only blocking is left to do.
        val v = Vault(power = true, profiles = listOf(Profile(id = "vpn"), Profile(id = "office")), siteRules = emptyMap(), appRoutes = AppRoutes().withFilter("chat", a))
        assertEquals(emptySet<String>(), v.looked)
        assertEquals(emptyList<String>(), v.appConnections())
        val on = v.copy(chain = listOf(ChainEntry("vpn", vpn = true)))
        assertEquals(setOf("chat"), on.looked)
        assertEquals(listOf("office"), on.appConnections())
        assertTrue(on.copy(appRoutes = AppRoutes().withFilter(AppRoutes.EVERY, Filter("10.0.0.5"))).privateInVpn)
        // To look at the direct ones too is a choice of its own.
        val direct = Vault(power = true, watchAll = true, appRoutes = AppRoutes(mapOf("bank" to AppRoutes.DIRECT)))
        assertEquals(emptySet<String>(), direct.looked)
        assertEquals(setOf("bank"), direct.copy(watchDirect = true).looked)
    }

    /** A connection's proxy: says its [name] to everybody, wherever they want to go. */
    private fun proxy(name: String): ServerSocket = ServerSocket(0, 50, loopback).also { s ->
        open += s
        thread(isDaemon = true) {
            while (!s.isClosed) runCatching {
                val c = s.accept()
                thread(isDaemon = true) {
                    runCatching {
                        val i = java.io.DataInputStream(c.getInputStream())
                        i.readFully(ByteArray(3))
                        c.getOutputStream().write(byteArrayOf(5, 0))
                        val head = ByteArray(4).also(i::readFully)
                        i.readFully(ByteArray((if (head[3].toInt() == 3) i.readUnsignedByte() else 4) + 2))
                        Socks5.replySuccess(c.getOutputStream())
                        i.read(ByteArray(1024))
                        c.getOutputStream().write(name.toByteArray())
                        while (i.read() >= 0) Unit
                    }
                    c.close()
                }
            }
        }
    }

    @Test
    fun aFilterSendsAPlaceItsOwnWay() {
        val here = echo()
        val vpn = proxy("vpn")
        val office = proxy("office")
        TunnelHub.update("office") { TunnelStatus(phase = Phase.CONNECTED, proxyPort = office.localPort) }
        val routes = AppRoutes()
            .withFilter("chat", Filter("7.7.7.7", target = "office"))
            .withFilter("chat", Filter("office.example", target = "office"))
            .withFilter("chat", Filter("127.0.0.1", target = AppRoutes.DIRECT))
            .withFilter("chat", Filter("9.9.9.0/24"))
            .withFilter("chat", Filter("9.9.9.9", target = Filter.ALLOW))
            .withFilter("chat", Filter("vpn.example", target = SiteRules.VPN))
        // Rules for everybody say otherwise, but the filter is narrower.
        val rules = listOf(OwnRule(sites = listOf("7.0.0.0/8", "bad.example"), target = AppRoutes.BLOCK))
        setVault(Vault(power = true, profiles = listOf(Profile(id = "vpn"), Profile(id = "office")), chain = listOf(ChainEntry("vpn", vpn = true)), siteRules = emptyMap(), ownRules = rules, appRoutes = routes))
        var route = DnsFront.Route(vpn.localPort, pkg = "chat")
        val front = DnsFront(vpn.localPort, tlsPort = 4433) { route }.start()
        open += AutoCloseable { front.close() }
        assertEquals("office", ask(front, "7.7.7.7", 80))
        assertEquals("office", Requests.list().first().way)
        assertNull(ask(front, "7.7.7.8", 80))
        assertEquals("vpn", ask(front, "8.8.8.8", 80))
        assertEquals(SiteRules.VPN, Requests.list().first().way)
        assertEquals("echo hello", ask(front, "127.0.0.1", here.localPort))
        assertEquals(AppRoutes.DIRECT, Requests.list().first().way)
        assertNull(ask(front, "9.9.9.1", 80))
        assertEquals("vpn", ask(front, "9.9.9.9", 80))
        // By what the first message says, whatever the address.
        assertEquals("office", ask(front, "8.8.8.8", 4433, hello("www.office.example")))
        assertEquals("vpn", ask(front, "8.8.8.8", 4433, hello("other.example")))
        assertNull(ask(front, "8.8.8.8", 4433, hello("bad.example")))
        // Also for an app that otherwise goes direct, or has a connection of its own.
        route = DnsFront.Route(vpn.localPort, app = AppRoutes.DIRECT, pkg = "chat")
        assertEquals("office", ask(front, "7.7.7.7", 80))
        route = DnsFront.Route(office.localPort, pkg = "chat")
        assertEquals("office", ask(front, "8.8.8.8", 80))
        assertEquals("office", Requests.list().first().way)
        assertEquals("vpn", ask(front, "8.8.8.8", 4433, hello("vpn.example")))
        // One that may only use the VPN never goes direct.
        route = DnsFront.Route(vpn.localPort, pkg = "chat", only = true)
        assertEquals("vpn", ask(front, "127.0.0.1", here.localPort))
        // Nobody else is meant.
        route = DnsFront.Route(vpn.localPort, pkg = "tube")
        assertNull(ask(front, "7.7.7.7", 80))
        // If its connection is down, it goes nowhere.
        route = DnsFront.Route(vpn.localPort, pkg = "chat")
        TunnelHub.update("office") { TunnelStatus(phase = Phase.ERROR) }
        assertNull(ask(front, "7.7.7.7", 80))
    }

    @Test
    fun allButSomePlacesCanBeBlocked() {
        val site = echo()
        val routes = AppRoutes().withFilter("chat", Filter()).withFilter("chat", Filter("good.example", target = Filter.ALLOW)).withFilter("chat", Filter("localhost", target = Filter.ALLOW))
        setVault(Vault(power = true, appRoutes = routes, siteRules = emptyMap()))
        val front = front({ direct("chat") }, tls = site.localPort)
        assertNotNull(ask(front, "127.0.0.1", site.localPort, hello("www.good.example")))
        assertNotNull(ask(front, "localhost", site.localPort))
        assertNull(ask(front, "127.0.0.1", site.localPort, hello("other.example")))
        assertNull(ask(front, "127.0.0.1", site.localPort))
        assertNull(ask(front, "other.example", 80))
    }

    @Test
    fun whatIsOpenEndsWhenItsWayChanges() {
        val vpn = proxy("vpn")
        setVault(Vault(power = true, profiles = listOf(Profile(id = "vpn")), chain = listOf(ChainEntry("vpn", vpn = true)), watched = setOf("chat"), siteRules = emptyMap()))
        val front = DnsFront(vpn.localPort) { DnsFront.Route(vpn.localPort, pkg = "chat") }.start()
        open += AutoCloseable { front.close() }
        Socks5Client.connect(front.port, "8.8.8.8", 80, 5_000).use { s ->
            s.soTimeout = 5_000
            s.getOutputStream().write(1)
            assertEquals('v'.code, s.getInputStream().read())
            setVault(Store.vault.value.let { it.copy(appRoutes = it.appRoutes.withFilter("chat", Filter("9.9.9.9", target = "x"))) })
            Requests.recheck()
            assertEquals(Requests.State.OPEN, Requests.list().single().state)
            setVault(Store.vault.value.let { it.copy(appRoutes = it.appRoutes.withFilter("chat", Filter("8.8.8.8", target = AppRoutes.DIRECT))) })
            Requests.recheck()
            assertTrue(runCatching { while (s.getInputStream().read() >= 0) Unit }.exceptionOrNull() !is java.net.SocketTimeoutException)
            waitFor { Requests.list().single().state == Requests.State.DONE }
        }
    }

    /** Opens a UDP relay; what [use] gets sends "ping" somewhere. */
    private fun udp(front: DnsFront, use: DatagramSocket.((String, Int) -> Unit) -> Unit) {
        Socket(loopback, front.port).use { control ->
            control.getOutputStream().write(byteArrayOf(5, 1, 0, 5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
            val reply = ByteArray(12).also { java.io.DataInputStream(control.getInputStream()).readFully(it) }
            assertEquals(0, reply[3].toInt())
            val port = ((reply[10].toInt() and 0xFF) shl 8) or (reply[11].toInt() and 0xFF)
            DatagramSocket(0, loopback).use { s ->
                s.soTimeout = 5_000
                s.use { host, to ->
                    val data = byteArrayOf(0, 0, 0, 1) + InetAddress.getByName(host).address + byteArrayOf((to shr 8).toByte(), to.toByte()) + "ping".toByteArray()
                    s.send(DatagramPacket(data, data.size, loopback, port))
                }
            }
        }
    }

    @Test
    fun datagramsAreNotedByWhereTheyGo() {
        val other = DatagramSocket(0, loopback)
        open += other
        thread(isDaemon = true) {
            runCatching {
                while (true) {
                    val p = DatagramPacket(ByteArray(100), 100)
                    other.receive(p)
                    other.send(DatagramPacket("pong!".toByteArray(), 5, p.socketAddress))
                }
            }
        }
        setVault(Vault(power = true, watched = setOf("chat"), siteRules = emptyMap()))
        val front = front({ direct("chat") })
        udp(front) { send ->
            repeat(2) {
                send("127.0.0.1", other.localPort)
                receive(DatagramPacket(ByteArray(100), 100))
            }
            val r = Requests.list().single()
            assertEquals(listOf(8L, 10L, other.localPort.toLong()), listOf(r.up, r.down, r.port.toLong()))
            assertFalse(r.tcp)
            setVault(Store.vault.value.let { it.copy(appRoutes = it.appRoutes.withFilter("chat", Filter("127.0.0.1"))) })
            Requests.recheck()
            send("127.0.0.1", other.localPort)
            waitFor { Requests.list().let { l -> l.size == 2 && l.all { it.blocked } } }
            // Allowed again, on the same socket.
            setVault(Store.vault.value.copy(appRoutes = AppRoutes()))
            send("127.0.0.1", other.localPort)
            receive(DatagramPacket(ByteArray(100), 100))
            assertEquals(3, Requests.list().size)
        }
    }

    @Test
    fun aDumpHasWhatWasSent() {
        val site = echo()
        setVault(Vault(power = true, watchAll = true, siteRules = emptyMap()))
        var app = "chat"
        val front = front({ direct(app) })
        val file = File(System.getProperty("java.io.tmpdir"), "tunely-test.pcap")
        Requests.startDump(file, "chat")
        val long = ByteArray(5_000) { ('a' + it % 26).code.toByte() }
        ask(front, "localhost", site.localPort, "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
        ask(front, "127.0.0.1", site.localPort, long)
        app = "tube"
        ask(front, "127.0.0.1", site.localPort, "secret".toByteArray())
        waitFor { Requests.list().none { it.state == Requests.State.OPEN } }
        val d = Requests.stopDump()!!
        assertNull(d.stopped)
        val b = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(d.bytes, file.length())
        assertEquals(0xA1B2C3D4.toInt(), b.getInt(0))
        assertEquals(101, b.getInt(20))
        var at = 24
        var n = 0
        val sent = HashMap<Int, StringBuilder>()
        while (at < b.capacity()) {
            val size = b.getInt(at + 8)
            val p = ByteArray(size).also { b.position(at + 16); b.get(it) }
            assertEquals(size, ((p[2].toInt() and 0xFF) shl 8) or (p[3].toInt() and 0xFF))
            assertEquals(0xFFFF, sum(p, 0, 20))
            val length = size - 20
            assertEquals(0xFFFF, sum(p.copyOfRange(12, 20) + byteArrayOf(0, p[9], (length shr 8).toByte(), length.toByte()) + p.copyOfRange(20, size), 0, 12 + length))
            if (p[9].toInt() == 6 && p[12].toInt() == 10) sent.getOrPut(((p[20].toInt() and 0xFF) shl 8) or (p[21].toInt() and 0xFF)) { StringBuilder() }.append(String(p, 40, size - 40))
            at += 16 + size
            n++
        }
        assertEquals(d.packets, n)
        assertEquals(listOf("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n", String(long)), sent.toSortedMap().values.map { it.toString() })
        file.delete()
    }

    private fun sum(b: ByteArray, from: Int, n: Int): Int {
        var s = 0
        for (i in from until from + n) s += (b[i].toInt() and 0xFF) shl (if ((i - from) % 2 == 0) 8 else 0)
        while (s shr 16 != 0) s = (s and 0xFFFF) + (s shr 16)
        return s
    }
}
