package app.tunely.mac

import app.tunely.mac.ui.Speed
import app.tunely.mac.ui.Traffic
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
