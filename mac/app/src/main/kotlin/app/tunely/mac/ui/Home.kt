package app.tunely.mac.ui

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
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.Attention
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.data.Vault
import app.tunely.mac.MacHost
import app.tunely.mac.Tunnels
import app.tunely.service.ConnectionTests
import app.tunely.service.IpChecks
import app.tunely.service.Phase
import app.tunely.service.TestResult
import app.tunely.service.TunnelHub
import app.tunely.ssh.formatBytes
import app.tunely.ui.Badge
import app.tunely.ui.Sparkline
import app.tunely.ui.TnIcons
import app.tunely.ui.Traffic

/** Can [p] run in this build? */
fun runnable(p: Profile, host: MacHost) = Tunnels.supported(p) && (!p.isKeyhan || host.hasKeyhan)

/** What the big button is about: what has the Mac's traffic, or else what the user chose or used last. */
private fun focus(vault: Vault, host: MacHost, chosen: String?): Profile? {
    fun ok(id: String?) = vault.shownProfiles.firstOrNull { it.id == id && runnable(it, host) }
    return vault.vpnEntry?.let { Store.profile(it.id) }
        ?: ok(chosen) ?: ok(vault.lastChain.lastOrNull { it.vpn }?.id)
        ?: vault.shownProfiles.firstOrNull { runnable(it, host) }
}

/** The connection of this Mac, with one button. */
@Composable
fun HomePage(host: MacHost, actions: Actions, onConnections: () -> Unit) {
    val vault by Store.vault.collectAsState()
    val statuses by TunnelHub.status.collectAsState()
    val route by host.route.collectAsState()
    val whole by host.wholeMac.collectAsState()
    val now by rememberNow()
    val p = focus(vault, host, actions.chosen)
    val state = stateOf(p.takeIf { vault.vpnEntry != null || it != null && statuses[it.id]?.phase == Phase.ERROR }, vault, statuses, route, now)
    val status = p?.let { statuses[it.id] }
    val on = vault.vpnEntry != null

    // Once per connection, so that the page can say where it comes out.
    LaunchedEffect(p?.id, state.mood == Mood.ON, status?.since) {
        if (p != null && on && state.mood == Mood.ON && (Store.vault.value.exitIps[p.id]?.at ?: 0) < (status?.since ?: 0)) IpChecks.runFor(listOf(p))
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 28.dp).padding(top = 34.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val shape = RoundedCornerShape(18.dp)
        val glow by animateColorAsState(if (state.mood == Mood.OFF) accent.copy(alpha = 0.05f) else state.color.copy(alpha = 0.16f), tween(600))
        Column(
            Modifier.fillMaxWidth().clip(shape).background(MaterialTheme.colorScheme.surface)
                .background(Brush.radialGradient(listOf(glow, Color.Transparent), center = Offset.Unspecified, radius = 900f)).border(1.dp, hairline, shape)
                .padding(horizontal = 24.dp, vertical = 26.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (p == null) {
                Icon(TnIcons.Servers, null, Modifier.padding(top = 30.dp).size(44.dp), tint = accent)
                Text("Add your first connection", Modifier.padding(top = 8.dp), fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    "Paste a link from your provider or from Tunely on Android, or type in a server.",
                    Modifier.widthIn(max = 380.dp).padding(bottom = 10.dp), color = muted, textAlign = TextAlign.Center,
                )
                Action("Go to Connections", strong = true, onClick = onConnections)
                Box(Modifier.height(24.dp))
                return@Column
            }
            PowerButton(state.mood, state.color, if (on) "Disconnect" else "Connect") {
                if (on) actions.tunnels.stop(vault.vpnEntry!!.id) else actions.start(p, system = true)
            }
            Text(
                when (state.mood) {
                    Mood.OFF -> "Not connected"
                    else -> state.short
                },
                Modifier.padding(top = 8.dp), fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold, color = if (state.mood == Mood.OFF) MaterialTheme.colorScheme.onSurface else state.color,
            )
            Text(
                when (state.mood) {
                    Mood.OFF -> if (whole) "All of this Mac's traffic will go through it" else "Browsers and other programs with proxy support will go through it"
                    Mood.ON -> duration(now - (status?.since ?: now))
                    else -> state.text
                },
                Modifier.widthIn(max = 460.dp), color = muted, textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis,
            )
            Box(Modifier.height(6.dp))
            Chooser(p, vault, host, actions, enabled = !on)
            if (on) Way(vault, statuses.mapValues { it.value.phase })
        }

        if (p != null) Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ExitCard(p, on && state.mood == Mood.ON, actions, Modifier.weight(1f).fillMaxHeight())
            val speeds = if (on) Traffic.of(p.id) else emptyList()
            SpeedCard("Download", TnIcons.ArrowDown, speeds.map { it.down }, status?.received ?: 0, on, MaterialTheme.colorScheme.secondary, Modifier.weight(1f).fillMaxHeight())
            SpeedCard("Upload", TnIcons.ArrowUp, speeds.map { it.up }, status?.sent ?: 0, on, Color(0xFF8B7CF6), Modifier.weight(1f).fillMaxHeight())
        }

        if (vault.proxies.isNotEmpty()) {
            Caption("Proxies running next to it")
            Rows(*vault.proxies.mapNotNull { Store.profile(it.id) }.map { q ->
                @Composable {
                    val s = stateOf(q, vault, statuses, route, now)
                    val port = statuses[q.id]?.proxyPort ?: 0
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Dot(s.color)
                        Column(Modifier.weight(1f).clickable { actions.open(Over.Details(q.id)) }) {
                            Text(q.displayName, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Note(if (s.mood == Mood.ON) "SOCKS5 on 127.0.0.1:$port" else s.text, lines = 1)
                        }
                        if (port > 0) IconAction(TnIcons.Copy, "Copy the address") { actions.copy("127.0.0.1:$port", "Copied 127.0.0.1:$port") }
                        IconAction(TnIcons.Power, "Stop", Status.Bad) { actions.tunnels.stop(q.id) }
                    }
                }
            }.toTypedArray())
        }
    }
}

