package app.tunely

import app.tunely.data.UsageHistory
import app.tunely.data.Used
import app.tunely.service.TunnelStatus
import app.tunely.ui.Speed
import app.tunely.ui.Traffic
import app.tunely.vpn.AppNames
import app.tunely.vpn.PhoneUsage
import app.tunely.vpn.aroundVpn
import app.tunely.vpn.since
import app.tunely.vpn.speedsOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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

    @Test fun downloadsAreOfTheAppThatAskedForThem() {
        // Counts of a real download through the VPN: the engine knows only the download manager.
        val vpn = mapOf(AppNames.DOWNLOADS to Used(941, 50_153_649), "browser" to Used(22_493, 1_578_835))
        val all = mapOf("browser" to Used(130_925, 53_311_107), "direct" to Used(0, 2_000_000))
        assertEquals(mapOf("direct" to Used(0, 200_000)), aroundVpn(all, vpn, 10_000))
        val day = PhoneUsage.merge(UsageHistory(mapOf(4L to vpn, 5L to vpn), emptyMap()), PhoneUsage.State(true, mapOf(5L to all))).days
        assertEquals(all, day[5L])
        assertEquals(vpn, day[4L])
    }

    @Test fun appsAreNeverFasterThanThePhone() {
        val vpn = listOf("a" to Used(0, 500), "b" to Used(0, 100))
        val around = mapOf("d" to Used(0, 300), "b" to Used(0, 100))
        assertEquals(listOf("a" to Used(0, 500), "d" to Used(0, 300), "b" to Used(0, 200)), speedsOf(vpn, around, 2_000))
        // Only half as much goes around the VPN now.
        assertEquals(listOf("a" to Used(0, 500), "b" to Used(0, 150), "d" to Used(0, 150)), speedsOf(vpn, around, 800))
        assertEquals(vpn, speedsOf(vpn, emptyMap(), 800))
    }

    @Test fun onlyWhatTheConnectionsDontCarryGoesAroundThem() {
        // Counted a second later than the phone's, in bursts.
        val bursts = listOf(0L, 0L, 5_000_000L, 0L, 0L, 0L, 3_000_000L, 0L, 0L, 0L, 0L, 0L)
        fun run(direct: Long): Long {
            Traffic.restart(0)
            var sent = 0L
            Traffic.sample(mapOf("a" to TunnelStatus(proxyPort = 1)), now = 0)
            bursts.forEachIndexed { i, b ->
                Traffic.sampleAll(Speed(0, bursts.getOrElse(i + 1) { 0 } * 104 / 100 + direct))
                sent += b
                Traffic.sample(mapOf("a" to TunnelStatus(received = sent, proxyPort = 1)), now = (i + 1) * 1000L)
                if (direct == 0L) assertEquals(0L, Traffic.around(setOf("a")))
            }
            return Traffic.around(setOf("a"))
        }
        assertEquals(0L, run(0))
        assertTrue(run(2_000_000) > 1_000_000)
        assertEquals(2_520_000L, Traffic.around(emptyList()))
        assertEquals(0L, Traffic.lately("a"))
        Traffic.restart()
    }
}
