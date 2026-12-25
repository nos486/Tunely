package app.tunely.mac

import app.tunely.Host
import app.tunely.data.Kind
import app.tunely.data.LogBus
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.service.XrayLink
import app.tunely.vpn.DnsFront
import app.tunely.vpn.Socks5Client
import app.tunely.vpn.VpnConfig
import app.tunely.xray.freePort
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** What every program of a Mac makes together is a lot more than what a test of one of them shows. */
class ManyConnectionsTest {
    private val dir: File = Files.createTempDirectory("tunely").toFile()
    private val program = File(System.getProperty("tunely.xray").orEmpty())
    private val id = "b831381d-6324-4d53-ad4f-8cda48b30811"
    private val here = InetAddress.getByName("127.0.0.1")

    private fun waitFor(what: String, sec: Int, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + sec * 1000
        while (!ok()) {
            if (System.currentTimeMillis() > end) throw AssertionError("$what\n" + LogBus.lines.value.joinToString("\n") { it.text })
            Thread.sleep(50)
        }
    }

    private fun associate(port: Int): Pair<Socket, InetSocketAddress> {
        val s = Socket(here, port).apply { soTimeout = 10_000 }
        val input = DataInputStream(s.getInputStream())
        s.getOutputStream().write(byteArrayOf(5, 1, 0))
        input.readFully(ByteArray(2))
        s.getOutputStream().write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
        input.readFully(ByteArray(8))
        return s to InetSocketAddress(here, input.readUnsignedShort())
    }

    @Test fun theFrontCarriesThousandsAtOnce() {
        Host.current = MacHost(dir, program, { ByteArray(32) })
        Store.init()
        // A proxy that sends every datagram back.
        val echo = DatagramSocket(InetSocketAddress(here, 0))
        thread(isDaemon = true) {
            val p = DatagramPacket(ByteArray(2_000), 2_000)
            while (true) {
                p.length = 2_000
                echo.receive(p)
                echo.send(p)
            }
        }
        val proxy = ServerSocket(0, 500, here)
        val held = ArrayList<Socket>()
        thread(isDaemon = true) {
            while (true) {
                val s = proxy.accept().also { held += it }
                val input = DataInputStream(s.getInputStream())
                val p = echo.localPort
                input.readFully(ByteArray(3))
                s.getOutputStream().write(byteArrayOf(5, 0))
                input.readFully(ByteArray(10))
                s.getOutputStream().write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, (p shr 8).toByte(), p.toByte()))
            }
        }
        val front = DnsFront(proxy.localPort).start()
        val threads = Thread.activeCount()
        val datagram = byteArrayOf(0, 0, 0, 1, 1, 2, 3, 4, 1, 0xBB.toByte()) + "hello".toByteArray()
        val client = DatagramSocket(InetSocketAddress(here, 0)).apply { soTimeout = 10_000 }
        val flows = List(FLOWS) {
            associate(front.port).also { (_, relay) ->
                client.send(DatagramPacket(datagram, datagram.size, relay))
                val back = DatagramPacket(ByteArray(100), 100)
                client.receive(back)
                assertArrayEquals(datagram, back.data.copyOf(back.length))
            }.first
        }
        assertTrue("${Thread.activeCount()} threads", Thread.activeCount() < threads + 50)

        // The way the VPN is looked at, with all of them still there.
        Socks5Client.connect(front.port, VpnConfig.DNS_V4, DnsFront.CHECK_PORT, 5_000).use {
            assertArrayEquals(DnsFront.CHECK_ANSWER, it.inputStream.readBytes())
        }
        flows.forEach { it.close() }
        front.close()
    }

    @Test fun programsShareConnectionsWhereNewOnesAreTurnedAway() {
        assumeTrue("no Xray", program.isFile)
        val host = MacHost(dir, program, { ByteArray(32) })
        Host.current = host
        Store.init()
        val web = HttpServer.create(InetSocketAddress(here, 0), 0)
        web.createContext("/") { x -> x.sendResponseHeaders(200, 5); x.responseBody.use { it.write("hello".toByteArray()) } }
        web.start()
        val port = freePort()
        File(dir, "server.json").writeText(
            """{"inbounds":[{"port":$port,"listen":"127.0.0.1","protocol":"vless","settings":{"clients":[{"id":"$id"}],"decryption":"none"},
            "streamSettings":{"network":"ws"}}],"outbounds":[{"protocol":"freedom","settings":{"finalRules":[{"action":"allow"}]}}]}""",
        )
        val server = ProcessBuilder(program.path, "run", "-c", "$dir/server.json").redirectErrorStream(true).redirectOutput(File(dir, "server.out")).start()
        waitFor("the server", 20) { runCatching { Socket(here, port).close() }.isSuccess }

        // The network between: it lets a few connections live at a time, and cuts all others.
        val open = AtomicInteger()
        val network = ServerSocket(0, 500, here)
        thread(isDaemon = true) {
            while (true) {
                val c = network.accept()
                if (open.incrementAndGet() > 3) {
                    open.decrementAndGet()
                    c.close()
                    continue
                }
                val s = Socket(here, port)
                for ((from, to) in listOf(c to s, s to c)) thread(isDaemon = true) {
                    runCatching { from.getInputStream().copyTo(to.getOutputStream()) }
                    runCatching { from.close() }
                    runCatching { to.close() }
                    if (from === c) open.decrementAndGet()
                }
            }
        }
        val p = Profile(
            kind = Kind.XRAY, name = "A", host = "127.0.0.1", port = network.localPort,
            xrayLink = "vless://$id@127.0.0.1:${network.localPort}?type=ws&encryption=none&security=none#A",
        )
        val proxy = freePort()
        fun hold() = Socks5Client.connect(proxy, "127.0.0.1", web.address.port, 5_000).apply { soTimeout = 3_000 }
        fun answers(s: Socket) = runCatching {
            s.outputStream.write("GET / HTTP/1.1\r\nHost: a\r\n\r\n".toByteArray())
            s.inputStream.read() >= 0
        }.getOrDefault(false)
        val link = XrayLink(p, proxy, measure = { hold().use { s -> if (answers(s)) 5 else error("no answer") } })
        try {
            link.connect()
            val first = List(20) { hold() }
            // All at once, as programs do.
            assertFalse(first.map { s -> CompletableFuture.supplyAsync({ answers(s) }) { thread(isDaemon = true) { it.run() } } }.map { it.get() }.all { it })
            first.forEach { it.close() }
            waitFor("programs share", 30) { LogBus.lines.value.any { "now share" in it.text } }
            assertTrue(link.isAlive())
            val then = List(20) { hold() }
            assertTrue(LogBus.lines.value.joinToString("\n") { it.text }, then.all(::answers))
            then.forEach { it.close() }
        } finally {
            link.close()
            server.destroy()
            web.stop(0)
        }
    }

    @Test fun theTunnelIsMadeAgainOnlyWhenThatCanHelp() {
        val looks = Looks()
        repeat(5) { assertFalse("never worked", looks.stuck(false)) }
        assertFalse(looks.stuck(true))
        assertFalse(looks.stuck(false))
        assertTrue(looks.stuck(false))
        assertFalse(looks.stuck(true))
        val tries = (1..20).count { looks.stuck(false) }
        assertTrue("$tries", tries == 3)
    }

    private companion object {
        const val FLOWS = 1_500
    }
}
