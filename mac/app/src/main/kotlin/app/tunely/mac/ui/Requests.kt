package app.tunely.mac.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.Attention
import app.tunely.data.AppRoutes
import app.tunely.data.Filter
import app.tunely.data.Protocol
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.data.Vault
import app.tunely.mac.AppMeter
import app.tunely.mac.MacApps
import app.tunely.mac.MacHost
import app.tunely.ssh.formatBytes
import app.tunely.ui.TnIcons
import app.tunely.vpn.Destination
import app.tunely.vpn.DnsResolver
import app.tunely.vpn.Dump
import app.tunely.vpn.Request
import app.tunely.vpn.RequestCount
import app.tunely.vpn.Requests
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Desktop
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** What the list shows, as it was a moment ago. */
private class Seen(val list: List<Request>, val places: List<Destination>, val today: RequestCount, val week: RequestCount, val dump: Dump?, val packets: Int, val bytes: Long)

private fun look(app: String?): Seen {
    val list = Requests.list(app)
    val dump = Requests.dump
    return Seen(list, Requests.destinations(list), Requests.count(1, app), Requests.count(7, app), dump, dump?.packets ?: 0, dump?.bytes ?: 0)
}

private enum class Part(val title: String) { LIST("Requests"), PLACES("Places"), APPS("Apps"), FILTERS("Filters"), FILE("File") }

/** Which requests are shown, by what became of them. */
private enum class Show(val title: String, val fits: (Request) -> Boolean) {
    ALL("All", { true }), BLOCKED("Blocked", { it.blocked }), OPEN("Open", { it.state == Requests.State.OPEN }),
    FAILED("Failed", { it.state == Requests.State.FAILED }), TCP("TCP", { it.tcp }), UDP("UDP", { !it.tcp }),
}

/** Whether something can be chosen for [app]: not for programs that nobody knows. */
private fun known(app: String) = app.startsWith("/")

/** Which way a request went, in a word or two. */
private fun wayName(way: String, vault: Vault): String = if (way == SiteRules.VPN) "VPN" else targetName(way, vault)

/** What happens to a filter's traffic, in a word or two. */
private fun filterTarget(target: String, vault: Vault): String = when (target) {
    AppRoutes.BLOCK -> "Block"
    Filter.ALLOW -> "Allow"
    else -> wayName(target, vault)
}

@Composable
private fun filterColor(target: String): Color = when (target) {
    AppRoutes.BLOCK -> Status.Bad
    Filter.ALLOW, AppRoutes.DIRECT -> Status.Good
    else -> accent
}

/** The page about one app: where it connects to, as it happens, and what of it is blocked. */
@Composable
fun RequestsPage(app: String, host: MacHost, actions: Actions) {
    val whole by host.wholeMac.collectAsState()
    PageFrame(AppMeter.name(app), "What it connects to", onBack = actions::back, scroll = false) {
        if (!whole) AppsNeedVpn(actions)
        RequestsList(app, actions)
    }
}

