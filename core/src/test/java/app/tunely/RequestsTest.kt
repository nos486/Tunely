package app.tunely

import app.tunely.data.AppRoutes
import app.tunely.data.Denial
import app.tunely.data.Denials
import app.tunely.data.NetPin
import app.tunely.data.OwnRule
import app.tunely.data.Store
import app.tunely.data.Vault
import app.tunely.data.Wall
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
        assertEquals(Denial("1.2.3.4"), Denial.parse(" 1.2.3.4 "))
        assertEquals(Denial("1.2.3.4", 443), Denial.parse("1.2.3.4:443"))
        assertEquals(Denial("10.0.0.0/8"), Denial.parse("10.0.0.0/8"))
        assertEquals(Denial("ads.example.com"), Denial.parse("https://Ads.Example.com/"))
        assertEquals(Denial("example.com", 80), Denial.parse("example.com:80"))
        assertEquals(Denial(port = 25), Denial.parse(":25"))
        assertEquals("[2001:db8:0:0:0:0:0:1]:53", Denial.parse("[2001:db8::1]:53")!!.label)
        assertEquals("Port 25", Denial(port = 25).label)
        for (bad in listOf("", ":", ":0", "a b", "example.com:99999", "1.2.3", "1.2.3.4:x")) assertNull(bad, Denial.parse(bad))
    }

    @Test
    fun whatADenialIsAbout() {
        val d = Denials(listOf(Denial("example.com"), Denial("site.org", 80), Denial("5.6.0.0/16"), Denial("9.9.9.9", 53), Denial(port = 25), Denial("2001:db8:0:0:0:0:0:1")))
        assertTrue(d.deny("example.com", null, 443))
        assertTrue(d.deny("a.b.Example.com", null, 1))
        assertFalse(d.deny("notexample.com", null, 443))
        assertTrue(d.deny("www.site.org", null, 80))
        assertFalse(d.deny("www.site.org", null, 443))
        assertTrue(d.deny(null, "5.6.7.8", 443))
        assertFalse(d.deny(null, "5.7.7.8", 443))
        assertTrue(d.deny(null, "9.9.9.9", 53))
        assertFalse(d.deny(null, "9.9.9.9", 443))
        assertTrue(d.deny("any.net", "7.7.7.7", 25))
        assertTrue(d.deny(null, "2001:db8:0:0:0:0:0:1", 443))
    }

    @Test
    fun onlyWhatIsLookedAtGoesThroughTunely() {
        val none = Vault(power = true)
        assertFalse(none.stays)
        assertFalse(none.records("chat"))
        val v = none.copy(watched = setOf("chat"))
        assertTrue(v.stays)
        assertTrue(v.records("chat"))
        assertFalse(v.records("tube"))
        assertEquals(Wall(setOf("chat"), allBut = false, looked = setOf("chat")), v.wall(NetPin.WIFI))
        assertTrue(v.wall(NetPin.WIFI)!!.carries)
        assertNull(v.copy(power = false).wall(NetPin.WIFI))

        val denied = none.copy(appRoutes = AppRoutes().withDenial("tube", Denial("1.2.3.4"), true))
        assertEquals(setOf("tube"), denied.looked)
        assertEquals("1 destination blocked", denied.appRoutes.firewallSummary)
        assertEquals(AppRoutes(), denied.appRoutes.withDenial("tube", Denial("1.2.3.4"), false))
        // Without internet at all, there is nothing left to keep it from.
        val blocked = denied.copy(appRoutes = denied.appRoutes.assign(AppRoutes.BLOCK, listOf("tube")))
        assertEquals(Wall(setOf("tube"), allBut = false), blocked.wall(NetPin.WIFI))
        assertEquals(setOf("tube"), blocked.copy(watched = setOf("tube")).wall(NetPin.WIFI)!!.looked)
        // While all others are blocked, those let through stay out of the VPN, but not the watched one.
        val only = v.copy(appRoutes = AppRoutes(mapOf("chat" to AppRoutes.DIRECT, "mail" to AppRoutes.DIRECT), othersBlocked = true))
        assertEquals(Wall(setOf("mail", AppRoutes.ANDROID_AUTO), allBut = true, looked = setOf("chat")), only.wall(NetPin.WIFI))
        assertTrue(none.copy(appRoutes = AppRoutes().withDenial(AppRoutes.EVERY, Denial(port = 25), true)).records("anything"))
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
        setVault(v.copy(appRoutes = AppRoutes().withDenial("chat", Denial("127.0.0.0/8", site.localPort), true)))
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
        val routes = AppRoutes().withDenial("chat", Denial("bad.example"), true)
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
            setVault(Store.vault.value.let { it.copy(appRoutes = it.appRoutes.withDenial(AppRoutes.EVERY, Denial("127.0.0.1"), true)) })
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
            setVault(Store.vault.value.let { it.copy(appRoutes = it.appRoutes.withDenial("chat", Denial("127.0.0.1"), true)) })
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
