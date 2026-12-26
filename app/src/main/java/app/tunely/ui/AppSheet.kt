@file:OptIn(ExperimentalMaterial3Api::class)

package app.tunely.ui

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.data.AppRoutes
import app.tunely.data.Profile
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.data.Used
import app.tunely.data.Vault
import app.tunely.service.ConnectionTests
import app.tunely.service.TestResult
import app.tunely.ssh.formatBytes
import app.tunely.vpn.AppMeter
import app.tunely.vpn.AppRouter
import app.tunely.vpn.PhoneUsage
import app.tunely.vpn.VpnBridge
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val dayFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE, d MMM", Locale.US)
private val names = ConcurrentHashMap<String, String>()

/** Android's own parts and traffic of nobody known: they are counted, but nothing can be chosen for them. */
fun isNoApp(app: String) = app == AppMeter.SYSTEM || app == AppMeter.UNKNOWN

/** The app's name if it is known by now, or its package name: for searching. */
internal fun appNameNow(app: String): String = names[app] ?: app

/** Slow the first time: not on the main thread. */
internal fun nameOf(ctx: Context, app: String): String = names.getOrPut(app) {
    when (app) {
        AppMeter.SYSTEM -> "Android system"
        AppMeter.UNKNOWN -> "Unknown app"
        // No longer installed: only its package is known.
        else -> runCatching { ctx.packageManager.run { getApplicationLabel(getApplicationInfo(app, 0)).toString() } }.getOrDefault(app)
    }
}

@Composable
fun appName(app: String): String {
    val ctx = LocalContext.current
    val name by produceState(names[app].orEmpty(), app) { value = withContext(Dispatchers.IO) { nameOf(ctx, app) } }
    return name
}

/** Which way [app] goes, in one word and a color. */
@Composable
fun WayTag(app: String, vault: Vault, modifier: Modifier = Modifier) {
    val way = vault.wayOfApp(app)
    val top = vault.plan.lastOrNull()?.id
    when {
        way == AppRoutes.DIRECT -> Tag("Direct", Tone.Good, modifier = modifier)
        way == AppRoutes.BLOCK -> Tag("Blocked", Tone.Bad, modifier = modifier)
        way == SiteRules.VPN || way == top -> Tag("VPN", Tone.Neutral, modifier = modifier)
        else -> Tag(targetName(way, vault), Tone.Accent, modifier = modifier)
    }
}

/** One app in a list: what it used, and which way it goes. [note] is said instead of up and down. */
@Composable
fun AppRow(app: String, used: Used, vault: Vault, modifier: Modifier = Modifier, per: String = "", note: String? = null, onClick: () -> Unit) {
    Row(
        modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "Choose its connection", onClick = onClick).heightIn(min = 56.dp).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppIcon(app, 34.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(appName(app), fontWeight = FontWeight.Medium, fontSize = Ds.textName, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val text = note ?: if (used.total > 0 || per.isNotEmpty()) "↓ ${formatBytes(used.down)}$per  ↑ ${formatBytes(used.up)}$per" else ""
            if (text.isNotEmpty()) Muted(text, lines = 1)
        }
        Column(Modifier.widthIn(max = 130.dp), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(3.dp)) {
            if (note == null && (used.total > 0 || per.isNotEmpty())) Text(formatBytes(used.total) + per, fontFamily = Mono, fontSize = Ds.textMeta, maxLines = 1)
            WayTag(app, vault)
            if (AppRouter.supported) vault.appRoutes.pinned[app]?.let { NetTag(it) }
            if (AppRouter.supported && app in vault.appRoutes.vpnOnly) Tag(VPN_ONLY_TITLE, Tone.Warn)
        }
    }
}

/** What an app used, and which way it goes. */
@Composable
fun AppSheet(app: String, onRequests: () -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface) {
        AppSheetContent(app, onRequests)
    }
}