@Composable
private fun PowerButton(mood: Mood, color: Color, what: String, onClick: () -> Unit) {
    val touch = remember { MutableInteractionSource() }
    val over by touch.collectIsHoveredAsState()
    // Only while there is something to wait for: it draws the page again all the time.
    val seen by Attention.watched.collectAsState()
    val turn = if (mood == Mood.BUSY && seen) rememberInfiniteTransition().animateFloat(0f, 360f, infiniteRepeatable(tween(1_400, easing = LinearEasing))).value else 0f
    val ink by animateColorAsState(if (mood == Mood.OFF) (if (over) accent else muted) else color, tween(400))
    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
    val face = MaterialTheme.colorScheme.surfaceContainerHigh
    Box(
        Modifier.size(148.dp).clip(CircleShape).semantics { contentDescription = what }.clickable(touch, null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val w = 5.dp.toPx()
            val at = Offset(w * 2, w * 2)
            val box = Size(size.width - w * 4, size.height - w * 4)
            if (mood != Mood.OFF) drawCircle(Brush.radialGradient(0.72f to ink.copy(alpha = 0.28f), 1f to Color.Transparent), size.width / 2)
            drawCircle(face, box.width / 2)
            drawCircle(ink.copy(alpha = if (over) 0.12f else 0.06f), box.width / 2)
            drawArc(track, 0f, 360f, false, at, box, style = Stroke(w))
            when (mood) {
                Mood.OFF -> {}
                Mood.BUSY -> drawArc(ink, turn, 90f, false, at, box, style = Stroke(w, cap = StrokeCap.Round))
                else -> drawArc(ink, 0f, 360f, false, at, box, style = Stroke(w))
            }
        }
        Icon(TnIcons.Power, null, Modifier.size(50.dp), tint = ink)
    }
}

