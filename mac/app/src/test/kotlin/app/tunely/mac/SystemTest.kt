package app.tunely.mac

import app.tunely.data.Net
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

class SystemTest {
    private val dir: File = Files.createTempDirectory("tunely").toFile()

    /** Answers like networksetup. */
    private class Mac(vararg services: String) {
        val socks = services.associateWith { Triple(false, "", 0) }.toMutableMap()
        var refuse = false

        fun run(args: List<String>): Finished {
            val s = args.getOrNull(1).orEmpty()
            val old = socks[s] ?: Triple(false, "", 0)
            return when (args[0]) {
                "-listallnetworkservices" -> Finished(0, "An asterisk (*) denotes that a network service is disabled.\n" + socks.keys.joinToString("\n") + "\n*Old Modem")
                "-getsocksfirewallproxy" -> Finished(0, "Enabled: ${if (old.first) "Yes" else "No"}\nServer: ${old.second}\nPort: ${old.third}\nAuthenticated Proxy Enabled: 0")
                "-setsocksfirewallproxy" -> {
                    if (refuse) return Finished(14, "** Error: Command requires admin privileges.")
                    socks[s] = Triple(true, args[2], args[3].toInt())
                    Finished(0, "")
                }
                "-setsocksfirewallproxystate" -> {
                    socks[s] = old.copy(first = args[2] == "on")
                    Finished(0, "")
                }
                else -> throw IllegalArgumentException("$args")
            }
        }
    }

    @Test fun proxySettingsComeBack() {
        val mac = Mac("Wi-Fi", "USB 10/100 LAN")
        mac.socks["Wi-Fi"] = Triple(true, "proxy.example.com", 8080)
        val before = mac.socks.toMap()
        val file = File(dir, "before.json")
        val p = SystemProxy(file, mac::run)
        p.set(5001)
        p.set(5002)
        assertTrue(mac.socks.values.all { it == Triple(true, "127.0.0.1", 5002) })
        // Another run of Tunely, after a crash.
        SystemProxy(file, mac::run).restore()
        assertEquals(before["Wi-Fi"], mac.socks["Wi-Fi"])
        assertFalse(mac.socks.getValue("USB 10/100 LAN").first)
        assertFalse(file.exists())
    }

    @Test fun proxyChangedByTheUserStays() {
        val mac = Mac("Wi-Fi")
        val p = SystemProxy(File(dir, "b.json"), mac::run)
        p.set(5001)
        mac.socks["Wi-Fi"] = Triple(true, "10.0.0.1", 1080)
        p.restore()
        assertEquals(Triple(true, "10.0.0.1", 1080), mac.socks["Wi-Fi"])
    }

    @Test fun refusedProxyIsAnError() {
        val mac = Mac("Wi-Fi").apply { refuse = true }
        val e = assertThrows(IOException::class.java) { SystemProxy(File(dir, "c.json"), mac::run).set(5001) }
        assertTrue(e.message!!.contains("admin"))
        assertFalse(mac.socks.getValue("Wi-Fi").first)
    }

    @Test fun keyIsMadeOnceAndNeverReplaced() {
        var item: String? = null
        var made = 0
        val keychain = { args: Array<String>, input: String ->
            if (args[1] == "-i") {
                assertTrue(args.none { it.length > 40 })
                item = input.trim().substringAfterLast(" \"").removeSuffix("\"")
                made++
                Finished(0, "")
            } else item?.let { Finished(0, it) } ?: Finished(44, "not found")
        }
        val vault = File(dir, "vault.bin")
        val key = KeychainKey(vault, keychain).bytes
        assertEquals(32, key.size)
        vault.writeBytes(SecretBox { key }.encrypt("hello".toByteArray()))
        assertArrayEquals(key, KeychainKey(vault, keychain).bytes)
        assertEquals(1, made)
        assertEquals("hello", SecretBox { key }.decrypt(vault.readBytes()).decodeToString())

        item = null
        assertThrows(IOException::class.java) { KeychainKey(vault, keychain).bytes }
        assertEquals(1, made)
    }

    @Test fun readsCounters() {
        val json = """{"stat":[{"name":"outbound>>>proxy>>>traffic>>>uplink","value":"12"},{"name":"outbound>>>proxy>>>traffic>>>downlink","value":34},{"name":"outbound>>>proxy>>>traffic>>>downlink"}]}"""
        assertEquals(12L to 34L, XrayProcess.counters(json))
        assertEquals(0L to 0L, XrayProcess.counters("failed to dial"))
    }

    @Test fun readsTheNetwork() {
        val answers = mutableMapOf(
            "State:/Network/Global/IPv4" to "<dictionary> {\n  PrimaryInterface : en0\n  PrimaryService : AB-12\n  Router : 192.168.1.1\n}",
            "State:/Network/Service/AB-12/DNS" to "<dictionary> {\n  DomainName : lan\n  ServerAddresses : <array> {\n    0 : 192.168.1.1\n    1 : fe80::1%en0\n  }\n}",
        )
        val show = { key: String -> answers[key] ?: "  No such key" }
        assertEquals(MacNetwork("en0", listOf("192.168.1.1")), MacNetwork.read(show))
        answers["Setup:/Network/Service/AB-12/DNS"] = "<dictionary> {\n  ServerAddresses : <array> {\n    0 : 9.9.9.9\n    1 : 1.0.0.1\n  }\n}"
        assertEquals(listOf("9.9.9.9", "1.0.0.1"), MacNetwork.read(show)!!.dns)
        answers.clear()
        assertEquals(null, MacNetwork.read(show))
    }

    @Test fun wayOutCarriesConnections() {
        val program = File(System.getProperty("tunely.xray").orEmpty())
        assumeTrue("no Xray", program.isFile)
        val web = java.net.ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))
        kotlin.concurrent.thread(isDaemon = true) { while (true) web.accept().use { it.getOutputStream().write("hello".toByteArray()) } }
        val files = File(dir, "out")
        app.tunely.Host.current = MacHost(files, program, { ByteArray(32) })
        app.tunely.data.Store.init()
        var card = "no-card"
        val outside = Outside(program) { MacNetwork(card, listOf("192.0.2.1")) }
        try {
            repeat(2) {
                outside.open()
                Net.connect("127.0.0.1", web.localPort, 5_000).use { s -> assertEquals("hello", s.getInputStream().readBytes().decodeToString()) }
                card = "another"
            }
        } finally {
            outside.close()
        }
        assertEquals(0, Net.outside)
    }

    @Test fun routesLeaveTheLocalNetworkOut() {
        val internet = Vpn.routes(Vpn.Range.INTERNET)
        assertTrue("\"8.0.0.0/7\"" in internet && "\"11.0.0.0/8\"" in internet)
        assertFalse("\"10." in internet)
        val company = Vpn.routes(Vpn.Range.COMPANY)
        assertTrue("\"8.0.0.0/5\"" in company)
        // One from the address zero would hide the way out beside the tunnel.
        for (r in listOf(internet, company)) assertFalse(r, "\"0.0.0.0/" in r || "\"::/" in r || "\"0::/" in r)
        assertEquals("\"0.0.0.0/0\",\"::/0\"", Vpn.routes(Vpn.Range.ALL))
    }
}
