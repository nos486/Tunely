package app.tunely

import app.tunely.data.AppRoutes
import app.tunely.data.ChainEntry
import app.tunely.data.Filter
import app.tunely.data.IpRange
import app.tunely.data.KeyhanLogin
import app.tunely.data.Kind
import app.tunely.data.OwnRule
import app.tunely.data.Profile
import app.tunely.data.SiteRules
import app.tunely.data.SiteText
import app.tunely.data.Store
import app.tunely.data.Vault
import app.tunely.geo.GeoRules
import app.tunely.geo.OwnRules
import app.tunely.service.Phase
import app.tunely.service.TunnelHub
import app.tunely.service.TunnelStatus
import app.tunely.ssh.Socks5
import app.tunely.vpn.DnsFront
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

class OwnRulesTest {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val servers = ArrayList<ServerSocket>()

    @After
    fun reset() {
        setVault(Vault())
        servers.forEach { it.close() }
    }

    @Test
    fun whatPeopleType() {
        val p = SiteText.parse(
            """
            10.20.0.0/16, 1.2.3.4
            5.6.7.8 - 5.6.7.20   # the office
            https://www.Example.com/page?x=1 *.shop.ir .de
            http://9.9.9.9:8080/ my-host example.com:443
            """.trimIndent(),
        )
        assertEquals(
            listOf("10.20.0.0/16", "1.2.3.4", "5.6.7.8-5.6.7.20", "www.example.com", "shop.ir", "de", "9.9.9.9", "my-host", "example.com"),
            p.sites,
        )
        assertTrue(p.bad.isEmpty())
        assertEquals(listOf("xn--mgbaam7a8h.com"), SiteText.parse("امارات.com").sites)
        assertEquals(listOf("300.1.1.1", "10.0.0.0/33", "9.9.9.9-1.1.1.1", "1.2.3", "a..b", "2001:db8::/32"), SiteText.parse("300.1.1.1 10.0.0.0/33 9.9.9.9-1.1.1.1 1.2.3 a..b 2001:db8::/32").bad)
    }

    @Test
    fun rangesAndPrivateAddresses() {
        assertEquals(IpRange(0x0A140000, 0x0A14FFFF), SiteText.range("10.20.3.4/16"))
        assertEquals(IpRange(0, 0xFFFFFFFF), SiteText.range("0.0.0.0/0"))
        assertNull(SiteText.range("example.com"))
        assertTrue(SiteText.isPrivate("10.20.0.0/16"))
        assertTrue(SiteText.isPrivate("0.0.0.0/0"))
        assertFalse(SiteText.isPrivate("8.8.8.8"))
        assertFalse(SiteText.isPrivate("10.com"))
    }

    @Test
    fun theNarrowerOneWins() {
        val r = OwnRules(
            listOf(
                OwnRule(sites = listOf("10.0.0.0/8", "example.com"), target = "a"),
                OwnRule(sites = listOf("10.5.0.0/16", "mail.example.com"), target = AppRoutes.DIRECT),
                OwnRule(sites = listOf("10.5.5.0/24"), target = "off", on = false),
            ),
        )
        fun at(s: String) = r.ofAddress(InetAddress.getByName(s).address)
        assertEquals("a", at("10.1.1.1"))
        assertEquals(AppRoutes.DIRECT, at("10.5.5.5"))
        assertNull(at("11.0.0.1"))
        assertEquals("a", r.ofName("WWW.example.com."))
        assertEquals(AppRoutes.DIRECT, r.ofName("x.mail.example.com"))
        assertNull(r.ofName("notexample.com"))
    }

    @Test
    fun whatTheVpnHasToTakeAndRun() {
        val keyhan = Profile(id = "k", kind = Kind.KEYHAN, keyhan = KeyhanLogin())
        val v = Vault(profiles = listOf(Profile(id = "a"), Profile(id = "v"), keyhan), chain = listOf(ChainEntry("v", true)), keyhanOn = true, siteRules = emptyMap())
        assertFalse(v.hasRules)
        assertFalse(v.privateInVpn)
        assertTrue(v.copy(restDirect = true).hasRules)
        val company = OwnRule(id = "1", sites = listOf("10.0.0.0/8"), target = "k")
        val with = v.withOwnRule(company)
        assertTrue(with.privateInVpn)
        assertEquals(listOf("k"), with.appConnections())
        // Keyhan switched off never runs, and its rules wait.
        assertFalse(with.withKeyhan(false).privateInVpn)
        assertEquals(emptyList<String>(), with.withKeyhan(false).appConnections())
        assertFalse(with.withOwnRule(company.copy(target = AppRoutes.DIRECT)).privateInVpn)
        val off = with.withOwnRule(company.copy(on = false))
        assertEquals(1, off.ownRules.size)
        assertFalse(off.privateInVpn)
        assertEquals(emptyList<String>(), off.appConnections())
    }

