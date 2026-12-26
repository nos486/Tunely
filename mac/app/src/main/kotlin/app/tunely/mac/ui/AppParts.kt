package app.tunely.mac.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.data.AppRoutes
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.data.Usage
import app.tunely.data.Used
import app.tunely.data.Vault
import app.tunely.mac.AppIcons
import app.tunely.mac.AppMeter
import app.tunely.mac.MacApps
import app.tunely.mac.MacHost
import app.tunely.ssh.formatBytes
import app.tunely.ui.Badge
import app.tunely.ui.DayBars
import app.tunely.ui.TnIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

internal val dayFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE, d MMM", Locale.US)

/** macOS's own parts, and programs that ended before anybody saw where they are: nothing can be chosen for them. */
fun isNoApp(app: String) = app == AppMeter.SYSTEM || !app.startsWith("/")

/** The app's own icon, as Finder shows it. */
@Composable
internal fun AppIcon(app: String, size: Dp = 26.dp) {
    val image by produceState(AppIcons.cached(app), app) { value = withContext(Dispatchers.IO) { AppIcons.icon(app) } }
    AppImage(image, size)
}

@Composable
private fun AppImage(image: ImageBitmap?, size: Dp) {
    if (image != null) Image(image, null, Modifier.size(size))
    else Box(Modifier.size(size).padding(size * 0.08f).background(inset, RoundedCornerShape(size * 0.22f)), contentAlignment = Alignment.Center) {
        Icon(TnIcons.Laptop, null, Modifier.size(size * 0.55f), tint = muted)
    }
}

/** The icons of [apps], as many as there is room for and at most [max], then how many more there are. */
@Composable
fun AppIconStack(apps: List<String>, max: Int, size: Dp) {
    var width by remember { mutableIntStateOf(0) }
    val room = with(LocalDensity.current) {
        val one = (size + 4.dp).toPx()
        // The number at the end takes about one and a half of them.
        val all = ((width + 4.dp.toPx()) / one).toInt()
        if (all >= apps.size) all else (all - 1.5f).toInt()
    }
    val shown = if (width == 0) minOf(max, 6) else room.coerceIn(1, max)
    Row(Modifier.fillMaxWidth().onSizeChanged { width = it.width }, horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        apps.take(shown).forEach { AppIcon(it, size) }
        if (apps.size > shown) Note("+${apps.size - shown}", lines = 1)
    }
}

/** What is installed, and those of [also] that are still there, by name. Null until it is known. */
@Composable
internal fun rememberApps(also: Set<String> = emptySet()): List<String>? {
    val all by produceState<List<String>?>(null, also) {
        value = withContext(Dispatchers.IO) {
            val found = runCatching { MacApps.installed() }.getOrDefault(emptyList())
            (found + also.filterNot(::isNoApp)).distinct().sortedBy { MacApps.name(it).lowercase() }
        }
    }
    return all
}

/** Which way [app] goes, in one word and a color. */
@Composable
fun WayTag(app: String, vault: Vault) {
    val way = vault.wayOfApp(app)
    if (app in vault.appRoutes.vpnOnly && way != AppRoutes.BLOCK) return Tag("VPN only", accent)
    when (way) {
        AppRoutes.DIRECT -> Tag("Direct", Status.Good)
        AppRoutes.BLOCK -> Tag("Blocked", Status.Bad)
        SiteRules.VPN, vault.vpnEntry?.id -> Tag("VPN")
        else -> Tag(targetName(way, vault), accent)
    }
}

