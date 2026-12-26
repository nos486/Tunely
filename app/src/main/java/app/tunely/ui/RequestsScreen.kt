@file:OptIn(ExperimentalMaterial3Api::class)

package app.tunely.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import app.tunely.data.AppRoutes
import app.tunely.data.Filter
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.data.Vault
import app.tunely.ssh.formatBytes
import app.tunely.vpn.AppRouter
import app.tunely.vpn.Destination
import app.tunely.vpn.DnsResolver
import app.tunely.vpn.Dump
import app.tunely.vpn.Request
import app.tunely.vpn.RequestCount
import app.tunely.vpn.Requests
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val PCAP = "application/vnd.tcpdump.pcap"

/** What the page shows, as it was a moment ago. */
private class Seen(val app: String?, val list: List<Request>, val places: List<Destination>, val today: RequestCount, val week: RequestCount, val dump: Dump?, val packets: Int, val bytes: Long)

private fun look(ctx: Context, app: String?): Seen {
    val list = Requests.list(app)
    // To find them by name.
    if (app == null) list.mapTo(HashSet()) { it.app }.forEach { nameOf(ctx, it) }
    val dump = Requests.dump
    return Seen(app, list, Requests.destinations(list), Requests.count(1, app), Requests.count(7, app), dump, dump?.packets ?: 0, dump?.bytes ?: 0)
}

private enum class Part(val title: String) { LIST("Requests"), PLACES("Places"), APPS("Apps"), FILTERS("Filters"), FILE("File") }

/** Which requests are shown, by what became of them. */
private enum class Show(val title: String, val fits: (Request) -> Boolean) {
    ALL("All", { true }), BLOCKED("Blocked", { it.blocked }), OPEN("Open", { it.state == Requests.State.OPEN }),
    FAILED("Failed", { it.state == Requests.State.FAILED }), TCP("TCP", { it.tcp }), UDP("UDP", { !it.tcp }),
}

/** The page about one app: where it connects to, as it happens, and what of it is blocked. With null, about every app that is looked at. */
@Composable
fun RequestsScreen(app: String?, onBack: () -> Unit, onApp: (String) -> Unit, onPick: () -> Unit) = Scaffold(
    containerColor = MaterialTheme.colorScheme.background,
    topBar = { BackTopBar(if (app == null) "Live" else appName(app), onBack) },
) { pad ->
    RequestsList(app, onApp, onPick, padding = PaddingValues(start = Ds.screen, end = Ds.screen, top = pad.calculateTopPadding() + 4.dp, bottom = pad.calculateBottomPadding() + 24.dp))
}

