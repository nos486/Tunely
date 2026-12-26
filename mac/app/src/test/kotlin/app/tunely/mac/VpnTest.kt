package app.tunely.mac

import app.tunely.Host
import app.tunely.data.AppRoutes
import app.tunely.data.Filter
import app.tunely.data.Kind
import app.tunely.data.LogBus
import app.tunely.data.Net
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.data.Usage
import app.tunely.service.Phase
import app.tunely.service.TunnelHub
import app.tunely.vpn.Requests
import app.tunely.xray.freePort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The VPN itself, on a Mac where sudo asks nothing. It takes over the network of the whole machine
 * for a moment, so it only runs when TUNELY_VPN_TEST is set, as the "Mac app" workflow does.
 */
class VpnTest {
    private val dir: File = Files.createTempDirectory("tunely").toFile()
    private val program = File(System.getProperty("tunely.xray").orEmpty())
    private val id = "b831381d-6324-4d53-ad4f-8cda48b30811"

    private fun waitFor(what: String, sec: Int = 40, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + sec * 1000
        while (!ok()) {
            if (System.currentTimeMillis() > end) throw AssertionError("$what\n" + LogBus.lines.value.joinToString("\n") { "${it.profileName}: ${it.text}" })
            Thread.sleep(100)
        }
    }

    /** A program that knows nothing of proxies. */
    private fun page(url: String): String = run("/usr/bin/curl", "-sS", "-m", "15", "-o", "/dev/null", "-w", "%{http_code}", url, timeoutSec = 20).output

    /** curl says why before it says that there was no answer. */
    private fun refused(url: String): Boolean = page(url).endsWith("000")

    /** Where it breaks, when it does: each part of the way on its own, and what every program on it said. */
    private fun report(proxy: Int, card: String): String {
        fun said(vararg command: String) = "\$ " + command.joinToString(" ") + "\n" + run(*command, timeoutSec = 20).output.trim().take(4_000)
        fun curl(vararg way: String) = said("/usr/bin/curl", "-sS", "-m", "8", "-o", "/dev/null", "-w", "%{http_code} from %{remote_ip}", *way)
        val helper = File("/var/run").listFiles { f -> f.name.startsWith("tunely.") }.orEmpty().firstOrNull()
        return listOf(
            curl("https://example.com"),
            curl("https://1.1.1.1"),
            curl("--interface", card, "https://1.1.1.1"),
            curl("-x", "socks5h://127.0.0.1:${Net.outside}", "https://example.com"),
            curl("-x", "socks5h://127.0.0.1:${Net.outside}", "https://1.1.1.1"),
            curl("-x", "socks5h://127.0.0.1:$proxy", "https://example.com"),
            curl("-x", "socks5h://127.0.0.1:$proxy", "https://1.1.1.1"),
            said("/usr/bin/dscacheutil", "-q", "host", "-a", "name", "example.com"),
            said("/usr/sbin/scutil", "--dns"),
            said("/sbin/route", "-n", "get", "1.1.1.1"),
            said("/sbin/route", "-n", "get", "-ifscope", card, "1.1.1.1"),
            said("/usr/sbin/netstat", "-rn", "-f", "inet"),
        ).joinToString("\n") + listOf(File(helper, "status"), File(helper, "log"), File(dir, "server.log"), File(dir, "server.out"))
            .joinToString("") { f -> "\n== ${f.name}\n" + runCatching { f.readText().takeLast(6_000) }.getOrElse { "$it" } } +
            "\n== Tunely\n" + LogBus.lines.value.joinToString("\n") { "${it.profileName}: ${it.text}" }
    }

