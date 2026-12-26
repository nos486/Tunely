package app.tunely.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import app.tunely.data.Store
import app.tunely.data.Usage
import app.tunely.data.UsageHistory
import app.tunely.data.Used
import app.tunely.geo.AdBlock
import app.tunely.geo.AdCount
import app.tunely.service.SpeedMeter
import app.tunely.ssh.formatBytes
import app.tunely.vpn.AppMeter
import app.tunely.vpn.PhoneUsage
import app.tunely.vpn.RequestCount
import app.tunely.vpn.Requests
import java.time.LocalDate
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val MAX_BEFORE = 30
private const val DAYS_LIVE = 0

/** The choices at the top; the first is "now". */
private val SPANS = listOf("Live" to DAYS_LIVE, "Today" to 1, "7 days" to 7, "30 days" to 30)

/** What every app uses, now and before, what was blocked, and the way to the logs. A tap on an app opens what can be chosen for it. */
@Composable
fun ReportsScreen(list: LazyListState = rememberLazyListState(), onApp: (String) -> Unit, onLogs: () -> Unit) {
    val ctx = LocalContext.current
    val vault by Store.vault.collectAsState()
    val history = usageHistory()
    val speeds = usageSpeeds()
    val phone by PhoneUsage.state.collectAsState()
    val phoneSpeed by SpeedMeter.reading.collectAsState()
    val scope = rememberCoroutineScope()
    val counting by Usage.counting.collectAsState()
    var span by rememberSaveable { mutableIntStateOf(0) }
    /** A day in the bars, counted back from today. */
    var day by remember(span) { mutableStateOf<Int?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var clearing by remember { mutableStateOf(false) }
    val installed by rememberApps(vault)
    val labels = remember(installed) { installed.orEmpty().associate { it.pkg to it.label } }

    WatchUsage(days = 30)

    val today = LocalDate.now().toEpochDay()
    val now = rememberNow()
    val days = SPANS[span].second
    val live = days == DAYS_LIVE
    fun fits(app: String) = query.isBlank() || (labels[app] ?: app).contains(query.trim(), ignoreCase = true)

    val used = (if (live) speeds else history.apps(if (day == null) days else 1, today - (day ?: 0))).filter { fits(it.first) }
    val first = used.mapTo(HashSet()) { it.first }
    val before = if (!live) emptyList() else history.last.toList().filter { it.first !in first && fits(it.first) }.sortedByDescending { it.second }.take(MAX_BEFORE)
    val blocked = rememberBlocked(if (live) 1 else days)

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TabTopBar("Reports", "What the phone and each app use") {
                if (history.days.isNotEmpty()) IconAction(TnIcons.Trash, "Clear history", { clearing = true })
            }
        },
    ) { pad ->
        LazyColumn(
            state = list,
            contentPadding = PaddingValues(start = Ds.screen, end = Ds.screen, top = pad.calculateTopPadding() + 4.dp, bottom = pad.calculateBottomPadding() + 24.dp),
        ) {
            if (!AppMeter.supported) item(key = "old") {
                Note("Seeing what each app uses needs Android 10 or newer.")
            } else {
                item(key = "span") { Segmented(SPANS.map { it.first }, span, { span = it }) }
                item(key = "total") {
                    Box(Modifier.padding(top = Ds.gapM)) {
                        if (!live) Total(history, today, days, day) { day = if (day == it) null else it }
                        // The whole phone's, like the number in the status bar.
                        else Panel { Numbers(phoneSpeed.speed, "/s") }
                    }
                }
                if (!phone.allowed) item(key = "access") { CountAllNote(Modifier.padding(top = Ds.gapM)) }
            }
            if (day == null && (blocked.any || vault.ads.on || vault.looks)) item(key = "blocked") { BlockedPanel(blocked, if (days <= 1) "today" else "in $days days", Modifier.padding(top = Ds.gapXl)) }
            item(key = "logs") { Box(Modifier.padding(top = Ds.gapXl)) { LinkRow("Logs", "What each connection did, and why it failed", onLogs) } }
            item(key = "search") { Box(Modifier.padding(top = Ds.gapXl)) { SearchField(query, "Search apps") { query = it } } }

            if (live && (counting || phone.allowed) && used.isEmpty() && query.isBlank()) item(key = "quiet") { Muted("No app uses the internet now", Modifier.padding(start = 4.dp, top = 14.dp)) }
            if (!live && used.isEmpty() && query.isBlank()) item(key = "none") {
                Muted("Nothing was counted " + if (days == 1 || day != null) "on this day" else "in these days", Modifier.padding(start = 4.dp, top = 14.dp))
            }
            appGroup(if (live) "Now" else "Most used", used, { it.first }) { (app, u), shape ->
                AppRow(app, u, vault, shape, per = if (live) "/s" else "") { onApp(app) }
            }
            appGroup("Earlier", before, { it.first }) { (app, at), shape ->
                val u = history.days[today]?.get(app) ?: Used()
                AppRow(app, u, vault, shape, note = formatAgo(at, now) + if (u.total > 0) " · ${formatBytes(u.total)} today" else "") { onApp(app) }
            }
            if (query.isNotBlank() && used.isEmpty() && before.isEmpty()) item(key = "nomatch") { Muted("No app fits", Modifier.padding(start = 4.dp, top = 14.dp)) }
            if (AppMeter.supported) item(key = "hint") {
                Muted(
                    if (phone.allowed) "Counted with the VPN and without. The speed of direct apps is new every 15 seconds: Android tells it no more often."
                    else "Counted while the VPN is on, without what goes around it.",
                    Modifier.padding(start = 4.dp, end = 4.dp, top = 14.dp),
                )
            }
        }
    }

    if (clearing) AlertDialog(
        onDismissRequest = { clearing = false },
        properties = SafeDialog,
        title = { Text("Clear data usage?") },
        text = { Text("What each app used so far is no longer shown in Tunely.") },
        confirmButton = {
            GhostButton(onClick = {
                scope.launch { PhoneUsage.clear(ctx) }
                clearing = false
            }) { Text("Clear", color = StatusColors.Bad) }
        },
        dismissButton = { GhostButton(onClick = { clearing = false }) { Text("Cancel") } },
    )
}