/** One app in a list: what it used, and which way it goes. [note] is said instead of up and down. */
@Composable
fun AppRow(app: String, used: Used, vault: Vault, per: String = "", note: String? = null, onClick: () -> Unit) {
    val touch = remember { MutableInteractionSource() }
    val over by touch.collectIsHoveredAsState()
    Row(
        Modifier.fillMaxWidth().height(44.dp).background(if (over) inset else Color.Transparent)
            .clickable(touch, null, role = Role.Button, onClickLabel = "Choose its connection", onClick = onClick).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        AppIcon(app)
        Text(AppMeter.name(app), Modifier.weight(1f), fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (note != null) Note(note, lines = 1)
        else if (used.total > 0 || per.isNotEmpty()) {
            Box(Modifier.width(92.dp), Alignment.CenterEnd) { Note("↓ ${formatBytes(used.down)}$per", lines = 1) }
            Box(Modifier.width(92.dp), Alignment.CenterEnd) { Note("↑ ${formatBytes(used.up)}$per", lines = 1) }
            Box(Modifier.width(82.dp), Alignment.CenterEnd) { Text(formatBytes(used.total) + per, fontSize = 12.5.sp, fontWeight = FontWeight.Medium, maxLines = 1) }
        }
        Box(Modifier.width(104.dp), Alignment.CenterEnd) { WayTag(app, vault) }
    }
}

/** What an app used, and which way it goes. A click on a way is saved at once; a running VPN picks it up by itself. */
@Composable
internal fun AppSheet(app: String, host: MacHost, actions: Actions, onClose: () -> Unit) =
    Sheet(AppMeter.name(app), onClose, { Action("Done", strong = true, onClick = onClose) }) { AppSheetContent(app, host, actions) }

@Composable
internal fun AppSheetContent(app: String, host: MacHost, actions: Actions) {
    val vault by Store.vault.collectAsState()
    val history by Usage.history.collectAsState()
    val whole by host.wholeMac.collectAsState()
    val today = LocalDate.now().toEpochDay()
    val daily = history.daily(7, today, app)
    var picked by remember(app) { mutableStateOf<Int?>(null) }

    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        AppIcon(app, 40.dp)
        Column(Modifier.weight(1f)) {
            if (!isNoApp(app)) Note(app, lines = 2)
            if (!isNoApp(app)) WayTag(app, vault)
        }
    }
    if (daily.any { it.total > 0 }) Panel {
        fun date(i: Int) = if (i == daily.lastIndex) "Today" else LocalDate.ofEpochDay(today - (daily.lastIndex - i)).format(dayFormat)
        val shown = picked?.let { daily[it] } ?: daily.fold(Used(), Used::plus)
        Row {
            Box(Modifier.weight(1f)) { Note(picked?.let(::date) ?: "Last 7 days") }
            Note("↓ ${formatBytes(shown.down)}  ↑ ${formatBytes(shown.up)}")
        }
        DayBars(daily.map { it.total }, picked, accent, 48.dp, describe = { "${date(it)}: ${formatBytes(daily[it].total)}" }) { picked = if (picked == it) null else it }
    }
    if (vault.records(app) || app == MacApps.OTHERS) Rows({
        Lead(TnIcons.Pulse, "Requests", "Where it connects to, and what of that is blocked") {
            actions.app = null
            actions.open(Over.Requests(app))
        }
    })
    if (app == MacApps.OTHERS) {
        Note("Programs that Tunely doesn't know yet, or that had ended before it could look which ones they were. They go with all other apps.")
        return
    }
    if (!app.startsWith("/")) {
        Note("Tunely doesn't know where this program is, so nothing can be chosen for it.")
        return
    }
    if (app == AppMeter.SYSTEM) Note("Parts of macOS itself, such as updates, iCloud and notifications.")
    if (!whole) {
        AppsNeedVpn(actions)
        return
    }

    val own = vault.appRoutes.apps[app]
    val top = vault.vpnEntry?.let { Store.profile(it.id) }
    val without = vault.copy(appRoutes = vault.appRoutes.copy(apps = vault.appRoutes.apps - app)).wayOfApp(app)
    val vpn = "Through the VPN" + (top?.let { ": ${it.displayName}" } ?: "")
    fun choose(way: String?) {
        if (way != own) actions.save { Store.setApp(app, way) }
    }
    Caption("This app goes")
    Option("Like all other apps", if (without == AppRoutes.DIRECT) "Direct now" else if (without == AppRoutes.BLOCK) "Blocked now" else vpn, own == null, { WayIcon(TnIcons.Apps, muted) }) { choose(null) }
    if (without != SiteRules.VPN || own == SiteRules.VPN) Option("VPN", vpn, own == SiteRules.VPN, { WayIcon(TnIcons.Lock, accent) }) { choose(SiteRules.VPN) }
    Option("Direct", "Around the VPN, over this Mac's own internet", own == AppRoutes.DIRECT, { WayIcon(TnIcons.Globe, Status.Good) }) { choose(AppRoutes.DIRECT) }
    Option("Blocked", "No internet for this app, with the VPN and without it", own == AppRoutes.BLOCK, { WayIcon(TnIcons.Close, Status.Bad) }) { choose(AppRoutes.BLOCK) }
    val way = vault.wayOfApp(app)
    if (way != AppRoutes.DIRECT && way != AppRoutes.BLOCK || app in vault.appRoutes.vpnOnly) Rows({
        Toggle("Only through the VPN", "No internet for it while no connection is up", app in vault.appRoutes.vpnOnly) { on ->
            actions.save { Store.setVpnOnly(if (on) vault.appRoutes.vpnOnly + app else vault.appRoutes.vpnOnly - app) }
        }
    })
    if (!vault.on && (own == AppRoutes.BLOCK || app in vault.appRoutes.vpnOnly)) WallHint(vault, actions)
    if (!vault.records(app)) Rows({
        Lead(TnIcons.Pulse, "See its requests", "Where it connects to, to block single sites or addresses") {
            actions.app = null
            actions.save { Store.setWatched(app, true) }
            actions.open(Over.Requests(app))
        }
    })
    if (MacApps.name(app) == "Safari") Note("macOS loads Safari's pages together with those that other apps show, so this holds for some of them too.")

    val others = targets(vault, own = true)
    if (others.isEmpty()) return
    Caption("Or always through one connection")
    others.forEach { p -> Option(p.displayName, p.address, own == p.id, { Badge(p, vault.exitIps[p.id], 30.dp) }) { choose(p.id) } }
    Note("It starts and stops with the VPN and runs next to it. If it is down, this app is blocked rather than sent another way.")
}

