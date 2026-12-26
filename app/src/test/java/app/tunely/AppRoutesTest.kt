package app.tunely

import app.tunely.data.AppRoutes
import app.tunely.data.ChainEntry
import app.tunely.data.LocalWifiApps
import app.tunely.data.Profile
import app.tunely.data.Vault
import app.tunely.ssh.Socks5
import app.tunely.vpn.AppFlow
import app.tunely.vpn.DnsFront
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

class AppRoutesTest {
    private val insta = "com.instagram.android"
    private val chrome = "com.android.chrome"
    private val bank = "ir.bank"

    @Test
    fun assigningMovesAppsBetweenConnections() {
        val r = AppRoutes().assign("a", listOf(insta, chrome)).assign("b", listOf(chrome))
        assertEquals(listOf(insta), r.appsOf("a"))
        assertEquals(listOf(chrome), r.appsOf("b"))
        assertEquals(emptyList<String>(), r.assign("a", emptyList()).appsOf("a"))
    }

    @Test
    fun othersStayInTheVpnUntilSomeAppHasAConnection() {
        val r = AppRoutes(othersDirect = true).assign(AppRoutes.DIRECT, listOf(bank))
        assertFalse(r.onlyListed)
        assertTrue(r.assign("a", listOf(insta)).onlyListed)
    }

    @Test
    fun androidAutoNeverEntersTheVpn() {
        val auto = AppRoutes.ANDROID_AUTO
        assertEquals(setOf(auto), AppRoutes().outside(localDirect = false))
        val r = AppRoutes(othersDirect = true).assign("a", listOf(insta, auto)).assign(AppRoutes.DIRECT, listOf(bank))
        assertEquals(setOf(insta), r.inside)
        assertEquals(setOf(bank, auto), r.outside(localDirect = false))
    }

    @Test
    fun localWifiAppsStayOutUnlessGivenAConnection() {
        val home = "com.google.android.apps.chromecast.app"
        assertTrue(AppRoutes().outside(localDirect = true).containsAll(LocalWifiApps.packages))
        val r = AppRoutes().assign("a", listOf(home))
        assertFalse(home in r.outside(localDirect = true))
        assertTrue("com.oplus.cast" in r.outside(localDirect = true))
    }