/** What that page shows, without its bar: also a part of the Firewall tab, for all apps. */
@Composable
fun RequestsList(app: String?, onApp: (String) -> Unit, onPick: () -> Unit, modifier: Modifier = Modifier, padding: PaddingValues = PaddingValues(start = Ds.screen, end = Ds.screen, top = 4.dp, bottom = 24.dp)) {
    val ctx = LocalContext.current
    val vault by Store.vault.collectAsState()
    var paused by rememberSaveable { mutableStateOf(false) }
    // Read each second while this page is open. Nobody has to tell it of every single connection.
    val seen by produceState<Seen?>(null, app, paused) {
        while (!paused || value == null) {
            value = withContext(Dispatchers.IO) { look(ctx, app) }
            delay(1_000)
        }
    }
    val parts = Part.entries.filter { it != Part.APPS || app == null }
    var part by rememberSaveable { mutableStateOf(Part.LIST) }
    var show by rememberSaveable { mutableStateOf(Show.ALL) }
    /** Only what goes this way, as a filter's target has it. */
    var way by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    /** A place that is being made a filter of. */
    var making by remember { mutableStateOf<String?>(null) }
    /** What was tapped: one request, or the last one to a place. */
    var opened by remember { mutableStateOf<Pair<Request, List<String>>?>(null) }

    LazyColumn(modifier.imePadding(), contentPadding = padding) {
        if (!AppRouter.supported) {
            item { Note("Seeing the requests of apps needs Android 10 or newer.") }
            return@LazyColumn
        }
        item(key = "watch") {
            Column(verticalArrangement = Arrangement.spacedBy(Ds.gapM)) {
                if (app == null) WatchAll(vault, onPick) else WatchOne(app, vault)
                if (vault.looks) FirewallHint(vault)
            }
        }
        item(key = "numbers") { Numbers(seen, Modifier.padding(top = Ds.gapM)) { if (app == null) Requests.clear() } }
        item(key = "parts") { Segmented(parts.map { it.title }, parts.indexOf(part).coerceAtLeast(0), { part = parts[it] }, Modifier.padding(top = Ds.gapL)) }

        val now = seen ?: return@LazyColumn
        val q = query.trim()
        when (part.takeIf { it in parts } ?: Part.LIST) {
            Part.APPS -> {
                val apps = now.list.groupBy { it.app }.toList()
                if (apps.isEmpty()) nothing(vault, app)
                rows(apps, { it.first }) { (a, all), shape -> AppRequests(a, all, shape) { onApp(a) } }
            }
            Part.PLACES -> {
                item(key = "search") { Box(Modifier.padding(top = Ds.gapM)) { SearchField(query, "Search sites, addresses and ports") { query = it } } }
                filterFor(q) { making = it }
                val places = now.places.filter { d -> q.isEmpty() || d.port.toString() == q || (d.ips + d.host).any { it.contains(q, ignoreCase = true) } }
                if (places.isEmpty()) nothing(vault, app, now.list.isNotEmpty())
                rows(places, { "${it.host} ${it.port}" }) { d, shape ->
                    Place(d, shape) { now.list.firstOrNull { it.host == d.host && it.port == d.port }?.let { opened = it to d.ips } }
                }
            }
            Part.LIST -> {
                val ways = now.list.mapNotNull { it.way }.distinct()
                item(key = "search") {
                    Column(Modifier.padding(top = Ds.gapM), verticalArrangement = Arrangement.spacedBy(Ds.gapM)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box(Modifier.weight(1f)) { SearchField(query, if (app == null) "Search apps, sites, ports" else "Search sites, addresses, ports") { query = it } }
                            TonalButton(onClick = { paused = !paused }) { Text(if (paused) "Go on" else "Pause") }
                        }
                        Pills { Show.entries.forEach { Pill(it.title, show == it) { show = it } } }
                        if (ways.size > 1 || way != null) Pills {
                            Pill("Every way", way == null) { way = null }
                            (ways + listOfNotNull(way)).distinct().forEach { w -> Pill(wayName(w, vault), way == w) { way = w } }
                        }
                    }
                }
                filterFor(q) { making = it }
                val list = now.list.filter { r ->
                    show.fits(r) && (way == null || r.way == way) && (q.isEmpty() || r.port.toString() == q ||
                        listOfNotNull(r.name, r.ip, r.says, r.protocol, appNameNow(r.app).takeIf { app == null }).any { it.contains(q, ignoreCase = true) })
                }
                if (list.isEmpty()) nothing(vault, app, now.list.isNotEmpty())
                rows(list, { it.id }) { r, shape -> OneRequest(r, app == null, vault, shape) { opened = r to listOfNotNull(r.ip) } }
                if (now.list.size >= Requests.KEEP) item(key = "more") { Muted("Only the last ${Requests.KEEP} are kept.", Modifier.padding(start = 4.dp, top = 10.dp)) }
            }
            Part.FILTERS -> item(key = "filters") {
                Column(Modifier.padding(top = Ds.gapM), verticalArrangement = Arrangement.spacedBy(Ds.gapM)) {
                    FilterList(app)
                    Muted("A filter wins over all other rules. An app's own filters win over those for all apps, and then the narrower one wins. They are also under Rules.", Modifier.padding(start = 4.dp))
                }
            }
            Part.FILE -> item(key = "dump") {
                if (app == null || vault.records(app)) DumpPanel(app, seen, Modifier.padding(top = Ds.gapM))
                else Muted("Turn on \"Check this app\" to save its traffic to a file.", Modifier.padding(start = 4.dp, top = 14.dp))
            }
        }
        item(key = "hint") {
            Column(Modifier.padding(start = 4.dp, end = 4.dp, top = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Muted("Most apps encrypt what they send, so you see where it goes, when and how much, but not what it says. Only plain HTTP can be read.")
                Muted("The list is kept in memory only and is gone when Tunely ends. Only the number of requests on each day is saved.")
            }
        }
    }
    opened?.let { (r, ips) -> RequestSheet(r, ips, app ?: r.app) { opened = null } }
    making?.let { FilterSheet(app?.takeUnless(::isNoApp) ?: AppRoutes.EVERY, null, it) { making = null } }
}

