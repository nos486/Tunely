package app.tunely.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.data.AppRoutes
import app.tunely.data.Net
import app.tunely.data.NetPin
import app.tunely.data.OnNewApp
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.data.Vault
import app.tunely.service.TunnelService
import app.tunely.vpn.AppRouter
import app.tunely.vpn.VpnBridge
import java.util.Locale
import kotlinx.coroutines.delay

/** Turns Tunely on, for its firewall, or off, which ends every connection too. [FirewallHost] does what follows from "on". */
@Composable
internal fun rememberPower(): (Boolean) -> Unit {
    val ctx = LocalContext.current
    return { on -> if (!on && TunnelService.running) TunnelService.send(ctx, TunnelService.ACTION_OFF) else Store.setPower(on) }
}

/** Why the firewall doesn't work now although it should, or null. */
@Composable
internal fun firewallProblem(vault: Vault): String? {
    val vpn by VpnBridge.state.collectAsState()
    var late by remember { mutableStateOf(false) }
    val carried = vault.chain.lastOrNull()?.vpn == true
    val missing = AppRouter.supported && vault.stays && !vpn.up && !vpn.walled && !carried && (vpn.takenAway || vault.keepVpn || vault.namesHere || vault.looksAtAll || vault.wall(Net.current) != null)
    LaunchedEffect(missing) {
        late = false
        // It takes a moment to start.
        if (missing) delay(2_000)
        late = missing
    }
    return if (!missing || !late) null
    else if (vpn.takenAway) "The firewall is not working: another VPN app is on, and Android allows only one at a time."
    else "The firewall is not working yet. Android has to allow it: it asks as if for a VPN."
}

@Composable
internal fun FirewallProblem(vault: Vault) {
    val fix = rememberFirewallStart()
    firewallProblem(vault)?.let { Note(it, Tone.Bad) { TonalButton(onClick = fix) { Text("Turn on") } } }
}

/** Next to a choice that the firewall carries out: when it holds. */
@Composable
fun FirewallHint(vault: Vault) {
    val power = rememberPower()
    if (vault.on) Muted("Holds with the VPN and without it, as long as the firewall is on.", Modifier.padding(horizontal = 2.dp))
    else Note("The firewall is off, so this waits until you turn it on.") { TonalButton(onClick = { power(true) }) { Text("Turn on") } }
}

/** Turns the firewall on or off; asks first when that ends the VPN as well. */
@Composable
internal fun rememberFirewallSwitch(vault: Vault): () -> Unit {
    val power = rememberPower()
    var ending by remember { mutableStateOf(false) }
    if (ending) AlertDialog(
        onDismissRequest = { ending = false },
        properties = SafeDialog,
        title = { Text("Turn off the VPN too?") },
        text = { Text("The VPN runs behind the firewall, so without the firewall it ends as well. To end only the VPN, use its own button.") },
        confirmButton = {
            GhostButton(onClick = {
                ending = false
                power(false)
            }) { Text("Turn off both", color = StatusColors.Bad) }
        },
        dismissButton = { GhostButton(onClick = { ending = false }) { Text("Cancel") } },
    )
    return { if (vault.on && vault.chain.isNotEmpty()) ending = true else power(!vault.on) }
}

/** What the Firewall tab is made of. */
enum class FirewallPart(val title: String) { OVERVIEW("Overview"), APPS("Apps"), RULES("Rules"), LIVE("Live") }

/** Where the parts of the Firewall tab lead. */
class FirewallLinks(
    /** Opens what can be chosen for an app. */
    val onApp: (String) -> Unit,
    /** Opens the list of apps that have one limit, or go one way. */
    val onPickApps: (String) -> Unit,
    val onAddRule: () -> Unit,
    val onRule: (String) -> Unit,
    val onOwnRule: (String?) -> Unit,
    /** Opens the requests of an app. */
    val onRequests: (String) -> Unit,
    val onPickRequests: () -> Unit,
    val onAds: () -> Unit,
    val onDns: () -> Unit,
    val onProfile: (String?) -> Unit,
)