/** What that page shows, without its title: also a part of the firewall's page, for all apps ([app] null). */
@Composable
internal fun RequestsList(app: String?, actions: Actions) {
    val vault by Store.vault.collectAsState()
    val watched by Attention.watched.collectAsState()
    var paused by remember { mutableStateOf(false) }
    // Read each second while this is open. Nobody has to tell it of every single connection.
    val seen by produceState<Seen?>(null, app, paused, watched) {
        while (value == null || !paused && watched) {
            value = withContext(Dispatchers.IO) { look(app) }
            delay(1_000)
        }
    }
    val parts = Part.entries.filter { it != Part.APPS || app == null }
    var part by remember { mutableStateOf(Part.LIST) }
    var show by remember { mutableStateOf(Show.ALL) }
    /** Only what goes this way, as a filter's target has it. */
    var way by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    /** A place that is being made a filter of. */
    var making by remember { mutableStateOf<String?>(null) }
    /** What was clicked: one request, or the last one to a place, with every address that was seen for it. */
    var opened by remember { mutableStateOf<Pair<Request, List<String>>?>(null) }

    val now = seen
    val q = query.trim()
    if (app == null) WatchAll(vault, now, actions) else WatchOne(app, vault, now, actions)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Choice(parts.map { it to it.title }, part) { part = it }
        Box(Modifier.weight(1f))
        if (part != Part.FILTERS && part != Part.FILE) {
            Action(if (paused) "Go on" else "Pause") { paused = !paused }
            if (app == null) IconAction(TnIcons.Trash, "Clear requests") {
                actions.confirm("Clear the requests?", "The list, and how many requests there were on each day, are deleted from this Mac. Filters stay.", "Clear") { Requests.clear() }
            }
        }
    }
    if (part == Part.LIST || part == Part.PLACES) {
        Field("", query, { query = it }, Modifier.fillMaxWidth(), hint = if (app == null && part == Part.LIST) "Search apps, sites, addresses and ports" else "Search sites, addresses and ports", icon = TnIcons.Search)
        // A word may be a part of a name, and is no site yet.
        if (Filter.parse(q) != null && ('.' in q || ':' in q)) Action("Make a filter for $q", icon = TnIcons.Plus) { making = q }
    }
    if (part == Part.LIST) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Show.entries.forEach { Pill(it.title, show == it) { show = it } }
        Box(Modifier.weight(1f))
        MenuOf({
            listOf(MenuChoice("Every way", chosen = way == null) { way = null }) +
                (now?.list.orEmpty().mapNotNull { it.way } + listOfNotNull(way)).distinct().map { w -> MenuChoice(wayName(w, vault), chosen = way == w) { way = w } }
        }) { open -> Action((way?.let { wayName(it, vault) } ?: "Every way") + "  ▾", onClick = open) }
    }

    if (part == Part.FILTERS) Scrolling { FilterList(app, actions) }
    else if (part == Part.FILE) Scrolling { DumpPanel(app, now, vault, actions) }
    else LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 28.dp)) {
        if (now == null) return@LazyColumn
        when (part) {
            Part.APPS -> {
                val apps = now.list.groupBy { it.app }.toList()
                if (apps.isEmpty()) nothing(vault, null)
                group("", apps, { it.first }) { (a, all) -> AppRequests(a, all) { actions.open(Over.Requests(a)) } }
            }
            Part.PLACES -> {
                val places = now.places.filter { d -> q.isEmpty() || d.port.toString() == q || (d.ips + d.host).any { it.contains(q, ignoreCase = true) } }
                if (places.isEmpty()) nothing(vault, app, now.list.isNotEmpty())
                group("", places, { "${it.host} ${it.port}" }) { d ->
                    Place(d) { now.list.firstOrNull { it.host == d.host && it.port == d.port }?.let { opened = it to d.ips } }
                }
            }
            else -> {
                val list = now.list.filter { r ->
                    show.fits(r) && (way == null || r.way == way) && (q.isEmpty() || r.port.toString() == q ||
                        listOfNotNull(r.name, r.ip, r.says, r.protocol, AppMeter.name(r.app).takeIf { app == null }).any { it.contains(q, ignoreCase = true) })
                }
                if (list.isEmpty()) nothing(vault, app, now.list.isNotEmpty())
                group("", list, { it.id }) { r -> OneRequest(r, app == null, vault) { opened = r to listOfNotNull(r.ip) } }
                if (now.list.size >= Requests.KEEP) item(key = "more") { Box(Modifier.padding(top = 10.dp)) { Note("Only the last ${number(Requests.KEEP.toLong())} are kept.") } }
            }
        }
        item(key = "hint") {
            Column(Modifier.padding(top = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Note("Most apps encrypt what they send, so you see where it goes, when and how much, but not what it says. Only plain HTTP can be read. The list is kept in memory only and is gone when Tunely ends.")
            }
        }
    }
    opened?.let { (r, ips) ->
        Sheet(r.host, { opened = null }, { Action("Done", strong = true) { opened = null } }) { RequestSheetContent(r, ips, app ?: r.app, actions) }
    }
    making?.let { FilterSheet(app?.takeIf(::known) ?: AppRoutes.EVERY, null, it, actions) { making = null } }
}

