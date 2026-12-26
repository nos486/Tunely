@file:OptIn(ExperimentalMaterial3Api::class)

package app.tunely.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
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
import app.tunely.data.Denial
import app.tunely.data.Store
import app.tunely.data.Vault
import app.tunely.ssh.formatBytes
import app.tunely.vpn.AppRouter
import app.tunely.vpn.Destination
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
private class Seen(val list: List<Request>, val places: List<Destination>, val today: RequestCount, val week: RequestCount, val dump: Dump?, val packets: Int, val bytes: Long)

private fun look(app: String?): Seen {
    val list = Requests.list(app)
    val dump = Requests.dump
    return Seen(list, Requests.destinations(list), Requests.count(1, app), Requests.count(7, app), dump, dump?.packets ?: 0, dump?.bytes ?: 0)
}

private enum class Part(val title: String) { APPS("Apps"), PLACES("Places"), LIST("Requests"), BLOCKED("Blocked") }

/** Where [app] connects to, or with null every app that is looked at, as it happens; and what of it is blocked. */
@Composable
fun RequestsScreen(app: String?, onBack: () -> Unit, onApp: (String) -> Unit, onPick: () -> Unit) {
    val vault by Store.vault.collectAsState()
    // Read each second while this page is open. Nobody has to tell it of every single connection.
    val seen by produceState<Seen?>(null, app) {
        while (true) {
            value = withContext(Dispatchers.IO) { look(app) }
            delay(1_000)
        }
    }
    val parts = Part.entries.filter { it != Part.APPS || app == null }
    var part by rememberSaveable { mutableIntStateOf(0) }
    var onlyBlocked by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    /** What was tapped: one request, or the last one to a place. */
    var opened by remember { mutableStateOf<Pair<Request, List<String>>?>(null) }
    val title = if (app == null) "Requests" else appName(app)

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            BackTopBar(title, onBack) { if (app == null && seen?.week?.all != 0L) IconAction(TnIcons.Trash, "Clear requests", { Requests.clear() }) }
        },
    ) { pad ->
        LazyColumn(
            Modifier.imePadding(),
            contentPadding = PaddingValues(start = Ds.screen, end = Ds.screen, top = pad.calculateTopPadding() + 4.dp, bottom = pad.calculateBottomPadding() + 24.dp),
        ) {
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
            item(key = "numbers") { Numbers(seen, Modifier.padding(top = Ds.gapXl)) }
            if (app == null || vault.records(app)) item(key = "dump") { DumpPanel(app, seen, Modifier.padding(top = Ds.gapXl)) }
            item(key = "parts") { Segmented(parts.map { it.title }, part, { part = it }, Modifier.padding(top = Ds.gapXl)) }

            val now = seen ?: return@LazyColumn
            fun fits(r: Request) = (!onlyBlocked || r.blocked) && (query.isBlank() || listOfNotNull(r.name, r.ip, r.says).any { it.contains(query.trim(), ignoreCase = true) })
            when (parts[part.coerceAtMost(parts.lastIndex)]) {
                Part.APPS -> {
                    val apps = now.list.groupBy { it.app }.toList()
                    if (apps.isEmpty()) nothing(vault, app)
                    rows(apps, { it.first }) { (a, all), shape -> AppRequests(a, all, shape) { onApp(a) } }
                }
                Part.PLACES -> {
                    item(key = "search") { Box(Modifier.padding(top = Ds.gapM)) { SearchField(query, "Search sites and addresses") { query = it } } }
                    val places = now.places.filter { d -> query.isBlank() || (d.ips + d.host).any { it.contains(query.trim(), ignoreCase = true) } }
                    if (places.isEmpty()) nothing(vault, app)
                    rows(places, { "${it.host} ${it.port}" }) { d, shape ->
                        Place(d, shape) { now.list.firstOrNull { it.host == d.host && it.port == d.port }?.let { opened = it to d.ips } }
                    }
                }
                Part.LIST -> {
                    item(key = "search") {
                        Column(Modifier.padding(top = Ds.gapM), verticalArrangement = Arrangement.spacedBy(Ds.gapM)) {
                            SearchField(query, "Search sites and addresses") { query = it }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Pill("All", !onlyBlocked) { onlyBlocked = false }
                                Pill("Only blocked", onlyBlocked) { onlyBlocked = true }
                            }
                        }
                    }
                    val list = now.list.filter(::fits)
                    if (list.isEmpty()) nothing(vault, app)
                    rows(list, { it.id }) { r, shape -> OneRequest(r, app == null, shape) { opened = r to listOfNotNull(r.ip) } }
                    if (now.list.size >= Requests.KEEP) item(key = "more") { Muted("Only the last ${Requests.KEEP} are kept.", Modifier.padding(start = 4.dp, top = 10.dp)) }
                }
                Part.BLOCKED -> item(key = "denied") { Denied(app, vault) }
            }
            item(key = "hint") {
                Column(Modifier.padding(start = 4.dp, end = 4.dp, top = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Muted("Most apps encrypt what they send, so you see where it goes, when and how much, but not what it says. Only plain HTTP can be read.")
                    Muted("The list is kept in memory only and is gone when Tunely ends. Only the number of requests on each day is saved.")
                }
            }
        }
    }
    opened?.let { (r, ips) -> RequestSheet(r, ips, app ?: r.app) { opened = null } }
}