/** The firewall: its switch, what it does now, the apps, the rules for sites and addresses, and the requests as they happen. */
@Composable
fun FirewallScreen(part: FirewallPart, onPart: (FirewallPart) -> Unit, links: FirewallLinks) {
    val vault by Store.vault.collectAsState()
    val switch = rememberFirewallSwitch(vault)
    val broken = firewallProblem(vault) != null
    val kept = rememberSaveableStateHolder()
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Column {
                TabTopBar("Firewall", if (broken) "Not working" else if (vault.on) "On" else "Off") {
                    ProfileButton(links.onProfile)
                    if (part == FirewallPart.RULES) IconAction(TnIcons.Plus, "Add a rule", links.onAddRule, filled = true)
                    if (AppRouter.supported) Toggle(vault.on, { switch() }, Modifier.semantics { contentDescription = if (vault.on) "Turn the firewall off" else "Turn the firewall on" })
                }
                Segmented(FirewallPart.entries.map { it.title }, part.ordinal, { onPart(FirewallPart.entries[it]) }, Modifier.padding(start = Ds.screen, end = Ds.screen, bottom = 8.dp))
            }
        },
    ) { pad ->
        val padding = PaddingValues(start = Ds.screen, end = Ds.screen, top = pad.calculateTopPadding() + 6.dp, bottom = pad.calculateBottomPadding() + 24.dp)
        kept.SaveableStateProvider(part) {
            when (part) {
                FirewallPart.OVERVIEW -> FirewallOverview(vault, padding, onPart, links)
                FirewallPart.APPS -> FirewallApps(padding, links.onApp, links.onPickApps)
                FirewallPart.RULES -> RulesList(padding, links.onAddRule, links.onRule, links.onOwnRule)
                FirewallPart.LIVE -> RequestsList(null, links.onRequests, links.onPickRequests, padding = padding)
            }
        }
    }
}

/** What the firewall does now, in numbers that lead to the other parts, and what holds for all of it. */
@Composable
private fun FirewallOverview(vault: Vault, padding: PaddingValues, onPart: (FirewallPart) -> Unit, links: FirewallLinks) {
    val routes = vault.appRoutes
    val seen = rememberBlocked(1)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding), verticalArrangement = Arrangement.spacedBy(Ds.gapXl)) {
        if (!AppRouter.supported) Note("The firewall needs Android 10 or newer. The rules for sites work without it.")
        else {
            FirewallHint(vault)
            FirewallProblem(vault)
        }
        val limited = routes.blocked + routes.pinned.keys + routes.vpnOnly
        val rules = vault.rules.size + vault.ownRules.count { it.on } + routes.filters.values.sumOf { l -> l.count { it.on } }
        Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(Ds.gapM)) {
            Tile(TnIcons.Apps, "${limited.size}", if (limited.size == 1) "App with a limit" else "Apps with a limit", if (routes.othersBlocked) "All others are blocked" else "${routes.blocked.size} blocked", Modifier.weight(1f)) { onPart(FirewallPart.APPS) }
            Tile(TnIcons.Route, "$rules", if (rules == 1) "Rule" else "Rules", "For sites, addresses and ports", Modifier.weight(1f)) { onPart(FirewallPart.RULES) }
        }
        Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(Ds.gapM)) {
            Tile(
                TnIcons.Pulse, if (vault.looks || seen.requests.all > 0) count(seen.requests.all) else "Off", "Live requests",
                if (vault.looks || seen.requests.all > 0) "${count(seen.requests.blocked)} blocked today" else "See where apps connect to", Modifier.weight(1f),
            ) { onPart(FirewallPart.LIVE) }
            Tile(TnIcons.Shield, if (vault.ads.on) count(seen.ads.blocked) else "Off", "Ad blocker", if (vault.ads.on) "Blocked today" else "Ads and trackers in all apps", Modifier.weight(1f), links.onAds)
        }
        LinkRow("DNS server", dnsSummary(vault.dns), links.onDns)
        if (AppRouter.supported) {
            Panel {
                ListRow(
                    "Keep Android's VPN up",
                    "It stays up for as long as Tunely is on, and connecting, switching or disconnecting doesn't touch it. " +
                        "Nothing goes out while a connection is starting. Without one, apps use the phone's own internet through Tunely, which takes more battery.",
                    trailing = { Toggle(vault.keepVpn, Store::setKeepVpn, Modifier.semantics { contentDescription = "Keep Android's VPN up" }) },
                )
            }
            Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Muted("Battery: blocking and \"Wi-Fi only\" cost practically nothing. On Wi-Fi, mobile data is switched on while a \"Mobile data only\" app uses the internet, and that takes some.")
                Muted("For \"VPN only\" apps, their connection stays on while the VPN is off, which takes about as much battery as the VPN does when only those apps use it.")
                Muted("Android shows the VPN key while the firewall has something to stop, also without a VPN connection.")
                Muted("Rules for sites hold while the VPN is connected.")
            }
        }
    }
}