private fun counted(seen: Seen?): String {
    val today = seen?.today ?: RequestCount()
    val week = seen?.week ?: RequestCount()
    return "Requests today: ${number(today.all)}, blocked: ${number(today.blocked)}. In 7 days: ${number(week.all)}, blocked: ${number(week.blocked)}."
}

@Composable
private fun WatchAll(vault: Vault, seen: Seen?, actions: Actions) {
    Panel {
        Toggle(
            "Show all requests live",
            if (vault.looksAtAll) counted(seen) else "Every request of every app, as it happens, with the VPN and without it. Takes more battery while it is on.",
            vault.watchAll,
        ) { actions.save { Store.setWatchAll(it) } }
    }
    if (vault.looks && !vault.on) WallHint(vault, actions)
}

@Composable
private fun WatchOne(app: String, vault: Vault, seen: Seen?, actions: Actions) {
    if (!known(app)) return Note("Programs that Tunely doesn't know yet, or that had ended before it could look which ones they were. They are only seen while all apps are recorded.")
    val blocked = vault.wayOfApp(app) == AppRoutes.BLOCK
    Panel {
        Toggle(
            "Check this app",
            when {
                app !in vault.watched && vault.records(app) -> (if (vault.watchAll) "It is recorded with all other apps. " else "It is recorded, because there are filters. ") + counted(seen)
                app in vault.watched -> counted(seen)
                else -> "Shows where it connects to. Takes some battery while it is on."
            },
            app in vault.watched,
        ) { actions.save { Store.setWatched(app, it) } }
        if (blocked) Note("It has no internet: you blocked it. What it tries is shown here." + if (app in vault.appRoutes.filters) " Its filters wait until you unblock it." else "", Status.Bad)
    }
    if (vault.records(app) && !vault.on) WallHint(vault, actions)
}

private fun LazyListScope.nothing(vault: Vault, app: String?, some: Boolean = false) = item(key = "nothing") {
    Box(Modifier.padding(top = 6.dp)) {
        Note(
            when {
                some -> "Nothing here fits what you search for."
                if (app == null) !vault.looks else !vault.records(app) -> if (app == null) "Nothing is recorded now. Turn on the switch above, or check one app from its own page." else "Turn on \"Check this app\" to see its requests."
                else -> "Nothing yet. Open an app, and its requests appear here."
            },
        )
    }
}

@Composable
private fun RowFrame(label: String, onClick: () -> Unit, content: @Composable RowScope.() -> Unit) {
    val touch = remember { MutableInteractionSource() }
    val over by touch.collectIsHoveredAsState()
    Row(
        Modifier.fillMaxWidth().background(if (over) inset else Color.Transparent).clickable(touch, null, role = Role.Button, onClickLabel = label, onClick = onClick)
            .heightIn(min = 46.dp).padding(horizontal = 14.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp), content = content,
    )
}

/** What passed, each in a column of its own. */
@Composable
private fun Passed(down: Long, up: Long) {
    Box(Modifier.width(78.dp), Alignment.CenterEnd) { Note("↓ ${formatBytes(down)}", lines = 1) }
    Box(Modifier.width(78.dp), Alignment.CenterEnd) { Note("↑ ${formatBytes(up)}", lines = 1) }
}

