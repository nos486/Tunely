@file:OptIn(ExperimentalMaterial3Api::class)

package app.tunely.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
fun DetailScreen(id: String, onBack: () -> Unit, onEdit: () -> Unit) {
    val ctx = LocalContext.current
    val vault by Store.vault.collectAsState()
    val statuses by TunnelHub.status.collectAsState()
    val vpnState by VpnBridge.state.collectAsState()
    val connect = rememberConnect()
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
                TextButton(onClick = { shareOpen = true }) { Text("Export") }
                TextButton(onClick = onEdit) { Text("Edit") }
            }
        },
    ) { pad ->
        Column(
            Modifier.padding(pad).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(p.displayName, fontSize = 28.sp, fontWeight = FontWeight.Bold)
                Text(p.address, fontFamily = Mono, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Surface(shape = RoundedCornerShape(50), color = sv.color.copy(alpha = 0.14f), modifier = Modifier.padding(top = 4.dp)) {
                    Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatusDot(sv.color)
                        Text(sv.text, color = sv.color, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    }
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
                    Text(
                        "Traffic on this connection, counted since it connected.",
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (p.isXray) {
                        val ms = st!!.latencyMs
                        Text(
                            if (ms >= 0) "Ping through the server: $ms ms" else "Ping through the server: no answer yet",
                            fontSize = 13.sp,
                            color = if (ms >= 0) MaterialTheme.colorScheme.onSurface else StatusColors.Bad,
                        )
                    }
                }
            }

            if (hops.isNotEmpty()) SectionCard("Route") {
                RouteChips(hops + p.displayName, okCount = if (running) st?.hopsOk ?: 0 else -1)
            }

            if (p.forwards.isNotEmpty()) SectionCard("Forwards") {
                p.forwards.forEachIndexed { i, f ->
                    if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    val fs = st?.forwards?.get(f.id)
                    val (mark, color, note) = when {
                        !f.enabled -> Triple("–", StatusColors.Off, "Disabled")
                        fs == null -> Triple("·", StatusColors.Off, if (st?.phase == Phase.CONNECTED) "Waiting" else "Not connected")
                        fs.ok -> Triple("✓", StatusColors.Good, fs.message)
                        else -> Triple("✗", StatusColors.Bad, fs.message + " · retrying")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(mark, color = color, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        Column(Modifier.weight(1f)) {
                            Text(f.label(), fontFamily = Mono, fontSize = 13.sp)
                            Text(note, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                    fontSize = 13.sp,
                )
                if (entryVpn) {
                    val problem = vpnState.problems[p.id]
                    val (mark, color, note) = when {
                        vpnState.ownerId == p.id && vpnState.up -> Triple("✓", StatusColors.Good, "VPN on: all phone traffic goes through this chain")
                        vpnState.ownerId == p.id -> Triple("·", StatusColors.Off, "VPN starting…")
                        problem != null -> Triple("✗", StatusColors.Bad, problem)
                        else -> Triple("·", StatusColors.Off, "VPN starts when this connects")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(mark, color = color, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        Text(note, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    }
                }
            }

            if (!st?.lastError.isNullOrBlank()) {
                SectionCard("Last problem") { Text(st!!.lastError, fontSize = 14.sp) }
            }

            if (running) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = { TunnelService.send(ctx, TunnelService.ACTION_RECONNECT, p.id) },
                        modifier = Modifier.weight(1f).height(52.dp),
                    ) { Text("Reconnect now") }
                    Button(
                        onClick = { TunnelService.send(ctx, TunnelService.ACTION_STOP, p.id) },
                        colors = ButtonDefaults.buttonColors(containerColor = StatusColors.Bad),
                        modifier = Modifier.weight(1f).height(52.dp),
                    ) { Text(if (above.isEmpty()) "Stop" else "Stop (+${above.size})") }
                }
            } else {
                SectionCard(null) {
                    StartButtons(closed = closed, topName = top?.displayName) { vpn -> connect(p, vpn) }
                }
            }
            AdvancedSection(
                title = "Connection details",
                summary = if (p.isXray) "Reconnects" else "Reconnects, server identity",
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
                if (!p.isXray) SectionCard("Server identity", action = {
                    if (keys.isNotEmpty()) TextButton(onClick = { Store.forgetHost(alias) }) { Text("Forget") }
                }) {
                    if (keys.isEmpty()) {
                        Text("Not seen yet. The key is trusted on the first connection.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    keys.forEach { (k, v) ->
                        Text(k.substringAfter('|'), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(KeyTools.fingerprintOfBase64(v), fontFamily = Mono, fontSize = 12.sp)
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
        Text(value, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
