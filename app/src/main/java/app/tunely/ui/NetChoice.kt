package app.tunely.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.tunely.data.AppRoutes
import app.tunely.data.NetPin
import app.tunely.data.Profile
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.data.Vault

/** Stands for "the apps that may only use [net]" where the apps of a connection are picked too. */
fun targetOf(net: NetPin): String = "net:$net"

fun netOfTarget(target: String): NetPin? = NetPin.entries.firstOrNull { it != NetPin.ANY && targetOf(it) == target }

private val NetPin.words: String get() = if (this == NetPin.WIFI) "Wi-Fi" else "mobile data"

@Composable
private fun NetSwitch(net: NetPin, onChange: (NetPin) -> Unit) =
    Segmented(listOf("Default", "Wi-Fi only", "Mobile data only"), net.ordinal, { onChange(NetPin.entries[it]) })

/** Says that something is kept to one network; nothing when it isn't. */
@Composable
fun NetTag(net: NetPin) {
    if (net != NetPin.ANY) Tag(if (net == NetPin.WIFI) "Wi-Fi only" else "Mobile only", Tone.Warn)
}

/** In a connection's settings: which network it connects over. */
@Composable
fun NetworkSection(net: NetPin, onChange: (NetPin) -> Unit) {
    SectionCard("Network") {
        NetSwitch(net, onChange)
        Muted(
            when (net) {
                NetPin.ANY -> "Connects over whatever the phone is using."
                NetPin.WIFI -> "Never uses mobile data. Without Wi-Fi it waits until there is one."
                NetPin.MOBILE -> "Uses mobile data also while you are on Wi-Fi. Both stay on then, which takes some more battery."
            } + if (net == NetPin.ANY) "" else " On top of another connection, that one's choice counts instead.",
        )
    }
}

/** In an app's sheet: which network it may use. */
@Composable
fun AppNetwork(app: String, vault: Vault) {
    val net = vault.appRoutes.pinned[app] ?: NetPin.ANY
    NetSwitch(net) { if (it != net) Store.setNet(app, it) }
    val problem = netProblem(app, vault)
    if (problem != null) Note(problem, Tone.Bad)
    else Muted(netNote(app, vault), Modifier.padding(horizontal = 2.dp))
}

/** The connection that carries [app], or null if it goes direct or is blocked. */
private fun carrier(app: String, vault: Vault): Profile? {
    val way = vault.wayOfApp(app)
    if (way == AppRoutes.DIRECT || way == AppRoutes.BLOCK) return null
    val id = if (way == SiteRules.VPN) vault.plan.lastOrNull()?.id else way
    return vault.profiles.firstOrNull { it.id == id }
}

/** The way of [p] as it will run: with the chain that is there or that "Connect" starts. */
private fun wayTo(p: Profile, vault: Vault): List<Profile> {
    val plan = vault.plan.map { it.id }
    val ids = if (p.id in plan) plan.take(plan.indexOf(p.id) + 1) else listOf(p.id)
    return ids.mapNotNull { id -> vault.profiles.firstOrNull { it.id == id } }
}

/** Why [app] can never have internet the way things are set, or null. */
fun netProblem(app: String, vault: Vault): String? {
    val net = vault.appRoutes.pinned[app] ?: return null
    val first = carrier(app, vault)?.let { wayTo(it, vault) }?.firstOrNull() ?: return null
    if (first.net == NetPin.ANY || first.net == net) return null
    return "No internet for this app: its connection goes over ${first.net.words} only (${first.displayName}), and the app may only use ${net.words}. Change one of the two, or give it another connection."
}

fun netNote(app: String, vault: Vault): String {
    val net = vault.appRoutes.pinned[app] ?: return "Uses whatever the phone is using."
    val only = "Only over ${net.words}, and no internet without ${net.words}."
    val p = carrier(app, vault)
        ?: return "$only It is inside a VPN for that, which some bank apps refuse." + if (net == NetPin.MOBILE) " On Wi-Fi, mobile data is switched on only while the app uses the internet, which takes some battery." else ""
    val way = wayTo(p, vault)
    return when {
        way.firstOrNull()?.net == net -> only
        way.all { it.canRunTwice } -> "$only When the phone is on another network, ${p.displayName} connects a second time for it, which takes some more battery."
        else -> "$only While the VPN is connected, it only has internet when the phone itself is on ${net.words}: ${way.first { !it.canRunTwice }.displayName} can't connect twice at once."
    }
}