/** The connection the button is about, and the others to choose from. */
@Composable
private fun Chooser(p: Profile, vault: Vault, host: MacHost, actions: Actions, enabled: Boolean) {
    val tests by ConnectionTests.results.collectAsState()
    MenuOf({
        vault.shownProfiles.filter { runnable(it, host) }.map { q ->
            MenuChoice((vault.exitIps[q.id]?.flag?.ifEmpty { null }?.let { "$it  " } ?: "") + q.displayName, kindName(q) + ((tests[q.id] as? TestResult.Ok)?.let { " · ${it.ms} ms" } ?: ""), chosen = q.id == p.id) {
                actions.chosen = q.id
                // Switches over at once when the Mac is connected.
                if (!enabled && q.id != p.id) actions.start(q, system = true)
            }
        }
    }) { open ->
        val shape = RoundedCornerShape(12.dp)
        Row(
            Modifier.widthIn(min = 260.dp, max = 400.dp).clip(shape).background(inset).border(1.dp, hairline, shape).clickable(onClick = open).padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            Badge(p, vault.exitIps[p.id], 32.dp)
            Column(Modifier.weight(1f, fill = false).widthIn(min = 160.dp)) {
                Text(p.displayName, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Note(p.address, lines = 1)
            }
            Icon(TnIcons.ChevronDown, "Choose another", Modifier.size(16.dp), tint = muted)
        }
    }
}

/** This Mac, each connection on the way, and the internet. */
@Composable
private fun Way(vault: Vault, phases: Map<String, Phase>) {
    val path = vault.pathOf(vault.vpnEntry!!.id).mapNotNull(Store::profile)
    Row(Modifier.padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(TnIcons.Laptop, "This Mac", Modifier.size(18.dp), tint = muted)
        path.forEach { q ->
            val good = phases[q.id] == Phase.CONNECTED
            Joint(good)
            Tag(q.displayName, if (good) Status.Good else Status.Warn)
        }
        Joint(path.all { phases[it.id] == Phase.CONNECTED })
        Icon(TnIcons.Globe, "Internet", Modifier.size(18.dp), tint = muted)
    }
}

@Composable
private fun Joint(good: Boolean) {
    val color = if (good) Status.Good else muted
    Canvas(Modifier.size(width = 22.dp, height = 8.dp)) {
        val y = size.height / 2
        var x = 0f
        while (x < size.width) {
            drawCircle(color.copy(alpha = 0.7f), 1.2.dp.toPx(), Offset(x + 1.2.dp.toPx(), y))
            x += 5.dp.toPx()
        }
    }
}

@Composable
private fun ExitCard(p: Profile, up: Boolean, actions: Actions, modifier: Modifier) {
    val vault by Store.vault.collectAsState()
    val checking by IpChecks.checking.collectAsState()
    val errors by IpChecks.errors.collectAsState()
    val ip = vault.exitIps[p.id]
    Panel(modifier, padding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Note("Exit address")
            Box(Modifier.weight(1f))
            IconAction(TnIcons.Refresh, "Check again", enabled = up && checking.isEmpty()) { IpChecks.runFor(listOf(p)) }
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                if (p.id in checking) "Checking…" else ip?.ip ?: "–",
                Modifier.clickable(enabled = ip != null) { actions.copy(ip!!.ip) },
                fontSize = 16.sp, lineHeight = 21.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            when {
                errors[p.id] != null && ip == null -> Note(errors.getValue(p.id), Status.Bad, lines = 2)
                ip != null -> Note(listOf(ip.flag, ip.countryName).filter { it.isNotEmpty() }.joinToString(" ").ifEmpty { "Country not known" } + if (up) "" else " · last time")
                else -> Note("Shown once connected")
            }
        }
    }
}

@Composable
private fun SpeedCard(title: String, icon: androidx.compose.ui.graphics.vector.ImageVector, speeds: List<Long>, total: Long, on: Boolean, color: Color, modifier: Modifier) {
    Panel(modifier, padding = PaddingValues(0.dp)) {
        Column {
            Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(icon, null, Modifier.size(14.dp), tint = color)
                Note(title)
                Box(Modifier.weight(1f))
                if (on) Note(formatBytes(total))
            }
            Text(if (on) "${formatBytes(speeds.lastOrNull() ?: 0)}/s" else "–", Modifier.padding(start = 16.dp, top = 10.dp), fontSize = 16.sp, lineHeight = 21.sp, fontWeight = FontWeight.Medium, maxLines = 1)
            if (on) Sparkline(speeds, color, Modifier.fillMaxWidth().height(34.dp).padding(top = 6.dp))
        }
    }
}
