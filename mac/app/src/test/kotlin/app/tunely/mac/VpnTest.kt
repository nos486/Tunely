package app.tunely.mac

import app.tunely.Host
import app.tunely.data.Kind
import app.tunely.data.LogBus
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.service.Phase
import app.tunely.service.TunnelHub
import app.tunely.xray.freePort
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

    @Test fun everyProgramGoesThroughTheConnection() {
        assumeTrue(System.getenv("TUNELY_VPN_TEST") != null)
        val network = MacNetwork.read()!!
        // The V2Ray server is on this Mac as well, so its own traffic has to stay out of the tunnel.
        val port = freePort()
        val seen = File(dir, "server.log")
        File(dir, "server.json").writeText(
            """{"log":{"access":"$seen"},"dns":{"servers":["${network.dns.first()}"]},"inbounds":[{"port":$port,"listen":"127.0.0.1","protocol":"vless",
            "settings":{"clients":[{"id":"$id"}],"decryption":"none"},"streamSettings":{"network":"ws"}}],
            "outbounds":[{"protocol":"freedom","settings":{"domainStrategy":"UseIPv4","finalRules":[{"action":"allow"}]},"streamSettings":{"sockopt":{"interface":"${network.card}"}}}]}""",
        )
        val server = ProcessBuilder(program.path, "run", "-c", "$dir/server.json").redirectErrorStream(true).redirectOutput(File(dir, "server.out")).start()
        val vpn = Vpn(dir, program) { command -> run("/usr/bin/sudo", "-n", "/bin/sh", "-c", command) }
        val host = MacHost(dir, program, { ByteArray(32) }, vpn = vpn)
        Host.current = host
        Store.init()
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

            // Its interface ends by itself, and comes back.
            run("/usr/bin/sudo", "-n", "/usr/bin/pkill", "-f", "^/var/run/tunely.*/xray ")
            waitFor("the VPN comes back") { page("https://www.wikipedia.org") in listOf("200", "301") && "wikipedia.org" in seen.readText() }

            tunnels.stop(p.id)
            waitFor("the VPN is off") { host.route.value.ownerId == null }
            seen.writeText("")
            assertEquals("200", page("https://example.org"))
            assertFalse("example.org" in seen.readText())
        } finally {
            host.close()
            server.destroy()
        }
        waitFor("the helper ends") { File("/var/run").list().orEmpty().none { it.startsWith("tunely.") } }
        assertFalse("198.18.0.2" in run("/usr/sbin/scutil", "--dns").output)
    }
}
