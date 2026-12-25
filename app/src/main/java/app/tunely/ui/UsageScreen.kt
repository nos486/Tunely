package app.tunely.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.tunely.data.Usage
import app.tunely.data.UsageHistory
import app.tunely.data.Used
import app.tunely.ssh.formatBytes
import app.tunely.vpn.AppMeter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** The choices at the top; the first is "now". */
private val SPANS = listOf("Live" to 1, "Today" to 1, "7 days" to 7, "30 days" to 30)
private const val MAX_BEFORE = 30

private val dayFormat = DateTimeFormatter.ofPattern("EEE, d MMM", Locale.US)
private val names = ConcurrentHashMap<String, String>()

/** Slow the first time: not on the main thread. */
private fun nameOf(ctx: Context, app: String): String = names.getOrPut(app) {
    when (app) {
        AppMeter.SYSTEM -> "Android system"
        AppMeter.UNKNOWN -> "Unknown app"
        // No longer installed: only its package is known.
        else -> runCatching { ctx.packageManager.run { getApplicationLabel(getApplicationInfo(app, 0)).toString() } }.getOrDefault(app)
    }
}

/** Which apps use the internet now, and how much each one used before. */
@Composable
fun UsageScreen(onBack: () -> Unit) {
    val history by Usage.history.collectAsState()
    val speeds by Usage.speeds.collectAsState()
    val counting by Usage.counting.collectAsState()
    var span by rememberSaveable { mutableIntStateOf(0) }
    /** A day in the bars, counted back from today. */
    var day by remember(span) { mutableStateOf<Int?>(null) }
    var app by remember(span) { mutableStateOf<String?>(null) }
    var clearing by remember { mutableStateOf(false) }

    // Only while this is on the screen, so it costs nothing the rest of the time.
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner) { owner.repeatOnLifecycle(Lifecycle.State.STARTED) { Usage.watch() } }

    val today = LocalDate.now().toEpochDay()
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            BackTopBar("Data usage", onBack) {
                if (history.days.isNotEmpty()) IconAction(TnIcons.Trash, "Clear history", { clearing = true })
            }
        },
    ) { pad ->
        LazyColumn(
            contentPadding = PaddingValues(
                start = Ds.screen, end = Ds.screen,
                top = pad.calculateTopPadding() + 4.dp,
                bottom = pad.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(Ds.gapM),
        ) {
            if (!AppMeter.supported) {
                item { Note("Seeing what each app uses needs Android 10 or newer.") }
                return@LazyColumn
            }
            item { Segmented(SPANS.map { it.first }, span, { span = it }) }
            if (span == 0) live(speeds, counting, history, today)
            else {
                val days = SPANS[span].second
                val shown = history.apps(if (day == null) days else 1, today - (day ?: 0))
                item {
                    Total(history, today, days, day, app, onDay = { day = if (day == it) null else it }) { app = null }
                }
                if (shown.isEmpty()) item { Hint("Nothing was counted " + if (days == 1 || day != null) "on this day" else "in these days") }
                val most = shown.firstOrNull()?.second?.total ?: 0
                items(shown, key = { it.first }) { (name, used) ->
                    AppUse(name, used, part = used.total.toFloat() / most.coerceAtLeast(1), on = name == app) { app = if (app == name) null else name }
                }
            }
            item { Hint("Counted while the VPN is on. Apps that you keep out of the VPN are not in it.", Modifier.padding(top = 6.dp)) }
        }
    }

    if (clearing) AlertDialog(
        onDismissRequest = { clearing = false },
        properties = SafeDialog,
        title = { Text("Clear data usage?") },
        text = { Text("What each app used so far is deleted from this phone.") },
        confirmButton = {
            GhostButton(onClick = {
                Usage.clear()
                clearing = false
            }) { Text("Clear", color = StatusColors.Bad) }
        },
        dismissButton = { GhostButton(onClick = { clearing = false }) { Text("Cancel") } },
    )
}

