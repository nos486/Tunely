package app.tunely.mac.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.data.AppRoutes
import app.tunely.data.OnNewApp
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.data.Used
import app.tunely.data.Vault
import app.tunely.mac.MacApps
import app.tunely.mac.MacHost
import app.tunely.ui.TnIcons

/** What the firewall's page is made of. The same as on Android. */
enum class FirewallPart(val title: String) { OVERVIEW("Overview"), APPS("Apps"), RULES("Rules"), LIVE("Live") }

/** How the firewall is doing: in a word, in a line, and as a color. */
class WallView(val mood: Mood, val short: String, val text: String, val color: Color, val problem: String? = null)

@Composable
fun wallState(vault: Vault, host: MacHost): WallView {
    val whole by host.wholeMac.collectAsState()
    val wall by host.wall.collectAsState()
    val route by host.route.collectAsState()
    val problem = wall.problem
    return when {
        !vault.on -> WallView(Mood.OFF, "Off", "Apps, rules and filters block nothing", Status.Off)
        !whole -> WallView(Mood.BAD, "Not working", "It needs all traffic of this Mac", Status.Warn)
        problem != null -> WallView(Mood.BAD, "Not working", problem, Status.Bad, problem)
        route.ownerId != null || wall.up -> WallView(Mood.ON, "On", "Checks what apps send to the internet", Status.Good)
        !MacHost.needsWall(vault) -> WallView(Mood.ON, "On", "Nothing to stop yet", Status.Good)
        vault.vpnEntry != null -> WallView(Mood.BUSY, "Waiting", "Starts together with the VPN", Status.Warn)
        else -> WallView(Mood.BUSY, "Starting", "macOS may ask for your password", Status.Warn)
    }
}

/** On the first page while there are no connections: what the firewall does, and its switch. */
@Composable
internal fun FirewallSwitch(host: MacHost, actions: Actions) {
    val vault by Store.vault.collectAsState()
    val state = wallState(vault, host)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
        Row(
            Modifier.weight(1f).clickable(role = Role.Button, onClickLabel = "Open the firewall") { actions.go(Page.FIREWALL) },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            WayIcon(TnIcons.Shield, state.color, 32.dp)
            Column {
                Text("Firewall", fontWeight = FontWeight.Medium, maxLines = 1)
                Note(if (state.short == "On") state.text else "${state.short}. ${state.text}", if (state.problem != null) Status.Bad else muted, lines = 2)
            }
        }
        WallSwitch(vault, actions)
    }
}

@Composable
private fun WallSwitch(vault: Vault, actions: Actions) = Box(Modifier.semantics { contentDescription = if (vault.on) "Turn the firewall off" else "Turn the firewall on" }) {
    Switch(vault.on) { on -> actions.save { actions.tunnels.setFirewall(on) } }
}

/** Next to a choice that the firewall carries out: when it holds. */
@Composable
internal fun WallHint(vault: Vault, actions: Actions) {
    if (vault.on) Note("Holds with the VPN and without it, as long as the firewall is on.")
    else Banner("The firewall is off, so this waits until you turn it on.", Status.Warn) { Action("Turn on") { actions.save { actions.tunnels.setFirewall(true) } } }
}

/** Asks about apps that were installed just now. */
@Composable
internal fun NewAppsNote(host: MacHost) {
    val vault by Store.vault.collectAsState()
    val asked by host.newApps.asked.collectAsState()
    asked.forEach { app ->
        val blocked = vault.appRoutes.apps[app] == AppRoutes.BLOCK
        Panel {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                AppIcon(app, 32.dp)
                Column(Modifier.weight(1f)) {
                    Text("${MacApps.name(app)} is new on this Mac", fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Note(if (blocked) "The firewall blocks it" else "It may use the internet")
                }
                Action(if (blocked) "Keep blocked" else "Block") { host.newApps.answer(app, allow = false) }
                Action("Allow", strong = true) { host.newApps.answer(app, allow = true) }
            }
        }
    }
}