    @Test
    fun theFrontFollowsThem() {
        val here = server("here", socks = false)
        val main = server("main")
        val office = server("office")
        TunnelHub.update("a") { TunnelStatus(phase = Phase.CONNECTED, proxyPort = office.localPort) }
        val profiles = listOf(Profile(id = "a"))
        val rules = listOf(
            OwnRule(sites = listOf("10.20.0.0/16", "office.example"), target = "a"),
            OwnRule(sites = listOf("10.20.9.0/24", "9.0.0.0/8", "both.example"), target = SiteRules.VPN),
            OwnRule(sites = listOf("127.0.0.1"), target = AppRoutes.DIRECT),
        )
        setVault(Vault(profiles = profiles, ownRules = rules, siteRules = mapOf("us" to "a")))
        GeoRules.put("us", listOf("8.0.0.0/8", "9.0.0.0/8"), emptyList(), 1)
        val front = DnsFront(main.localPort).start()
        try {
            // A private range of a company, not kept on the local network.
            assertEquals("office", ask(front, "10.20.1.1"))
            assertEquals("main", ask(front, "10.20.9.1"))
            assertEquals("office", ask(front, "www.office.example"))
            // The country's rule holds where the user's own say nothing.
            assertEquals("office", ask(front, "8.8.8.8"))
            assertEquals("main", ask(front, "9.9.9.9"))
            assertEquals("main", ask(front, "7.7.7.7"))
            assertEquals("here", ask(front, "127.0.0.1", here.localPort))

            // Only what a rule names uses the VPN.
            setVault(Vault(profiles = profiles, ownRules = rules.take(2), siteRules = emptyMap(), restDirect = true))
            assertEquals("here", ask(front, "127.0.0.1", here.localPort))
            assertEquals("office", ask(front, "10.20.1.1"))
            assertEquals("main", ask(front, "9.9.9.9"))
            assertEquals("main", ask(front, "both.example"))
        } finally {
            front.close()
        }
    }

    /** On a Mac, the VPN engine tells whose traffic it is by a login. */
    @Test
    fun appsWithARuleOfTheirOwn() {
        val here = server("here", socks = false)
        val main = server("main")
        val office = server("office")
        TunnelHub.update("a") { TunnelStatus(phase = Phase.CONNECTED, proxyPort = office.localPort) }
        TunnelHub.update("b") { TunnelStatus() }
        val vault = Vault(profiles = listOf(Profile(id = "a"), Profile(id = "b")), siteRules = emptyMap(), ownRules = listOf(OwnRule(sites = listOf("5.0.0.0/8"), target = "a")))
        setVault(vault)
        val targets = mapOf("1" to "a", "2" to AppRoutes.DIRECT, "3" to SiteRules.VPN, "4" to "b")
        val front = DnsFront(main.localPort, named = { DnsFront.Route(DnsFront.BY_TARGET, app = targets[it]) }).start()
        try {
            assertEquals("main", ask(front, "7.7.7.7"))
            assertEquals("office", ask(front, "7.7.7.7", app = "1"))
            assertEquals("here", ask(front, "127.0.0.1", here.localPort, app = "2"))
            assertEquals("office", ask(front, "5.5.5.5", app = "3"))
            // Its connection is not running: blocked, not sent another way.
            assertEquals("refused", ask(front, "7.7.7.7", app = "4"))
            assertEquals("main", ask(front, "7.7.7.7", app = "9"))
            setVault(vault.copy(restDirect = true))
            assertEquals("here", ask(front, "127.0.0.1", here.localPort))
            assertEquals("main", ask(front, "7.7.7.7", app = "3"))
        } finally {
            front.close()
        }
    }

