package app.tunely

import app.tunely.ui.otherVpnName
import app.tunely.vpn.OtherVpn
import org.junit.Assert.assertEquals
import org.junit.Test

class OtherVpnTest {
    private val apps = mapOf("a" to "Alpha", "b" to "Beta", "c" to "Gamma", "d" to "Delta")

    @Test fun onlyThoseWithARunningServiceAreLeft() {
        assertEquals(listOf("Beta"), OtherVpn.narrow(apps, setOf("b", "music")))
        // Without access, or when it runs without a notification.
        assertEquals(listOf("Alpha", "Beta", "Delta", "Gamma"), OtherVpn.narrow(apps, setOf("music")))
    }

    @Test fun aGuessIsNeverSaidAsAFact() {
        assertEquals("Another VPN is on", otherVpnName(emptyList()))
        assertEquals("Another VPN is on, probably Alpha", otherVpnName(listOf("Alpha")))
        assertEquals("Another VPN is on: Alpha, Beta or Gamma", otherVpnName(listOf("Alpha", "Beta", "Gamma")))
        assertEquals("Another VPN is on", otherVpnName(apps.values.toList()))
    }
}
