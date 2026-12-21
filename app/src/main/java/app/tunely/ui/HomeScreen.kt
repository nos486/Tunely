@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package app.tunely.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.tunely.R
import app.tunely.data.Kind
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.service.Phase
import app.tunely.service.TunnelHub
import app.tunely.service.TunnelService
import app.tunely.service.TunnelStatus
import app.tunely.ssh.formatBytes

@Composable
fun HomeScreen(onOpen: (String) -> Unit, onAdd: (Kind) -> Unit, onLogs: () -> Unit, onSettings: () -> Unit) {
    val ctx = LocalContext.current
    val vault by Store.vault.collectAsState()
    val statuses by TunnelHub.status.collectAsState()
    val connect = rememberConnect()
    val now = rememberNow()
    var resumeTick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        resumeTick++
        onPauseOrDispose { }
    }
    val batteryOk = remember(resumeTick) { SystemChecks.ignoringBattery(ctx) }
    val notifOk = remember(resumeTick) { SystemChecks.notificationsAllowed(ctx) }
    var addOpen by remember { mutableStateOf(false) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            painterResource(R.drawable.ic_stat_tunnel),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(28.dp),
                        )
                        Spacer(Modifier.width(10.dp))
                        Text("Tunely", fontWeight = FontWeight.Bold)
                    }
                },
                actions = {
                    IconButton(onClick = onLogs) { Icon(Icons.AutoMirrored.Filled.List, contentDescription = "Logs") }
                    IconButton(onClick = onSettings) { Icon(Icons.Default.Settings, contentDescription = "Settings") }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { addOpen = true },
                icon = { Icon(Icons.Default.Add, contentDescription = null) },
                text = { Text("Add") },
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            )
        },
    ) { pad ->
        LazyColumn(
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp,
                top = pad.calculateTopPadding(),
                bottom = pad.calculateBottomPadding() + 96.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (vault.profiles.isNotEmpty()) item {
                val up = vault.profiles.count { statuses[it.id]?.phase == Phase.CONNECTED }
                Text(
                    "$up of ${vault.profiles.size} tunnels running",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 14.sp,
                    modifier = Modifier.padding(start = 4.dp, bottom = 4.dp),
                )
            }
            if (!notifOk || !batteryOk) item {
                WarningBanner(
                    text = if (!notifOk) "Notifications are off. Android needs them to keep tunnels running."
                    else "Battery optimization is on. Android may stop tunnels in the background.",
                    button = "Fix",
                    onClick = onSettings,
                )
            }
            if (vault.profiles.isEmpty()) item { EmptyState { addOpen = true } }
            items(vault.profiles, key = { it.id }) { p ->
                ProfileCard(
                    p = p,
                    st = statuses[p.id],
                    now = now,
                    hopNames = p.jumpIds.mapNotNull { id -> vault.profiles.firstOrNull { it.id == id }?.displayName },
                    onClick = { onOpen(p.id) },
                    onToggle = { on ->
                        if (on) connect(p) else TunnelService.send(ctx, TunnelService.ACTION_STOP, p.id)
                    },
                )
            }
        }
    }

    if (addOpen) {
        AddSheet(
            onDismiss = { addOpen = false },
            onPick = { kind ->
                addOpen = false
                onAdd(kind)
            },
        )
    }
}

/** Asks what to add: a V2Ray link (most people) or an SSH server. */
@Composable
private fun AddSheet(onDismiss: () -> Unit, onPick: (Kind) -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Add a connection", fontWeight = FontWeight.Bold, fontSize = 20.sp, modifier = Modifier.padding(start = 4.dp, bottom = 4.dp))
            AddOption("V2Ray link", "Paste a vless://, vmess://, trojan:// or ss:// link") { onPick(Kind.XRAY) }
            AddOption("SSH server", "Sign in to your own server with a password or key") { onPick(Kind.SSH) }
        }
    }
}

@Composable
private fun AddOption(title: String, subtitle: String, onClick: () -> Unit) {
    Card(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            Text(subtitle, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun EmptyState(onAdd: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(top = 80.dp, start = 24.dp, end = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            painterResource(R.drawable.ic_stat_tunnel),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(56.dp),
        )
        Text("No connections yet", fontWeight = FontWeight.Bold, fontSize = 20.sp)
        Text(
            "Paste a V2Ray link or add an SSH server. Tunely keeps the connection open, even after a reboot.",
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(onClick = onAdd) { Text("Add your first connection") }
    }
}

@Composable
private fun ProfileCard(
    p: Profile,
    st: TunnelStatus?,
    now: Long,
    hopNames: List<String>,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val sv = statusView(st, p.active, now)
    Card(
        onClick = onClick,
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(p.displayName, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                    Text(p.address, fontFamily = Mono, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (hopNames.isNotEmpty()) {
                        Text(
                            "via ${hopNames.joinToString(" → ")}",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Switch(checked = p.active, onCheckedChange = onToggle)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusDot(sv.color)
                Text(sv.text, color = sv.color, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, modifier = Modifier.weight(1f, fill = false))
                if (st?.phase == Phase.CONNECTED) {
                    Text(
                        "↑ ${formatBytes(st.sent)}  ↓ ${formatBytes(st.received)}",
                        fontFamily = Mono, fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            val enabled = p.forwards.filter { it.enabled }
            if (enabled.isNotEmpty() || p.vpn || p.isXray) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (p.isXray) MonoChip("V2Ray")
                    if (p.vpn) MonoChip("VPN")
                    enabled.forEach { MonoChip(it.chip()) }
                }
            }
        }
    }
}