    /** Android 11+ hides apps the manifest doesn't name, and those could not be left out of the VPN.
     *  Play services is named for another reason: it can be chosen as one of the few apps with internet. */
    @Test
    fun theManifestNamesEveryAppKeptOutside() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val named = Regex("<package android:name=\"([^\"]+)\"").findAll(manifest).map { it.groupValues[1] }.toSet()
        assertEquals(LocalWifiApps.packages + AppRoutes.ALWAYS_OUTSIDE + "com.google.android.gms", named)
    }

    @Test
    fun aVaultSavedBeforeThisHasNoRoutes() {
        val v = Json { ignoreUnknownKeys = true }.decodeFromString(Vault.serializer(), """{"profiles":[],"chain":[{"id":"a","vpn":true}]}""")
        assertEquals(AppRoutes(), v.appRoutes)
        assertEquals(emptyList<String>(), v.appConnections())
    }

    @Test
    fun appConnectionsRunOnlyNextToAVpn() {
        val v = Vault(
            profiles = listOf(Profile(id = "a"), Profile(id = "b"), Profile(id = "c")),
            appRoutes = AppRoutes(mapOf(insta to "a", chrome to "b", bank to AppRoutes.DIRECT, "x" to "deleted")),
        )
        assertEquals(emptyList<String>(), v.appConnections())
        assertEquals(emptyList<String>(), v.copy(chain = listOf(ChainEntry("c", false))).appConnections())
        assertEquals(listOf("a", "b"), v.copy(chain = listOf(ChainEntry("c", true))).appConnections())
        // Already in the chain: not started a second time.
        assertEquals(listOf("b"), v.copy(chain = listOf(ChainEntry("a", false), ChainEntry("c", true))).appConnections())
    }

    @Test
    fun readsTheEnginesFlowRecord() {
        val b = ByteArray(38)
        b[0] = 6
        b[1] = 4
        b[2] = 0x9C.toByte(); b[3] = 0x43 // 40003
        b[4] = 0x01; b[5] = 0xBB.toByte() // 443
        byteArrayOf(198.toByte(), 18, 0, 1).copyInto(b, 6)
        byteArrayOf(100, 64, 0, 9).copyInto(b, 22)
        assertEquals(AppFlow(6, InetSocketAddress("198.18.0.1", 40003), InetSocketAddress("100.64.0.9", 443)), AppFlow.parse(b))
        assertNull(AppFlow.parse(ByteArray(38)))
        assertNull(AppFlow.parse(ByteArray(5)))
    }

    /** A SOCKS proxy that accepts any CONNECT and answers with [name]. */
    private fun proxy(name: String): ServerSocket {
        val ss = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (true) {
                val s = try { ss.accept() } catch (_: Exception) { break }
                s.use {
                    Socks5.handshake(it.getInputStream(), it.getOutputStream())
                    Socks5.replySuccess(it.getOutputStream())
                    it.getOutputStream().write(name.toByteArray())
                }
            }
        }
        return ss
    }

    /** Connects through the front from [client]; returns the SOCKS reply code and what the proxy sent. */
    private fun ask(client: Socket, front: DnsFront, to: ByteArray = byteArrayOf(93, 184.toByte(), 216.toByte(), 34, 1, 0xBB.toByte())): Pair<Int, String> = client.use { s ->
        s.soTimeout = 5_000
        s.connect(InetSocketAddress("127.0.0.1", front.port))
        val out = s.getOutputStream()
        val input = DataInputStream(s.getInputStream())
        out.write(byteArrayOf(5, 1, 0))
        assertArrayEquals(byteArrayOf(5, 0), ByteArray(2).also { input.readFully(it) })
        out.write(byteArrayOf(5, 1, 0, 1) + to)
        val reply = ByteArray(10).also { input.readFully(it) }
        reply[1].toInt() to if (reply[1].toInt() == 0) String(input.readBytes()) else ""
    }

    /** The front connects to the site by itself, so the proxy behind it is not asked. */
    @Test
    fun aDirectPageSkipsTheProxy() {
        val a = proxy("A")
        val site = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) { runCatching { site.accept().use { it.getOutputStream().write("site".toByteArray()) } } }
        val front = DnsFront(a.localPort) { DnsFront.STRAIGHT }.start()
        try {
            val p = site.localPort
            assertEquals(0 to "site", ask(client(), front, byteArrayOf(127, 0, 0, 1, (p shr 8).toByte(), p.toByte())))
        } finally {
            front.close(); a.close(); site.close()
        }
    }

    private fun client() = Socket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }

    @Test
    fun theFrontSendsEachClientToItsOwnProxy() {
        val a = proxy("A")
        val b = proxy("B")
        val toB = client()
        val refused = client()
        val blocked = client()
        val portB = toB.localPort
        val portBlocked = blocked.localPort
        val portRefused = refused.localPort
        val front = DnsFront(a.localPort) { p ->
            when (p) {
                portB -> b.localPort
                portRefused -> 0
                portBlocked -> DnsFront.BLOCKED
                else -> a.localPort
            }
        }.start()
        val plain = DnsFront(a.localPort).start()
        try {
            assertEquals(0 to "B", ask(toB, front))
            assertEquals(0 to "A", ask(client(), front))
            // Its connection is down: refused, not sent through another one.
            assertEquals(1 to "", ask(refused, front))
            assertEquals(1 to "", ask(blocked, front))
            assertEquals(0 to "A", ask(client(), plain))
        } finally {
            front.close(); plain.close(); a.close(); b.close()
        }
    }
}