    @Test fun everyProgramGoesThroughTheConnection() {
        assumeTrue(System.getenv("TUNELY_VPN_TEST") != null)
        val network = MacNetwork.read()!!
        // The V2Ray server is on this Mac as well, so its own traffic has to stay out of the tunnel.
        val port = freePort()
        val seen = File(dir, "server.log")
        File(dir, "server.json").writeText(
            """{"log":{"access":"$seen","loglevel":"info"},"dns":{"servers":["${network.dns.first()}"]},"inbounds":[{"port":$port,"listen":"127.0.0.1","protocol":"vless",
            "settings":{"clients":[{"id":"$id"}],"decryption":"none"},"streamSettings":{"network":"ws"}}],
            "outbounds":[{"protocol":"freedom","settings":{"finalRules":[{"action":"allow"}]},"streamSettings":{"sockopt":{"domainStrategy":"UseIPv4","interface":"${network.card}"}}}]}""",
        )
        val server = ProcessBuilder(program.path, "run", "-c", "$dir/server.json").redirectErrorStream(true).redirectOutput(File(dir, "server.out")).start()
        val vpn = Vpn(dir, program, admin = { command -> run("/usr/bin/sudo", "-n", "/bin/sh", "-c", command) })
        val host = MacHost(dir, program, { ByteArray(32) }, vpn = vpn)
        Host.current = host
        Store.init()
        Usage.init()
        val p = Profile(
            kind = Kind.XRAY, name = "A", host = "127.0.0.1", port = port,
            xrayLink = "vless://$id@127.0.0.1:$port?type=ws&encryption=none&security=none#A",
        )
        Store.upsert(p)
        val tunnels = Tunnels(host)
        try {
            assertEquals("200", page("https://example.com"))
            assertFalse(seen.exists() && "example.com" in seen.readText())

            tunnels.start(p, system = true)
            waitFor("the VPN is up") { host.route.value.ownerId == p.id || host.route.value.problems.isNotEmpty() }
            assertEquals(emptyMap<String, String>(), host.route.value.problems)
            assertEquals(Phase.CONNECTED, TunnelHub.get(p.id)?.phase)
            assertEquals("200", page("https://example.com"))
            assertTrue(seen.readText(), "example.com:443" in seen.readText())

            // macOS says who uses how much, and what Tunely carries is not counted again.
            val looking = CoroutineScope(Dispatchers.IO).also { it.launch { Usage.watch() } }
            run("/usr/bin/curl", "-sS", "-m", "30", "--limit-rate", "1M", "-o", "/dev/null", "https://speed.cloudflare.com/__down?bytes=5000000", timeoutSec = 40)
            fun used() = Usage.history.value.days.values.flatMap { it.entries }.associate { it.key to it.value.down }
            waitFor("curl's download is counted") { (used()["/usr/bin/curl"] ?: 0) > 4_000_000 }
            looking.cancel()
            println("Counted: ${used()}")
            assertTrue("${used()}", used().getValue("/usr/bin/curl") < 6_000_000)
            assertTrue("${used()}", used().keys.none { "xray" in it })

            // Its interface ends by itself, and comes back.
            run("/usr/bin/sudo", "-n", "/usr/bin/pkill", "-f", "^/var/run/tunely.*/xray ")
            waitFor("the VPN comes back") { page("https://www.wikipedia.org") in listOf("200", "301") && "wikipedia.org" in seen.readText() }

            // Its interface is there but lets nothing through: Tunely sees that by itself.
            waitFor("a look gets through") { host.arrives() }
            Thread.sleep(16_000) // for Tunely's own look
            run("/usr/bin/sudo", "-n", "/usr/bin/pkill", "-STOP", "-f", "^/var/run/tunely.*/xray ")
            assertFalse(host.arrives())
            seen.writeText("")
            waitFor("the VPN is made again", 90) { page("https://example.com") == "200" && "example.com:443" in seen.readText() }
            assertEquals(p.id, host.route.value.ownerId)

            // A program with a rule of its own goes around it, and back.
            Store.setApp("/usr/bin/curl", AppRoutes.DIRECT)
            waitFor("curl goes around the VPN") {
                seen.writeText("")
                page("https://example.net") == "200" && "example.net" !in seen.readText()
            }
            assertEquals(p.id, host.route.value.ownerId)
            Store.setApp("/usr/bin/curl", null)
            waitFor("curl goes through the VPN again") { page("https://example.net") == "200" && "example.net" in seen.readText() }

            tunnels.stop(p.id)
            waitFor("the VPN is off") { host.route.value.ownerId == null }
            seen.writeText("")
            assertEquals("200", page("https://example.org"))
            assertFalse("example.org" in seen.readText())

            // The firewall alone: it stops an app, then only its way to one site, and tells who asked.
            tunnels.setFirewall(true)
            Store.setApp("/usr/bin/curl", AppRoutes.BLOCK)
            waitFor("the firewall is up") { host.wall.value.up || host.wall.value.problem != null }
            assertEquals(WallState(up = true), host.wall.value)
            waitFor("curl is blocked") { refused("https://example.org") }
            Store.setApp("/usr/bin/curl", null)
            waitFor("the firewall has nothing to do") { !host.wall.value.up }
            assertEquals("200", page("https://example.org"))

            Store.putFilter("/usr/bin/curl", Filter("example.org"))
            waitFor("the firewall is up for a filter") { host.wall.value.up }
            waitFor("curl can't open that site") { refused("https://example.org") }
            assertEquals("200", page("https://example.com"))
            // All others go straight out over the network card, and Tunely doesn't see them.
            val other = run("/usr/bin/nc", "-z", "-G", "10", "example.net", "443", timeoutSec = 20)
            assertEquals(other.output, 0, other.code)
            assertTrue("${Requests.list()}", Requests.list().none { it.name == "example.net" })
            val asked = Requests.list("/usr/bin/curl")
            assertEquals("$asked", Requests.Why.DENIED, asked.first { it.name == "example.org" }.why)
            assertTrue("$asked", asked.any { it.name == "example.com" && !it.blocked && it.way == AppRoutes.DIRECT && it.down > 0 })
            Store.removeFilter("/usr/bin/curl", Filter("example.org"))

            // It holds for a program that was given nothing too, and with a connection.
            Store.setWatchAll(true)
            waitFor("the requests of all come") { page("https://example.net") == "200" && Requests.list().any { it.name == "example.net" } }
            tunnels.start(p, system = true)
            waitFor("the VPN is up again") { host.route.value.ownerId == p.id }
            waitFor("traffic goes through it") { page("https://example.net") == "200" && "example.net" in seen.readText() }
            tunnels.disconnect()
            waitFor("only the firewall stays") { host.route.value.ownerId == null && host.wall.value.up }
            seen.writeText("")
            waitFor("traffic goes out") { page("https://example.org") == "200" }
            assertFalse("example.org" in seen.readText())
            tunnels.setFirewall(false)
            waitFor("the firewall is off") { !host.wall.value.up }
            assertEquals("200", page("https://example.org"))
        } catch (e: Throwable) {
            println(report(TunnelHub.get(p.id)?.proxyPort ?: 0, network.card))
            throw e
        } finally {
            host.close()
            server.destroy()
        }
        waitFor("the helper ends") { File("/var/run").list().orEmpty().none { it.startsWith("tunely.") } }
        assertFalse("198.18.0.2" in run("/usr/sbin/scutil", "--dns").output)
    }
}
