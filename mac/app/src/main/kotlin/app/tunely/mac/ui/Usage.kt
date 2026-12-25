package app.tunely.mac.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.Attention
import app.tunely.data.Usage
import app.tunely.data.UsageHistory
import app.tunely.data.Used
import app.tunely.mac.AppMeter
import app.tunely.ssh.formatBytes
import app.tunely.ui.DayBars
import app.tunely.ui.TnIcons
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The choices at the top; the first is "now". */
enum class Span(val title: String, val days: Int) { LIVE("Live", 1), TODAY("Today", 1), WEEK("7 days", 7), MONTH("30 days", 30) }

private const val MAX_APPS = 60
private const val MAX_BEFORE = 30
private val dayFormat = DateTimeFormatter.ofPattern("EEE, d MMM", Locale.US)

/** Which apps use the internet now, and how much each one used before. */
@Composable
fun UsagePage(actions: Actions, first: Span = Span.LIVE) {
    val history by Usage.history.collectAsState()
    val speeds by Usage.speeds.collectAsState()
    val counting by Usage.counting.collectAsState()
    var span by remember { mutableStateOf(first) }
    /** A day in the bars, counted back from today. */
    var day by remember(span) { mutableStateOf<Int?>(null) }
    var app by remember(span) { mutableStateOf<String?>(null) }
    val seen by Attention.watched.collectAsState()
    if (seen) LaunchedEffect(Unit) { Usage.watch() }

    val today = LocalDate.now().toEpochDay()
    PageFrame("Data usage", "Counted while this Mac's traffic goes through a connection", actions = {
        Choice(Span.entries.map { it to it.title }, span) { span = it }
        if (history.days.isNotEmpty()) IconAction(TnIcons.Trash, "Clear history") {
            actions.confirm("Clear data usage?", "What each app used so far is deleted from this Mac.", "Clear") { Usage.clear() }
        }
    }) {
        if (span == Span.LIVE) {
            Live(speeds, counting, history, today)
            return@PageFrame
        }
        Total(history, today, span.days, day, app, onDay = { day = if (day == it) null else it }) { app = null }
        val shown = history.apps(if (day == null) span.days else 1, today - (day ?: 0))
        if (shown.isEmpty()) Note("Nothing was counted " + if (span.days == 1 || day != null) "on this day" else "in these days")
        else {
            val most = shown[0].second.total.coerceAtLeast(1)
            Panel(padding = PaddingValues(6.dp)) {
                Column {
                    shown.take(MAX_APPS).forEach { (name, used) ->
                        key(name) { AppUse(name, used, part = used.total.toFloat() / most, on = name == app) { app = if (app == name) null else name } }
                    }
                }
            }
        }
    }
}

@Composable
private fun Live(speeds: List<Pair<String, Used>>, counting: Boolean, history: UsageHistory, today: Long) {
    Panel {
        if (counting) Numbers(speeds.fold(Used()) { sum, (_, s) -> sum + s }, "/s")
        else Note("Connect to see which apps use the internet")
    }
    if (counting && speeds.isEmpty()) Note("No app uses the internet now")
    if (speeds.isNotEmpty()) Panel(padding = PaddingValues(6.dp)) {
        Column { speeds.forEach { (name, speed) -> key(name) { AppUse(name, speed, "/s") } } }
    }
    val active = speeds.mapTo(HashSet()) { it.first }
    val before = history.last.toList().filter { it.first !in active }.sortedByDescending { it.second }.take(MAX_BEFORE)
    if (before.isEmpty()) return
    Caption("Before that")
    val now = System.currentTimeMillis()
    Panel(padding = PaddingValues(6.dp)) {
        Column { before.forEach { (name, at) -> key(name) { AppUse(name, history.days[today]?.get(name) ?: Used(), note = ago(now - at)) } } }
    }
}

/** What all apps or one [app] used, in all [days] or on the [picked] one, over a bar for each day. */
@Composable
private fun Total(history: UsageHistory, today: Long, days: Int, picked: Int?, app: String?, onDay: (Int) -> Unit, onAllApps: () -> Unit) {
    val daily = history.daily(days, today, app)
    fun date(back: Int) = if (back == 0) "Today" else LocalDate.ofEpochDay(today - back).format(dayFormat)
    Panel {
        Row(Modifier.height(30.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { Note(listOfNotNull(app?.let(AppMeter::name) ?: "All apps", picked?.let(::date)).joinToString(" · "), lines = 1) }
            if (app != null) Action("All apps", onClick = onAllApps)
        }
        Numbers(if (picked != null) daily[days - 1 - picked] else daily.fold(Used(), Used::plus))
        if (days > 1) {
            DayBars(
                daily.map { it.total }, picked?.let { days - 1 - it }, accent, 90.dp,
                describe = { "${date(days - 1 - it)}: ${formatBytes(daily[it].total)}" },
            ) { onDay(days - 1 - it) }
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
            Text(formatBytes(bytes) + per, fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.Medium)
            Note(label)
        }
    }
}

/** One app. [part] is its share of the app that used the most, and [note] is said instead of up and down. */
@Composable
private fun AppUse(app: String, used: Used, per: String = "", part: Float? = null, on: Boolean = false, note: String? = null, onClick: (() -> Unit)? = null) {
    AppRow(on, onClick) {
        AppIcon(app)
        Text(AppMeter.name(app), Modifier.weight(1f), fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (part != null) Box(Modifier.width(120.dp).height(4.dp).background(inset, CircleShape)) {
            Box(Modifier.fillMaxWidth(part.coerceIn(0.01f, 1f)).height(4.dp).background(accent, CircleShape))
        }
        if (note == null) {
            Box(Modifier.width(96.dp), Alignment.CenterEnd) { Note("↓ ${formatBytes(used.down)}$per", lines = 1) }
            Box(Modifier.width(96.dp), Alignment.CenterEnd) { Note("↑ ${formatBytes(used.up)}$per", lines = 1) }
            Box(Modifier.width(88.dp), Alignment.CenterEnd) { Text(formatBytes(used.total) + per, fontSize = 12.5.sp, fontWeight = FontWeight.Medium, maxLines = 1) }
        } else Note(note + if (used.total > 0) " · ${formatBytes(used.total)} today" else "", lines = 1)
    }
}

@Composable
private fun AppRow(on: Boolean, onClick: (() -> Unit)?, content: @Composable RowScope.() -> Unit) {
    val touch = remember { MutableInteractionSource() }
    val over by touch.collectIsHoveredAsState()
    Row(
        Modifier.fillMaxWidth().height(38.dp).clip(RoundedCornerShape(8.dp))
            .background(if (on) accent.copy(alpha = 0.13f) else if (over && onClick != null) inset else Color.Transparent)
            .then(if (onClick != null) Modifier.clickable(touch, null, onClick = onClick) else Modifier).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), content = content,
    )
}

private fun ago(ms: Long): String = (ms / 60_000).let { min ->
    when {
        min < 1 -> "just now"
        min < 60 -> "$min min ago"
        min < 48 * 60 -> "${min / 60} h ago"
        else -> "${min / (24 * 60)} days ago"
    }
}