    @Test
    fun whatIsBlockedGoesNowhere() {
        val here = server("here", socks = false)
        val main = server("main")
        val vault = Vault(siteRules = emptyMap(), ownRules = listOf(OwnRule(sites = listOf("5.0.0.0/8", "bad.example"), target = AppRoutes.BLOCK), OwnRule(sites = listOf("5.5.0.0/16"), target = SiteRules.VPN)))
        setVault(vault)
        assertEquals(emptyList<String>(), vault.ruleConnections)
        var others: String? = null
        val targets = mapOf("1" to AppRoutes.BLOCK, "2" to SiteRules.VPN)
        val front = DnsFront(main.localPort, named = { DnsFront.Route(DnsFront.BY_TARGET, app = if (it == null) others else targets[it]) }).start()
        try {
            assertEquals("refused", ask(front, "5.1.1.1"))
            assertEquals("refused", ask(front, "www.bad.example"))
            assertEquals("main", ask(front, "5.5.5.5"))
            assertEquals("main", ask(front, "7.7.7.7"))
            // A blocked app stays blocked, also where a rule leads elsewhere.
            assertEquals("refused", ask(front, "7.7.7.7", app = "1"))
            assertEquals("refused", ask(front, "5.5.5.5", app = "1"))
            others = AppRoutes.BLOCK
            assertEquals("refused", ask(front, "7.7.7.7"))
            assertEquals("main", ask(front, "7.7.7.7", app = "2"))
            others = AppRoutes.DIRECT
            assertEquals("here", ask(front, "127.0.0.1", here.localPort))
        } finally {
            front.close()
        }
    }

    /** The Mac's firewall without a connection: all goes direct, but what the user blocked. */
    @Test
    fun withoutAConnectionOnlyBlockingHolds() {
        val here = server("here", socks = false)
        val office = server("office")
        TunnelHub.update("a") { TunnelStatus(phase = Phase.CONNECTED, proxyPort = office.localPort) }
        val block = OwnRule(sites = listOf("127.0.0.0/8", "5.0.0.0/8"), target = AppRoutes.BLOCK)
        val vault = Vault(profiles = listOf(Profile(id = "a")), siteRules = emptyMap(), ownRules = listOf(block), appRoutes = AppRoutes(filters = mapOf("mail" to listOf(Filter("127.0.0.1")))))
        val ways = mapOf(
            null to DnsFront.Route(DnsFront.BY_TARGET, app = DnsFront.GUARDED),
            "1" to DnsFront.Route(DnsFront.BY_TARGET, app = AppRoutes.BLOCK, pkg = "game"),
            "2" to DnsFront.Route(DnsFront.BY_TARGET, app = "a", only = true),
            "3" to DnsFront.Route(DnsFront.BY_TARGET, app = DnsFront.GUARDED, pkg = "mail"),
            "4" to DnsFront.Route(DnsFront.BY_TARGET, app = AppRoutes.DIRECT),
        )
        val front = DnsFront(0, dnsHere = true, named = { ways[it]!! }).start()
        try {
            setVault(vault)
            assertEquals("refused", ask(front, "127.0.0.1", here.localPort))
            assertEquals("here", ask(front, "127.0.0.1", here.localPort, app = "4"))
            // A rule to a connection waits for one.
            setVault(vault.copy(ownRules = listOf(block.copy(target = "a"))))
            assertEquals("here", ask(front, "127.0.0.1", here.localPort))
            assertEquals("refused", ask(front, "127.0.0.1", here.localPort, app = "1"))
            assertEquals("office", ask(front, "7.7.7.7", app = "2"))
            assertEquals("refused", ask(front, "127.0.0.1", here.localPort, app = "3"))
            setVault(vault.copy(ownRules = emptyList(), appRoutes = AppRoutes()))
            assertEquals("here", ask(front, "127.0.0.1", here.localPort, app = "3"))
        } finally {
            front.close()
        }
    }

    /** On Android, the port that a connection comes from tells whose it is. */
    @Test
    fun aChosenAppUsesTheVpnWhileTheRestDoesNot() {
        val here = server("here", socks = false)
        val main = server("main")
        setVault(Vault(siteRules = emptyMap(), restDirect = true))
        var way = main.localPort
        val front = DnsFront(main.localPort) { DnsFront.Route(way) }.start()
        try {
            assertEquals("here", ask(front, "127.0.0.1", here.localPort))
            way = DnsFront.CHOSEN
            assertEquals("main", ask(front, "7.7.7.7"))
            way = DnsFront.ONLY_DNS
            assertEquals("refused", ask(front, "7.7.7.7"))
            way = DnsFront.BLOCKED
            assertEquals("refused", ask(front, "7.7.7.7"))
        } finally {
            front.close()
        }
    }