/** The firewall: its switch, what it does now, the apps, the rules and filters, and the requests as they happen. */
@Composable
fun FirewallPage(host: MacHost, actions: Actions) {
    val vault by Store.vault.collectAsState()
    val whole by host.wholeMac.collectAsState()
    val state = wallState(vault, host)
    val part = actions.part
    PageFrame("Firewall", "${state.short}. ${state.text}".takeIf { state.problem == null } ?: state.short, actions = {
        if (part == FirewallPart.RULES) AddRule(actions)
        WallSwitch(vault, actions)
    }, scroll = false) {
        Choice(FirewallPart.entries.map { it to it.title }, part) { actions.part = it }
        if (!whole) AppsNeedVpn(actions)
        else if (state.problem != null) Banner("The firewall is not working, so nothing is blocked. ${state.problem}", Status.Bad) { Action("Try again") { actions.save { actions.tunnels.setFirewall(true) } } }
        when (part) {
            FirewallPart.OVERVIEW -> Overview(vault, host, actions)
            FirewallPart.APPS -> AppsPart(vault, actions)
            FirewallPart.RULES -> RulesPart(actions)
            FirewallPart.LIVE -> RequestsList(null, actions)
        }
    }
}

/** What the firewall does now, in numbers that lead to the other parts, and what holds for all of it. */
@Composable
private fun Overview(vault: Vault, host: MacHost, actions: Actions) {
    val routes = vault.appRoutes
    val seen = rememberBlocked(1)
    Scrolling {
        NewAppsNote(host)
        if (!vault.on) WallHint(vault, actions)
        val limited = routes.blocked + routes.vpnOnly
        val rules = vault.rules.size + vault.ownRules.count { it.on } + routes.filters.values.sumOf { l -> l.count { it.on } }
        val looks = vault.looks || seen.requests.all > 0
        Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Tile(TnIcons.Apps, "${limited.size}", if (limited.size == 1) "App with a limit" else "Apps with a limit", if (routes.othersBlocked) "All others are blocked" else "${routes.blocked.size} blocked") { actions.part = FirewallPart.APPS }
            Tile(TnIcons.Route, "$rules", if (rules == 1) "Rule" else "Rules and filters", "For sites, addresses and ports") { actions.part = FirewallPart.RULES }
        }
        Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Tile(TnIcons.Pulse, if (looks) number(seen.requests.all) else "Off", "Live requests", if (looks) "${number(seen.requests.blocked)} blocked today" else "See where apps connect to") { actions.part = FirewallPart.LIVE }
            Tile(TnIcons.Lock, if (vault.ads.on) number(seen.ads.blocked) else "Off", "Ad blocker", if (vault.ads.on) "Blocked today" else "Ads and trackers in all apps") { actions.open(Over.Ads) }
        }
        Rows({ Lead(TnIcons.Globe, "DNS server", dnsSummary(vault.dns)) { actions.open(Over.Dns) } })
        Note("The firewall works while Tunely is open, and macOS asks for your password once each time Tunely starts. It sees what apps send to the internet. Your local network, and what comes in from outside, are not its business.")
        Note("Battery: while only some apps are blocked, all others go straight out and cost nothing. Live requests, filters for all apps and blocked sites need all traffic to pass through Tunely, which takes some.")
    }
}

/** A number of the firewall, and the way to what it counts. */
@Composable
private fun RowScope.Tile(icon: ImageVector, value: String, title: String, text: String, onClick: () -> Unit) = Panel(Modifier.weight(1f).fillMaxHeight(), onClick = onClick) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(value, Modifier.weight(1f), fontSize = 20.sp, lineHeight = 25.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        Icon(icon, null, Modifier.size(18.dp), tint = accent)
    }
    Column {
        Text(title, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Note(text)
    }
}

