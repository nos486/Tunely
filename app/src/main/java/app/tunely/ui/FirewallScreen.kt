package app.tunely.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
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
import kotlinx.coroutines.delay

/** Turns Tunely on, for its firewall, or off, which ends every connection too. [FirewallHost] does what follows from "on". */
@Composable
private fun rememberPower(): (Boolean) -> Unit {
    val ctx = LocalContext.current
    return { on -> if (!on && TunnelService.running) TunnelService.send(ctx, TunnelService.ACTION_OFF) else Store.setPower(on) }
}

/** Why the firewall doesn't work now although it should, or null. */
@Composable
private fun firewallProblem(vault: Vault): String? {
    val vpn by VpnBridge.state.collectAsState()
    var late by remember { mutableStateOf(false) }
    val carried = vault.chain.lastOrNull()?.vpn == true
    val missing = AppRouter.supported && vault.stays && !vpn.up && !vpn.walled && !carried && (vpn.takenAway || vault.keepVpn || vault.looksAtAll || vault.wall(Net.current) != null)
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
private fun FirewallProblem(vault: Vault) {
    val fix = rememberFirewallStart()
    firewallProblem(vault)?.let { Note(it, Tone.Bad) { TonalButton(onClick = fix) { Text("Turn on") } } }
}

/** At the top of the home page: Tunely itself, on or off, and its firewall. The VPN has its own button below. */
@Composable
fun PowerCard(vault: Vault, onFirewall: () -> Unit) {
    val power = rememberPower()
    val cs = MaterialTheme.colorScheme
    Panel(padding = PaddingValues(0.dp), spacing = 0.dp) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(if (vault.on) "Tunely is on" else "Tunely is off", fontWeight = FontWeight.SemiBold, fontSize = Ds.textTitle)
                Muted(
                    when {
                        !vault.on -> "No firewall and no VPN. The phone's internet works as if Tunely weren't there."
                        vault.chain.isNotEmpty() -> "The firewall works next to your connection. Turning Tunely off ends both."
                        else -> "Works as a firewall, also without a VPN. To use the VPN too, connect it below."
                    },
                )
            }
            Toggle(vault.on, power, Modifier.semantics { contentDescription = "Tunely on or off" })
        }
        Line()
        Row(
            Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "Open the firewall", onClick = onFirewall).heightIn(min = 52.dp).padding(horizontal = 14.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(TnIcons.Shield, null, Modifier.size(20.dp), tint = if (vault.guards) StatusColors.Good else cs.onSurfaceVariant)
            Column(Modifier.weight(1f)) {
                Text("Firewall", fontWeight = FontWeight.Medium, fontSize = Ds.textName)
                val sum = vault.appRoutes.firewallSummary
                Muted(
                    when {
                        !AppRouter.supported -> "Needs Android 10 or newer"
                        sum.isEmpty() -> "Block apps, or keep them to Wi-Fi or mobile data"
                        vault.on -> sum
                        else -> "Off now: $sum"
                    },
                    lines = 2,
                )
            }
            Icon(TnIcons.ChevronDown, null, Modifier.size(18.dp).rotate(-90f), tint = cs.onSurfaceVariant)
        }
    }
    FirewallProblem(vault)
}

/** Next to a choice that the firewall carries out: when it holds. */
@Composable
fun FirewallHint(vault: Vault) {
    val power = rememberPower()
    if (vault.on) Muted("Holds with the VPN and without it, as long as Tunely is on.", Modifier.padding(horizontal = 2.dp))
    else Note("Tunely is off, so this waits until you turn it on.") { TonalButton(onClick = { power(true) }) { Text("Turn on") } }
}

/** Everything that holds without a VPN too: who has no internet, and who only on one kind of network. */
@Composable
fun FirewallScreen(onBack: () -> Unit, onPickApps: (String) -> Unit, onRequests: () -> Unit) {
    val vault by Store.vault.collectAsState()
    val routes = vault.appRoutes
    Scaffold(containerColor = MaterialTheme.colorScheme.background, topBar = { BackTopBar("Firewall", onBack) }) { pad ->
        Column(
            Modifier.fillMaxSize().padding(top = pad.calculateTopPadding()).verticalScroll(rememberScrollState())
                .padding(start = Ds.screen, end = Ds.screen, top = 4.dp, bottom = pad.calculateBottomPadding() + 24.dp),
            verticalArrangement = Arrangement.spacedBy(Ds.gapXl),
        ) {
            if (!AppRouter.supported) {
                Note("The firewall needs Android 10 or newer.")
                return@Column
            }
            FirewallHint(vault)
            FirewallProblem(vault)
            Group("Blocked", "No internet at all", routes.blocked, onClick = { onPickApps(AppRoutes.BLOCK) })
            Panel {
                ListRow("Block all other apps", "Only the apps you choose have internet", trailing = {
                    Toggle(routes.othersBlocked, Store::setOthersBlocked, Modifier.semantics { contentDescription = "Block all other apps" })
                })
                if (routes.othersBlocked) TonalButton(onClick = { onPickApps(SiteRules.VPN) }) { Text("Choose apps with internet") }
            }
            Group("Wi-Fi only", "Never uses your mobile data. No internet without Wi-Fi.", routes.pinned.filterValues { it == NetPin.WIFI }.keys, onClick = { onPickApps(targetOf(NetPin.WIFI)) })
            Group("Mobile data only", "Goes over mobile data even while the phone is on Wi-Fi. No internet without it.", routes.pinned.filterValues { it == NetPin.MOBILE }.keys, onClick = { onPickApps(targetOf(NetPin.MOBILE)) })
            Panel(onClick = onRequests, spacing = 10.dp) {
                ListRow("Requests", "See where an app connects to, block single addresses, sites or ports, or save its traffic to a file", trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (vault.looks) Muted(if (vault.looksAtAll) "All apps" else "${vault.looked.size}")
                        Icon(TnIcons.ChevronDown, null, Modifier.size(18.dp).rotate(-90f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                })
                if (vault.looked.isNotEmpty()) AppIconStack(vault.looked.toList(), max = 8, size = 28.dp)
            }
            Panel {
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
                Muted("Android shows the VPN key while the firewall has something to stop, also without a VPN connection.")
                Muted("Where sites go is under Rules. Those hold while the VPN is connected.")
            }
        }
    }
}

@Composable
private fun Group(title: String, text: String, apps: Set<String>, onClick: () -> Unit) {
    Panel(onClick = onClick, spacing = 10.dp) {
        ListRow(title, text, trailing = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Muted(if (apps.isEmpty()) "Add" else "${apps.size}")
                Icon(TnIcons.ChevronDown, null, Modifier.size(18.dp).rotate(-90f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        })
        if (apps.isNotEmpty()) AppIconStack(apps.toList(), max = 8, size = 28.dp)
    }
}