private fun LazyListScope.live(speeds: List<Pair<String, Used>>, counting: Boolean, history: UsageHistory, today: Long) {
    val all = speeds.fold(Used()) { sum, (_, s) -> sum + s }
    item {
        Panel {
            if (counting) Numbers(all, "/s") else Text("Connect the VPN to see which apps use the internet", fontSize = Ds.textBody)
        }
    }
    if (counting && speeds.isEmpty()) item { Hint("No app uses the internet now") }
    items(speeds, key = { it.first }) { (name, speed) -> AppUse(name, speed, "/s", Modifier.animateItem()) }

    val now = System.currentTimeMillis()
    val active = speeds.mapTo(HashSet()) { it.first }
    val before = history.last.toList().filter { it.first !in active }.sortedByDescending { it.second }.take(MAX_BEFORE)
    if (before.isNotEmpty()) item(key = "before") { Caption("Before that", Modifier.padding(start = 4.dp, top = 6.dp)) }
    items(before, key = { it.first }) { (name, at) ->
        AppUse(name, history.days[today]?.get(name) ?: Used(), modifier = Modifier.animateItem(), note = formatAgo(at, now))
    }
}

/** What all apps or one [app] used, in all [days] or on the [picked] one, over a bar for each day. */
@Composable
private fun Total(history: UsageHistory, today: Long, days: Int, picked: Int?, app: String?, onDay: (Int) -> Unit, onAllApps: () -> Unit) {
    val daily = history.daily(days, today, app)
    fun date(back: Int) = if (back == 0) "Today" else LocalDate.ofEpochDay(today - back).format(dayFormat)
    Panel(spacing = 10.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                listOfNotNull(app?.let { appName(it) } ?: "All apps", picked?.let(::date)).joinToString(" · "),
                Modifier.weight(1f), fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (app != null) GhostButton(onClick = onAllApps) { Text("All apps") }
        }
        Numbers(if (picked != null) daily[days - 1 - picked] else daily.fold(Used(), Used::plus))
        if (days > 1) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            DayBars(
                daily.map { it.total }, picked?.let { days - 1 - it }, MaterialTheme.colorScheme.primary, 72.dp,
                describe = { "${date(days - 1 - it)}: ${formatBytes(daily[it].total)}" },
            ) { onDay(days - 1 - it) }
            Row {
                Text(date(days - 1), Modifier.weight(1f), fontSize = Ds.textTag, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Today", fontSize = Ds.textTag, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun Numbers(used: Used, per: String = "") {
    Row {
        for ((label, bytes) in listOf("↓ Download" to used.down, "↑ Upload" to used.up)) Column(Modifier.weight(1f)) {
            Text(formatBytes(bytes) + per, fontSize = 17.sp, fontWeight = FontWeight.Light, fontFamily = Mono)
            Text(label, fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** One app. [part] is its share of the app that used the most, and [note] is said instead of up and down. */
@Composable
private fun AppUse(app: String, used: Used, per: String = "", modifier: Modifier = Modifier, part: Float? = null, on: Boolean = false, note: String? = null, onClick: (() -> Unit)? = null) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Panel(modifier, color = if (on) Fill.active else Fill.panel, onClick = onClick, padding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AppIcon(app, 32.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(appName(app), Modifier.weight(1f), fontWeight = FontWeight.Medium, fontSize = Ds.textName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (note == null) Text(formatBytes(used.total) + per, fontFamily = Mono, fontSize = Ds.textBody)
                }
                Text(
                    if (note == null) "↓ ${formatBytes(used.down)}$per   ↑ ${formatBytes(used.up)}$per"
                    else note + if (used.total > 0) " · ${formatBytes(used.total)} today" else "",
                    fontSize = Ds.textMeta, color = muted, maxLines = 1,
                )
                if (part != null) Box(Modifier.padding(top = 3.dp).fillMaxWidth().height(3.dp).background(Fill.inset, CircleShape)) {
                    Box(Modifier.fillMaxWidth(part.coerceIn(0.01f, 1f)).height(3.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
                }
            }
        }
    }
}

@Composable
private fun appName(app: String): String {
    val ctx = LocalContext.current
    val name by produceState(names[app].orEmpty(), app) { value = withContext(Dispatchers.IO) { nameOf(ctx, app) } }
    return name
}

@Composable
private fun Hint(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier.padding(horizontal = 4.dp), fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant)
