package app.tunely.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.tunely.Attention
import app.tunely.R
import app.tunely.data.AppRoutes
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.data.Used
import app.tunely.service.SpeedMeter
import app.tunely.service.TunnelHub
import app.tunely.service.TunnelService
import app.tunely.ssh.formatBytes
import app.tunely.vpn.AppRouter
import app.tunely.vpn.PhoneUsage
import app.tunely.vpn.UsageAccess
import app.tunely.vpn.VpnBridge
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** How many days back an app counts as one that is used. */
private const val RECENT_DAYS = 7
private const val TOP_APPS = 5

/** The firewall and the VPN with a button each, the ways that traffic takes, and the apps that use the most. */
@Composable
fun HomeScreen(
    list: LazyListState = rememberLazyListState(),
    /** Opens a connection's status page. */
    onDetails: (String) -> Unit,
    /** Opens what can be chosen for an app. */
    onApp: (String) -> Unit,
    /** Opens the list of apps that go one way: a connection's id, or what [AppRoutes] has for it. */
    onPickApps: (String) -> Unit,
    /** The same for the rules that send sites there. */
    onSites: (String) -> Unit,
    onConnections: () -> Unit,
    onApps: () -> Unit,
    onSettings: () -> Unit,
    onLogs: () -> Unit,
    onProfile: (String?) -> Unit,
    onFirewall: () -> Unit,
) {
    val ctx = LocalContext.current
    val vault by Store.vault.collectAsState()
    val statuses by TunnelHub.status.collectAsState()
    val vpn by VpnBridge.state.collectAsState()
    val history = usageHistory()
    val now = rememberNow()
    val run = rememberRun()
    var choosing by remember { mutableStateOf(false) }
    /** Another app's VPN is on. */
    var otherVpn by remember { mutableStateOf(false) }

    val owner = LocalLifecycleOwner.current
    WatchUsage()

    // Not every second, so that the icons don't jump about while somebody looks at them.
    var last by remember { mutableStateOf(history.last) }
    var opened by remember { mutableStateOf(emptyMap<String, Long>()) }
    LaunchedEffect(owner) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // Once is enough: no other app is opened while this one is looked at.
            opened = withContext(Dispatchers.IO) { if (AppRouter.supported) UsageAccess.opened(ctx) else emptyMap() }
            while (true) {
                // The first sums since the page was opened come in now.
                delay(400)
                last = withContext(Dispatchers.IO) {
                    // What can't be opened, like Google's services, works in the background. Nobody used it.
                    PhoneUsage.history().last.filterKeys { ctx.packageManager.getLaunchIntentForPackage(it) != null }
                }
                delay(30_000)
            }
        }
    }

    val state = stateOf(vault, statuses, vpn, now)
    val on = vault.chain.isNotEmpty()
    val top = vault.plan.lastOrNull()?.let { e -> vault.profiles.firstOrNull { it.id == e.id } }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            DsTopBar("Tunely", leading = {
                Icon(painterResource(R.drawable.ic_stat_tunnel), null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 6.dp).size(22.dp))
            }) {
                IconAction(TnIcons.Logs, "Logs", onLogs)
                ProfileButton(onProfile)
            }
        },
    ) { pad ->
        LazyColumn(
            state = list,
            contentPadding = PaddingValues(start = Ds.screen, end = Ds.screen, top = pad.calculateTopPadding() + 2.dp, bottom = pad.calculateBottomPadding() + 20.dp),
            verticalArrangement = Arrangement.spacedBy(Ds.gapXl),
        ) {
            item(key = "hero") {
                Column(verticalArrangement = Arrangement.spacedBy(Ds.gapXl)) {
                    HomeHeader(top, vault, statuses, state, now, onChoose = { choosing = true }, onAdd = onConnections, onFirewall = onFirewall) {
                        if (on) TunnelService.send(ctx, TunnelService.ACTION_STOP_ALL) else run(vault.plan)
                    }
                    FirewallProblem(vault)
                    OtherVpnNote { otherVpn = it }
                    HealthNote(onSettings)
                }
            }
            if (top == null) return@LazyColumn
            item(key = "graph") {
                val seen by Attention.watched.collectAsState()
                val around = speedAround()
                val today = LocalDate.now().toEpochDay()
                val used = remember(history, today) { history.apps(RECENT_DAYS, today).map { it.first }.filterNot(::isNoApp) }
                val lanes = remember(vault, used, last, opened) { lanesOf(vault, used, last, opened, split = AppRouter.supported) }
                Panel(spacing = 12.dp) {
                    Column {
                        Text("Where traffic goes", fontWeight = FontWeight.SemiBold, fontSize = Ds.textName)
                        Muted(
                            when {
                                vault.plan.lastOrNull()?.vpn != true -> "Without a VPN, apps go direct"
                                on -> "Tap a way to change who takes it"
                                otherVpn -> "Now the other VPN decides. Once connected:"
                                vpn.walled -> "Now the firewall decides, and the rest goes direct. Once connected:"
                                else -> "Now everything goes direct. Once connected:"
                            },
                        )
                    }
                    // The connections that reach the internet by themselves, not through another one.
                    val outer = statuses.filterValues { it.proxyPort != 0 }.keys - vault.chain.drop(1).map { it.id }.toSet()
                    fun rate(lane: Lane): Long = if (lane.kind == LaneKind.DIRECT) maxOf(around, Traffic.around(outer)) else Traffic.lately(lane.profile?.id)
                    fun open(lane: Lane) {
                        // What the card shows is what opens: sites when it has only those.
                        val pick = if (lane.apps.isEmpty() && lane.sites.isNotEmpty()) onSites else onPickApps
                        when (lane.kind) {
                            LaneKind.DIRECT -> pick(AppRoutes.DIRECT)
                            // With all others blocked, the choice is who is not.
                            LaneKind.BLOCKED -> if (vault.appRoutes.othersBlocked) onPickApps(SiteRules.VPN) else pick(AppRoutes.BLOCK)
                            LaneKind.OWN -> pick(lane.profile!!.id)
                            LaneKind.VPN -> pick(SiteRules.VPN)
                            // No app can be sent there from here: each one is pointed at it in its own settings.
                            LaneKind.PROXY -> onDetails(lane.profile!!.id)
                        }
                    }
                    RouteGraph(lanes, statuses, on = on && vpn.up, TnIcons.Phone, "This phone", rate = ::rate, moves = seen) { lane, look, place ->
                        LaneCard(lane, look, statuses[lane.profile?.id], vault.exitIps[lane.profile?.id], place) { open(lane) }
                    }
                }
            }
            item(key = "speed") {
                // The whole phone's, like the number in the status bar. A connection's own are on its page.
                val speeds by SpeedMeter.recent.collectAsState()
                val phone by SpeedMeter.reading.collectAsState()
                Row(horizontalArrangement = Arrangement.spacedBy(Ds.gapXl)) {
                    SpeedCard("Download", TnIcons.ArrowDown, speeds.map { it.down }, phone.today.all.down, MaterialTheme.colorScheme.secondary, Modifier.weight(1f))
                    SpeedCard("Upload", TnIcons.ArrowUp, speeds.map { it.up }, phone.today.all.up, Palette.Upload, Modifier.weight(1f))
                }
            }
            item(key = "apps") { TopApps(onApp, onApps) }
        }
    }

    if (choosing) ConnectionSheet("Connect to", { choosing = false }, vault.shownProfiles.filterNot { it.isKeyhan }, chosen = top?.id, onManage = {
        choosing = false
        onConnections()
    }) { p ->
        choosing = false
        // Switches over at once when the phone is connected.
        if (p.id != top?.id) if (on) run(vault.planWith(p.id)) else Store.setPlan(vault.planWith(p.id))
    }
}

