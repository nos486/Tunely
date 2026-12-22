package app.tunely

import app.tunely.tunnel.BadPacketException
import app.tunely.tunnel.VpnConfigException
import app.tunely.wireguard.Noise
import app.tunely.wireguard.WgConfig
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WireGuardTest {
    private val key = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="
    private val file = """
        [Interface]
        PrivateKey = $key # mine
        Address = fd00::2/128, 10.94.0.2/32
        DNS = 1.1.1.1, fd00::1, example.com
        MTU = 1280

        [Peer]
        PublicKey = $key
        AllowedIPs = 0.0.0.0/0
        AllowedIPs = ::/0
        Endpoint = vpn.example.com:51820
        PersistentKeepalive = 25
    """.trimIndent()

    @Test
    fun readsAFile() {
        assertTrue(WgConfig.looksLikeConfig(file))
        assertFalse(WgConfig.looksLikeConfig("client\nremote a 1\n"))
        val c = WgConfig.parse(file)
        assertEquals("10.94.0.2", c.address)
        assertEquals(listOf("1.1.1.1"), c.dns)
        assertEquals(1280, c.mtu)
        assertEquals("vpn.example.com", c.host)
        assertEquals(51820, c.port)
        assertEquals(25, c.keepalive)
        assertEquals(31.toByte(), c.privateKey[31])
        assertFalse(c.disguise.active)
        assertArrayEquals(ByteArray(32), c.presharedKey)
    }

    @Test
    fun readsAmneziasAdditions() {
        val c = WgConfig.parse(file.replace("MTU = 1280", "Jc = 4\nJmin = 40\nJmax = 70\nS1 = 50\nS2 = 60\nH1 = 11\nH2 = 4000000000\nH3 = 33\nH4 = 44"))
        assertEquals(WgConfig.Disguise(4, 40, 70, 50, 60, listOf(11, 4000000000L.toInt(), 33, 44)), c.disguise)
        assertThrows(VpnConfigException::class.java) { WgConfig.parse(file.replace("MTU = 1280", "H1 = 2")) }
        assertThrows(VpnConfigException::class.java) { WgConfig.parse(file.replace("MTU = 1280", "S4 = 5")) }
    }

    @Test
    fun saysWhatIsWrong() {
        for (bad in listOf(file.replace("Endpoint", "Endpoints"), file.replace(", 10.94.0.2/32", ""), file.replace("PublicKey = $key", "PublicKey = abc"), file.replace("51820", "x"), "")) {
            assertThrows(VpnConfigException::class.java) { WgConfig.parse(bad) }
        }
    }

    @Test
    fun readsALink() {
        val private = key.replace("=", "%3D")
        val link = "wireguard://$private@192.0.2.7:2408?publickey=$private&address=172.16.0.2%2F32,2606:4700::1%2F128&reserved=1,2,255&mtu=1280#My%20server"
        assertTrue(WgConfig.looksLikeLink(link))
        val (text, name) = WgConfig.fromLink(link)
        val c = WgConfig.parse(text)
        assertEquals("My server", name)
        assertEquals("172.16.0.2", c.address)
        assertEquals("192.0.2.7", c.host)
        assertEquals(2408, c.port)
        assertArrayEquals(byteArrayOf(1, 2, -1), c.reserved)
    }

    @Test
    fun cryptographyMatchesTheStandard() {
        fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        // draft-irtf-cfrg-xchacha, 2.2.1.
        assertArrayEquals(
            bytes("82413b4227b27bfed30e42508a877d73a0f9e4d58a74a853c12ec41326d3ecdc"),
            Noise.hChaCha(ByteArray(32) { it.toByte() }, bytes("000000090000004a0000000031415927")),
        )
        val a = Noise.privateKey()
        val b = Noise.privateKey()
        assertArrayEquals(Noise.agree(a, Noise.publicKey(b)), Noise.agree(b, Noise.publicKey(a)))
        assertThrows(BadPacketException::class.java) { Noise.agree(a, ByteArray(32)) }
    }

    @Test
    fun takesEachPacketOnce() {
        val k1 = ByteArray(32) { 1 }
        val k2 = ByteArray(32) { 2 }
        val ours = Noise.Keys(1, 2, k1, k2, 0)
        val theirs = Noise.Keys(2, 1, k2, k1, 0)
        repeat(3) { round ->
            val b = ByteArray(64) { (it + round).toByte() }
            val plain = b.copyOf()
            assertEquals(round.toLong(), ours.seal(b, 8, 32))
            val copy = b.copyOf()
            theirs.open(b, 8, 48, round.toLong())
            assertArrayEquals(plain.copyOf(40), b.copyOf(40))
            assertThrows(BadPacketException::class.java) { theirs.open(copy.copyOf(), 8, 48, round.toLong()) }
            assertThrows(BadPacketException::class.java) { theirs.open(copy, 8, 48, 9) }
        }
    }
}