@Composable
private fun AppRequests(app: String, all: List<Request>, onClick: () -> Unit) = RowFrame("Show its requests", onClick) {
    AppIcon(app)
    Column(Modifier.weight(1f)) {
        Text(AppMeter.name(app), fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        val places = all.distinctBy { it.host }.size
        Note("${if (all.size == 1) "1 request" else "${number(all.size.toLong())} requests"} to " + if (places == 1) "1 place" else "$places places", lines = 1)
    }
    Passed(all.sumOf { it.down }, all.sumOf { it.up })
    val blocked = all.count { it.blocked }
    Box(Modifier.width(84.dp), Alignment.CenterEnd) { if (blocked > 0) Tag("$blocked blocked", Status.Bad) }
}

@Composable
private fun Place(d: Destination, onClick: () -> Unit) = RowFrame("Make a filter or show more", onClick) {
    Column(Modifier.weight(1f)) {
        Text(d.host, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        val ips = d.ips - d.host
        Note(
            "${d.protocol} ${d.port} · ${if (d.requests == 1) "1 request" else "${d.requests} requests"}" +
                if (ips.isEmpty()) "" else " · ${ips.first()}" + if (ips.size > 1) " +${ips.size - 1}" else "",
            lines = 1,
        )
    }
    Passed(d.down, d.up)
    Box(Modifier.width(84.dp), Alignment.CenterEnd) { if (d.blocked > 0) Tag(if (d.blocked == d.requests) "Blocked" else "${d.blocked} blocked", Status.Bad) }
}

@Composable
private fun OneRequest(r: Request, withApp: Boolean, vault: Vault, onClick: () -> Unit) = RowFrame("Make a filter or show more", onClick) {
    if (withApp) AppIcon(r.app)
    Column(Modifier.weight(1f)) {
        Text(r.host, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Note(listOfNotNull(clock(r.time), AppMeter.name(r.app).takeIf { withApp }, "${r.protocol} ${r.port}", r.way?.let { wayName(it, vault) }, r.says).joinToString(" · "), lines = 1)
    }
    Passed(r.down, r.up)
    Box(Modifier.width(62.dp), Alignment.CenterEnd) {
        when (r.state) {
            Requests.State.OPEN -> Tag("Open", Status.Good)
            Requests.State.BLOCKED -> Tag("Blocked", Status.Bad)
            Requests.State.FAILED -> Tag("Failed", Status.Warn)
            Requests.State.DONE -> {}
        }
    }
}

private val clockFormat = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

private fun clock(time: Long): String = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).format(clockFormat)

private fun reason(why: Requests.Why): String = when (why) {
    Requests.Why.APP -> "The app has no internet: you blocked it."
    Requests.Why.DENIED -> "One of your filters blocks it."
    Requests.Why.AD -> "The ad blocker knows it as an ad or a tracker."
    Requests.Why.RULE -> "One of your rules for sites blocks it."
    Requests.Why.UNREACHABLE -> "It could not be reached, or the connection it goes through isn't running."
}

/** [name] without what stands before the part that somebody registered: "example.com" for "a.b.example.com". Null if that is all there is. */
private fun parentOf(name: String): String? {
    val parts = name.split('.')
    // Under a country, "co", "com", "ac" and the like are not anybody's.
    val n = if (parts.size > 2 && parts.last().length == 2 && parts[parts.size - 2].length <= 3) 3 else 2
    return parts.takeLast(n).joinToString(".").takeIf { parts.size > n }
}

private const val MAX_IPS = 4

/** One request, and what of it can be filtered. [ips] is every address its site was seen at. */
@Composable
internal fun RequestSheetContent(r: Request, ips: List<String>, app: String, actions: Actions) {
    val vault by Store.vault.collectAsState()
    var everyone by remember { mutableStateOf(!known(app)) }
    val who = if (everyone) AppRoutes.EVERY else app
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        AppIcon(r.app, 32.dp)
        Text(AppMeter.name(r.app), fontWeight = FontWeight.Medium)
    }
    Panel {
        val facts = listOfNotNull(
            "Time" to clock(r.time),
            "Address" to ips.joinToString("\n").ifEmpty { "Only the VPN server knows it" },
            r.way?.let { "Way" to if (it == AppRoutes.DIRECT) "Direct, without a VPN" else targetName(it, vault) },
            "Port" to "${r.port} · ${r.protocol}",
            "Received, sent" to "↓ ${formatBytes(r.down)}  ↑ ${formatBytes(r.up)}",
            r.says?.let { "Asks for" to it },
            "Content" to if (r.says != null) "Not encrypted" else if (r.tls || r.protocol == "QUIC") "Encrypted" else "Unknown protocol",
        )
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            facts.forEach { (what, text) ->
                Row {
                    Box(Modifier.width(120.dp)) { Note(what) }
                    Text(text, Modifier.weight(1f), fontSize = 12.sp, lineHeight = 16.5.sp, fontFamily = Mono)
                }
            }
        }
    }
    r.why?.let { why ->
        val allows = r.name?.takeIf { why == Requests.Why.AD && it !in vault.ads.allowed }
        Banner(reason(why), if (r.blocked) Status.Bad else Status.Warn, action = allows?.let { name ->
            {
                Action("Allow") {
                    actions.save { Store.setAds(vault.ads.copy(allowed = vault.ads.allowed + name)) }
                    DnsResolver.clearCache()
                }
            }
        })
    }

    Caption("Make a filter")
    if (known(app)) Choice(listOf(false to "For this app", true to "For all apps"), everyone) { everyone = it }
    val choices = listOfNotNull(
        r.name?.let { Filter(it) to "This site, and all under it" },
        r.name?.let(::parentOf)?.let { Filter(it) to "The whole domain, with every site under it" },
    ) + ips.take(MAX_IPS).map { Filter(it) to "This address, whatever site is there" } + (Filter(port = r.port) to "This port, wherever it leads")
    var at by remember { mutableIntStateOf(0) }
    val what = choices[at.coerceAtMost(choices.lastIndex)].first
    fun saved(f: Filter) = vault.appRoutes.filters[who]?.firstOrNull { it.sameAs(f) && it.on }
    choices.forEachIndexed { i, (f, text) ->
        Option(f.label, text + (saved(f)?.let { ". Now: ${filterTarget(it.target, vault)}" } ?: ""), i == at) { at = i }
    }
    val target = saved(what)?.target
    FilterTargets(target, vault) { t -> actions.save { if (t == target) Store.removeFilter(who, what) else Store.putFilter(who, what.copy(target = t)) } }
    Note(
        (if (target == null) "Click what is to happen. " else "Click it again to remove the filter. ") +
            if (everyone) "A filter for all apps needs all traffic to pass through Tunely, and that takes more battery." else "Only this app passes through Tunely for that.",
    )
    if (target != null && !vault.on) WallHint(vault, actions)
}

