package app.tunely.mac.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.Attention
import app.tunely.data.AppRoutes
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.data.Usage
import app.tunely.data.UsageHistory
import app.tunely.data.Used
import app.tunely.data.Vault
import app.tunely.mac.AppMeter
import app.tunely.mac.MacHost
import app.tunely.ssh.formatBytes
import app.tunely.ui.DayBars
import app.tunely.ui.TnIcons
import java.time.LocalDate

/** The choices at the top; the first is "now". */
enum class Span(val title: String, val days: Int) { LIVE("Live", 1), TODAY("Today", 1), WEEK("7 days", 7), MONTH("30 days", 30) }

private const val MAX_BEFORE = 30

/** What every app uses, now and before, and which way it goes. A click on one opens what can be chosen for it. */
@Composable
fun AppsPage(host: MacHost, actions: Actions, first: Span = Span.LIVE) {
    val vault by Store.vault.collectAsState()
    val history by Usage.history.collectAsState()
    val speeds by Usage.speeds.collectAsState()
    val counting by Usage.counting.collectAsState()
    val whole by host.wholeMac.collectAsState()
    val seen by Attention.watched.collectAsState()
    if (seen) LaunchedEffect(Unit) { Usage.watch() }
    var span by remember { mutableStateOf(first) }
    /** A day in the bars, counted back from today. */
    var day by remember(span) { mutableStateOf<Int?>(null) }
    /** Only the apps that go this way (see [Vault.wayOfApp]). */
    var way by remember { mutableStateOf<String?>(null) }
    var search by remember { mutableStateOf("") }
    // Every app with a choice is in it, so that it can be found and changed here.
    val installed = rememberApps(vault.appRoutes.apps.keys)

    val today = LocalDate.now().toEpochDay()
    val live = span == Span.LIVE
    val top = vault.vpnEntry?.id
    fun wayOf(app: String) = vault.wayOfApp(app).let { if (it == top) SiteRules.VPN else it }
    val ways = listOf(SiteRules.VPN, AppRoutes.DIRECT) +
        (if (AppRoutes.BLOCK in vault.appRoutes.apps.values || vault.appRoutes.othersBlocked) listOf(AppRoutes.BLOCK) else emptyList()) +
        vault.appRoutes.connections.filter { it != top }
    val only = way?.takeIf { it in ways }
    val all = only == null && search.isBlank()
    fun fits(app: String) = (only == null || wayOf(app) == only) && (search.isBlank() || AppMeter.name(app).contains(search.trim(), ignoreCase = true))

    val used = (if (live) speeds else history.apps(if (day == null) span.days else 1, today - (day ?: 0))).filter { fits(it.first) }
    val listed = used.mapTo(HashSet()) { it.first }
    val before = if (!live) emptyList() else history.last.toList().filter { it.first !in listed && fits(it.first) }.sortedByDescending { it.second }.take(MAX_BEFORE)
    listed += before.map { it.first }
    val others = installed.orEmpty().filter { it !in listed && fits(it) }
    val now = System.currentTimeMillis()

    PageFrame("Apps", "Click one to choose its way", actions = {
        Choice(Span.entries.map { it to it.title }, span) { span = it }
        if (history.days.isNotEmpty()) IconAction(TnIcons.Trash, "Clear history") {
            actions.confirm("Clear data usage?", "What each app used so far is deleted from this Mac.", "Clear") { Usage.clear() }
        }
    }, scroll = false) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 28.dp)) {
            item(key = "total") {
                if (!live) Total(history, today, span.days, day) { day = if (day == it) null else it }
                else Panel {
                    if (counting) Numbers(speeds.fold(Used()) { sum, (_, s) -> sum + s }, "/s")
                    else Note("Not connected. While this Mac's traffic goes through a connection, you see here which apps use the internet right now.")
                }
            }
            item(key = "rest") {
                Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (whole) Others(vault, actions) else AppsNeedVpn(actions)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Field("", search, { search = it }, Modifier.weight(1f), hint = "Search apps", icon = TnIcons.Search)
                        Row(Modifier.weight(1.4f, fill = false).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Pill("All", only == null) { way = null }
                            ways.forEach { w -> Pill(if (w == SiteRules.VPN) "VPN" else targetName(w, vault), only == w) { way = w } }
                        }
                    }
                }
            }
            if (live && counting && used.isEmpty() && all) item(key = "quiet") { Box(Modifier.padding(top = 14.dp)) { Note("No app uses the internet now") } }
            if (!live && used.isEmpty() && all) item(key = "none") {
                Box(Modifier.padding(top = 14.dp)) { Note("Nothing was counted " + if (span.days == 1 || day != null) "on this day" else "in these days") }
            }
            group(if (live) "Now" else "Most used", used, { it.first }) { (app, u) -> AppRow(app, u, vault, per = if (live) "/s" else "") { actions.app = app } }
            group("Earlier", before, { it.first }) { (app, at) ->
                val u = history.days[today]?.get(app) ?: Used()
                AppRow(app, u, vault, note = ago(now - at) + if (u.total > 0) " · ${formatBytes(u.total)} today" else "") { actions.app = app }
            }
            group(if (listed.isEmpty()) "Installed apps" else "Other apps", others, { it }) { app -> AppRow(app, Used(), vault) { actions.app = app } }
            if (installed != null && listed.isEmpty() && others.isEmpty() && !all) item(key = "nomatch") { Box(Modifier.padding(top = 14.dp)) { Note("No app fits") } }
            item(key = "hint") { Box(Modifier.padding(top = 14.dp)) { Note("Counted by macOS while this Mac's traffic goes through a connection.") } }
        }
    }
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

