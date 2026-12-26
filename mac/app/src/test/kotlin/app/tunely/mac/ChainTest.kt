package app.tunely.mac

import app.tunely.Attention
import app.tunely.Host
import app.tunely.data.ChainEntry
import app.tunely.data.Kind
import app.tunely.data.LogBus
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.service.Phase
import app.tunely.service.TunnelHub
import app.tunely.vpn.Socks5Client
import app.tunely.xray.XrayConfigException
import app.tunely.xray.freePort
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.AssumptionViolatedException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runners.model.Statement
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files

/** The real thing, with Xray's program at both ends: two V2Ray servers, one reached through the other. */
class ChainTest {
    private val dir: File = Files.createTempDirectory("tunely").toFile()
    private val program = File(System.getProperty("tunely.xray").orEmpty())
    private val id = "b831381d-6324-4d53-ad4f-8cda48b30811"

    /** Whatever fails, Tunely's log tells what its connections were doing. */
    @get:Rule val log = TestRule { test, _ ->
        object : Statement() {
            override fun evaluate() = try {
                test.evaluate()
            } catch (e: AssumptionViolatedException) {
                throw e
            } catch (e: Throwable) {
                throw AssertionError("$e\nat ${System.currentTimeMillis()}\n" + LogBus.lines.value.joinToString("\n") { "${it.time} ${it.profileName}: ${it.text}" }, e)
            }
        }
    }

    private fun waitFor(what: String, sec: Int = 25, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + sec * 1000
        while (!ok()) {
            if (System.currentTimeMillis() > end) throw AssertionError(what)
            Thread.sleep(50)
        }
    }

    private fun server(port: Int): Process {
        val config = File(dir, "server$port.json")
        config.writeText(
            """{"log":{"access":"$dir/server$port.log"},"inbounds":[{"port":$port,"listen":"127.0.0.1","protocol":"vless",
            "settings":{"clients":[{"id":"$id"}],"decryption":"none"},"streamSettings":{"network":"ws"}}],
            "outbounds":[{"protocol":"freedom","settings":{"finalRules":[{"action":"allow"}]}}]}""",
        )
        return ProcessBuilder(program.path, "run", "-c", config.path).redirectErrorStream(true).redirectOutput(File(dir, "server$port.out")).start()
            .also { waitFor("server $port") { runCatching { Socket("127.0.0.1", port).close() }.isSuccess } }
    }

    private fun profile(name: String, port: Int) = Profile(
        kind = Kind.XRAY, name = name, host = "127.0.0.1", port = port,
        xrayLink = "vless://$id@127.0.0.1:$port?type=ws&encryption=none&security=none#$name",
    )

