package app.tunely

import app.tunely.data.Subscriptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class SubscriptionsTest {
    private val a = "vless://11111111-2222-3333-4444-555555555555@a.example.com:443?security=tls&type=ws#Germany%201"
    private val b = "trojan://secret@b.example.com:8443?security=tls#Netherlands"
    private val c = "vless://11111111-2222-3333-4444-555555555555@c.example.com:2053?security=none#Finland"

    @Test
    fun readsPlainList() {
        val nodes = Subscriptions.parse("$a\n\n$b\nnot a link\n$a\n")
        assertEquals(2, nodes.size)
        assertEquals("Germany 1", nodes[0].name)
        assertEquals("a.example.com", nodes[0].host)
        assertEquals(443, nodes[0].port)
        assertEquals("trojan", nodes[1].protocol)
    }

    @Test
    fun readsBase64List() {
        val body = Base64.getEncoder().encodeToString("$a\r\n$b\r\n$c".toByteArray())
        // Some panels wrap the base64 text over several lines.
        val wrapped = body.chunked(60).joinToString("\n")
        assertEquals(3, Subscriptions.parse(wrapped).size)
        val url = Base64.getUrlEncoder().withoutPadding().encodeToString("$a\n$c".toByteArray())
        assertEquals(2, Subscriptions.parse(url).size)
    }

    @Test
    fun emptyOrJunkGivesNothing() {
        assertTrue(Subscriptions.parse("").isEmpty())
        assertTrue(Subscriptions.parse("<html>Not found</html>").isEmpty())
    }

    @Test
    fun usageHeader() {
        val u = Subscriptions.parseUsage("upload=100; download=2048; total=10737418240; expire=1767225600")
        assertEquals(100L, u.upload)
        assertEquals(2048L, u.download)
        assertEquals(10737418240L, u.total)
        assertEquals(1767225600L, u.expire)
        assertEquals(0L, Subscriptions.parseUsage(null).total)
        assertEquals(0L, Subscriptions.parseUsage("total=abc").total)
    }

    @Test
    fun titleHeader() {
        assertEquals("My VPN", Subscriptions.parseTitle("My VPN"))
        val b64 = Base64.getEncoder().encodeToString("سرور من".toByteArray())
        assertEquals("سرور من", Subscriptions.parseTitle("base64:$b64"))
        assertEquals("", Subscriptions.parseTitle(null))
    }

    @Test
    fun matchFollowsServerAcrossUpdates() {
        val nodes = Subscriptions.parse("$a\n$b\n$c")
        // Same link.
        assertEquals(b, Subscriptions.match(b, "Netherlands", nodes)?.link)
        // The panel changed the port, the name stayed.
        val oldGermany = a.replace(":443", ":8080")
        assertEquals(a, Subscriptions.match(oldGermany, "Germany 1", nodes)?.link)
        // Renamed, same server and port.
        val renamed = c.replace("#Finland", "#Helsinki")
        assertEquals(c, Subscriptions.match(renamed, "Helsinki", nodes)?.link)
        // Gone.
        assertNull(Subscriptions.match("trojan://x@gone.example.com:443#Gone", "Gone", nodes))
    }

    @Test
    fun urlCheck() {
        assertTrue(Subscriptions.isUrl("https://panel.example.com/sub/abc"))
        assertTrue(Subscriptions.isUrl("http://1.2.3.4:2096/sub/abc"))
        assertFalse(Subscriptions.isUrl("vless://x@y:1"))
        assertFalse(Subscriptions.isUrl("https://"))
        assertFalse(Subscriptions.isUrl("https://a b"))
    }
}