// ---- Filters ----

private fun whatItDoes(target: String, vault: Vault): String = when (target) {
    AppRoutes.BLOCK -> "Nothing gets there, with the VPN and without it."
    Filter.ALLOW -> "Goes its usual way: an exception from a wider filter that blocks it."
    AppRoutes.DIRECT -> "Uses this Mac's own internet while the VPN is on."
    SiteRules.VPN -> "Goes through the VPN connection while the VPN is on, also from an app that goes direct."
    else -> "Goes through ${targetName(target, vault)} while the VPN is on. If that is down, it is blocked rather than sent another way."
}

/** Everything that can happen to a filter's traffic, with a line about what is [chosen]. */
@Composable
private fun FilterTargets(chosen: String?, vault: Vault, onPick: (String) -> Unit) {
    val connections = targets(vault, own = true)
    val own = connections.firstOrNull { it.id == chosen }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(AppRoutes.BLOCK, Filter.ALLOW, AppRoutes.DIRECT, SiteRules.VPN).forEach { t -> Pill(filterTarget(t, vault), t == chosen) { onPick(t) } }
        if (connections.isNotEmpty()) MenuOf({ connections.map { p -> MenuChoice(p.displayName, p.address, chosen = p.id == chosen) { onPick(p.id) } } }) { open ->
            Pill((own?.displayName ?: "One connection") + "  ▾", own != null, open)
        }
    }
    if (chosen != null) Note(whatItDoes(chosen, vault))
}