private fun count(n: Long) = "%,d".format(Locale.US, n)

/** A number of the firewall, and the way to what it counts. */
@Composable
private fun Tile(icon: ImageVector, value: String, title: String, text: String, modifier: Modifier, onClick: () -> Unit) {
    Panel(modifier.fillMaxHeight(), onClick = onClick, spacing = 6.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(value, Modifier.weight(1f), fontSize = 22.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        }
        Column {
            Text(title, fontWeight = FontWeight.Medium, fontSize = Ds.textName)
            Muted(text)
        }
    }
}

/** The apps with each kind of limit. A tap opens the list. */
@Composable
internal fun FirewallLimits(vault: Vault, onPickApps: (String) -> Unit) {
    val routes = vault.appRoutes
    fun pinned(net: NetPin) = routes.pinned.filterValues { it == net }.keys
    Rows(
        listOf<@Composable () -> Unit>(
            { Limit("Blocked", "No internet at all", routes.blocked) { onPickApps(AppRoutes.BLOCK) } },
            { Limit("Wi-Fi only", "Never uses your mobile data", pinned(NetPin.WIFI)) { onPickApps(targetOf(NetPin.WIFI)) } },
            { Limit("Mobile data only", "Also while the phone is on Wi-Fi", pinned(NetPin.MOBILE)) { onPickApps(targetOf(NetPin.MOBILE)) } },
            { Limit(VPN_ONLY_TITLE, "No internet without the VPN, even while it is off for all others", routes.vpnOnly) { onPickApps(AppRoutes.VPN_ONLY) } },
        ),
    )
}

@Composable
internal fun NewAppsPanel(vault: Vault) = Panel {
    ListRow(
        "Newly installed apps",
        when (vault.onNewApp) {
            OnNewApp.NOTHING -> "May use the internet like all others."
            OnNewApp.ASK -> "May use the internet, and a notification asks whether to block them. It can take up to 15 minutes to come while the firewall has nothing else to do."
            OnNewApp.BLOCK -> "Blocked at once, and a notification asks whether to allow them."
        },
    )
    Segmented(listOf("Allow", "Ask me", "Block"), vault.onNewApp.ordinal, { Store.setOnNewApp(OnNewApp.entries[it]) })
}

internal const val VPN_ONLY_TITLE = "VPN only"

/** Why no app that may only use the VPN has internet, or nothing. */
@Composable
internal fun VpnOnlyProblem(vault: Vault) {
    if (vault.appRoutes.vpnOnly.any { vault.appRoutes.apps[it] == SiteRules.VPN } && vault.plan.isEmpty())
        Note("\"VPN only\" apps have no internet until you add a connection.", Tone.Bad)
}

@Composable
private fun Limit(title: String, text: String, apps: Set<String>, onClick: () -> Unit) = ListRow(
    title, text, Modifier.clickable(role = Role.Button, onClick = onClick).padding(horizontal = 14.dp, vertical = 10.dp),
    trailing = {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (apps.isEmpty()) Muted("Add") else AppIconStack(apps.toList(), max = 3, size = 24.dp)
            Icon(TnIcons.ChevronDown, null, Modifier.size(18.dp).rotate(-90f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    },
)