    /** The company's network goes through Keyhan and all else around it, also when only a name is known. */
    @Test
    fun aRangeHoldsForANameInIt() {
        val company = server("company", dns = byteArrayOf(10, 20, 5, 5))
        TunnelHub.update("k") { TunnelStatus(phase = Phase.CONNECTED, proxyPort = company.localPort, dns = listOf("10.20.0.1")) }
        setVault(
            Vault(
                profiles = listOf(Profile(id = "k", kind = Kind.KEYHAN, keyhan = KeyhanLogin())), keyhanOn = true, siteRules = emptyMap(), restDirect = true,
                ownRules = listOf(OwnRule(sites = listOf("10.20.0.0/16"), target = SiteRules.VPN)),
            ),
        )
        val front = DnsFront(company.localPort).start()
        try {
            assertEquals("company", ask(front, "portal.company.example"))
            assertEquals("company", ask(front, "10.20.7.7"))
            // Goes around it, where this address leads nowhere.
            assertEquals("refused", ask(front, "127.0.0.1", 1))
        } finally {
            front.close()
        }
    }

    private fun setVault(v: Vault) {
        val f = Store::class.java.getDeclaredField("_vault").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (f.get(Store) as MutableStateFlow<Vault>).value = v
    }

    private fun ask(front: DnsFront, host: String, port: Int = 443, app: String? = null): String = Socket(loopback, front.port).use { s ->
        s.soTimeout = 10_000
        val input = DataInputStream(s.getInputStream())
        s.getOutputStream().write(byteArrayOf(5, 1, if (app == null) 0 else 2))
        input.readFully(ByteArray(2))
        if (app != null) {
            s.getOutputStream().write(byteArrayOf(1, app.length.toByte()) + app.toByteArray() + byteArrayOf(1, '-'.code.toByte()))
            input.readFully(ByteArray(2))
        }
        val to = SiteText.range(host)?.let { byteArrayOf(1) + InetAddress.getByName(host).address }
            ?: (byteArrayOf(3, host.length.toByte()) + host.toByteArray())
        s.getOutputStream().write(byteArrayOf(5, 1, 0) + to + byteArrayOf((port shr 8).toByte(), port.toByte()))
        val reply = ByteArray(10).also { input.readFully(it) }
        if (reply[1].toInt() == 0) String(input.readBytes()) else "refused"
    }

    /** Answers every connection with [name], as a SOCKS5 proxy or right away; as one with [dns], questions with that address. */
    private fun server(name: String, socks: Boolean = true, dns: ByteArray? = null): ServerSocket = ServerSocket(0, 10, loopback).also { server ->
        servers += server
        thread(isDaemon = true) {
            while (true) {
                val s = try { server.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) {
                    runCatching {
                        s.use {
                            val input = DataInputStream(it.getInputStream())
                            val out = it.getOutputStream()
                            if (socks) {
                                input.readFully(ByteArray(3))
                                out.write(byteArrayOf(5, 0))
                                val head = ByteArray(4).also { b -> input.readFully(b) }
                                val to = ByteArray((if (head[3].toInt() == 3) input.readUnsignedByte() else 4) + 2).also { b -> input.readFully(b) }
                                Socks5.replySuccess(out)
                                if (dns != null && to.last().toInt() == 53) {
                                    val q = ByteArray(input.readUnsignedShort()).also { b -> input.readFully(b) }
                                    val a = q.copyOf(2) + byteArrayOf(0x81.toByte(), 0x80.toByte(), 0, 1, 0, 1, 0, 0, 0, 0) + q.copyOfRange(12, q.size) +
                                        byteArrayOf(0xC0.toByte(), 12, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4) + dns
                                    out.write(byteArrayOf((a.size shr 8).toByte(), a.size.toByte()) + a)
                                    return@use
                                }
                            }
                            out.write(name.toByteArray())
                        }
                    }
                }
            }
        }
    }
}