@Composable
private fun Pills(content: @Composable RowScope.() -> Unit) = Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), content = content)

/** Offers to make a filter of what was typed into the search, if it can be one. */
private fun LazyListScope.filterFor(text: String, onMake: (String) -> Unit) {
    // A word may be a part of a name, and is no site yet.
    if (Filter.parse(text) == null || '.' !in text && ':' !in text) return
    item(key = "make") { TonalButton(onClick = { onMake(text) }, modifier = Modifier.fillMaxWidth().padding(top = Ds.gapM)) { Text("Make a filter for $text", maxLines = 1, overflow = TextOverflow.Ellipsis) } }
}

/** Which way a request went, in a word or two. */
private fun wayName(way: String, vault: Vault): String = if (way == SiteRules.VPN) "VPN" else targetName(way, vault)

@Composable
private fun WatchAll(vault: Vault, onPick: () -> Unit) {
    Panel {
        ListRow(
            "Show all requests live",
            if (vault.watchAll) "Every request of every app passes through Tunely and is listed below. That takes more battery."
            else "Every request of every app, as it happens, with the VPN and without it. Takes more battery while it is on.",
            trailing = { Toggle(vault.watchAll, Store::setWatchAll, Modifier.semantics { contentDescription = "Show all requests live" }) },
        )
        if (vault.watchAll) ListRow(
            "Also apps that go direct", "They keep using your own internet, but some of them, such as bank apps, may notice a VPN.",
            trailing = { Toggle(vault.watchDirect, Store::setWatchDirect, Modifier.semantics { contentDescription = "Also apps that go direct" }) },
        )
        else {
            TonalButton(onClick = onPick) { Text("Check one app") }
            if (vault.watched.isNotEmpty()) AppIconStack(vault.watched.toList(), max = 8, size = 28.dp)
        }
    }
}

@Composable
private fun WatchOne(app: String, vault: Vault) {
    if (isNoApp(app)) return Note("Parts of Android share this one, and traffic whose app Android doesn't tell. It is only seen while all apps are recorded.", Tone.Neutral)
    if (app in AppRoutes.ALWAYS_OUTSIDE) return Note("Android Auto can't reach the car from inside a VPN, so its requests can't be seen.", Tone.Neutral)
    val filters = app in vault.appRoutes.filters
    Panel {
        ListRow(
            "Check this app",
            when {
                app !in vault.watched && vault.records(app) -> if (vault.watchAll) "It is recorded with all other apps" else "It is recorded, because there are filters"
                vault.wayOfApp(app) == AppRoutes.DIRECT -> "It passes through Tunely meanwhile, but still uses your own internet. It may notice a VPN."
                else -> "Shows where it connects to. Takes some battery while it is on."
            },
            trailing = { Toggle(app in vault.watched, { Store.setWatched(app, it) }, Modifier.semantics { contentDescription = "Check this app" }) },
        )
        if (vault.wayOfApp(app) == AppRoutes.BLOCK) Muted("It has no internet: you blocked it. What it tries is shown here." + if (filters) " Its filters wait until you unblock it." else "")
    }
}

@Composable
private fun Numbers(seen: Seen?, modifier: Modifier, onClear: () -> Unit) {
    val today = seen?.today ?: RequestCount()
    val week = seen?.week ?: RequestCount()
    fun n(n: Long) = "%,d".format(Locale.US, n)
    Row(modifier.fillMaxWidth().heightIn(min = Ds.control).padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("${n(today.all)} requests today, ${n(today.blocked)} blocked", fontSize = Ds.textBody, fontWeight = FontWeight.Medium)
            Muted("${n(week.all)} in 7 days, ${n(week.blocked)} blocked")
        }
        if (seen != null && seen.app == null && week.all > 0) IconAction(TnIcons.Trash, "Clear requests", onClear)
    }
}

private fun LazyListScope.nothing(vault: Vault, app: String?, some: Boolean = false) = item(key = "nothing") {
    Muted(
        when {
            some -> "Nothing here fits what you search for."
            if (app == null) !vault.looks else !vault.records(app) -> if (app == null) "Nothing is recorded now. Turn on the switch above, or check one app." else "Turn on \"Check this app\" to see its requests."
            else -> "Nothing yet. Open an app, and its requests appear here."
        },
        Modifier.padding(start = 4.dp, top = 14.dp),
    )
}

