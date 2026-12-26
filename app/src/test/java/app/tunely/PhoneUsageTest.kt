package app.tunely

import app.tunely.data.UsageHistory
import app.tunely.data.Used
import app.tunely.vpn.PhoneUsage
import app.tunely.vpn.aroundVpn
import app.tunely.vpn.since
import app.tunely.vpn.speedsOf
import org.junit.Assert.assertEquals
import org.junit.Test

class PhoneUsageTest {
    @Test fun vpnTrafficIsNotCountedTwice() {
        // Android's count has what the VPN's engine counted, and a little more.
        val own = UsageHistory(mapOf(5L to mapOf("chat" to Used(10, 1_000), "old" to Used(1, 1))), mapOf("chat" to 7L))
        val phone = PhoneUsage.State(true, mapOf(5L to mapOf("chat" to Used(11, 1_050), "bank" to Used(5, 500))), last = mapOf("bank" to 9L, "chat" to 3L))
        val all = PhoneUsage.merge(own, phone)
        assertEquals(mapOf("chat" to Used(11, 1_050), "bank" to Used(5, 500), "old" to Used(1, 1)), all.days[5L])
        assertEquals(mapOf("chat" to 7L, "bank" to 9L), all.last)
        assertEquals(own, PhoneUsage.merge(own, PhoneUsage.State()))
    }

    @Test fun findsWhatGoesAroundTheVpn() {
        val all = mapOf("vpn" to Used(1_050, 105_000), "direct" to Used(20_000, 300_000), "both" to Used(0, 90_000), "quiet" to Used(100, 100))
        val vpn = mapOf("vpn" to Used(1_000, 100_000), "both" to Used(0, 30_000))
        assertEquals(mapOf("direct" to Used(2_000, 30_000), "both" to Used(0, 6_000)), aroundVpn(all, vpn, 10_000))
        assertEquals(mapOf("a" to Used(1, 2)), since(mapOf("a" to Used(4, 4), "b" to Used(1, 1)), mapOf("a" to Used(5, 6), "b" to Used(1, 1))))
    }

    @Test fun appsAreNeverFasterThanThePhone() {
        val vpn = listOf("a" to Used(0, 500), "b" to Used(0, 100))
        val around = mapOf("d" to Used(0, 300), "b" to Used(0, 100))
        assertEquals(listOf("a" to Used(0, 500), "d" to Used(0, 300), "b" to Used(0, 200)), speedsOf(vpn, around, 2_000))
        // Only half as much goes around the VPN now.
        assertEquals(listOf("a" to Used(0, 500), "d" to Used(0, 150), "b" to Used(0, 150)), speedsOf(vpn, around, 800))
        assertEquals(vpn, speedsOf(vpn, emptyMap(), 800))
    }
}