/** The user's filters: those of [app] and the ones that hold for it, or with null all there are. Each can be changed here. */
@Composable
internal fun FilterList(app: String?, actions: Actions) {
    val vault by Store.vault.collectAsState()
    /** The one that is being changed, and whose it is. With a null filter, a new one. */
    var opened by remember { mutableStateOf<Pair<String, Filter?>?>(null) }
    val all = vault.appRoutes.filters
    val shown = listOfNotNull(app?.takeIf(::known)?.let { it to all[it].orEmpty() }, AppRoutes.EVERY to all[AppRoutes.EVERY].orEmpty()) +
        if (app == null) all.filterKeys { it != AppRoutes.EVERY }.toList() else emptyList()
    val rows = shown.flatMap { (who, list) -> list.map { who to it } }
    if (rows.isEmpty()) Note("No filters yet. Click a request to make one, or type in a site, an address or a port.")
    else Rows(*rows.map { (who, f) ->
        @Composable {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (who == AppRoutes.EVERY) WayIcon(TnIcons.Apps, muted, 26.dp) else AppIcon(who)
                Column(Modifier.weight(1f)) {
                    Text(f.label, fontFamily = Mono, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Note(if (who == AppRoutes.EVERY) "All apps" else MacApps.name(who), lines = 1)
                }
                Tag(filterTarget(f.target, vault), if (f.on) filterColor(f.target) else muted)
                IconAction(TnIcons.Edit, "Edit") { opened = who to f }
                Switch(f.on) { on -> actions.save { Store.putFilter(who, f.copy(on = on)) } }
            }
        }
    }.toTypedArray())
    Row { Action("Add a filter", icon = TnIcons.Plus) { opened = (app?.takeIf(::known) ?: AppRoutes.EVERY) to null } }
    Note("A filter wins over all other rules. An app's own filters win over those for all apps, and then the narrower one wins.")
    opened?.let { (who, f) -> FilterSheet(who, f, "", actions) { opened = null } }
}

/** Makes a filter for [who], an app or [AppRoutes.EVERY], or changes the [saved] one. [place] is typed in already. */
@Composable
internal fun FilterSheet(who: String, saved: Filter?, place: String, actions: Actions, onClose: () -> Unit) {
    val draft = remember { FilterDraft(who, saved, place) }
    val filter = draft.filter
    val whose = draft.whose
    Sheet(if (saved == null) "New filter" else "Change the filter", onClose, {
        if (saved != null) Action("Delete", color = Status.Bad) {
            actions.save { Store.removeFilter(who, saved) }
            onClose()
        }
        Action("Cancel", onClick = onClose)
        Action("Save", strong = true, enabled = filter != null && whose != null) {
            if (filter == null || whose == null) return@Action
            actions.save {
                if (saved != null) Store.removeFilter(who, saved)
                Store.putFilter(whose, filter)
            }
            onClose()
        }
    }) { FilterForm(draft, actions) }
}

/** A filter as it is being typed. */
internal class FilterDraft(who: String, saved: Filter?, place: String) {
    var everyone by mutableStateOf(who == AppRoutes.EVERY)
    /** Null while an app is still to be picked. */
    var app by mutableStateOf(who.takeIf { it != AppRoutes.EVERY })
    var text by mutableStateOf(saved?.let { if (it.site.isEmpty()) if (it.port > 0) ":${it.port}" else "*" else it.copy(protocol = Protocol.ANY).label } ?: place)
    var protocol by mutableStateOf(saved?.protocol ?: Protocol.ANY)
    var target by mutableStateOf(saved?.target ?: AppRoutes.BLOCK)
    private val on = saved?.on ?: true
    val filter: Filter? get() = Filter.parse(text)?.copy(protocol = protocol, target = target, on = on)
    val whose: String? get() = if (everyone) AppRoutes.EVERY else app
}

private const val MAX_FOUND = 6

