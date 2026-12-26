package app.tunely.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import app.tunely.data.AppRoutes
import app.tunely.data.NetPin
import app.tunely.data.OnNewApp
import app.tunely.data.Store
import app.tunely.vpn.AppRouter
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.unit.sp
import app.tunely.data.RouteProfile
import app.tunely.data.SiteRules
import app.tunely.data.Usage
import app.tunely.data.UsageHistory
import app.tunely.data.Used
import app.tunely.data.Vault
import app.tunely.ssh.formatBytes
import app.tunely.geo.IranianApps
import app.tunely.service.SpeedMeter
import app.tunely.vpn.AppMeter
import app.tunely.vpn.PhoneUsage
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val DIRECT_TITLE = "Direct, without VPN"
private const val BLOCK_TITLE = "Blocked apps"
private const val MAX_BEFORE = 30
private const val PLAY_SERVICES = "com.google.android.gms"

private const val DAYS_LIVE = 0

/** The choices at the top; the first is "now". */
private val SPANS = listOf("Live" to DAYS_LIVE, "Today" to 1, "7 days" to 7, "30 days" to 30)

/** What every app uses, now and before, and which way it goes. A tap on one opens what can be chosen for it. */
@Composable
fun AppsScreen(list: LazyListState = rememberLazyListState(), onApp: (String) -> Unit, onPickApps: (String) -> Unit, onProfile: (String?) -> Unit) {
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
    /** Only the apps that go this way (see [Vault.wayOfApp]). */
    var way by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var clearing by remember { mutableStateOf(false) }
    // Every app with a choice is in it, so that it can be found and changed here.
    val installed by produceState<List<AppInfo>?>(null, vault.appRoutes.apps.keys, vault.appRoutes.pinned.keys) { value = withContext(Dispatchers.IO) { InstalledApps.list(ctx, vault.appRoutes.apps.keys + vault.appRoutes.pinned.keys) } }
    val labels = remember(installed) { installed.orEmpty().associate { it.pkg to it.label } }

    val suggested = vault.directToSuggest(rememberIranian(installed))

    WatchUsage(days = 30)

    val today = LocalDate.now().toEpochDay()
    val now = rememberNow()
    val days = SPANS[span].second
    val live = days == DAYS_LIVE
    val top = vault.plan.lastOrNull()?.id
    fun wayOf(app: String) = vault.wayOfApp(app).let { if (it == top) SiteRules.VPN else it }
    val ways = listOf(SiteRules.VPN, AppRoutes.DIRECT) + (if (AppRoutes.BLOCK in vault.appRoutes.apps.values || vault.appRoutes.othersBlocked) listOf(AppRoutes.BLOCK) else emptyList()) +
        vault.appRoutes.connections.filter { it != top }
    val only = way?.takeIf { it in ways }
    fun fits(app: String) = (only == null || wayOf(app) == only) &&
        (query.isBlank() || (labels[app] ?: app).contains(query.trim(), ignoreCase = true))

    val used = (if (live) speeds else history.apps(if (day == null) days else 1, today - (day ?: 0))).filter { fits(it.first) }
    val first = used.mapTo(HashSet()) { it.first }
    val before = if (!live) emptyList() else history.last.toList().filter { it.first !in first && fits(it.first) }.sortedByDescending { it.second }.take(MAX_BEFORE)
    val listed = first + before.map { it.first }
    val others = installed.orEmpty().filter { it.pkg !in listed && fits(it.pkg) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TabTopBar("Apps", "Tap one to choose its way") {
                ProfileButton(onProfile)
                if (history.days.isNotEmpty()) IconAction(TnIcons.Trash, "Clear history", { clearing = true })
            }
        },
    ) { pad ->
        LazyColumn(
            state = list,
            contentPadding = PaddingValues(start = Ds.screen, end = Ds.screen, top = pad.calculateTopPadding() + 4.dp, bottom = pad.calculateBottomPadding() + 24.dp),
        ) {
            if (!AppMeter.supported) item(key = "old") {
                Note("Seeing what each app uses, and giving one a connection of its own, needs Android 10 or newer. On this phone, apps can only be kept out of the VPN.")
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
            // Not the first item: it arrives after the others, and the list would keep it out of sight above them.
            if (suggested.isNotEmpty()) item(key = "iranian") {
                IranianSuggestion(suggested, Modifier.animateItem().padding(top = Ds.gapXl)) { onPickApps(AppRoutes.DIRECT) }
            }
            item(key = "ways") {
                Column(Modifier.padding(top = Ds.gapXl), verticalArrangement = Arrangement.spacedBy(Ds.gapM)) {
                    SearchField(query, "Search apps") { query = it }
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Pill("All", only == null) { way = null }
                        ways.forEach { w -> Pill(if (w == SiteRules.VPN) "VPN" else targetName(w, vault), only == w) { way = w } }
                    }
                }
            }
            if (AppRouter.supported) item(key = "rest") { Others(vault, Modifier.padding(top = Ds.gapXl)) { onPickApps(SiteRules.VPN) } }

            if (live && (counting || phone.allowed) && used.isEmpty() && only == null && query.isBlank()) item(key = "quiet") { Muted("No app uses the internet now", Modifier.padding(start = 4.dp, top = 14.dp)) }
            if (!live && used.isEmpty() && only == null && query.isBlank()) item(key = "none") {
                Muted("Nothing was counted " + if (days == 1 || day != null) "on this day" else "in these days", Modifier.padding(start = 4.dp, top = 14.dp))
            }
            group(if (live) "Now" else "Most used", used, { it.first }) { (app, u), shape ->
                AppRow(app, u, vault, shape, per = if (live) "/s" else "") { onApp(app) }
            }
            group("Earlier", before, { it.first }) { (app, at), shape ->
                val u = history.days[today]?.get(app) ?: Used()
                AppRow(app, u, vault, shape, note = formatAgo(at, now) + if (u.total > 0) " · ${formatBytes(u.total)} today" else "") { onApp(app) }
            }
            group(if (listed.isEmpty()) "Installed apps" else "Other apps", others, { it.pkg }) { app, shape ->
                AppRow(app.pkg, Used(), vault, shape) { onApp(app.pkg) }
            }
            if (installed == null) item(key = "wait") { Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { Spinner() } }
            else if (listed.isEmpty() && others.isEmpty()) item(key = "nomatch") { Muted("No app fits", Modifier.padding(start = 4.dp, top = 14.dp)) }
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

/** What apps do that nothing was chosen for. */
@Composable
private fun Others(vault: Vault, modifier: Modifier, onChoose: () -> Unit) {
    val ways = listOf(SiteRules.VPN, AppRoutes.DIRECT, AppRoutes.BLOCK)
    val routes = vault.appRoutes
    Panel(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("All other apps", fontWeight = FontWeight.Medium, fontSize = Ds.textName)
                Muted(
                    when {
                        routes.othersBlocked -> "Only apps you choose have internet"
                        routes.onlyListed -> "Only apps you choose use the VPN"
                        routes.othersDirect -> "Choose who uses the VPN. Until then all apps do"
                        else -> "The ones you chose nothing for"
                    },
                )
            }
            if (routes.others != SiteRules.VPN) TonalButton(onClick = onChoose) { Text("Choose") }
        }
        Segmented(listOf("VPN", "Direct", "Blocked"), ways.indexOf(routes.others), { Store.setOthers(ways[it]) })
        if (routes.othersBlocked) FirewallHint(vault)
    }
}