/** What the firewall saw and stopped. [requests] counts only the apps that are recorded, [ads] the names that were looked up. */
internal class BlockedCounts(val requests: RequestCount = RequestCount(), val ads: AdCount = AdCount(), val names: List<Pair<String, Long>> = emptyList()) {
    val any: Boolean get() = requests.all > 0 || ads.asked > 0
}

/** The counts of the last [days], read again each second while the page is looked at. */
@Composable
internal fun rememberBlocked(days: Int): BlockedCounts {
    val owner = LocalLifecycleOwner.current
    val counts by produceState(BlockedCounts(), days, owner) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = withContext(Dispatchers.IO) {
                    val ads = AdBlock.history()
                    BlockedCounts(Requests.count(days, null), ads.last(days, LocalDate.now().toEpochDay()), ads.top(3))
                }
                delay(1_000)
            }
        }
    }
    return counts
}

@Composable
private fun BlockedPanel(counts: BlockedCounts, span: String, modifier: Modifier) {
    Panel(modifier, spacing = 10.dp) {
        Column {
            Text("Firewall", fontWeight = FontWeight.SemiBold, fontSize = Ds.textName)
            Muted("What it saw and stopped $span")
        }
        Row {
            for ((label, n) in listOf("Requests" to counts.requests.all, "Blocked" to counts.requests.blocked, "Ads blocked" to counts.ads.blocked)) Column(Modifier.weight(1f)) {
                Text("%,d".format(Locale.US, n), fontSize = 18.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                Muted(label)
            }
        }
        if (counts.names.isNotEmpty()) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Muted("Blocked most, of all days")
            counts.names.forEach { (name, n) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(name, Modifier.weight(1f), fontFamily = Mono, fontSize = Ds.textMeta, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Muted("%,d".format(Locale.US, n))
                }
            }
        }
        Muted("Requests are counted only for apps that you check under Firewall, Live.")
    }
}

/** What all apps used, in all [days] or on the [picked] one, over a bar for each day. */
@Composable
private fun Total(history: UsageHistory, today: Long, days: Int, picked: Int?, onDay: (Int) -> Unit) {
    val daily = history.daily(days, today)
    fun date(back: Int) = if (back == 0) "Today" else LocalDate.ofEpochDay(today - back).format(dayFormat)
    Panel(spacing = 10.dp) {
        if (picked != null) Muted(date(picked))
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
            Text(formatBytes(bytes) + per, fontSize = 18.sp, fontWeight = FontWeight.Medium)
            Muted(label)
        }
    }
}