@Composable
private fun Pill(text: String, on: Boolean, onClick: () -> Unit) = Text(
    text,
    Modifier.clip(CircleShape).background(if (on) accent.copy(alpha = 0.16f) else inset).clickable(role = Role.RadioButton, onClick = onClick).padding(horizontal = 12.dp, vertical = 6.dp),
    fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, color = if (on) accent else muted, maxLines = 1,
)

/** A titled run of [rows] that looks like one card. Nothing when there are none. */
private fun <T> LazyListScope.group(title: String, rows: List<T>, id: (T) -> String, row: @Composable (T) -> Unit) {
    if (rows.isEmpty()) return
    item(key = "title $title") { Box(Modifier.padding(top = 6.dp, bottom = 6.dp)) { Caption(title) } }
    itemsIndexed(rows, key = { _, r -> id(r) }) { i, r ->
        val up = if (i == 0) 12.dp else 0.dp
        val down = if (i == rows.lastIndex) 12.dp else 0.dp
        val shape = RoundedCornerShape(up, up, down, down)
        // The edge of the whole card: each row draws its part, and the lines between are where two meet.
        Column(Modifier.fillMaxWidth().clip(shape).background(hairline).padding(start = 1.dp, end = 1.dp, top = if (i == 0) 1.dp else 0.dp, bottom = 1.dp)) {
            val inner = RoundedCornerShape((up - 1.dp).coerceAtLeast(0.dp), (up - 1.dp).coerceAtLeast(0.dp), (down - 1.dp).coerceAtLeast(0.dp), (down - 1.dp).coerceAtLeast(0.dp))
            Box(Modifier.clip(inner).background(MaterialTheme.colorScheme.surface)) { row(r) }
        }
    }
}

/** What all apps used, in all [days] or on the [picked] one, over a bar for each day. */
@Composable
private fun Total(history: UsageHistory, today: Long, days: Int, picked: Int?, onDay: (Int) -> Unit) {
    val daily = history.daily(days, today)
    fun date(back: Int) = if (back == 0) "Today" else LocalDate.ofEpochDay(today - back).format(dayFormat)
    Panel {
        if (picked != null) Note(date(picked))
        Numbers(if (picked != null) daily[days - 1 - picked] else daily.fold(Used(), Used::plus))
        if (days > 1) {
            DayBars(daily.map { it.total }, picked?.let { days - 1 - it }, accent, 72.dp, describe = { "${date(days - 1 - it)}: ${formatBytes(daily[it].total)}" }) { onDay(days - 1 - it) }
            Row {
                Box(Modifier.weight(1f)) { Note(date(days - 1)) }
                Note("Today")
            }
        }
    }
}

@Composable
private fun Numbers(used: Used, per: String = "") {
    Row {
        for ((label, bytes) in listOf("↓ Download" to used.down, "↑ Upload" to used.up)) Column(Modifier.weight(1f)) {
            Text(formatBytes(bytes) + per, fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium)
            Note(label)
        }
    }
}

internal fun ago(ms: Long): String = (ms / 60_000).let { min ->
    when {
        min < 1 -> "just now"
        min < 60 -> "$min min ago"
        min < 48 * 60 -> "${min / 60} h ago"
        else -> "${min / (24 * 60)} days ago"
    }
}
