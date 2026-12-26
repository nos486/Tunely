package app.tunely

import app.tunely.data.AdList
import app.tunely.data.AdSettings
import app.tunely.data.DnsSettings
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.data.Vault
import app.tunely.geo.AdBlock
import app.tunely.geo.NameSet
import app.tunely.service.Link
import app.tunely.ssh.Socks5
import app.tunely.tunnel.Dialer
import app.tunely.vpn.DnsFront
import app.tunely.vpn.DnsWire
import app.tunely.vpn.VpnConfig
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import kotlin.concurrent.thread

class AdBlockTest {
    private val dir = Files.createTempDirectory("ads").toFile()

    /** Its network's DNS server says that everything is at 5.6.7.8. */
    private val host = object : Host {
        override val files: File = dir
        override fun encrypt(plain: ByteArray) = plain
        override fun decrypt(data: ByteArray) = data
        override fun setting(name: String, default: Int) = default
        override fun setSetting(name: String, value: Int) {}
        override fun asset(name: String): InputStream = InputStream.nullInputStream()
        override fun alert(id: Int, title: String, text: String) {}
        override fun ask(profile: Profile, title: String, hint: String): String? = null
        override fun xray(onMessage: (String) -> Unit): XrayCore = throw UnsupportedOperationException()
        override fun keyhan(profile: Profile, socksPort: Int, onDns: (List<String>) -> Unit): Link = throw UnsupportedOperationException()
        override fun vpnUp(profile: Profile, socksPort: Int) {}
        override fun vpnWait(profileId: String) {}
        override fun vpnDown(profileId: String) {}
        override fun systemDns(query: ByteArray) = DnsWire.answer(query, listOf(if (DnsWire.questionType(query) == DnsWire.TYPE_A) byteArrayOf(5, 6, 7, 8) else ByteArray(16) { 1 }), 60)
    }

    @Suppress("UNCHECKED_CAST")
    private fun setVault(v: Vault) {
        (Store.javaClass.getDeclaredField("_vault").apply { isAccessible = true }.get(Store) as MutableStateFlow<Vault>).value = v
    }

    private val on = Vault(power = true, siteRules = emptyMap(), ads = AdSettings(on = true))

    @Before fun start() {
        Host.current = host
        AdBlock.clearCounts()
        AdBlock.put(AdList.NORMAL.name, NameSet.parse("# a list\nads.example\ntracker.shop.example\n"))
        AdBlock.put("iran", NameSet.parse("0.0.0.0 tabligh.example.ir # hosts\n"))
        setVault(on)
    }

    @After fun end() = setVault(Vault())

    @Test
    fun aNameStandsForThoseUnderIt() {
        val s = NameSet.parse("[AdBlock]\n! no\n# no\nAds.Example.\n\n0.0.0.0 one.ir two.ir\n127.0.0.1\ncom\n")
        assertEquals(2, s.size)
        assertTrue(s.covers("ads.example"))
        assertTrue(s.covers("a.b.ads.example"))
        assertTrue(s.covers("two.ir"))
        assertFalse(s.covers("example"))
        assertFalse(s.covers("bads.example"))
        assertFalse(s.covers("ads.example.com"))
        assertFalse(s.covers(""))
        assertTrue(NameSet.read(s.bytes()).covers("x.ads.example"))
        assertNull(NameSet.nameIn("localhost"))
    }

    @Test
    fun theUserMayAllowASite() {
        assertTrue(AdBlock.blocks("Cdn.ADS.example."))
        assertTrue(AdBlock.blocks("tabligh.example.ir"))
        assertFalse(AdBlock.blocks("shop.example"))
        setVault(on.copy(ads = AdSettings(on = true, iran = false, allowed = setOf("ads.example"))))
        assertFalse(AdBlock.blocks("cdn.ads.example"))
        assertFalse(AdBlock.blocks("tabligh.example.ir"))
        assertTrue(AdBlock.blocks("tracker.shop.example"))
        setVault(on.copy(ads = AdSettings()))
        assertFalse(AdBlock.blocks("tracker.shop.example"))
    }