@Composable
private fun WatchAll(vault: Vault, onPick: () -> Unit) {
    Panel {
        ListRow(
            "Record all apps", "All traffic passes through Tunely for this, also without a VPN connection, and that takes more battery. Apps that go direct are left out.",
            trailing = { Toggle(vault.watchAll, Store::setWatchAll, Modifier.semantics { contentDescription = "Record all apps" }) },
        )
        TonalButton(onClick = onPick) { Text("Check one app") }
        if (vault.watched.isNotEmpty()) AppIconStack(vault.watched.toList(), max = 8, size = 28.dp)
    }
}

@Composable
private fun WatchOne(app: String, vault: Vault) {
    if (isNoApp(app)) return Note("Parts of Android share this one, and traffic whose app Android doesn't tell. It is only seen while all apps are recorded.", Tone.Neutral)
    if (app in AppRoutes.ALWAYS_OUTSIDE) return Note("Android Auto can't reach the car from inside a VPN, so its requests can't be seen.", Tone.Neutral)
    val denied = app in vault.appRoutes.denied
    Panel {
        ListRow(
            "Check this app",
            when {
                app !in vault.watched && vault.records(app) -> if (vault.watchAll) "It is recorded with all other apps" else "It is recorded, because some destinations are blocked"
                vault.wayOfApp(app) == AppRoutes.DIRECT -> "It passes through Tunely meanwhile, but still uses your own internet. It may notice a VPN."
                else -> "Shows where it connects to. Takes some battery while it is on."
            },
            trailing = { Toggle(app in vault.watched, { Store.setWatched(app, it) }, Modifier.semantics { contentDescription = "Check this app" }) },
        )
        if (vault.wayOfApp(app) == AppRoutes.BLOCK) Muted("It has no internet: you blocked it. What it tries is shown here." + if (denied) " Its list of blocked destinations waits until you unblock it." else "")
    }
}

@Composable
private fun Numbers(seen: Seen?, modifier: Modifier) {
    val today = seen?.today ?: RequestCount()
    val week = seen?.week ?: RequestCount()
    Panel(modifier) {
        Row {
            for ((label, n, sum) in listOf(Triple("Requests today", today.all, week.all), Triple("Blocked today", today.blocked, week.blocked))) Column(Modifier.weight(1f)) {
                Text("%,d".format(Locale.US, n), fontSize = 18.sp, fontWeight = FontWeight.Medium)
                Muted(label)
                Muted("%,d in 7 days".format(Locale.US, sum))
            }
        }
    }
}

