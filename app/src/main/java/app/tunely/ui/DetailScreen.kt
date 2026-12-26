@file:OptIn(ExperimentalMaterial3Api::class)

package app.tunely.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.data.Store
import app.tunely.service.Phase
import app.tunely.service.TunnelHub
import app.tunely.service.TunnelService
import app.tunely.ssh.KeyTools
import app.tunely.ssh.formatBytes
import app.tunely.vpn.VpnBridge
import java.text.DateFormat
import java.util.Date

@Composable
fun DetailScreen(id: String, onBack: () -> Unit, onUsage: () -> Unit, onEdit: () -> Unit) {
    val ctx = LocalContext.current
    val vault by Store.vault.collectAsState()
    val statuses by TunnelHub.status.collectAsState()
    val vpnState by VpnBridge.state.collectAsState()
    val connect = rememberConnect()
    val run = rememberRun()
    val now = rememberNow()
    var detailsOpen by remember { mutableStateOf(false) }
    var shareOpen by remember { mutableStateOf(false) }
    val p = vault.profiles.firstOrNull { it.id == id }
    if (p == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val st = statuses[p.id]
    val chain = vault.chain
    val position = chain.indexOfFirst { it.id == p.id }
    val running = position >= 0
    val entryVpn = chain.getOrNull(position)?.vpn == true
    val below = chain.getOrNull(position - 1)?.let { e -> vault.profiles.firstOrNull { it.id == e.id } }
    val above = if (running) chain.drop(position + 1).mapNotNull { e -> vault.profiles.firstOrNull { it.id == e.id } } else emptyList()
    val closed = chain.lastOrNull()?.vpn == true
    val top = chain.lastOrNull()?.let { e -> vault.profiles.firstOrNull { it.id == e.id } }
    val sv = statusView(st, running, now)
    val hops = Store.chainFor(p)?.dropLast(1)?.map { it.displayName } ?: listOf("deleted connection")

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            BackTopBar("", onBack) {
                // A Keyhan licence is personal, so there is nothing to share.
                if (!p.isKeyhan) IconAction(TnIcons.Export, "Export", { shareOpen = true })
                IconAction(TnIcons.Edit, "Edit", onEdit)
            }
        },
    ) { pad ->
        Column(
            Modifier.padding(pad).verticalScroll(rememberScrollState()).padding(horizontal = Ds.screen),
            verticalArrangement = Arrangement.spacedBy(Ds.gapL),
        ) {
            Column(Modifier.padding(start = 4.dp, end = 4.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(p.displayName, fontSize = Ds.textPage, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f, fill = false))
                    Tag(p.kindLabel())
                    NetTag(p.net)
                }
                Text(p.address, fontFamily = Mono, fontSize = Ds.textMono, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(
                    Modifier.padding(top = 4.dp).background(sv.color.copy(alpha = 0.13f), CircleShape).padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    StatusDot(sv.color)
                    Text(sv.text, color = sv.color, fontWeight = FontWeight.Medium, fontSize = Ds.textMeta)
                }
            }

            val connected = st?.phase == Phase.CONNECTED
            SectionCard(null) {
                Row {
                    Stat(if (connected) formatDuration(now - st!!.since) else "–", "Uptime", Modifier.weight(1f))
                    Stat(if (connected) formatBytes(st!!.sent) else "–", "↑ Sent", Modifier.weight(1f))
                    Stat(if (connected) formatBytes(st!!.received) else "–", "↓ Received", Modifier.weight(1f))
                }
                if (connected) {
                    Sparkline(Traffic.of(p.id).map { it.down }, MaterialTheme.colorScheme.primary, Modifier.fillMaxWidth().height(40.dp))
                    if (p.isXray) {
                        val ms = st!!.latencyMs
                        Text(
                            if (ms >= 0) "Ping through the server: $ms ms" else "Ping through the server: no answer yet",
                            fontSize = Ds.textMeta,
                            color = if (ms >= 0) MaterialTheme.colorScheme.onSurfaceVariant else StatusColors.Bad,
                        )
                    }
                }
            }

            if (hops.isNotEmpty()) SectionCard("Route") {
                RouteChips(hops + p.displayName, okCount = if (running) st?.hopsOk ?: 0 else -1)
            }

            if (p.forwards.isNotEmpty()) SectionCard("Forwards") {
                p.forwards.forEach { f ->
                    val fs = st?.forwards?.get(f.id)
                    val (color, note) = when {
                        !f.enabled -> StatusColors.Off to "Disabled"
                        fs == null -> StatusColors.Off to if (st?.phase == Phase.CONNECTED) "Waiting" else "Not connected"
                        fs.ok -> StatusColors.Good to fs.message
                        else -> StatusColors.Bad to fs.message + " · retrying"
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        StatusDot(color)
                        Column(Modifier.weight(1f)) {
                            Text(f.label(), fontFamily = Mono, fontSize = Ds.textMono)
                            Text(note, fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }

            if (running) SectionCard("In the chain", action = { ModeChip(entryVpn, st) }) {
                Text(
                    buildString {
                        append("#${position + 1} · ")
                        append(if (below == null) "Connects directly." else "Connects through ${below.displayName}.")
                        if (above.isNotEmpty()) append(" ${above.joinToString(", ") { it.displayName }} " + (if (above.size == 1) "goes" else "go") + " through this one.")
                        if (!entryVpn && st?.proxyPort != null && st.proxyPort > 0) {
                            append(" Apps on this phone can use the SOCKS5 proxy 127.0.0.1:${st.proxyPort}.")
                        }
                    },
                    fontSize = 12.5.sp,
                )
                if (entryVpn) {
                    val problem = vpnState.problems[p.id]
                    val (color, note) = when {
                        vpnState.ownerId == p.id && vpnState.up -> StatusColors.Good to (if (vault.appRoutes.apps.isEmpty()) "VPN on: all phone traffic goes through this chain" else "VPN on: apps without a connection of their own go through this chain")
                        vpnState.ownerId == p.id -> StatusColors.Off to "VPN starting…"
                        problem != null -> StatusColors.Bad to problem
                        else -> StatusColors.Off to "VPN starts when this connects"
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        StatusDot(color)
                        Text(note, fontSize = Ds.textMeta, modifier = Modifier.weight(1f))
                        GhostButton(onClick = onUsage) { Text("Usage by app") }
                    }
                }
            }

            if (!st?.lastError.isNullOrBlank()) {
                SectionCard("Last problem") { Text(st!!.lastError, fontSize = 13.sp) }
            }

            if (running) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TonalButton(
                        onClick = { TunnelService.send(ctx, TunnelService.ACTION_RECONNECT, p.id) },
                        modifier = Modifier.weight(1f),
                    ) { Text("Reconnect now") }
                    DangerButton(
                        onClick = { TunnelService.send(ctx, TunnelService.ACTION_STOP, p.id) },
                        modifier = Modifier.weight(1f),
                    ) { Text(if (above.isEmpty()) "Stop" else "Stop (+${above.size})") }
                }
            } else {
                SectionCard(null) {
                    if (closed) {
                        Muted("${top?.displayName ?: "Another connection"} is the VPN now. Switching puts this one in its place.")
                        PrimaryButton(onClick = { run(vault.planWith(p.id)) }, modifier = Modifier.fillMaxWidth()) { Text("Switch to this connection") }
                    } else StartButtons(topName = top?.displayName) { vpn -> connect(p, vpn) }
                }
            }
            AdvancedSection(
                title = "Connection details",
                summary = if (!p.isSsh) "Reconnects" else "Reconnects, server identity",
                expanded = detailsOpen,
                onExpandedChange = { detailsOpen = it },
            ) {
                Row {
                    Stat("${st?.reconnects ?: 0}", "Reconnects", Modifier.weight(1f))
                    Stat(
                        if (connected) DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(st!!.since)) else "–",
                        "Connected at", Modifier.weight(1f),
                    )
                }
                val alias = "${p.host}:${p.port}"
                val keys = Store.knownHostsFor(alias)
                if (p.isSsh) Panel(color = Fill.inset) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SectionTitle("Server identity", Modifier.weight(1f))
                        if (keys.isNotEmpty()) GhostButton(onClick = { Store.forgetHost(alias) }) { Text("Forget") }
                    }
                    if (keys.isEmpty()) {
                        Text("Not seen yet. The key is trusted on the first connection.", fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    keys.forEach { (k, v) ->
                        Text(k.substringAfter('|'), fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(KeyTools.fingerprintOfBase64(v), fontFamily = Mono, fontSize = Ds.textMono)
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    if (shareOpen) ShareDialog(p) { shareOpen = false }
}

@Composable
private fun Stat(value: String, label: String, modifier: Modifier) {
    Column(modifier) {
        Text(value, fontSize = 17.sp, fontWeight = FontWeight.Medium)
        Text(label, fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