/** A tap on a way is saved at once; a running VPN picks it up by itself. */
@Composable
fun AppSheetContent(app: String, onRequests: () -> Unit) {
    val vault by Store.vault.collectAsState()
    val history = usageHistory()
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { PhoneUsage.load(ctx, 7) }
    val today = LocalDate.now().toEpochDay()
    val daily = history.daily(7, today, app)
    var picked by remember(app) { mutableStateOf<Int?>(null) }

    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = Ds.screen, end = Ds.screen, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(Ds.gapM),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            AppIcon(app, 44.dp)
            Column(Modifier.weight(1f)) {
                Text(appName(app), fontWeight = FontWeight.SemiBold, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!isNoApp(app)) Muted(app, lines = 1)
            }
        }
        if (daily.any { it.total > 0 }) Panel(Modifier.padding(top = 4.dp), spacing = 8.dp) {
            fun date(i: Int) = if (i == daily.lastIndex) "Today" else LocalDate.ofEpochDay(today - (daily.lastIndex - i)).format(dayFormat)
            val shown = picked?.let { daily[it] } ?: daily.fold(Used(), Used::plus)
            Row {
                Muted(picked?.let(::date) ?: "Last 7 days", Modifier.weight(1f))
                Muted("↓ ${formatBytes(shown.down)}  ↑ ${formatBytes(shown.up)}")
            }
            DayBars(
                daily.map { it.total }, picked, MaterialTheme.colorScheme.primary, 48.dp,
                describe = { "${date(it)}: ${formatBytes(daily[it].total)}" },
            ) { picked = if (picked == it) null else it }
        }
        if (isNoApp(app)) {
            Note("Parts of Android share this one, and traffic whose app Android doesn't tell. It goes with the VPN, and nothing else can be chosen for it.", Tone.Neutral)
            return@Column
        }
        if (app in AppRoutes.ALWAYS_OUTSIDE) {
            Note("Android Auto can't reach the car from inside a VPN, so it always goes direct.", Tone.Neutral)
            return@Column
        }
        if (AppRouter.supported) Firewall(app, vault, onRequests)
        Ways(app, vault)
    }
}

/** What holds for [app] with the VPN and without it. */
@Composable
private fun Firewall(app: String, vault: Vault, onRequests: () -> Unit) {
    val own = vault.appRoutes.apps[app]
    val way = vault.wayOfApp(app)
    Caption("Firewall", Modifier.padding(start = 2.dp, top = 6.dp))
    Option("Blocked", if (own == null && way == AppRoutes.BLOCK) "Like all other apps now" else "No internet for this app", own == AppRoutes.BLOCK, icon = { WayIcon(TnIcons.Close, StatusColors.Bad) }) {
        Store.setApp(app, if (own == AppRoutes.BLOCK) null else AppRoutes.BLOCK)
    }
    if (way != AppRoutes.BLOCK) AppNetwork(app, vault)
    if (way != AppRoutes.BLOCK) {
        val only = app in vault.appRoutes.vpnOnly
        Option(VPN_ONLY_TITLE, "Even while the VPN is off for all others. No internet without it.", only, icon = { WayIcon(TnIcons.Lock, MaterialTheme.colorScheme.primary) }) {
            Store.setVpnOnly(vault.appRoutes.vpnOnly.let { if (only) it - app else it + app })
        }
        if (only) {
            VpnOnlyProblem(vault)
            Muted("Its connection stays on for it while the VPN is off, which takes some battery. Rules never send it direct.", Modifier.padding(horizontal = 2.dp))
        }
    }
    if (way == AppRoutes.BLOCK || app in vault.appRoutes.pinned || app in vault.appRoutes.vpnOnly) FirewallHint(vault)
    val filters = vault.appRoutes.filters[app].orEmpty().count { it.on }
    Panel(onClick = onRequests) {
        ListRow(
            "Requests",
            (if (filters == 0) "" else if (filters == 1) "1 filter. " else "$filters filters. ") + "See where it connects to, and block some of it or send it another way",
            trailing = { Icon(TnIcons.ChevronDown, null, Modifier.size(18.dp).rotate(-90f), tint = MaterialTheme.colorScheme.onSurfaceVariant) },
        )
    }
}