/** [rows] as one card. */
private fun <T> LazyListScope.rows(rows: List<T>, id: (T) -> Any, row: @Composable (T, Modifier) -> Unit) {
    if (rows.isEmpty()) return
    item(key = "gap") { Box(Modifier.padding(top = Ds.gapM)) }
    itemsIndexed(rows, key = { _, r -> id(r) }) { i, r -> row(r, Modifier.groupRow(i == 0, i == rows.lastIndex)) }
}

@Composable
private fun RowFrame(modifier: Modifier, label: String, onClick: () -> Unit, content: @Composable RowScope.() -> Unit) = Row(
    modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = label, onClick = onClick).heightIn(min = 52.dp).padding(horizontal = 14.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
) { content() }

@Composable
private fun AppRequests(app: String, all: List<Request>, modifier: Modifier, onClick: () -> Unit) = RowFrame(modifier, "Show its requests", onClick) {
    AppIcon(app, 34.dp)
    Column(Modifier.weight(1f)) {
        Text(appName(app), fontWeight = FontWeight.Medium, fontSize = Ds.textName, maxLines = 1, overflow = TextOverflow.Ellipsis)
        val places = all.distinctBy { it.host }.size
        Muted("${all.size} requests to " + (if (places == 1) "1 place" else "$places places"), lines = 1)
    }
    val blocked = all.count { it.blocked }
    if (blocked > 0) Tag("$blocked blocked", Tone.Bad)
}

@Composable
private fun Place(d: Destination, modifier: Modifier, onClick: () -> Unit) = RowFrame(modifier, "Block or show more", onClick) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(d.host, fontWeight = FontWeight.Medium, fontSize = Ds.textBody, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Muted("${d.protocol} · port ${d.port}" + (d.ips - d.host).let { if (it.isEmpty()) "" else " · ${it.first()}" + if (it.size > 1) " +${it.size - 1}" else "" }, lines = 1)
        Muted("${if (d.requests == 1) "1 request" else "${d.requests} requests"} · ↓ ${formatBytes(d.down)}  ↑ ${formatBytes(d.up)}", lines = 1)
    }
    if (d.blocked > 0) Tag(if (d.blocked == d.requests) "Blocked" else "${d.blocked} blocked", Tone.Bad)
}

@Composable
private fun OneRequest(r: Request, withApp: Boolean, vault: Vault, modifier: Modifier, onClick: () -> Unit) = RowFrame(modifier, "Block or show more", onClick) {
    if (withApp) AppIcon(r.app, 28.dp)
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(r.host, fontWeight = FontWeight.Medium, fontSize = Ds.textBody, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Muted("${clock(r.time)} · ${r.protocol} ${r.port}" + (r.way?.let { " · " + wayName(it, vault) } ?: ""), lines = 1)
        Muted("↓ ${formatBytes(r.down)}  ↑ ${formatBytes(r.up)}", lines = 1)
        r.says?.let { Muted(it, lines = 1) }
    }
    when (r.state) {
        Requests.State.OPEN -> Tag("Open", Tone.Good)
        Requests.State.BLOCKED -> Tag("Blocked", Tone.Bad)
        Requests.State.FAILED -> Tag("Failed", Tone.Warn)
        Requests.State.DONE -> {}
    }
}

private fun clock(time: Long): String = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(time))

private fun reason(why: Requests.Why): String = when (why) {
    Requests.Why.APP -> "The app has no internet: you blocked it."
    Requests.Why.DENIED -> "One of your filters blocks it."
    Requests.Why.AD -> "The ad blocker knows it as an ad or a tracker."
    Requests.Why.RULE -> "One of your rules for sites blocks it."
    Requests.Why.UNREACHABLE -> "It could not be reached, or the connection it goes through isn't running."
}

/** [name] without what stands before the part that somebody registered: "example.com" for "a.b.example.com". Null if that is all there is. */
internal fun parentOf(name: String): String? {
    val parts = name.split('.')
    // Under a country, "co", "com", "ac" and the like are not anybody's.
    val n = if (parts.size > 2 && parts.last().length == 2 && parts[parts.size - 2].length <= 3) 3 else 2
    return parts.takeLast(n).joinToString(".").takeIf { parts.size > n }
}

