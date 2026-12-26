package app.tunely.mac

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OtherVpnTest {
    private val a = "11111111-2222-3333-4444-555555555555"
    private val b = "AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE"

    private fun global(card: String, service: String) = "<dictionary> {\n  PrimaryInterface : $card\n  PrimaryService : $service\n  Router : 10.0.0.1\n}"
    private fun list(vararg on: String) = "Available network connection services in the current set (*=enabled):\n" +
        "* (${if (a in on) "Connected" else "Disconnected"})   $a VPN (com.wireguard.macos) \"Home\"    [VPN:com.wireguard.macos]\n" +
        "* (${if (b in on) "Connected" else "Disconnected"})   $b PPP --> L2TP          \"Work (new)\"    [PPP:L2TP]"

    private fun read(card: String, service: String, vararg on: String) = OtherVpn.read { args, _ -> if (args.isEmpty()) global(card, service) else list(*on) }

    @Test fun aMacWithoutAnotherVpn() {
        assertNull(read("en0", "x"))
        // On, but it doesn't have the Mac's traffic.
        assertNull(read("en0", "x", a))
        assertNull(OtherVpn.read { _, _ -> "No such key" })
    }

    @Test fun theOneWithTheTrafficIsNamed() {
        assertEquals(OtherVpn("Work (new)", b, sure = true), read("ppp0", b, a, b))
        assertEquals(OtherVpn("Home", a), read("utun4", "x", a))
        // Two could be it, or none: no name.
        assertEquals(OtherVpn(), read("utun4", "x", a, b))
        assertEquals(OtherVpn(), read("utun4", "x"))
    }

    @Test fun turnsItOff() {
        var on = true
        val asked = mutableListOf<List<String>>()
        assertTrue(OtherVpn.turnOff(OtherVpn("Home", a, true)) { args, _ ->
            asked += args
            if ("stop" in args) on = false
            if (args.isEmpty()) global(if (on) "utun4" else "en0", a) else list(a)
        })
        assertEquals(listOf("--nc", "stop", a), asked.first())
        assertFalse(OtherVpn.turnOff(OtherVpn()) { _, _ -> error("nothing to ask") })
    }
}