/** Says so when Android may stop Tunely in the background. */
@Composable
private fun HealthNote(onSettings: () -> Unit) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        tick++
        onPauseOrDispose { }
    }
    val batteryOk = remember(tick) { SystemChecks.ignoringBattery(ctx) }
    val notifOk = remember(tick) { SystemChecks.notificationsAllowed(ctx) }
    if (!notifOk || !batteryOk) WarningBanner(
        text = if (!notifOk) "Notifications are off. Android needs them to keep tunnels running."
        else "Battery optimization is on. Android may stop tunnels in the background.",
        button = "Fix",
        onClick = onSettings,
    )
}

@Composable
private fun SpeedCard(title: String, icon: ImageVector, speeds: List<Long>, today: Long, color: Color, modifier: Modifier) {
    Panel(modifier, padding = PaddingValues(0.dp), spacing = 0.dp) {
        Row(Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(icon, null, Modifier.size(14.dp), tint = color)
            Muted(title, Modifier.weight(1f), lines = 1)
            Muted("${formatBytes(today)} today", lines = 1)
        }
        Text(
            "${formatBytes(speeds.lastOrNull() ?: 0)}/s",
            Modifier.padding(start = 14.dp, top = 5.dp, bottom = 0.dp), fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium, maxLines = 1,
        )
        Sparkline(speeds, color, Modifier.fillMaxWidth().height(32.dp).padding(top = 4.dp))
    }
}

/** The apps that use the internet now, or if none does, those that used the most today. */
@Composable
private fun TopApps(onApp: (String) -> Unit, onAll: () -> Unit) {
    val vault by Store.vault.collectAsState()
    val history = usageHistory()
    val speeds = usageSpeeds()
    val live = speeds.isNotEmpty()
    val apps: List<Pair<String, Used>> = if (live) speeds else history.apps(1, LocalDate.now().toEpochDay())
    Panel(padding = PaddingValues(0.dp), spacing = 0.dp) {
        Row(Modifier.padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Apps", fontWeight = FontWeight.SemiBold, fontSize = Ds.textName)
                Muted(if (live) "Using the internet now" else "Today")
            }
            GhostButton(onClick = onAll) { Text("All apps") }
        }
        if (apps.isEmpty()) Muted("Shown here once apps use the internet. A tap on one lets you choose its connection.", Modifier.padding(start = 14.dp, end = 14.dp, top = 2.dp, bottom = 14.dp))
        apps.take(TOP_APPS).forEach { (app, used) ->
            Line(Modifier.padding(start = 60.dp))
            AppRow(app, used, vault, per = if (live) "/s" else "") { onApp(app) }
        }
    }
}