/** Apps can only be told apart inside the VPN. */
@Composable
internal fun AppsNeedVpn(actions: Actions) = Banner(
    "Ways for single apps need the VPN. In Settings, choose Every program for what a connection covers.", Status.Warn,
) { Action("Settings") { actions.go(Page.SETTINGS) } }

@Composable
internal fun WayIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, color: Color, size: Dp = 30.dp) {
    Box(Modifier.size(size).background(color.copy(alpha = 0.15f), RoundedCornerShape(size * 0.28f)), contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(size * 0.55f), tint = color)
    }
}

/** Tick the apps that go [target]: a connection's id, or what [AppRoutes] and [SiteRules] have for it. Nothing changes until Save. */
@Composable
internal fun PickAppsSheet(target: String, actions: Actions, onClose: () -> Unit) {
    val vault by Store.vault.collectAsState()
    val routes = vault.appRoutes
    val vpn = target == SiteRules.VPN
    /** All apps are in the VPN, and one that is not ticked goes around it. Otherwise only those sent there are. */
    val everyone = vpn && vault.allUseVpn
    val known = remember(target) { routes.apps.keys + Usage.history.value.last.keys }
    val all = rememberApps(known)
    val only = target == AppRoutes.VPN_ONLY
    val before = remember(target, all) { if (only) routes.vpnOnly else if (vpn) vault.vpnApps((known + all.orEmpty()).filterNot(::isNoApp)) else routes.appsOf(target).toSet() }
    /** Null as long as nothing was changed. */
    var ticks by remember(target) { mutableStateOf<Set<String>?>(null) }
    val picked = ticks ?: before
    val name = vault.profiles.firstOrNull { it.id == target }?.displayName
    val uses = if (vpn) vault.plan.lastOrNull()?.id else target
    val connection = vault.profiles.firstOrNull { it.id == uses }
    val sites = vault.ownRulesTo(target).map { it.displayName } + vault.rulesTo(target).map { SiteRules.name(it).substringBefore(':') }
    fun save() {
        if (picked == before) return
        actions.save { if (only) Store.setVpnOnly(picked) else if (vpn) Store.setVpnApps(picked - before, before - picked) else Store.setApps(target, picked) }
    }
    val title = when (target) {
        AppRoutes.DIRECT -> "Direct, without VPN"
        AppRoutes.BLOCK -> "Blocked apps"
        AppRoutes.VPN_ONLY -> "VPN only"
        SiteRules.VPN -> if (routes.othersBlocked) "Apps with internet" else "Apps that use the VPN"
        else -> "Apps for ${name.orEmpty()}"
    }
    val what = when (target) {
        AppRoutes.DIRECT -> "They go around the VPN, over this Mac's own internet."
        AppRoutes.BLOCK -> "They have no internet, with the VPN and without it, while the firewall is on."
        AppRoutes.VPN_ONLY -> "They never go out but through a VPN connection. While the VPN is off for all others, one runs only for them."
        SiteRules.VPN -> if (routes.othersBlocked) "They use the VPN. All others are blocked." else if (everyone) "They use the VPN, and so do new ones. One that isn't ticked goes around it." else "They use the VPN's connection, whatever all other apps do."
        else -> "They always use this connection while the VPN is on."
    }
    // A click beside the sheet closes it, but not when that would lose what was ticked.
    Sheet(title, { if (picked == before) onClose() }, {
        Action("Cancel", onClick = onClose)
        Action("Save", strong = true, enabled = picked != before) {
            save()
            onClose()
        }
    }) {
        // What was ticked is saved before the way to another page.
        if (connection != null) Lead(TnIcons.Servers, connection.displayName, "Connection status and settings") {
            save()
            onClose()
            actions.open(Over.Details(connection.id))
        }
        if (sites.isNotEmpty()) Lead(TnIcons.Route, "Sites that go this way too", sites.joinToString(", ")) {
            save()
            actions.firewall(FirewallPart.RULES)
        }
        PickApps(what, picked, first = before) { ticks = it }
    }
}

