package app.tunely

import app.tunely.data.AppRoutes
import app.tunely.data.ChainEntry
import app.tunely.data.Kind
import app.tunely.data.NetPin
import app.tunely.data.OnNewApp
import app.tunely.data.OwnRule
import app.tunely.data.Profile
import app.tunely.data.SiteRules
import app.tunely.data.Vault
import app.tunely.data.Wall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which way each app goes, and what "Connect" starts. */
class RoutesTest {
    private val v = Vault(profiles = listOf(Profile(id = "a"), Profile(id = "b"), Profile(id = "c")))

    @Test
    fun eachAppHasOneWay() {
        val r = v.copy(appRoutes = AppRoutes(mapOf("bank" to AppRoutes.DIRECT, "game" to AppRoutes.BLOCK, "tube" to "b")))
        assertEquals(AppRoutes.DIRECT, r.wayOfApp("bank"))
        assertEquals(AppRoutes.BLOCK, r.wayOfApp("game"))
        assertEquals("b", r.wayOfApp("tube"))
        assertEquals(SiteRules.VPN, r.wayOfApp("other"))
        assertEquals(AppRoutes.DIRECT, r.wayOfApp(AppRoutes.ANDROID_AUTO))
        assertEquals(AppRoutes.DIRECT, r.copy(restDirect = true).wayOfApp("other"))
        assertEquals(AppRoutes.DIRECT, r.copy(appRoutes = r.appRoutes.copy(othersDirect = true)).wayOfApp("other"))
        assertEquals(AppRoutes.DIRECT, r.wayOfApp("com.android.bips"))
        assertEquals(SiteRules.VPN, r.copy(bypassLan = false).wayOfApp("com.android.bips"))
        // Quick Share is part of Play services, so Files has no reason to stay out.
        assertEquals(SiteRules.VPN, r.wayOfApp("com.google.android.apps.nbu.files"))
        assertTrue(r.isNearbyApp("com.android.bips"))
        assertFalse(r.isNearbyApp("other"))
        assertFalse(r.copy(appRoutes = r.appRoutes.copy(othersBlocked = true)).isNearbyApp("com.android.bips"))
    }

    @Test
    fun theSitesOfAWayAreThoseOfItsRules() {
        val own = OwnRule(name = "Office", sites = listOf("company.com"), target = "a")
        val r = v.copy(siteRules = mapOf("s-youtube" to "b", "s-google" to SiteRules.VPN), ownRules = listOf(own, own.copy(id = "off", on = false)))
        // "a" is the VPN's connection.
        assertEquals(listOf(own), r.ownRulesTo(SiteRules.VPN))
        assertEquals(listOf(own), r.ownRulesTo("a"))
        assertEquals(listOf("s-google"), r.rulesTo(SiteRules.VPN))
        assertEquals(listOf("s-youtube"), r.rulesTo("b"))
        assertEquals(emptyList<OwnRule>(), r.ownRulesTo(AppRoutes.BLOCK))
    }

    @Test
    fun appsArePutIntoTheVpnAndTakenOut() {
        val nearby = "com.android.bips"
        val known = listOf("bank", "game", "tube", "chat", "mail", nearby)
        val all = v.copy(appRoutes = AppRoutes(mapOf("bank" to AppRoutes.DIRECT, "game" to AppRoutes.BLOCK, "tube" to "b", "mail" to "a")))
        // "a" is the VPN's connection.
        assertEquals(setOf("chat", "mail"), all.vpnApps(known))
        val changed = all.withVpnApps(on = listOf("game", nearby), off = listOf("mail"))
        assertEquals(mapOf("bank" to AppRoutes.DIRECT, "tube" to "b", nearby to SiteRules.VPN, "mail" to AppRoutes.DIRECT), changed.appRoutes.apps)
        assertEquals(setOf("game", "chat", nearby), changed.vpnApps(known))
        // Out again, it is as before: automatic.
        assertFalse(nearby in changed.withVpnApps(emptyList(), listOf(nearby)).appRoutes.apps)

        // When all others go another way, only what was sent there is in it.
        for (few in listOf(all.copy(appRoutes = all.appRoutes.copy(othersBlocked = true)), all.copy(appRoutes = all.appRoutes.copy(othersDirect = true)), all.copy(restDirect = true))) {
            assertEquals(setOf("mail"), few.vpnApps(known))
            val r = few.withVpnApps(on = listOf("chat"), off = listOf("mail"))
            assertEquals(setOf("chat"), r.vpnApps(known))
            assertFalse("mail" in r.appRoutes.apps)
            assertEquals(SiteRules.VPN, r.wayOfApp("chat"))
        }
    }

