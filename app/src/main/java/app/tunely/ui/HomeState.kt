package app.tunely.ui

import androidx.compose.ui.graphics.Color
import app.tunely.data.AppRoutes
import app.tunely.data.Profile
import app.tunely.data.SiteRules
import app.tunely.data.Vault
import app.tunely.service.Phase
import app.tunely.service.TunnelStatus
import app.tunely.vpn.AppRouter
import app.tunely.vpn.VpnState

enum class Mood { OFF, BUSY, ON, BAD }

/** How the phone's connection is doing, in words and a color. */
class StateView(val mood: Mood, val short: String, val text: String, val color: Color)

/** The state of the whole chain: it is only as good as its worst connection. */
fun stateOf(vault: Vault, statuses: Map<String, TunnelStatus>, vpn: VpnState, now: Long): StateView {
    fun name(id: String) = vault.profiles.firstOrNull { it.id == id }?.displayName.orEmpty()
    val top = vault.chain.lastOrNull()
    if (top == null) {
        val failed = vault.plan.firstOrNull { statuses[it.id]?.phase == Phase.ERROR }
        return if (failed == null) StateView(Mood.OFF, "Not connected", "", StatusColors.Off)
        else StateView(Mood.BAD, "Stopped", "${name(failed.id)}: ${statuses[failed.id]?.message.orEmpty()}", StatusColors.Bad)
    }
    val waiting = vault.chain.firstOrNull { statuses[it.id]?.phase != Phase.CONNECTED }
    val s = waiting?.let { statuses[it.id] }
    val problem = vpn.problems[top.id]
    return when {
        waiting != null && s?.phase == Phase.ERROR -> StateView(Mood.BAD, "Failed", "${name(waiting.id)}: ${s.message}", StatusColors.Bad)
        waiting != null && s?.phase == Phase.RECONNECTING -> StateView(
            Mood.BUSY, "Reconnecting", "${name(waiting.id)}: again in ${((s.nextRetryAt - now) / 1000).coerceAtLeast(0)} s. ${s.lastError}".trim(), StatusColors.Warn,
        )
        waiting != null -> StateView(Mood.BUSY, "Connecting", "To ${name(waiting.id)}…", StatusColors.Warn)
        !top.vpn -> StateView(Mood.ON, "Proxy is on", "Only for apps that you point at it", StatusColors.Good)
        problem != null -> StateView(Mood.BAD, "VPN problem", problem, StatusColors.Bad)
        vpn.ownerId != top.id || !vpn.up -> StateView(Mood.BUSY, "Starting the VPN", "Sending the phone's traffic through it…", StatusColors.Warn)
        else -> StateView(Mood.ON, "Connected", "", StatusColors.Good)
    }
}

enum class LaneKind { VPN, PROXY, OWN, DIRECT, BLOCKED }

/** One way that traffic can take, as the graph on the home screen shows it. */
data class Lane(
    val kind: LaneKind,
    /** The connection at its end, for all but DIRECT and BLOCKED. */
    val profile: Profile?,
    /** The connections before that one. */
    val via: List<String> = emptyList(),
    /** Who takes it, in words: "All other apps", "2 apps". */
    val who: String,
    val apps: List<String> = emptyList(),
    /** Names of the rules that send sites here. */
    val sites: List<String> = emptyList(),
) {
    val key: String get() = profile?.id ?: kind.name
}

/**
 * Every way that traffic takes while the VPN is on, or would take: the VPN's connection first, then
 * those that apps or sites have for themselves, then around the VPN, then nowhere. [used] are the
 * apps to show for "all other apps". Each way's apps are in the order of their [last] use, the latest first. For those around the
 * VPN, which [last] knows little about, [opened] says when each was on the screen; it is empty when Android doesn't tell. [split] is false on phones that can't tell apps apart.
 */