@Composable
private fun Ways(app: String, vault: Vault) {
    val tests by ConnectionTests.results.collectAsState()
    val own = vault.appRoutes.apps[app]
    val top = vault.plan.lastOrNull()?.let { e -> vault.profiles.firstOrNull { it.id == e.id } }
    val without = vault.copy(appRoutes = vault.appRoutes.copy(apps = vault.appRoutes.apps - app)).wayOfApp(app)
    fun choose(way: String?) {
        if (way != own) Store.setApp(app, way)
    }

    Caption("While the VPN is on, it goes", Modifier.padding(start = 2.dp, top = 6.dp))
    if (vault.isNearbyApp(app)) Option(
        "Automatic", "Direct, unlike other apps: it reaches TVs, printers or phones nearby over Wi-Fi",
        on = own == null, icon = { WayIcon(TnIcons.Globe, MaterialTheme.colorScheme.onSurfaceVariant) },
    ) { choose(null) } else Option(
        "Like all other apps", if (without == AppRoutes.DIRECT) "Direct now" else if (without == AppRoutes.BLOCK) "Blocked now" else "Through the VPN" + (top?.let { ": ${it.displayName}" } ?: ""),
        on = own == null, icon = { WayIcon(TnIcons.Apps, MaterialTheme.colorScheme.onSurfaceVariant) },
    ) { choose(null) }
    if (AppRouter.supported && (without != SiteRules.VPN || own == SiteRules.VPN)) Option(
        "VPN", "Through the VPN's connection" + (top?.let { ": ${it.displayName}" } ?: ""), own == SiteRules.VPN, icon = { WayIcon(TnIcons.Lock, MaterialTheme.colorScheme.primary) },
    ) { choose(SiteRules.VPN) }
    Option("Direct", "Around the VPN, over the phone's own internet", own == AppRoutes.DIRECT, icon = { WayIcon(TnIcons.Globe, StatusColors.Good) }) { choose(AppRoutes.DIRECT) }
    if ((without == AppRoutes.DIRECT && own == null || own == AppRoutes.DIRECT) && app !in vault.appRoutes.pinned) Lockdown()
    if (!AppRouter.supported) {
        Muted("Blocking an app, or giving it a connection of its own, needs Android 10 or newer.", Modifier.padding(horizontal = 2.dp))
        return
    }

    if (vault.shownProfiles.isEmpty()) return
    Caption("Or always through one connection", Modifier.padding(start = 2.dp, top = 6.dp))
    vault.shownProfiles.forEach { p ->
        Option(
            p.displayName, p.address, own == p.id,
            icon = { Badge(p, vault.exitIps[p.id]) },
            trailing = when (val t = tests[p.id]) {
                is TestResult.Ok -> { { Tag("${t.ms} ms", Tone.Good, mono = true) } }
                else -> null
            },
        ) { choose(p.id) }
    }
    Muted((if (app in vault.appRoutes.vpnOnly) "It runs next to the VPN, and without it too." else "It starts and stops with the VPN and runs next to it.") + " If it is down, this app is blocked rather than sent another way.", Modifier.padding(horizontal = 2.dp))
}

/** Says so when Android itself keeps apps outside the VPN offline. */
@Composable
private fun Lockdown() {
    val vpn by VpnBridge.state.collectAsState()
    if (!vpn.lockdown) return
    val ctx = LocalContext.current
    Note(
        "Direct apps have no internet now: \"Block connections without VPN\" is on for Tunely in Android's VPN settings. Turn it off, then connect again.",
        action = { TonalButton(onClick = { runCatching { ctx.startActivity(Intent(Settings.ACTION_VPN_SETTINGS)) } }) { Text("Open") } },
    )
}

@Composable
private fun WayIcon(icon: ImageVector, color: Color) =
    Box(Modifier.size(34.dp).background(color.copy(alpha = 0.13f), RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(18.dp), tint = color)
    }

/** Saved connections to choose one of. */
@Composable
fun ConnectionSheet(title: String, onDismiss: () -> Unit, from: List<Profile>, chosen: String?, onManage: (() -> Unit)? = null, onPick: (Profile) -> Unit) {
    val vault by Store.vault.collectAsState()
    val tests by ConnectionTests.results.collectAsState()
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = Ds.screen, end = Ds.screen, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(Ds.gapM),
        ) {
            Row(Modifier.padding(start = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), fontWeight = FontWeight.SemiBold, fontSize = Ds.textTitle)
                if (onManage != null) GhostButton(onClick = onManage) { Text("Manage") }
            }
            if (from.isEmpty()) Muted("There is no other connection. Add one first.", Modifier.padding(start = 2.dp))
            from.forEach { p ->
                Option(
                    p.displayName, p.address, p.id == chosen,
                    icon = { Badge(p, vault.exitIps[p.id]) },
                    trailing = when (val t = tests[p.id]) {
                        is TestResult.Ok -> { { Tag("${t.ms} ms", Tone.Good, mono = true) } }
                        is TestResult.Failed -> { { Tag("No answer", Tone.Bad) } }
                        else -> null
                    },
                ) { onPick(p) }
            }
        }
    }
}