@Composable
internal fun FilterForm(d: FilterDraft, actions: Actions) {
    val vault by Store.vault.collectAsState()
    Field("Site, address or port", d.text, { d.text = it }, Modifier.fillMaxWidth(), hint = "example.com, 1.2.3.4 or :25", mono = true)
    if (d.text.isNotBlank() && d.filter == null) Note("Not a site, an address or a port", Status.Bad)
    else Note("Also a range like 1.2.3.0/24, a port with it like example.com:443, or * for everything")
    Choice(Protocol.entries.zip(listOf("TCP and UDP", "Only TCP", "Only UDP")), d.protocol) { d.protocol = it }

    Caption("What happens to it")
    FilterTargets(d.target, vault) { d.target = it }

    Caption("For")
    Choice(listOf(true to "All apps", false to "One app"), d.everyone) { d.everyone = it }
    val app = d.app
    if (d.everyone) Note("All traffic passes through Tunely for this, and that takes more battery.")
    else if (app != null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        AppIcon(app)
        Text(AppMeter.name(app), Modifier.weight(1f), fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Action("Change") { d.app = null }
    } else {
        var search by remember { mutableStateOf("") }
        val found = rememberApps(remember { vault.appRoutes.apps.keys + vault.appRoutes.filters.keys }).orEmpty().filter { MacApps.name(it).contains(search.trim(), ignoreCase = true) }
        Field("", search, { search = it }, Modifier.fillMaxWidth(), hint = "Search apps", icon = TnIcons.Search)
        found.take(MAX_FOUND).forEach { a -> Option(MacApps.name(a), "", false, { AppIcon(a) }) { d.app = a } }
        if (found.size > MAX_FOUND) Note("${found.size - MAX_FOUND} more. Type a part of the name.")
    }
    if (!vault.on) WallHint(vault, actions)
}

// ---- The traffic as a file ----

private val fileFormat = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)

/** Writes the traffic to a file that Wireshark opens. */
@Composable
private fun DumpPanel(app: String?, seen: Seen?, vault: Vault, actions: Actions) {
    val scope = rememberCoroutineScope()
    /** The finished file. */
    var done by remember { mutableStateOf<Dump?>(null) }
    // One at a time, so another page may have started it.
    val running = seen?.dump
    Panel {
        Setting(
            "Save traffic to a file",
            when {
                running == null -> "A pcap file with everything " + (if (app == null) "the recorded apps send and get" else "it sends and gets") + ", for Wireshark. It can hold private data."
                running.app != app -> "Being written for " + (running.app?.let(AppMeter::name) ?: "all recorded apps") + " · ${formatBytes(seen.bytes)}"
                running.stopped != null -> "Stopped: ${running.stopped} · ${formatBytes(seen.bytes)}"
                else -> "Writing · ${number(seen.packets.toLong())} packets · ${formatBytes(seen.bytes)}"
            },
        ) {
            if (running != null) Action("Stop", color = Status.Bad) { scope.launch { done = withContext(Dispatchers.IO) { Requests.stopDump() } } }
            else Action("Start…", enabled = if (app == null) vault.looks else vault.records(app)) {
                val name = app?.let(AppMeter::name)?.filter { it.isLetterOrDigit() }?.ifEmpty { null } ?: "apps"
                val to = pickFile("Save the traffic", "tunely-$name-${LocalDateTime.now().format(fileFormat)}.pcap") ?: return@Action
                done = null
                scope.launch {
                    val problem = withContext(Dispatchers.IO) { runCatching { Requests.startDump(to, app) }.exceptionOrNull() }
                    if (problem != null) actions.say("The file could not be written: ${problem.message}")
                }
            }
        }
        done?.takeIf { running == null || running === it }?.let { d ->
            Line()
            Setting(d.file.name, "${number(d.packets.toLong())} packets · ${formatBytes(d.bytes)}") {
                Action("Show in Finder") { runCatching { Desktop.getDesktop().browseFileDirectory(d.file) } }
            }
        }
    }
    if (if (app == null) !vault.looks else !vault.records(app)) Note(if (app == null) "Turn on \"Show all requests live\" first." else "Turn on \"Check this app\" first.")
}