/** The Iranian ones of [apps]; empty until they are known. */
@Composable
private fun rememberIranian(apps: List<AppInfo>?): Set<String> {
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { IranianApps.sync() } }
    val version by IranianApps.version.collectAsState()
    val iranian by produceState(emptySet<String>(), apps, version) {
        value = withContext(Dispatchers.IO) { IranianApps.among(apps.orEmpty().map { it.pkg }) }
    }
    return iranian
}

/** Offers to send [apps] direct. */
@Composable
private fun IranianSuggestion(apps: Set<String>, modifier: Modifier, onChoose: () -> Unit) {
    val one = apps.size == 1
    Panel(modifier, spacing = 10.dp) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(if (one) "1 Iranian app uses the VPN" else "${apps.size} Iranian apps use the VPN", fontWeight = FontWeight.Medium, fontSize = Ds.textName)
            Muted("Many Iranian apps don't work from abroad. Direct, they skip the VPN and use your own internet.")
        }
        AppIconStack(apps.toList(), max = 7, size = 28.dp)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            PrimaryButton(onClick = { Store.answerDirect(apps, yes = true) }) { Text(if (one) "Send direct" else "Send all direct") }
            GhostButton(onClick = onChoose) { Text("Choose") }
            Spacer(Modifier.weight(1f))
            GhostButton(onClick = { Store.answerDirect(apps, yes = false) }) { Text("No") }
        }
    }
}