    @Test fun chainCarriesTheSystemsTraffic() {
        assumeTrue("no Xray", program.isFile)
        val web = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        web.createContext("/") { x -> x.sendResponseHeaders(200, 5); x.responseBody.use { it.write("hello".toByteArray()) } }
        web.start()
        val ports = listOf(freePort(), freePort())
        val servers = ports.map(::server)

        var systemPort = 0
        val key = ByteArray(32) { it.toByte() }
        val host = MacHost(dir, program, { key }, SystemProxy(File(dir, "before.json")) { args ->
            when (args[0]) {
                "-listallnetworkservices" -> Finished(0, "note\nWi-Fi")
                "-getsocksfirewallproxy" -> Finished(0, "Enabled: ${if (systemPort > 0) "Yes" else "No"}\nServer: ${if (systemPort > 0) "127.0.0.1" else ""}\nPort: $systemPort")
                "-setsocksfirewallproxy" -> { systemPort = args[3].toInt(); Finished(0, "") }
                else -> { if (args[2] == "off") systemPort = 0; Finished(0, "") }
            }
        })
        host.setWholeMac(false)
        Host.current = host
        Store.init()
        // This Mac's own addresses would go directly, and the web server here is one of those.
        Store.setBypassLan(false)
        val (a, b) = profile("A", ports[0]) to profile("B", ports[1])
        Store.upsert(a)
        Store.upsert(b)
        assertFalse(id in File(dir, "vault.bin").readBytes().decodeToString())

        val tunnels = Tunnels(host)
        tunnels.start(a, system = false)
        waitFor("A connects") { TunnelHub.get(a.id)?.phase == Phase.CONNECTED }
        tunnels.start(b, system = true, via = a.id)
        waitFor("B connects") { TunnelHub.get(b.id)?.phase == Phase.CONNECTED && host.route.value.ownerId == b.id }

        Socks5Client.connect(systemPort, "localhost", web.address.port, 5_000).use { s ->
            s.outputStream.write("GET / HTTP/1.0\r\n\r\n".toByteArray())
            assertTrue(s.inputStream.readBytes().decodeToString().endsWith("hello"))
        }
        assertTrue("B is reached through A", ":${ports[1]}" in File(dir, "server${ports[0]}.log").readText())
        assertTrue(":${web.address.port}" in File(dir, "server${ports[1]}.log").readText())
        // Only for someone who sees them, and then at once.
        Attention.watch(true)
        waitFor("bytes are counted") { (TunnelHub.get(b.id)?.received ?: 0) > 5 }

        val clients = { ProcessHandle.current().children().filter { it.info().command().orElse("") == program.path }.count() }
        assertEquals(4, clients())
        tunnels.stop(a.id)
        waitFor("all stopped") { clients() == 2L }
        assertEquals(emptyList<Any>(), Store.vault.value.running)
        assertEquals(0, systemPort)

        // Next to each other: neither goes through the other, and stopping one leaves the other.
        fun hello(port: Int): Boolean = Socks5Client.connect(port, "localhost", web.address.port, 5_000).use { s ->
            s.outputStream.write("GET / HTTP/1.0\r\n\r\n".toByteArray())
            s.inputStream.readBytes().decodeToString().endsWith("hello")
        }
        val logs = ports.map { File(dir, "server$it.log") }
        logs.forEach { it.writeText("") }
        tunnels.start(a, system = false)
        waitFor("A connects") { TunnelHub.get(a.id)?.phase == Phase.CONNECTED }
        tunnels.start(b, system = true)
        waitFor("B connects") { TunnelHub.get(b.id)?.phase == Phase.CONNECTED && host.route.value.ownerId == b.id }
        assertTrue(hello(systemPort))
        assertTrue(":${web.address.port}" in logs[1].readText())
        assertFalse(logs[0].readText(), ":${ports[1]}" in logs[0].readText() || ":${web.address.port}" in logs[0].readText())
        val portOfA = TunnelHub.get(a.id)!!.proxyPort
        assertTrue(hello(portOfA))
        assertTrue(":${web.address.port}" in logs[0].readText())
        tunnels.stop(b.id)
        waitFor("B stopped") { clients() == 3L && systemPort == 0 }
        assertTrue(hello(portOfA))

        // A proxy that runs can get the Mac's traffic, at the port it has.
        tunnels.start(a, system = true)
        waitFor("A has the traffic") { host.route.value.ownerId == a.id && TunnelHub.get(a.id)?.phase == Phase.CONNECTED }
        assertEquals(portOfA, TunnelHub.get(a.id)?.proxyPort)
        assertTrue(hello(systemPort))
        tunnels.stopAll()
        waitFor("all stopped again") { clients() == 2L && systemPort == 0 }
        tunnels.resume()
        waitFor("A is back") { host.route.value.ownerId == a.id }

        // The order of the connections can be changed while they run.
        fun up(vararg ps: Profile) = host.route.value.ownerId == ps.last().id && ps.all { TunnelHub.get(it.id)?.phase == Phase.CONNECTED }
        tunnels.run(listOf(ChainEntry(a.id), ChainEntry(b.id, vpn = true)))
        waitFor("B through A") { up(a, b) }
        logs.forEach { it.writeText("") }
        assertTrue(hello(systemPort))
        assertTrue(logs[0].readText(), ":${ports[1]}" in logs[0].readText())
        tunnels.run(listOf(ChainEntry(b.id), ChainEntry(a.id, vpn = true)))
        waitFor("A through B") { up(b, a) }
        logs.forEach { it.writeText("") }
        assertTrue(hello(systemPort))
        assertTrue(logs[1].readText(), ":${ports[0]}" in logs[1].readText())
        tunnels.disconnect()
        waitFor("both stopped") { clients() == 2L && systemPort == 0 }
        assertEquals(listOf(b.id, a.id), Store.vault.value.plan.map { it.id })
        tunnels.stopAll()
        waitFor("all stopped at last") { clients() == 2L }

        val e = assertThrows(XrayConfigException::class.java) {
            host.xray { }.start("""{"inbounds":[{"port":${freePort()},"protocol":"no such thing"}]}""")
        }
        assertTrue(e.message!!, "no such thing" in e.message!!)

        servers.forEach { it.destroy() }
        web.stop(0)
    }
}