fun lanesOf(vault: Vault, used: List<String>, last: Map<String, Long> = emptyMap(), opened: Map<String, Long> = emptyMap(), split: Boolean = AppRouter.supported): List<Lane> {
    val byId = vault.shownProfiles.associateBy { it.id }
    val plan = vault.plan.filter { it.id in byId }
    val top = plan.lastOrNull()
    val vpn = top?.vpn == true
    val given = vault.appRoutes.apps.filter { (_, way) -> split || way == AppRoutes.DIRECT }
    fun appsOf(way: String) = given.filterValues { it == way }.keys.toList()
    fun sitesOf(way: String) = vault.ownRules.filter { it.on && it.target == way }.map { it.displayName } +
        vault.rules.filterValues { it == way }.keys.map { SiteRules.name(it).substringBefore(':') }
    fun count(n: Int) = if (n == 1) "1 app" else "$n apps"

    val lanes = mutableListOf<Lane>()
    val othersBlocked = split && vault.appRoutes.othersBlocked
    val rest = used.filter { it !in given && vault.wayOfApp(it) == SiteRules.VPN }
    if (top != null) {
        val own = appsOf(top.id) + appsOf(SiteRules.VPN)
        val sites = sitesOf(SiteRules.VPN) + sitesOf(top.id)
        lanes += Lane(
            if (vpn) LaneKind.VPN else LaneKind.PROXY, byId[top.id], plan.dropLast(1).map { byId.getValue(it.id).displayName },
            who = when {
                !vpn -> "Only apps you point at it"
                // Rules for sites are of no use to an app that is blocked.
                othersBlocked -> if (own.isEmpty()) "Nothing now" else count(own.size)
                vault.appRoutes.onlyListed || vault.restDirect -> if (own.isEmpty()) (if (sites.isEmpty()) "Nothing now" else "Only these sites") else count(own.size)
                given.isEmpty() -> "All apps"
                else -> "All other apps"
            },
            apps = if (vpn) own + rest else emptyList(),
            sites = if (vpn) sites else emptyList(),
        )
    }
    if (vpn) ((if (split) vault.appRoutes.connections else emptyList()) + vault.ruleConnections).distinct().filter { it != top?.id }.mapNotNull { byId[it] }.forEach { p ->
        val apps = appsOf(p.id)
        // One that is also on the way of the VPN goes through those before it.
        val before = plan.map { it.id }.takeIf { p.id in it }?.takeWhile { it != p.id }.orEmpty()
        lanes += Lane(LaneKind.OWN, p, before.map { byId.getValue(it).displayName }, if (apps.isEmpty()) "Only these sites" else count(apps.size), apps, sitesOf(p.id))
    }
    val direct = appsOf(AppRoutes.DIRECT)
    lanes += Lane(
        LaneKind.DIRECT, null,
        who = when {
            !vpn -> "All apps"
            !othersBlocked && (vault.appRoutes.onlyListed || vault.restDirect) -> "All other apps"
            direct.isEmpty() && sitesOf(AppRoutes.DIRECT).isEmpty() -> "Nothing now"
            direct.isEmpty() -> "Only these sites"
            else -> count(direct.size)
        },
        apps = if (vpn) direct + used.filter { it !in given && vault.wayOfApp(it) == AppRoutes.DIRECT } else used,
        sites = if (vpn) sitesOf(AppRoutes.DIRECT) else emptyList(),
    )
    val blocked = appsOf(AppRoutes.BLOCK)
    val closed = sitesOf(AppRoutes.BLOCK)
    if (vpn && (othersBlocked || blocked.isNotEmpty() || closed.isNotEmpty())) lanes += Lane(
        LaneKind.BLOCKED, null,
        who = if (othersBlocked) (if (given.isEmpty()) "All apps" else "All other apps") else if (blocked.isEmpty()) "Only these sites" else count(blocked.size),
        apps = blocked + if (othersBlocked) used.filter { it !in given && vault.wayOfApp(it) == AppRoutes.BLOCK } else emptyList(),
        sites = closed,
    )
    return lanes.map { lane ->
        val times = if (lane.kind == LaneKind.DIRECT && opened.isNotEmpty()) opened else last
        lane.copy(apps = lane.apps.sortedByDescending { times[it] ?: 0 })
    }
}