/** Who may use the internet, and how. */
@Composable
private fun AppsPart(vault: Vault, actions: Actions) {
    val routes = vault.appRoutes
    var search by remember { mutableStateOf("") }
    val chosen = routes.apps.keys + routes.vpnOnly + routes.filters.keys.filterNot(::isNoApp)
    val all = rememberApps(remember { chosen })
    val found = (all.orEmpty() + chosen.filterNot(::isNoApp)).distinct().filter { MacApps.name(it).contains(search.trim(), ignoreCase = true) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 28.dp)) {
        item(key = "limits") {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!vault.on) WallHint(vault, actions)
                Rows(
                    { Limit("Blocked", "No internet at all", routes.blocked, Status.Bad, TnIcons.Close) { actions.picking = AppRoutes.BLOCK } },
                    { Limit("VPN only", "No internet without the VPN, even while it is off for all others", routes.vpnOnly, accent, TnIcons.Lock) { actions.picking = AppRoutes.VPN_ONLY } },
                )
                if (routes.vpnOnly.any { routes.apps[it] == SiteRules.VPN } && vault.plan.isEmpty()) Banner("Apps under VPN only have no internet until you add a connection.", Status.Bad)
                Others(vault, actions)
                Panel {
                    Setting(
                        "Newly installed apps",
                        when (vault.onNewApp) {
                            OnNewApp.NOTHING -> "May use the internet like all others"
                            OnNewApp.ASK -> "May use the internet, and Tunely asks whether to block them"
                            OnNewApp.BLOCK -> "Blocked at once, and Tunely asks whether to allow them"
                        },
                    ) { Choice(OnNewApp.entries.zip(listOf("Allow", "Ask me", "Block")), vault.onNewApp) { actions.save { Store.setOnNewApp(it) } } }
                }
                Field("", search, { search = it }, Modifier.fillMaxWidth(), hint = "Search apps", icon = TnIcons.Search)
            }
        }
        if (all == null) item(key = "wait") { Box(Modifier.padding(top = 14.dp)) { Note("Looking for apps…") } }
        else if (found.isEmpty()) item(key = "none") { Box(Modifier.padding(top = 14.dp)) { Note("No app fits") } }
        val (own, rest) = found.partition { it in chosen }
        group("Chosen", own, { it }) { app -> AppRow(app, Used(), vault, note = filtersOf(app, vault)) { actions.app = app } }
        group("All others", rest, { it }) { app -> AppRow(app, Used(), vault) { actions.app = app } }
    }
}

private fun filtersOf(app: String, vault: Vault): String? =
    vault.appRoutes.filters[app]?.count { it.on }?.takeIf { it > 0 }?.let { if (it == 1) "1 filter" else "$it filters" }

@Composable
private fun Limit(title: String, text: String, apps: Set<String>, color: Color, icon: ImageVector, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
) {
    WayIcon(icon, color)
    Column(Modifier.weight(1f)) {
        Text(title, fontWeight = FontWeight.Medium)
        Note(text)
    }
    if (apps.isEmpty()) Note("Add") else Box(Modifier.width(if (apps.size > 4) 128.dp else 26.dp * apps.size)) { AppIconStack(apps.toList(), max = 4, size = 22.dp) }
}

/** What apps do that nothing was chosen for. */
@Composable
private fun Others(vault: Vault, actions: Actions) {
    val routes = vault.appRoutes
    Panel {
        Setting(
            "All other apps",
            when {
                routes.othersBlocked -> "Only apps you choose have internet"
                routes.onlyListed -> "Only apps you choose use the VPN"
                routes.othersDirect -> "Choose who uses the VPN. Until then all apps do"
                else -> "The ones you chose nothing for"
            },
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (routes.others != SiteRules.VPN) Action("Choose") { actions.picking = SiteRules.VPN }
                Choice(listOf(SiteRules.VPN to "VPN", AppRoutes.DIRECT to "Direct", AppRoutes.BLOCK to "Blocked"), routes.others) { actions.save { Store.setOthers(it) } }
            }
        }
    }
}
