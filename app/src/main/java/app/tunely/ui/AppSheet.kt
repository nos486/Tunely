@file:OptIn(ExperimentalMaterial3Api::class)

package app.tunely.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.annotation.RequiresApi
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.tunely.data.AppRoutes
import app.tunely.data.Profile
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.data.Usage
import app.tunely.data.Used
import app.tunely.data.Vault
import app.tunely.service.ConnectionTests
import app.tunely.service.TestResult
import app.tunely.ssh.formatBytes
import app.tunely.vpn.AppMeter
import app.tunely.vpn.AppRouter
import app.tunely.vpn.BrowserPages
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

/** Slow the first time: not on the main thread. */
private fun nameOf(ctx: Context, app: String): String = names.getOrPut(app) {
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
        }
    }
}

/** What an app used, and which way it goes. */
@Composable
fun AppSheet(app: String, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface) {
        AppSheetContent(app)
    }
}

/** A tap on a way is saved at once; a running VPN picks it up by itself. */
@Composable
fun AppSheetContent(app: String) {
    val vault by Store.vault.collectAsState()
    val history by Usage.history.collectAsState()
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
        Ways(app, vault)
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
    Option(
        "Like all other apps", if (without == AppRoutes.DIRECT) "Direct now" else if (without == AppRoutes.BLOCK) "Blocked now" else "Through the VPN" + (top?.let { ": ${it.displayName}" } ?: ""),
        on = own == null, icon = { WayIcon(TnIcons.Apps, MaterialTheme.colorScheme.onSurfaceVariant) },
    ) { choose(null) }
    if (AppRouter.supported && (without != SiteRules.VPN || own == SiteRules.VPN)) Option(
        "VPN", "Through the VPN's connection" + (top?.let { ": ${it.displayName}" } ?: ""), own == SiteRules.VPN, icon = { WayIcon(TnIcons.Lock, MaterialTheme.colorScheme.primary) },
    ) { choose(SiteRules.VPN) }
    Option("Direct", "Around the VPN, over the phone's own internet", own == AppRoutes.DIRECT, icon = { WayIcon(TnIcons.Globe, StatusColors.Good) }) { choose(AppRoutes.DIRECT) }
    if (without == AppRoutes.DIRECT && own == null || own == AppRoutes.DIRECT) Lockdown()
    if (own == AppRoutes.DIRECT && AppRouter.supported && !vault.appRoutes.othersBlocked) Box(Modifier.padding(horizontal = 12.dp, vertical = 2.dp)) { PagesDirect() }
    if (!AppRouter.supported) {
        Muted("Blocking an app, or giving it a connection of its own, needs Android 10 or newer.", Modifier.padding(horizontal = 2.dp))
        return
    }
    Option("Blocked", "No internet for this app", own == AppRoutes.BLOCK, icon = { WayIcon(TnIcons.Close, StatusColors.Bad) }) { choose(AppRoutes.BLOCK) }
    if (own == AppRoutes.BLOCK) Box(Modifier.padding(horizontal = 12.dp, vertical = 2.dp)) { KeepBlocked() }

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
    Muted("It starts and stops with the VPN and runs next to it. If it is down, this app is blocked rather than sent another way.", Modifier.padding(horizontal = 2.dp))
}

/** Whether blocked apps stay blocked without a connection. It is one choice for all of them. */
@Composable
fun KeepBlocked() {
    val vault by Store.vault.collectAsState()
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text("Always keep blocked", fontWeight = FontWeight.Medium, fontSize = Ds.textBody)
            Muted("Also when you disconnect. Android shows the VPN key then, but only blocked apps are in it.")
        }
        Toggle(vault.appRoutes.keepBlocked, { Store.setKeepBlocked(it) })
    }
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

/** Whether pages that direct apps open in the browser go direct too. It is one choice for all of them. */
@RequiresApi(29)
@Composable
fun PagesDirect() {
    val ctx = LocalContext.current
    val vault by Store.vault.collectAsState()
    val on = vault.appRoutes.pagesDirect
    // Given or taken back in Android's settings, so it is looked at again on the way back from there.
    var allowed by remember { mutableStateOf(BrowserPages.allowed(ctx)) }
    LifecycleResumeEffect(Unit) {
        allowed = BrowserPages.allowed(ctx)
        onPauseOrDispose {}
    }
    fun ask() {
        // Some phones only have the list of all apps.
        val one = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.fromParts("package", ctx.packageName, null))
        runCatching { ctx.startActivity(one) }.onFailure { runCatching { ctx.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) } }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text("Pages in the browser too", fontWeight = FontWeight.Medium, fontSize = Ds.textBody)
                Muted("What direct apps open in Chrome or another browser goes direct. While such a page is in front, the browser's other tabs do too, and what they were loading starts again.")
            }
            // Without access it does nothing, so it isn't shown as on.
            Toggle(on && allowed, {
                Store.setPagesDirect(it)
                if (it && !allowed) ask()
            })
        }
        if (on && !allowed) Note(
            "This needs Usage access, to see which app opened the browser. Allow Tunely there." +
                if (Build.VERSION.SDK_INT >= 35) " If Android says it is restricted, open Tunely's App info, then ⋮ and Allow restricted settings." else "",
            action = { TonalButton(onClick = ::ask) { Text("Allow") } },
        )
    }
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
