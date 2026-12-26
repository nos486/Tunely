package app.tunely.mac

import app.tunely.ui.Speed
import app.tunely.ui.Traffic
import app.tunely.service.TunnelStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LoginItemTest {
    @Test fun writesAndRemovesItsFile() {
        val dir = Files.createTempDirectory("agents").toFile()
        val item = LoginItem(File("/Applications/Tom & Ann/Tunely.app"), dir)
        assertFalse(item.on)
        item.on = true
        assertTrue(item.on)
        val text = File(dir, "app.tunely.mac.plist").readText()
        assertTrue(text, "<string>/Applications/Tom &amp; Ann/Tunely.app</string>" in text && "<string>--hidden</string>" in text)
        // As macOS reads it.
        javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
            .newDocumentBuilder().parse(text.byteInputStream())
        item.on = false
        assertFalse(item.on)
        assertFalse(LoginItem(null, dir).supported)
    }

    @Test fun programsOfAnApp() {
        val home = Files.createTempDirectory("home").toFile()
        val app = File(home, "Applications/Games/My Game.app").apply { mkdirs() }
        assertEquals(listOf("My Game"), MacApps.installed(home).map(MacApps::name).filter { "Game" in it })
        assertEquals("${app.path}/", MacApps.programs(app.path).first())
        val helper = "/Library/SystemExtensions/1A2B/com.cisco.anyconnect.macos.acsockext.systemextension/Contents/MacOS/com.cisco.anyconnect.macos.acsockext"
        assertEquals("Cisco Anyconnect", MacApps.name(helper))
        assertEquals("python3.12", MacApps.name("/opt/homebrew/bin/python3.12"))
        assertEquals(null, MacApps.face(helper))
        assertEquals("/bin/sh", MacApps.face("/bin/sh"))
        assertEquals("/bin/sh", MacApps.programs("/bin/sh").first())
        assertTrue("com.apple.WebKit.Networking" in MacApps.programs("/Applications/Safari.app"))
        assertEquals(listOf("app=2:/A%20b%2520.app/", "app=2:x"), Vpn.words(mapOf(2 to listOf("/A b%20.app/", "x", "/a\"b", "/a\nb"))))
    }

    @Test fun speedIsWhatWasAddedInASecond() {
        fun at(ms: Long, since: Long, sent: Long, received: Long) = Traffic.sample(mapOf("a" to TunnelStatus(since = since, sent = sent, received = received, proxyPort = 1)), now = ms)
        at(1_000, 5, 100, 1_000)
        assertEquals(emptyList<Speed>(), Traffic.of("a"))
        at(2_000, 5, 300, 5_000)
        at(4_000, 5, 300, 7_000)
        // Connected again: counted from zero.
        at(5_000, 9, 50, 60)
        assertEquals(listOf(Speed(200, 4_000), Speed(0, 1_000), Speed(50, 60)), Traffic.of("a"))
        Traffic.sample(mapOf("a" to TunnelStatus()), now = 6_000)
        assertEquals(emptyList<Speed>(), Traffic.of("a"))
    }
}