    @Test
    fun aBlockedAppIsInsideTheVpnButHasNoConnection() {
        val r = AppRoutes(mapOf("game" to AppRoutes.BLOCK), othersDirect = true)
        assertEquals(emptyList<String>(), r.connections)
        assertTrue(r.splits)
        assertFalse(r.onlyListed)
        assertFalse("game" in r.outside(localDirect = true))
        assertEquals(setOf("game", "tube"), r.assign("b", listOf("tube")).inside)
        assertFalse(AppRoutes(mapOf("bank" to AppRoutes.DIRECT)).splits)
        assertEquals(emptyList<String>(), v.copy(chain = listOf(ChainEntry("a", true)), appRoutes = r).appConnections())
    }

    @Test
    fun blockedAppsStayBlockedWhileTunelyIsOn() {
        val r = AppRoutes(mapOf("game" to AppRoutes.BLOCK, "bank" to AppRoutes.DIRECT, AppRoutes.ANDROID_AUTO to AppRoutes.BLOCK))
        assertEquals(setOf("game"), r.blocked)
        assertNull(Vault(appRoutes = r).wall(NetPin.WIFI))
        assertEquals(Wall(setOf("game"), allBut = false), Vault(appRoutes = r, power = true).wall(NetPin.WIFI))
        // Kept blocked before there was a switch: that is on, until it is turned off.
        assertTrue(Vault(appRoutes = r.copy(keepBlocked = true)).guards)
        assertFalse(Vault(appRoutes = r.copy(keepBlocked = true), power = false).guards)
        assertFalse(Vault(appRoutes = AppRoutes(mapOf("bank" to AppRoutes.DIRECT)), power = true).guards)
        // The VPN can be there without anything to stop, but never while Tunely is off.
        assertTrue(Vault(power = true, keepVpn = true).stays)
        assertTrue(Vault(power = true, onNewApp = OnNewApp.BLOCK).stays)
        assertFalse(Vault(power = true).stays)
        assertFalse(Vault(power = false, keepVpn = true).stays)
    }

    @Test
    fun thePlanIsTheChainThenTheLastOneThenTheFirstConnection() {
        assertEquals(emptyList<ChainEntry>(), Vault().plan)
        assertEquals(listOf(ChainEntry("a", true)), v.plan)
        assertEquals("a", v.copy(keyhanOn = true, profiles = listOf(Profile(id = "k", kind = Kind.KEYHAN)) + v.profiles).plan.single().id)
        val last = v.copy(lastChain = listOf(ChainEntry("b"), ChainEntry("c", true)))
        assertEquals(last.lastChain, last.plan)
        assertEquals(listOf(ChainEntry("c")), last.copy(chain = listOf(ChainEntry("c"))).plan)
    }

    @Test
    fun anotherConnectionTakesTheLastPlace() {
        val two = v.copy(lastChain = listOf(ChainEntry("a"), ChainEntry("b", true)))
        assertEquals(listOf(ChainEntry("a"), ChainEntry("c", true)), two.planWith("c"))
        // One from further down is not in it twice.
        assertEquals(listOf(ChainEntry("a", true)), two.planWith("a"))
        assertEquals(listOf(ChainEntry("c")), v.copy(lastChain = listOf(ChainEntry("a"))).planWith("c"))
    }

    @Test
    fun onlyTheLastOneCanBeTheVpn() {
        assertEquals(
            listOf(ChainEntry("b"), ChainEntry("a", true)),
            v.runnable(listOf(ChainEntry("b", true), ChainEntry("gone"), ChainEntry("a", true), ChainEntry("b"))),
        )
    }
}
