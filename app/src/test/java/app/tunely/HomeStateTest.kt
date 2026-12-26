package app.tunely

import app.tunely.data.AppRoutes
import app.tunely.data.ChainEntry
import app.tunely.data.Profile
import app.tunely.data.SiteRules
import app.tunely.data.Vault
import app.tunely.service.Phase
import app.tunely.service.TunnelStatus
import app.tunely.ui.LaneKind
import app.tunely.ui.Mood
import app.tunely.ui.lanesOf
import app.tunely.ui.stateOf
import app.tunely.vpn.VpnState
import org.junit.Assert.assertEquals
import org.junit.Test

/** What the home screen says about the connection, and the ways in its graph. */
class HomeStateTest {
    private val first = Profile(name = "First", host = "a")
    private val last = Profile(name = "Last", host = "b")
    private val own = Profile(name = "Own", host = "c")
    private val chain = listOf(ChainEntry(first.id), ChainEntry(last.id, vpn = true))
    private val vault = Vault(profiles = listOf(first, last, own), chain = chain)
    private val up = listOf(first, last).associate { it.id to TunnelStatus(Phase.CONNECTED) }
    private val vpn = VpnState(ownerId = last.id, up = true)

    private fun mood(vault: Vault = this.vault, statuses: Map<String, TunnelStatus> = up, vpn: VpnState = this.vpn) = stateOf(vault, statuses, vpn, 0).mood

    @Test fun theChainIsAsGoodAsItsWorstConnection() {
        assertEquals(Mood.OFF, mood(vault.copy(chain = emptyList(), lastChain = chain), emptyMap(), VpnState()))
        assertEquals(Mood.ON, mood())
        assertEquals(Mood.BUSY, mood(vpn = VpnState()))
        assertEquals(Mood.BUSY, mood(statuses = up + (first.id to TunnelStatus(Phase.RECONNECTING))))
        assertEquals(Mood.BAD, mood(statuses = up + (first.id to TunnelStatus(Phase.ERROR))))
        assertEquals(Mood.BAD, mood(vpn = VpnState(problems = mapOf(last.id to "No permission"))))
    }

    @Test fun everyWayHasALane() {
        val routes = AppRoutes(mapOf("bank" to AppRoutes.DIRECT, "game" to AppRoutes.BLOCK, "work" to own.id))
        val lanes = lanesOf(vault.copy(appRoutes = routes), listOf("chat", "bank"), split = true)
        assertEquals(listOf(LaneKind.VPN, LaneKind.OWN, LaneKind.DIRECT, LaneKind.BLOCKED), lanes.map { it.kind })
        assertEquals(listOf("First"), lanes[0].via)
        assertEquals("All other apps", lanes[0].who)
        assertEquals(listOf(listOf("chat"), listOf("work"), listOf("bank"), listOf("game")), lanes.map { it.apps })
    }

    @Test fun theLastUsedAppComesFirst() {
        val routes = AppRoutes(mapOf("bank" to AppRoutes.DIRECT, "shop" to AppRoutes.DIRECT, "work" to own.id, "mail" to own.id))
        val last = mapOf("chat" to 30L, "video" to 10L, "mail" to 40L, "work" to 20L, "shop" to 5L)
        val lanes = lanesOf(vault.copy(appRoutes = routes), listOf("maps", "video", "chat"), last, split = true)
        assertEquals(listOf(listOf("chat", "video", "maps"), listOf("mail", "work"), listOf("shop", "bank")), lanes.map { it.apps })
    }

    /** Tunely doesn't see the traffic of direct apps, so for them it goes by when they were opened. */
    @Test fun directAppsAreInTheOrderTheyWereOpened() {
        val routes = AppRoutes(mapOf("bank" to AppRoutes.DIRECT, "shop" to AppRoutes.DIRECT, "taxi" to AppRoutes.DIRECT))
        val lanes = lanesOf(vault.copy(appRoutes = routes), listOf("video", "chat"), mapOf("chat" to 9L, "shop" to 5L), mapOf("video" to 50L, "taxi" to 40L, "bank" to 60L), split = true)
        assertEquals(listOf(listOf("chat", "video"), listOf("bank", "taxi", "shop")), lanes.map { it.apps })
    }

    @Test fun withoutAChoiceAllAppsShareTheVpn() {
        val lanes = lanesOf(vault.copy(siteRules = emptyMap()), listOf("chat"), split = true)
        assertEquals(listOf(LaneKind.VPN to "All apps", LaneKind.DIRECT to "Nothing now"), lanes.map { it.kind to it.who })
    }

    @Test fun aProxyLeavesAppsDirect() {
        val lanes = lanesOf(vault.copy(chain = listOf(ChainEntry(last.id))), listOf("chat"), split = true)
        assertEquals(listOf(LaneKind.PROXY, LaneKind.DIRECT), lanes.map { it.kind })
        assertEquals(emptyList<String>() to listOf("chat"), lanes[0].apps to lanes[1].apps)
    }

    @Test fun whenOthersAreBlockedOnlyChosenAppsAreInside() {
        val routes = AppRoutes(mapOf("mail" to SiteRules.VPN, "bank" to AppRoutes.DIRECT)).withOthers(AppRoutes.BLOCK)
        val lanes = lanesOf(vault.copy(appRoutes = routes, siteRules = emptyMap()), listOf("chat"), split = true)
        assertEquals(listOf(LaneKind.VPN to "1 app", LaneKind.DIRECT to "1 app", LaneKind.BLOCKED to "All other apps"), lanes.map { it.kind to it.who })
        assertEquals(listOf(listOf("mail"), listOf("bank"), listOf("chat")), lanes.map { it.apps })
    }

    @Test fun blockedSitesHaveALane() {
        val lanes = lanesOf(vault.copy(siteRules = mapOf("s-tiktok" to AppRoutes.BLOCK)), emptyList(), split = true)
        assertEquals("Only these sites" to listOf("TikTok"), lanes.last().who to lanes.last().sites)
    }

    @Test fun whenOthersGoDirectOnlyChosenAppsAreInside() {
        val routes = AppRoutes(mapOf("work" to own.id), othersDirect = true)
        val lanes = lanesOf(vault.copy(appRoutes = routes), listOf("chat"), split = true)
        assertEquals("Nothing now", lanes[0].who)
        assertEquals("All other apps" to listOf("chat"), lanes.last().who to lanes.last().apps)
    }
}
