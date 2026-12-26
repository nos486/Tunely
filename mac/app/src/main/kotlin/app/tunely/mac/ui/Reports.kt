package app.tunely.mac.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.Attention
import app.tunely.data.Store
import app.tunely.data.Usage
import app.tunely.data.UsageHistory
import app.tunely.data.Used
import app.tunely.geo.AdBlock
import app.tunely.geo.AdCount
import app.tunely.mac.AppMeter
import app.tunely.ssh.formatBytes
import app.tunely.ui.DayBars
import app.tunely.ui.TnIcons
import app.tunely.vpn.RequestCount
import app.tunely.vpn.Requests
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.Locale

/** The choices at the top; the first is "now". */
enum class Span(val title: String, val days: Int) { LIVE("Live", 1), TODAY("Today", 1), WEEK("7 days", 7), MONTH("30 days", 30) }

private const val MAX_BEFORE = 30

/** What every app uses, now and before, what the firewall blocked, and the way to the logs. A click on an app opens what can be chosen for it. */
@Composable
fun ReportsPage(actions: Actions, first: Span = Span.LIVE) {
    val vault by Store.vault.collectAsState()
    val history by Usage.history.collectAsState()
    val speeds by Usage.speeds.collectAsState()
    val counting by Usage.counting.collectAsState()
    val seen by Attention.watched.collectAsState()
    if (seen) LaunchedEffect(Unit) { Usage.watch() }
    var span by remember { mutableStateOf(first) }
    /** A day in the bars, counted back from today. */
    var day by remember(span) { mutableStateOf<Int?>(null) }
    var search by remember { mutableStateOf("") }

    val today = LocalDate.now().toEpochDay()
    val live = span == Span.LIVE
    fun fits(app: String) = search.isBlank() || AppMeter.name(app).contains(search.trim(), ignoreCase = true)
    val used = (if (live) speeds else history.apps(if (day == null) span.days else 1, today - (day ?: 0))).filter { fits(it.first) }
    val listed = used.mapTo(HashSet()) { it.first }
    val before = if (!live) emptyList() else history.last.toList().filter { it.first !in listed && fits(it.first) }.sortedByDescending { it.second }.take(MAX_BEFORE)
    val now = System.currentTimeMillis()
    val blocked = rememberBlocked(span.days)

    PageFrame("Reports", "What this Mac and each app use", actions = {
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
                    else Note("Nothing is counted now. While the VPN is on or the firewall has something to do, you see here which apps use the internet.")
                }
            }
            if (day == null && (vault.looks || vault.ads.on || blocked.any)) item(key = "blocked") { Box(Modifier.padding(top = 12.dp)) { BlockedPanel(blocked, if (span.days == 1) "today" else "in ${span.days} days", actions) } }
            item(key = "logs") { Box(Modifier.padding(top = 12.dp)) { Rows({ Lead(TnIcons.Logs, "Logs", "What each connection did, and why it failed") { actions.open(Over.Log) } }) } }
            item(key = "search") { Box(Modifier.padding(top = 12.dp)) { Field("", search, { search = it }, Modifier.fillMaxWidth(), hint = "Search apps", icon = TnIcons.Search) } }
            if (live && counting && used.isEmpty() && search.isBlank()) item(key = "quiet") { Box(Modifier.padding(top = 14.dp)) { Note("No app uses the internet now") } }
            if (!live && used.isEmpty() && search.isBlank()) item(key = "none") {
                Box(Modifier.padding(top = 14.dp)) { Note("Nothing was counted " + if (span.days == 1 || day != null) "on this day" else "in these days") }
            }
            group(if (live) "Now" else "Most used", used, { it.first }) { (app, u) -> AppRow(app, u, vault, per = if (live) "/s" else "") { actions.app = app } }
            group("Earlier", before, { it.first }) { (app, at) ->
                val u = history.days[today]?.get(app) ?: Used()
                AppRow(app, u, vault, note = ago(now - at) + if (u.total > 0) " · ${formatBytes(u.total)} today" else "") { actions.app = app }
            }
            if (search.isNotBlank() && used.isEmpty() && before.isEmpty()) item(key = "nomatch") { Box(Modifier.padding(top = 14.dp)) { Note("No app fits") } }
            item(key = "hint") { Box(Modifier.padding(top = 14.dp)) { Note("Counted by macOS while the VPN is on or the firewall has something to do.") } }
        }
    }
}

/** What the firewall stopped in some days, by what stopped it. */
class Stopped(val requests: RequestCount = RequestCount(), val ads: AdCount = AdCount()) {
    val any: Boolean get() = requests.blocked > 0 || ads.blocked > 0
}

@Composable
internal fun rememberBlocked(days: Int): Stopped {
    val seen by Attention.watched.collectAsState()
    val now by produceState(Stopped(), days, seen) {
        while (true) {
            value = withContext(Dispatchers.IO) { Stopped(Requests.count(days), AdBlock.history().last(days, LocalDate.now().toEpochDay())) }
            if (!seen) break
            delay(2_000)
        }
    }
    return now
}

internal fun number(n: Long): String = "%,d".format(Locale.US, n)

@Composable
private fun BlockedPanel(s: Stopped, span: String, actions: Actions) {
    Panel(onClick = { actions.firewall(FirewallPart.LIVE) }) {
        Row {
            for ((n, label) in listOf(s.requests.all to "Requests $span", s.requests.blocked to "Blocked $span", s.ads.blocked to "Ads and trackers $span")) Column(Modifier.weight(1f)) {
                Text(number(n), fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium)
                Note(label, lines = 1)
            }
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
