package app.tunely.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.tunely.Attention
import app.tunely.R
import app.tunely.data.AppRoutes
import app.tunely.data.Profile
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.data.Used
import app.tunely.data.Vault
import app.tunely.service.IpChecks
import app.tunely.service.Phase
import app.tunely.service.SpeedMeter
import app.tunely.service.TunnelHub
import app.tunely.service.TunnelService
import app.tunely.service.TunnelStatus
import app.tunely.ssh.formatBytes
import app.tunely.vpn.AppRouter
import app.tunely.vpn.PhoneUsage
import app.tunely.vpn.UsageAccess
import app.tunely.vpn.VpnBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.LocalDate

/** How many days back an app counts as one that is used. */
private const val RECENT_DAYS = 7
private const val TOP_APPS = 5

/** Tunely's own switch, the phone's connection with one button, the ways that traffic takes, and the apps that use the most. */
@Composable
fun HomeScreen(
    list: LazyListState = rememberLazyListState(),
    /** Opens a connection's status page. */
    onDetails: (String) -> Unit,
    /** Opens what can be chosen for an app. */
    onApp: (String) -> Unit,
    /** Opens the list of apps that go one way: a connection's id, or what [AppRoutes] has for it. */
    onPickApps: (String) -> Unit,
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
                    PowerCard(vault, onFirewall)
                    OtherVpnNote { otherVpn = it }
                    HealthNote(onSettings)
                    Hero(top, vault, statuses, state, now, onChoose = { choosing = true }, onAdd = onConnections) {
                        if (on) TunnelService.send(ctx, TunnelService.ACTION_STOP_ALL) else run(vault.plan)
                    }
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
                        val others = if (AppRouter.supported) vault.appRoutes.others else SiteRules.VPN
                        when (lane.kind) {
                            LaneKind.DIRECT -> onPickApps(AppRoutes.DIRECT)
                            // With all others blocked, the choice is who is not.
                            LaneKind.BLOCKED -> onPickApps(if (others == AppRoutes.BLOCK) SiteRules.VPN else AppRoutes.BLOCK)
                            LaneKind.OWN -> onPickApps(lane.profile!!.id)
                            LaneKind.VPN -> if (others == SiteRules.VPN) onDetails(lane.profile!!.id) else onPickApps(SiteRules.VPN)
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

/** The big button, what it is about, and the way there. */
@Composable
private fun Hero(
    p: Profile?,
    vault: Vault,
    statuses: Map<String, TunnelStatus>,
    state: StateView,
    now: Long,
    onChoose: () -> Unit,
    onAdd: () -> Unit,
    onPower: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(18.dp)
    val glow by animateColorAsState(if (state.mood == Mood.OFF) cs.primary.copy(alpha = 0.05f) else state.color.copy(alpha = 0.16f), tween(600), label = "glow")
    val on = vault.chain.isNotEmpty()
    Column(
        Modifier.fillMaxWidth().clip(shape).background(cs.surface).background(Brush.radialGradient(listOf(glow, Color.Transparent), radius = 900f))
            .border(1.dp, hairline, shape).padding(horizontal = 14.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        if (p == null) {
            Icon(TnIcons.Servers, null, Modifier.padding(top = 18.dp).size(44.dp), tint = cs.primary)
            Text("Add your first connection", Modifier.padding(top = 8.dp), fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            Text(
                "Paste a V2Ray link, add an OpenVPN or WireGuard file, or a server to sign in to. Tunely keeps it connected, even after a restart.",
                Modifier.padding(horizontal = 12.dp).padding(bottom = 10.dp), color = cs.onSurfaceVariant, textAlign = TextAlign.Center, fontSize = Ds.textBody,
            )
            PrimaryButton(onClick = onAdd, modifier = Modifier.padding(bottom = 14.dp)) { Text("Go to Connections") }
            return@Column
        }
        PowerButton(state.mood, state.color, if (on) "Disconnect" else "Connect", onPower)
        Text(state.short, Modifier.padding(top = 6.dp), fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold, color = if (state.mood == Mood.OFF) cs.onSurface else state.color)
        val top = statuses[p.id]
        Text(
            when {
                state.mood == Mood.OFF -> "Tap to connect"
                state.mood == Mood.ON && state.text.isEmpty() -> formatDuration(now - (top?.since ?: now))
                else -> state.text
            },
            color = cs.onSurfaceVariant, textAlign = TextAlign.Center, fontSize = Ds.textBody, maxLines = 3, overflow = TextOverflow.Ellipsis,
        )
        if (state.mood == Mood.ON) ExitLine(p)
        Chooser(p, vault, onChoose)
        if (on && vault.chain.size > 1) Way(vault, statuses)
    }
}

@Composable
private fun PowerButton(mood: Mood, color: Color, what: String, onClick: () -> Unit) {
    // Only while there is something to wait for: it draws the button again all the time.
    val turn = if (mood == Mood.BUSY) rememberInfiniteTransition(label = "turn").animateFloat(0f, 360f, infiniteRepeatable(tween(1_400, easing = LinearEasing)), label = "turn") else null
    val ink by animateColorAsState(if (mood == Mood.OFF) MaterialTheme.colorScheme.primary else color, tween(400), label = "ink")
    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
    val face = MaterialTheme.colorScheme.surfaceContainerHigh
    Box(
        Modifier.size(116.dp).clip(CircleShape).semantics { contentDescription = what }.clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val w = 5.dp.toPx()
            val at = Offset(w * 2, w * 2)
            val box = Size(size.width - w * 4, size.height - w * 4)
            if (mood != Mood.OFF) drawCircle(Brush.radialGradient(0.72f to ink.copy(alpha = 0.28f), 1f to Color.Transparent), size.width / 2)
            drawCircle(face, box.width / 2)
            drawCircle(ink.copy(alpha = 0.06f), box.width / 2)
            drawArc(track, 0f, 360f, false, at, box, style = Stroke(w))
            when (mood) {
                Mood.OFF -> {}
                Mood.BUSY -> drawArc(ink, turn?.value ?: 0f, 90f, false, at, box, style = Stroke(w, cap = StrokeCap.Round))
                else -> drawArc(ink, 0f, 360f, false, at, box, style = Stroke(w))
            }
        }
        Icon(TnIcons.Power, null, Modifier.size(40.dp), tint = ink)
    }
}

/** Where the traffic comes out. A tap looks again. */
@Composable
private fun ExitLine(p: Profile) {
    val vault by Store.vault.collectAsState()
    val checking by IpChecks.checking.collectAsState()
    val errors by IpChecks.errors.collectAsState()
    val ip = vault.exitIps[p.id]
    val error = errors[p.id]
    Row(
        Modifier.clip(CircleShape).clickable(role = Role.Button, onClickLabel = "Check the address again") { IpChecks.runFor(listOf(p)) }
            .heightIn(min = 28.dp).padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        when {
            p.id in checking -> Muted("Checking the address…")
            ip != null -> {
                if (ip.flag.isNotEmpty()) Text(ip.flag, fontSize = Ds.textName)
                Text(ip.ip, fontFamily = Mono, fontSize = Ds.textMono, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                if (ip.countryName.isNotEmpty()) Muted(ip.countryName, lines = 1)
            }
            error != null -> Muted("Address not found: $error", color = StatusColors.Bad, lines = 1)
            else -> Muted("Check the address")
        }
    }
}

/** The connection the button is about, which leads to the others to choose from. */
@Composable
private fun Chooser(p: Profile, vault: Vault, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        Modifier.padding(top = 6.dp).fillMaxWidth().clip(shape).background(MaterialTheme.colorScheme.surface).background(Fill.inset).border(1.dp, hairline, shape)
            .clickable(role = Role.Button, onClickLabel = "Choose another", onClick = onClick).padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        Badge(p, vault.exitIps[p.id])
        Column(Modifier.weight(1f)) {
            Text(p.displayName, fontWeight = FontWeight.Medium, fontSize = Ds.textName, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Muted(p.address, lines = 1)
        }
        Icon(TnIcons.ChevronDown, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** This phone, each connection on the way, and the internet. */
@Composable
private fun Way(vault: Vault, statuses: Map<String, TunnelStatus>) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier.padding(top = 10.dp).horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Icon(TnIcons.Phone, "This phone", Modifier.size(18.dp), tint = muted)
        vault.chain.forEach { e ->
            val good = statuses[e.id]?.phase == Phase.CONNECTED
            Joint(good)
            Tag(vault.profiles.firstOrNull { it.id == e.id }?.displayName.orEmpty(), if (good) Tone.Good else Tone.Warn)
        }
        Joint(vault.chain.all { statuses[it.id]?.phase == Phase.CONNECTED })
        Icon(TnIcons.Globe, "Internet", Modifier.size(18.dp), tint = muted)
    }
}

@Composable
private fun Joint(good: Boolean) {
    val color = if (good) StatusColors.Good else MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(Modifier.size(width = 18.dp, height = 8.dp)) {
        val r = 1.2.dp.toPx()
        var x = r
        while (x < size.width) {
            drawCircle(color.copy(alpha = 0.7f), r, Offset(x, size.height / 2))
            x += 5.dp.toPx()
        }
    }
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