/** One request, and what of it can be blocked. [ips] is every address its site was seen at. */
@Composable
private fun RequestSheet(r: Request, ips: List<String>, app: String, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface) {
        RequestSheetContent(r, ips, app)
    }
}

@Composable
internal fun RequestSheetContent(r: Request, ips: List<String>, app: String) {
    val vault by Store.vault.collectAsState()
    var everyone by rememberSaveable { mutableStateOf(isNoApp(app)) }
    val who = if (everyone) AppRoutes.EVERY else app
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = Ds.screen, end = Ds.screen, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(Ds.gapM),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            AppIcon(r.app, 40.dp)
            Column(Modifier.weight(1f)) {
                Text(r.host, fontWeight = FontWeight.SemiBold, fontSize = Ds.textTitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Muted(appName(r.app), lines = 1)
            }
        }
        Panel(spacing = 6.dp) {
            val facts = listOfNotNull(
                "Time" to clock(r.time),
                "Address" to ips.joinToString("\n").ifEmpty { "Only the VPN server knows it" },
                r.way?.let { "Way" to if (it == AppRoutes.DIRECT) "Direct, without a VPN" else targetName(it, vault) },
                "Port" to "${r.port} · ${r.protocol}",
                "Received, sent" to "↓ ${formatBytes(r.down)}  ↑ ${formatBytes(r.up)}",
                r.says?.let { "Asks for" to it },
                "Content" to if (r.says != null) "Not encrypted" else if (r.tls || r.protocol == "QUIC") "Encrypted" else "Unknown protocol",
            )
            facts.forEach { (what, text) ->
                Row {
                    Muted(what, Modifier.weight(0.35f))
                    Text(text, Modifier.weight(0.65f), fontSize = Ds.textMeta, fontFamily = Mono)
                }
            }
        }
        r.why?.let { why ->
            Note(reason(why), if (r.blocked) Tone.Bad else Tone.Warn, action = r.name?.takeIf { why == Requests.Why.AD && it !in vault.ads.allowed }?.let { name ->
                {
                    GhostButton(onClick = {
                        Store.setAds(vault.ads.copy(allowed = vault.ads.allowed + name))
                        DnsResolver.clearCache()
                    }) { Text("Allow") }
                }
            })
        }

        Caption("Make a filter", Modifier.padding(start = 2.dp, top = 6.dp))
        if (!isNoApp(app)) Segmented(listOf("For this app", "For all apps"), if (everyone) 1 else 0, { everyone = it == 1 })
        val choices = listOfNotNull(
            r.name?.let { Filter(it) to "This site, and all under it" },
            r.name?.let(::parentOf)?.let { Filter(it) to "The whole domain, with every site under it" },
        ) + ips.take(MAX_IPS).map { Filter(it) to "This address, whatever site is there" } + (Filter(port = r.port) to "This port, wherever it leads")
        var at by rememberSaveable { mutableIntStateOf(0) }
        val what = choices[at.coerceAtMost(choices.lastIndex)].first
        fun saved(f: Filter) = vault.appRoutes.filters[who]?.firstOrNull { it.sameAs(f) && it.on }
        choices.forEachIndexed { i, (f, text) ->
            Option(f.label, text, i == at, trailing = saved(f)?.let { { FilterTag(it.target, vault) } }) { at = i }
        }
        val target = saved(what)?.target
        FilterTargets(target, vault) { if (it == target) Store.removeFilter(who, what) else Store.putFilter(who, what.copy(target = it)) }
        Muted(
            (if (target == null) "Tap what is to happen. " else "Tap it again to remove the filter. ") +
                if (everyone) "All traffic passes through Tunely while there is a filter for all apps, and that takes more battery. Apps that go direct are left out."
                else "The app passes through Tunely while there is a filter for it, which takes some battery.",
            Modifier.padding(horizontal = 2.dp),
        )
        if (target == AppRoutes.BLOCK) FirewallHint(vault)
    }
}

private const val MAX_IPS = 4

