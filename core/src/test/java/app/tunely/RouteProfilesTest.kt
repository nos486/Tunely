package app.tunely

import app.tunely.data.AppRoutes
import app.tunely.data.ChainEntry
import app.tunely.data.Kind
import app.tunely.data.NetPin
import app.tunely.data.OwnRule
import app.tunely.data.Profile
import app.tunely.data.RouteProfile
import app.tunely.data.SiteRules
import app.tunely.data.Vault
import app.tunely.data.Wall
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteProfilesTest {
    private val list = OwnRule(id = "l", sites = listOf("10.0.0.0/8"), target = "a")
    private val before = Vault(
        profiles = listOf(Profile(id = "a"), Profile(id = "b")),
        appRoutes = AppRoutes(mapOf("bank" to AppRoutes.DIRECT, "tube" to "a")), ownRules = listOf(list), restDirect = true,
    )

    @Test
    fun whatWasSetBeforeIsTheFirstProfile() {
        // As saved by a version without profiles.
        val v = Json { ignoreUnknownKeys = true }.decodeFromString(Vault.serializer(), """{"appRoutes":{"apps":{"bank":"direct"}},"restDirect":true}""")
        val only = v.routeProfiles.single()
        assertEquals(RouteProfile.FIRST_NAME, only.name)
        assertEquals(mapOf("bank" to AppRoutes.DIRECT), only.appRoutes.apps)
        assertEquals(SiteRules.DEFAULT, only.siteRules)
        assertTrue(only.restDirect)
        assertEquals(only, v.currentRoutes)
    }

    @Test
    fun eachProfileKeepsWhatWasChangedInIt() {
        val made = before.withNewRoutes(RouteProfile("p", "Focus", AppRoutes(othersBlocked = true)))
        assertEquals("p", made.routeProfile)
        assertEquals(emptyMap<String, String>(), made.rules)
        assertEquals(emptyList<OwnRule>(), made.ownRules)
        assertFalse(made.restDirect)
        assertEquals(AppRoutes.BLOCK, made.wayOfApp("bank"))

        val changed = made.copy(appRoutes = made.appRoutes.assign(SiteRules.VPN, listOf("mail")))
        val back = changed.withRoutes(RouteProfile.FIRST)
        assertEquals(before.appRoutes, back.appRoutes)
        assertEquals(before.ownRules, back.ownRules)
        assertEquals(before.rules, back.rules)
        assertTrue(back.restDirect)
        // Nothing of the connections is a profile's.
        assertEquals(before.profiles, back.profiles)

        val again = back.withRoutes("p")
        assertEquals(SiteRules.VPN, again.wayOfApp("mail"))
        assertEquals(listOf("Default", "Focus"), again.routeProfiles.map { it.name })
        assertEquals(again, again.withRoutes("p"))
        assertEquals(again, again.withRoutes("gone"))
    }

    @Test
    fun profilesAreNamedAndDeleted() {
        assertEquals("Home", before.withRoutesNamed(RouteProfile.FIRST, "Home").currentRoutes.name)
        val two = before.withNewRoutes(RouteProfile("p", "Focus"))
        val renamed = two.withRoutesNamed("p", "Work")
        assertEquals(listOf("Default", "Work"), renamed.routeProfiles.map { it.name })
        assertEquals("p", renamed.routeProfile)
        // The one in use goes: the other one is used, as it was.
        val left = two.withoutRoutes("p")
        assertEquals(RouteProfile.FIRST, left.routeProfile)
        assertEquals(before.appRoutes, left.appRoutes)
        assertEquals("p", two.withoutRoutes(RouteProfile.FIRST).routeProfile)
        assertEquals(left, left.withoutRoutes(RouteProfile.FIRST))
    }

    @Test
    fun aDeletedConnectionLeavesTheOtherProfilesToo() {
        val p = RouteProfile("p", appRoutes = before.appRoutes, siteRules = mapOf("ir" to "a", "tr" to "b"), ownRules = listOf(list)).without("a")
        assertEquals(mapOf("bank" to AppRoutes.DIRECT), p.appRoutes.apps)
        assertEquals(mapOf("tr" to "b"), p.siteRules)
        assertEquals(listOf(list.copy(target = SiteRules.VPN, on = false)), p.ownRules)
        val keyhan = Vault(profiles = listOf(Profile(id = "k", kind = Kind.KEYHAN)), keyhanOn = true, appRoutes = AppRoutes(mapOf("work" to "k"))).withNewRoutes(RouteProfile("p"))
        assertEquals(emptyMap<String, String>(), keyhan.withKeyhan(false).withRoutes(RouteProfile.FIRST).appRoutes.apps)
    }

    @Test
    fun onlyTheChosenAppsHaveInternet() {
        val r = AppRoutes(mapOf("mail" to SiteRules.VPN, "tube" to "a", "bank" to AppRoutes.DIRECT, "game" to AppRoutes.BLOCK)).withOthers(AppRoutes.BLOCK)
        val v = Vault(profiles = listOf(Profile(id = "a"), Profile(id = "b")), chain = listOf(ChainEntry("b", true)), appRoutes = r)
        assertEquals(listOf(SiteRules.VPN, "a", AppRoutes.DIRECT, AppRoutes.BLOCK, AppRoutes.BLOCK), listOf("mail", "tube", "bank", "game", "other").map(v::wayOfApp))
        assertEquals(AppRoutes.BLOCK, v.wayOfApp("com.android.bips"))
        assertTrue(v.splitsApps)
        assertFalse(r.onlyListed)
        assertEquals(setOf("bank", AppRoutes.ANDROID_AUTO), r.outside(localDirect = true))
        assertEquals(listOf("a"), v.appConnections())
        assertNull(Vault(appRoutes = r).wall(NetPin.WIFI))
        assertEquals(Wall(setOf("mail", "tube", "bank", AppRoutes.ANDROID_AUTO), allBut = true), r.wall(NetPin.WIFI))
        assertEquals(Wall(setOf("game"), allBut = false), r.withOthers(SiteRules.VPN).wall(NetPin.WIFI))
        assertNull(AppRoutes().wall(NetPin.WIFI))
    }

    @Test
    fun onlyTheChosenAppsUseTheVpn() {
        val r = AppRoutes().withOthers(AppRoutes.DIRECT)
        assertFalse(r.onlyListed)
        assertTrue(r.assign(SiteRules.VPN, listOf("mail")).onlyListed)
        assertEquals(setOf("mail"), r.assign(SiteRules.VPN, listOf("mail")).inside)
        // Rules can send all the rest direct as well, and then the chosen app has to be known.
        assertTrue(Vault(restDirect = true, appRoutes = AppRoutes(mapOf("mail" to SiteRules.VPN))).splitsApps)
        assertFalse(Vault(appRoutes = AppRoutes(mapOf("mail" to SiteRules.VPN))).splitsApps)
    }

    @Test
    fun saysWhatItDoes() {
        assertEquals("All apps use the VPN", RouteProfile().summary)
        val apps = mapOf("mail" to SiteRules.VPN, "tube" to "a", "bank" to AppRoutes.DIRECT)
        assertEquals("All apps blocked, but 1 uses the VPN, 1 on its own connection, 1 direct · 1 rule", RouteProfile(appRoutes = AppRoutes(apps, othersBlocked = true), siteRules = SiteRules.DEFAULT).summary)
    }
}