    @Test
    fun countsByDayAndName() {
        AdBlock.count("a.example", false, today = 100)
        AdBlock.count("Ads.example", true, today = 100)
        AdBlock.count("ads.example.", true, today = 101)
        val h = AdBlock.history()
        assertEquals(1, h.last(1, 101).blocked)
        assertEquals(3, h.last(7, 101).asked)
        assertEquals(listOf("ads.example" to 2L), h.top(5))
        // A month later the first day is gone.
        AdBlock.count("a.example", false, today = 130)
        assertEquals(setOf(101L, 130L), AdBlock.history().days.keys)
    }

    @Test
    fun namesComeHereWithoutAConnectionOnlyIfSomethingNeedsThem() {
        assertFalse(Vault(power = true).namesHere)
        assertTrue(on.namesHere)
        assertTrue(Vault(power = true, dns = DnsSettings(alone = true)).namesHere)
        assertFalse(on.copy(power = false).namesHere)
    }

    private fun lookUp(front: DnsFront, name: String, type: Int = DnsWire.TYPE_A): ByteArray = Dialer(front.port).udp(VpnConfig.DNS_V4, 53, 5_000).use { d ->
        d.timeoutMs = 5_000
        val q = DnsWire.query(name, type, 77)
        d.send(ByteArray(d.headroom) + q, d.headroom, q.size)
        val buf = ByteArray(2_000)
        val at = d.receive(buf)!!
        buf.copyOfRange(at.first, at.last + 1)
    }

    @Test
    fun answersNamesWithoutAConnection() {
        val front = DnsFront(0, dnsHere = true, ipv6 = { true }).start()
        try {
            val a = lookUp(front, "shop.example")
            assertEquals(77, DnsWire.id(a))
            assertEquals(listOf("5.6.7.8"), DnsWire.addresses(a))
            // The apps go on without Tunely, so they may use IPv6 whatever its setting says.
            assertEquals(1, DnsWire.addresses(lookUp(front, "shop.example", DnsWire.TYPE_AAAA)).size)
            assertEquals(listOf("0.0.0.0"), DnsWire.addresses(lookUp(front, "x.ads.example")))
            assertEquals(DnsWire.RCODE_NXDOMAIN, DnsWire.rcode(lookUp(front, AdBlock.CANARY)))
            val h = AdBlock.history()
            assertEquals(3L, h.days.values.sumOf { it.asked })
            assertEquals(mapOf("x.ads.example" to 1L), h.names)
        } finally {
            front.close()
        }
    }

    @Test
    fun asksTheUsersServersWithoutAConnection() {
        val server = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            runCatching {
                while (true) {
                    val p = DatagramPacket(ByteArray(2_000), 2_000)
                    server.receive(p)
                    val a = DnsWire.answer(p.data.copyOf(p.length), listOf(byteArrayOf(9, 9, 9, 1)), 60)
                    server.send(DatagramPacket(a, a.size, p.socketAddress))
                }
            }
        }
        setVault(on.copy(dns = DnsSettings(servers = listOf("127.0.0.1:${server.localPort}"), cache = false, alone = true)))
        val front = DnsFront(0, dnsHere = true).start()
        try {
            assertEquals(listOf("9.9.9.1"), DnsWire.addresses(lookUp(front, "shop.example")))
            assertEquals(listOf("0.0.0.0"), DnsWire.addresses(lookUp(front, "ads.example")))
        } finally {
            front.close(); server.close()
        }
    }

    /** With names looked up at the far end, an ad's name first shows in what the app connects to. */
    @Test
    fun refusesAConnectionToAnAd() {
        val proxy = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            runCatching {
                while (true) proxy.accept().use {
                    Socks5.handshake(it.getInputStream(), it.getOutputStream())
                    Socks5.replySuccess(it.getOutputStream())
                }
            }
        }
        val front = DnsFront(proxy.localPort).start()
        fun opens(name: String) = runCatching { app.tunely.vpn.Socks5Client.connect(front.port, name, 80, 5_000).close() }.isSuccess
        try {
            assertTrue(opens("shop.example"))
            assertFalse(opens("tracker.shop.example"))
            assertEquals(2L, AdBlock.history().days.values.sumOf { it.asked })
            assertEquals(1L, AdBlock.history().days.values.sumOf { it.blocked })
        } finally {
            front.close(); proxy.close()
        }
    }
}