/** Writes the traffic to a file that Wireshark opens. */
@Composable
private fun DumpPanel(app: String?, seen: Seen?, modifier: Modifier) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    /** The finished file. */
    var done by remember { mutableStateOf<Dump?>(null) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(PCAP)) { to ->
        val from = done?.file
        if (to != null && from != null) scope.launch {
            val ok = withContext(Dispatchers.IO) { copy(ctx, from, to) }
            Toast.makeText(ctx, if (ok) "Saved" else "The file could not be saved", Toast.LENGTH_SHORT).show()
        }
    }
    // One at a time, so another page may have started it.
    val running = seen?.dump
    Panel(modifier) {
        ListRow(
            "Save traffic to a file",
            when {
                running == null -> "A pcap file with everything " + (if (app == null) "the recorded apps send and get" else "it sends and gets") + ", for Wireshark. It can hold private data."
                running.app != app -> "Being written for " + (running.app?.let { appName(it) } ?: "all recorded apps") + " · ${formatBytes(seen.bytes)}"
                running.stopped != null -> "Stopped: ${running.stopped} · ${formatBytes(seen.bytes)}"
                else -> "Writing · ${seen.packets} packets · ${formatBytes(seen.bytes)}"
            },
            trailing = {
                if (running == null) TonalButton(onClick = {
                    done = null
                    scope.launch(Dispatchers.IO) {
                        runCatching { Requests.startDump(newDump(ctx, app), app) }.onFailure {
                            withContext(Dispatchers.Main) { Toast.makeText(ctx, "The file could not be written", Toast.LENGTH_SHORT).show() }
                        }
                    }
                }) { Text("Start") }
                else DangerButton(onClick = { scope.launch { done = withContext(Dispatchers.IO) { Requests.stopDump() } } }) { Text("Stop") }
            },
        )
        done?.takeIf { running == null || running === it }?.let { d ->
            Muted("${d.file.name} · ${d.packets} packets · ${formatBytes(d.bytes)}")
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TonalButton(onClick = { save.launch(d.file.name) }) { Text("Save") }
                TonalButton(onClick = { share(ctx, d.file) }) { Text("Share") }
            }
        }
    }
}

/** Where the next one is written. The last one goes: it was saved or shared by now, or is not wanted. */
private fun newDump(ctx: Context, app: String?): File {
    val dir = File(ctx.cacheDir, "dumps").apply { mkdirs() }
    dir.listFiles()?.forEach { it.delete() }
    val name = app?.substringAfterLast('.')?.filter { it.isLetterOrDigit() }?.ifEmpty { null } ?: "apps"
    return File(dir, "tunely-$name-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.pcap")
}

private fun copy(ctx: Context, from: File, to: Uri): Boolean = runCatching {
    ctx.contentResolver.openOutputStream(to)!!.use { out -> from.inputStream().use { it.copyTo(out) } }
}.isSuccess

private fun share(ctx: Context, file: File) {
    val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.updates", file)
    val send = Intent(Intent.ACTION_SEND).setType(PCAP).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    SystemChecks.tryStart(ctx, Intent.createChooser(send, "Share the traffic file"))
}

/** Choose the app to look at. It is recorded from the tap on. */
@Composable
fun PickRequestsScreen(onBack: () -> Unit, onPick: (String) -> Unit) {
    val ctx = LocalContext.current
    var query by rememberSaveable { mutableStateOf("") }
    val apps by produceState<List<AppInfo>?>(null) { value = withContext(Dispatchers.IO) { InstalledApps.list(ctx) } }
    val shown = apps.orEmpty().filter { query.isBlank() || it.label.contains(query.trim(), ignoreCase = true) }
    Scaffold(containerColor = MaterialTheme.colorScheme.background, topBar = { BackTopBar("Check one app", onBack) }) { pad ->
        Column(Modifier.padding(top = pad.calculateTopPadding()).imePadding()) {
            Box(Modifier.padding(horizontal = Ds.screen, vertical = 4.dp)) { SearchField(query, "Search apps") { query = it } }
            if (apps == null) Box(Modifier.fillMaxWidth().padding(top = 40.dp), contentAlignment = Alignment.Center) { Spinner() }
            LazyColumn(contentPadding = PaddingValues(start = Ds.screen, end = Ds.screen, bottom = pad.calculateBottomPadding() + 24.dp)) {
                rows(shown, { it.pkg }) { a, shape ->
                    RowFrame(shape, "Check its requests", {
                        Store.setWatched(a.pkg, true)
                        onPick(a.pkg)
                    }) {
                        AppIcon(a.pkg, 34.dp)
                        Text(a.label, Modifier.weight(1f), fontWeight = FontWeight.Medium, fontSize = Ds.textName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}