/** A titled run of [rows] that looks like one card. Nothing when there are none. */
private fun <T> LazyListScope.group(title: String, rows: List<T>, id: (T) -> String, row: @Composable (T, Modifier) -> Unit) {
    if (rows.isEmpty()) return
    item(key = "title $title") { Caption(title, Modifier.padding(start = 4.dp, top = 14.dp, bottom = 6.dp)) }
    itemsIndexed(rows, key = { _, r -> id(r) }) { i, r -> row(r, Modifier.animateItem().groupRow(i == 0, i == rows.lastIndex)) }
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

/**
 * Tick the apps that use [target] (a connection's id, [AppRoutes.DIRECT], [AppRoutes.BLOCK] or
 * [SiteRules.VPN]), or that may only use one network ([targetOf]). What is ticked is saved as the page is left, however that happens. With [make], a new profile is made with these apps instead, by its button only.
 * [onDetails] opens the page of the connection that the apps use, and [onSites] the rules that send sites the same way.
 */
@Composable
fun PickAppsScreen(
    target: String,
    make: RouteProfile? = null,
    onDetails: ((String) -> Unit)? = null,
    onSites: (() -> Unit)? = null,
    onBack: () -> Unit,
) {
    val ctx = LocalContext.current
    val vault by Store.vault.collectAsState()
    val routes = make?.appRoutes ?: vault.appRoutes
    val vpn = target == SiteRules.VPN
    val direct = target == AppRoutes.DIRECT
    val block = target == AppRoutes.BLOCK
    val profile = vault.profiles.firstOrNull { it.id == target }
    val net = netOfTarget(target)
    /** Those that may use nothing but the VPN; see [AppRoutes.vpnOnly]. */
    val only = target == AppRoutes.VPN_ONLY
    if (!direct && !block && !vpn && !only && net == null && profile == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }

    /** The list is of all apps in the VPN, and one that is unticked goes direct. Otherwise it is of the apps sent to [target]. */
    val everyone = vpn && make == null && vault.allUseVpn
    /** What is ticked, or null as long as nothing was changed. */
    var ticks by remember(target) { mutableStateOf<Set<String>?>(null) }
    var query by remember { mutableStateOf("") }
    val apps by produceState<List<AppInfo>?>(null) {
        // The ones already chosen come first, and stay there while ticks change.
        val known = routes.apps.keys + routes.nets.keys + PhoneUsage.history().last.keys.filterNot(::isNoApp) + if (vpn) listOf(PLAY_SERVICES) else emptyList()
        value = withContext(Dispatchers.IO) { InstalledApps.list(ctx, known).filter { net == null && !only || it.pkg !in AppRoutes.ALWAYS_OUTSIDE } }
    }
    val before = remember(target, apps) {
        if (net != null) routes.pinned.filterValues { it == net }.keys
        else if (only) routes.vpnOnly
        else if (vpn && make == null) vault.vpnApps(routes.apps.keys + apps.orEmpty().map { it.pkg })
        else routes.appsOf(target).toSet()
    }
    val chosen = ticks ?: before
    val iranian = if (direct) rememberIranian(apps) else emptySet()
    /** Those that can be ticked in one go: not the ones the user gave another way. */
    val toTick = iranian.filter { it !in chosen && (routes.apps[it] ?: target) == target }
    val shown = apps.orEmpty().filter { query.isBlank() || it.label.contains(query.trim(), ignoreCase = true) }
        .sortedBy { if (it.pkg in before) 0 else if (it.pkg in iranian) 1 else 2 }

    val allowed = direct || everyone || AppRouter.supported

    fun save() {
        val picked = ticks ?: return
        val installed = apps?.map { it.pkg } ?: return
        if (make != null || !allowed) return
        // Not what this page began with: it may have saved before, as the user went to another app and came back.
        val now = Store.vault.value
        val pick = installed.filter { it in picked }
        if (vpn) {
            val inside = now.vpnApps(installed)
            val on = pick - inside
            val off = inside - picked
            if (on.isNotEmpty() || off.isNotEmpty()) Store.setVpnApps(on, off)
        } else if (net != null) {
            if (pick.toSet() != now.appRoutes.pinned.filterValues { it == net }.keys) Store.setNets(net, pick)
        } else if (only) {
            if (pick.toSet() != now.appRoutes.vpnOnly) Store.setVpnOnly(pick)
        } else if (pick.toSet() != now.appRoutes.appsOf(target).toSet() && (profile == null || now.profiles.any { it.id == target })) Store.setApps(target, pick)
        // They were at the top of this list, so the user has decided about them.
        if (iranian.isNotEmpty()) Store.answerDirect(iranian, yes = false)
    }
    val latest by rememberUpdatedState { save() }
    LifecycleStartEffect(target) { onStopOrDispose { latest() } }

    /** Where [app] goes now, when that isn't here, or where it will go. */
    fun other(app: String): String? {
        if (net != null) return routes.pinned[app]?.takeIf { it != net }?.let { if (it == NetPin.WIFI) "Wi-Fi only" else "Mobile data only" }
        // A connection of its own is one it keeps.
        if (only) return when (routes.apps[app]) {
            AppRoutes.BLOCK -> "Blocked"
            AppRoutes.DIRECT -> "Goes direct"
            else -> null
        }
        if (vpn && make == null && app in before) return "Goes direct from now on".takeIf { everyone && app !in chosen }
        val way = if (everyone) vault.wayOfApp(app) else routes.apps[app]
        return when {
            way == null || way == target -> "Goes direct".takeIf { way == null && !direct && app in routes.outside(vault.bypassLan) }
            way == AppRoutes.BLOCK -> "Blocked"
            way == SiteRules.VPN -> "Uses the VPN"
            way == AppRoutes.DIRECT -> "Goes direct"
            else -> "Uses ${targetName(way, vault)}"
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            BackTopBar(if (direct) DIRECT_TITLE else if (block) BLOCK_TITLE else if (only) VPN_ONLY_TITLE else if (net != null) (if (net == NetPin.WIFI) "Wi-Fi only" else "Mobile data only") else if (vpn) (if (routes.othersBlocked) "Apps with internet" else "Apps that use the VPN") else "Apps for ${profile?.displayName}", onBack) {
                if (make == null) PrimaryButton(onClick = onBack) { Text("Done") }
                else PrimaryButton(onClick = {
                    switchProfile { Store.addRoutes(make.copy(appRoutes = routes.assign(target, apps.orEmpty().map { it.pkg }.filter { it in chosen }))) }
                    onBack()
                }, enabled = apps != null && allowed && chosen.isNotEmpty()) { Text("Create") }
            }
        },
    ) { pad ->
        Column(Modifier.padding(top = pad.calculateTopPadding()).imePadding()) {
            Column(
                Modifier.padding(horizontal = Ds.screen, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(Ds.gapM),
            ) {
                if (!allowed) Note((if (block) "Blocking an app" else if (only) "Keeping an app to the VPN" else if (net != null) "Keeping an app to one network" else "Choosing a connection for an app") + " needs Android 10 or newer.")
                val uses = if (vpn) vault.plan.lastOrNull()?.let { e -> vault.profiles.firstOrNull { it.id == e.id } } else profile
                if (onDetails != null && uses != null) Panel(onClick = { onDetails(uses.id) }, padding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
                    ListRow(uses.displayName, "Connection status and settings", leading = { Badge(uses, vault.exitIps[uses.id]) }, trailing = {
                        Icon(TnIcons.ChevronDown, null, Modifier.size(18.dp).rotate(-90f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    })
                }
                val sites = if (net != null || make != null) emptyList() else vault.ownRulesTo(target).map { it.displayName } + vault.rulesTo(target).map { SiteRules.name(it).substringBefore(':') }
                if (onSites != null && sites.isNotEmpty()) LinkRow("Sites that go this way too", sites.joinToString(", "), onSites)
                SearchField(query, "Search apps") { query = it }
                if (toTick.isNotEmpty()) Panel {
                    ListRow(
                        if (toTick.size == 1) "1 Iranian app" else "${toTick.size} Iranian apps",
                        "Many don't work through a VPN abroad",
                        trailing = { TonalButton(onClick = { ticks = chosen + toTick }) { Text("Tick all") } },
                    )
                }
                if ((block || only || net != null) && AppRouter.supported) FirewallHint(vault)
                if (vpn && routes.othersBlocked) Note("All others are blocked. If an app's notifications stay away, tick Google Play services too: it brings them.", Tone.Neutral)
                val count = apps.orEmpty().count { it.pkg in chosen }
                Caption(
                    if (everyone) "Ticked apps use the VPN" + (if (vault.onNewApp == OnNewApp.BLOCK) "" else ", and so do new ones") + ". Untick one to send it direct." + (if (ticks != null) " Saved as you leave this page." else "")
                    else if (count == 0) "Tap the apps that should " + (if (direct) "skip the VPN" else if (block) "have no internet" else if (only) "only use the VPN" else if (net != null) "only use " + (if (net == NetPin.WIFI) "Wi-Fi" else "mobile data") else if (vpn) "use the VPN" else "use this connection")
                    else "$count chosen" + if (ticks != null && make == null) ". Saved as you leave this page." else "",
                    Modifier.padding(start = 4.dp),
                )
            }
            if (apps == null) Box(Modifier.fillMaxWidth().padding(top = 40.dp), contentAlignment = Alignment.Center) { Spinner() }
            LazyColumn(
                contentPadding = PaddingValues(start = Ds.screen, end = Ds.screen, top = 2.dp, bottom = pad.calculateBottomPadding() + 24.dp),
                verticalArrangement = Arrangement.spacedBy(Ds.gapS),
            ) {
                items(shown, key = { it.pkg }) { app ->
                    AppChoice(app, on = app.pkg in chosen, other = other(app.pkg)) {
                        ticks = if (app.pkg in chosen) chosen - app.pkg else chosen + app.pkg
                    }
                }
                if (apps != null && shown.isEmpty()) item {
                    Text(
                        "No app matches \"$query\"",
                        fontSize = Ds.textMeta,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                    )
                }
            }
        }
    }
}

/** A card that leads to another page. */
@Composable
internal fun LinkRow(title: String, text: String, onClick: () -> Unit) = Panel(onClick = onClick, padding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
    ListRow(title, text, trailing = { Icon(TnIcons.ChevronDown, null, Modifier.size(18.dp).rotate(-90f), tint = MaterialTheme.colorScheme.onSurfaceVariant) })
}

/** [other] is what the app does now, when that isn't the connection being edited. */
@Composable
private fun AppChoice(app: AppInfo, on: Boolean, other: String?, onClick: () -> Unit) {
    Panel(
        onClick = onClick,
        color = if (on) Fill.active else Fill.panel,
        padding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AppIcon(app.pkg, 36.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(app.label, fontWeight = FontWeight.Medium, fontSize = Ds.textName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (other != null) Text(
                    if (on) "Until now: ${other.replaceFirstChar { it.lowercase() }}" else other,
                    fontSize = Ds.textMeta,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(10.dp))
            CheckMark(on)
        }
    }
}

/** A connection's own apps, in its settings. */
@Composable
fun ConnectionAppsSection(id: String, onClick: () -> Unit) {
    val vault by Store.vault.collectAsState()
    val apps = vault.appRoutes.appsOf(id)
    Panel(onClick = onClick, spacing = 8.dp) {
        ListRow(
            "Apps",
            if (apps.isEmpty()) "Choose apps that always use this connection while the VPN is on" else "Always use this connection while the VPN is on",
            trailing = {
                Icon(TnIcons.ChevronDown, null, modifier = Modifier.size(18.dp).rotate(-90f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            },
        )
        if (apps.isNotEmpty()) AppIconStack(apps, max = 8, size = 28.dp)
    }
}

/** For the "Delete?" dialogs: what happens to the connection's apps and rules. Empty when it has none. */
fun appsFreedNote(id: String): String {
    val n = Store.vault.value.appRoutes.appsOf(id).size
    val rules = if (id in Store.vault.value.ruleConnections) " Its rules for sites are removed, and lists of your own that use it are switched off." else ""
    return rules + when (n) {
        0 -> ""
        1 -> " The app that uses it does what all other apps do."
        else -> " The $n apps that use it do what all other apps do."
    }
}