private fun LazyListScope.nothing(vault: Vault, app: String?) = item(key = "nothing") {
    Muted(
        when {
            if (app == null) !vault.looks else !vault.records(app) -> if (app == null) "Nothing is recorded now. Check one app, or record all." else "Turn on \"Check this app\" to see its requests."
            else -> "Nothing yet. Open the app, and its requests appear here."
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
private fun OneRequest(r: Request, withApp: Boolean, modifier: Modifier, onClick: () -> Unit) = RowFrame(modifier, "Block or show more", onClick) {
    if (withApp) AppIcon(r.app, 28.dp)
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(r.host, fontWeight = FontWeight.Medium, fontSize = Ds.textBody, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Muted("${clock(r.time)} · ${r.protocol} ${r.port} · ↓ ${formatBytes(r.down)}  ↑ ${formatBytes(r.up)}", lines = 1)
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
    Requests.Why.DENIED -> "You blocked this destination."
    Requests.Why.AD -> "The ad blocker knows it as an ad or a tracker."
    Requests.Why.RULE -> "One of your rules blocks it."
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
        r.why?.let { Note(reason(it), if (r.blocked) Tone.Bad else Tone.Warn) }

        Caption("Block", Modifier.padding(start = 2.dp, top = 6.dp))
        if (!isNoApp(app)) Segmented(listOf("For this app", "For all apps"), if (everyone) 1 else 0, { everyone = it == 1 })
        val choices = listOfNotNull(
            r.name?.let { Denial(it) to "This site, and all under it" },
            r.name?.let(::parentOf)?.let { Denial(it) to "The whole domain, with every site under it" },
        ) + ips.take(MAX_IPS).map { Denial(it) to "This address, whatever site is there" } + (Denial(port = r.port) to "This port, wherever it leads")
        choices.forEach { (d, text) ->
            val on = d in vault.appRoutes.denied[who].orEmpty()
            Option(d.label, text, on) { Store.setDenial(who, d, !on) }
        }
        Muted(
            if (everyone) "All traffic passes through Tunely while something is blocked for all apps, and that takes more battery. Apps that go direct are left out."
            else "The app passes through Tunely while something is blocked for it, which takes some battery.",
            Modifier.padding(horizontal = 2.dp),
        )
        FirewallHint(vault)
    }
}

private const val MAX_IPS = 6

/** The user's own list for [app], or for all apps. */
@Composable
private fun Denied(app: String?, vault: Vault) {
    val who = app ?: AppRoutes.EVERY
    var text by rememberSaveable { mutableStateOf("") }
    val typed = Denial.parse(text)
    fun add() {
        Store.setDenial(who, typed ?: return, true)
        text = ""
    }
    Column(Modifier.padding(top = Ds.gapM), verticalArrangement = Arrangement.spacedBy(Ds.gapM)) {
        if (app == null || !isNoApp(app)) Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Field(
                value = text, onValueChange = { text = it }, modifier = Modifier.weight(1f), singleLine = true,
                placeholder = { Text("example.com, 1.2.3.4 or :25") },
                supportingText = { Text(if (text.isNotBlank() && typed == null) "Not a site, an address or a port" else "A site, an address, a range like 1.2.3.0/24, or a port") },
            )
            PrimaryButton(onClick = ::add, enabled = typed != null) { Text("Block") }
        }
        if (app == null) Muted("What is blocked for all apps. Apps that go direct are left out.", Modifier.padding(start = 4.dp))
        DeniedList(who, vault.appRoutes.denied[who].orEmpty())
        // The other lists that hold as well.
        if (app != null) vault.appRoutes.denied[AppRoutes.EVERY]?.let {
            Caption("For all apps", Modifier.padding(start = 4.dp, top = 6.dp))
            DeniedList(AppRoutes.EVERY, it)
        } else vault.appRoutes.denied.filterKeys { it != AppRoutes.EVERY }.forEach { (a, list) ->
            Caption(appName(a), Modifier.padding(start = 4.dp, top = 6.dp))
            DeniedList(a, list)
        }
    }
}

@Composable
private fun DeniedList(who: String, list: List<Denial>) {
    if (list.isEmpty()) return Muted("Nothing is blocked here. Tap a place or a request to block it, or type it above.", Modifier.padding(start = 4.dp))
    Rows(list.map { d ->
        {
            Row(Modifier.padding(start = 14.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(d.label, Modifier.weight(1f), fontSize = Ds.textBody, fontFamily = Mono, maxLines = 1, overflow = TextOverflow.Ellipsis)
                IconAction(TnIcons.Close, "Allow ${d.label}", { Store.setDenial(who, d, false) })
            }
        }
    })
}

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