/** A list of apps to tick. [first] are at its top, and stay there while ticks change. */
@Composable
internal fun PickApps(what: String, picked: Set<String>, first: Set<String> = emptySet(), onPick: (Set<String>) -> Unit) {
    val vault by Store.vault.collectAsState()
    var search by remember { mutableStateOf("") }
    val known = remember { vault.appRoutes.apps.keys + Usage.history.value.last.keys + first }
    val all = rememberApps(known)
    val found = all.orEmpty().filter { MacApps.name(it).contains(search.trim(), ignoreCase = true) }.sortedBy { it !in first }
    Note(what)
    Field("", search, { search = it }, Modifier.fillMaxWidth(), hint = "Search apps", icon = TnIcons.Search)
    LazyColumn(Modifier.fillMaxWidth().height(300.dp)) {
        if (found.isEmpty()) item { Note(if (all == null) "Looking for apps…" else "Nothing found") }
        items(found, key = { it }) { app ->
            val on = app in picked
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(if (on) accent.copy(alpha = 0.09f) else Color.Transparent)
                    .clickable(role = Role.Checkbox) { onPick(if (on) picked - app else picked + app) }.padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AppIcon(app)
                Text(MacApps.name(app), Modifier.weight(1f), fontWeight = if (on) FontWeight.Medium else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!on && app !in first) vault.appRoutes.apps[app]?.let { Note(targetName(it, vault), lines = 1) }
                if (on) Icon(TnIcons.Check, null, Modifier.size(16.dp), tint = accent)
            }
        }
    }
    Note(if (picked.isEmpty()) "Nothing chosen yet" else "${picked.size} chosen")
}
