@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package app.tunely.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.semantics.Role
import app.tunely.data.ChainEntry
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import android.widget.Toast
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.tunely.R
import app.tunely.data.ExitIp
import app.tunely.data.Kind
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.service.ConnectionTests
import app.tunely.service.IpChecks
import app.tunely.service.Phase
import app.tunely.service.TestResult
import app.tunely.keyhan.KeyhanSupport
import app.tunely.service.TunnelHub
import app.tunely.service.TunnelService
import app.tunely.service.TunnelStatus
import app.tunely.ssh.formatBytes
import app.tunely.vpn.AppRouter

@Composable
fun HomeScreen(
    /** Opens a connection's settings. */
    onOpen: (String) -> Unit,
    /** Opens a running connection's status page. */
    onDetails: (String) -> Unit,
    onAdd: (Kind) -> Unit,
    onLogs: () -> Unit,
    onSettings: () -> Unit,
    onDns: () -> Unit,
    /** Opens the list of apps that use a connection. */
    onApps: (String) -> Unit,
    /** Opens the side menu. */
    onMenu: () -> Unit,
    onAddSubscription: () -> Unit,
    /** Opens the Keyhan section. */
    onKeyhan: () -> Unit,
) {
    val ctx = LocalContext.current
    val vault by Store.vault.collectAsState()
    val statuses by TunnelHub.status.collectAsState()
    val tests by ConnectionTests.results.collectAsState()
    val testing by ConnectionTests.running.collectAsState()
    val ipChecking by IpChecks.checking.collectAsState()
    val ipErrors by IpChecks.errors.collectAsState()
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
    val clipboard = LocalClipboardManager.current
    var confirmStop by remember { mutableStateOf<Profile?>(null) }
    val chain = vault.chain.mapNotNull { e -> vault.profiles.firstOrNull { it.id == e.id }?.let { e to it } }
    val closed = chain.lastOrNull()?.first?.vpn == true
    val forApps = AppRouter.extras(vault)
    // Keyhan has a section of its own; here it only gets a line that leads there.
    val profiles = vault.profiles.filterNot { it.isKeyhan }
    val keyhan = vault.shownProfiles.firstOrNull { it.isKeyhan }

    val resume = rememberResume()
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            if (vault.shownProfiles.isNotEmpty()) SessionButton(
                running = chain.isNotEmpty(),
                last = vault.lastChain.mapNotNull { e -> vault.profiles.firstOrNull { it.id == e.id }?.let { e to it } },
                onStart = { resume(Store.vault.value.lastChain.ifEmpty { Store.tileChain() }) },
                onStop = { TunnelService.send(ctx, TunnelService.ACTION_STOP_ALL) },
            )
        },
        topBar = {
            DsTopBar(
                title = "Tunely",
                leading = {
                    IconAction(TnIcons.Menu, "Menu", onMenu, tint = MaterialTheme.colorScheme.onSurface)
                    Icon(
                        painterResource(R.drawable.ic_stat_tunnel),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 2.dp).size(20.dp),
                    )
                },
            ) {
                IconAction(TnIcons.Logs, "Logs", onLogs)
                IconAction(TnIcons.Globe, "DNS server", onDns)
                IconAction(TnIcons.Settings, "Settings", onSettings)
                IconAction(TnIcons.Plus, "Add", { addOpen = true }, filled = true)
            }
        },
    ) { pad ->
        LazyColumn(
            contentPadding = PaddingValues(
                start = Ds.screen, end = Ds.screen,
                top = pad.calculateTopPadding() + 4.dp,
                bottom = pad.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(Ds.gapM),
        ) {
            if (chain.isNotEmpty()) item {
                ChainCard(
                    entries = chain,
                    statuses = statuses,
                    routes = vault.appRoutes,
                    forApps = forApps.mapNotNull { id -> vault.profiles.firstOrNull { it.id == id } },
                    onOpen = onDetails,
                    onStopAll = { TunnelService.send(ctx, TunnelService.ACTION_STOP_ALL) },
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
            if (keyhan != null) item { KeyhanPanel(keyhan, statuses[keyhan.id], onKeyhan) }
            if (profiles.isEmpty()) item { EmptyState { addOpen = true } }
            if (profiles.isNotEmpty()) item {
                Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Caption("Connections")
                    Spacer(Modifier.width(6.dp))
                    Caption("${profiles.size}", color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f))
                    Spacer(Modifier.weight(1f))
                    if (tests.isNotEmpty() && !testing) {
                        GhostButton(onClick = { ConnectionTests.clear() }) { Text("Clear") }
                    }
                    GhostButton(onClick = { IpChecks.runAll(ctx) }, enabled = ipChecking.isEmpty()) {
                        Text(if (ipChecking.isEmpty()) "Check IP" else "Checking…")
                    }
                    GhostButton(onClick = { ConnectionTests.runAll(ctx) }, enabled = !testing) {
                        Text(if (testing) "Testing…" else "Test all")
                    }
                }
            }
            items(profiles, key = { it.id }) { p ->
                val index = chain.indexOfFirst { it.second.id == p.id }
                ProfileRow(
                    p = p,
                    st = statuses[p.id],
                    now = now,
                    hopNames = Store.chainFor(p)?.dropLast(1)?.map { it.displayName } ?: listOf("deleted connection"),
                    position = index,
                    entryVpn = chain.getOrNull(index)?.first?.vpn == true,
                    closed = closed,
                    test = tests[p.id],
                    exitIp = vault.exitIps[p.id],
                    ipChecking = p.id in ipChecking,
                    ipError = ipErrors[p.id],
                    subName = vault.subscriptions.firstOrNull { it.id == p.subId }?.displayName,
                    apps = vault.appRoutes.appsOf(p.id),
                    forApps = p.id in forApps,
                    onApps = { onApps(p.id) },
                    onClick = { onOpen(p.id) },
                    onStart = { vpn -> connect(p, vpn) },
                    onStop = {
                        if (index in 0 until chain.lastIndex) confirmStop = p
                        else TunnelService.send(ctx, TunnelService.ACTION_STOP, p.id)
                    },
                )
            }
        }
    }

    confirmStop?.let { p ->
        val index = chain.indexOfFirst { it.second.id == p.id }
        val above = chain.drop(index + 1).map { it.second.displayName }
        AlertDialog(
            onDismissRequest = { confirmStop = null },
            properties = SafeDialog,
            title = { Text("Stop ${p.displayName}?") },
            text = {
                Text(
                    "${above.joinToString(", ")} " + (if (above.size == 1) "goes" else "go") +
                        " through it, so " + (if (above.size == 1) "it stops" else "they stop") + " too.",
                )
            },
            confirmButton = {
                GhostButton(onClick = {
                    TunnelService.send(ctx, TunnelService.ACTION_STOP, p.id)
                    confirmStop = null
                }) { Text(if (above.size == 1) "Stop both" else "Stop ${above.size + 1}", color = StatusColors.Bad) }
            },
            dismissButton = { GhostButton(onClick = { confirmStop = null }) { Text("Cancel") } },
        )
    }

    if (addOpen) {
        AddSheet(
            keyhan = KeyhanSupport.built && vault.keyhanOn,
            onDismiss = { addOpen = false },
            onSubscription = {
                addOpen = false
                onAddSubscription()
            },
            onPick = { kind ->
                addOpen = false
                if (kind == Kind.KEYHAN) onKeyhan() else onAdd(kind)
            },
            onImport = {
                addOpen = false
                val text = clipboard.getText()?.text.orEmpty()
                val (added, bad) = if (text.isBlank()) 0 to 0 else Store.importText(text)
                val msg = when {
                    text.isBlank() -> "The clipboard is empty"
                    added == 0 -> "No links and no OpenVPN or WireGuard file on the clipboard"
                    else -> "Added $added connection" + (if (added == 1) "" else "s") + if (bad > 0) " ($bad line(s) skipped)" else ""
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
            },
        )
    }
}

/** Asks what to add: a V2Ray link (most people), an OpenVPN file, or a server to sign in to. */
@Composable
private fun AddSheet(keyhan: Boolean, onDismiss: () -> Unit, onSubscription: () -> Unit, onPick: (Kind) -> Unit, onImport: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = Ds.screen, end = Ds.screen, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(Ds.gapM),
        ) {
            Text("Add a connection", fontWeight = FontWeight.Medium, fontSize = Ds.textTitle, modifier = Modifier.padding(start = 4.dp, bottom = 4.dp))
            AddOption("V2Ray link", "Paste a vless://, vmess://, trojan:// or ss:// link") { onPick(Kind.XRAY) }
            AddOption("V2Ray subscription", "A link from your provider. You pick which of its servers show here") { onSubscription() }
            AddOption("OpenVPN", "Choose or paste an .ovpn file") { onPick(Kind.OPENVPN) }
            AddOption("WireGuard or AmneziaWG", "Choose or paste a .conf file, or paste a wireguard:// link") { onPick(Kind.WIREGUARD) }
            AddOption("Cisco AnyConnect or ocserv", "Sign in with a username and password") { onPick(Kind.ANYCONNECT) }
            AddOption("IKEv2", "IPsec with a username and password, or with a pre-shared key") { onPick(Kind.IKEV2) }
            AddOption("L2TP or L2TP/IPsec", "A username and password, and usually a pre-shared key") { onPick(Kind.L2TP) }
            AddOption("SSTP", "Microsoft's VPN over HTTPS, with a username and password") { onPick(Kind.SSTP) }
            AddOption("SSH server", "Sign in to your own server with a password or key") { onPick(Kind.SSH) }
            if (keyhan) AddOption("Keyhan VPN", "Your company's Keyhan licence file (.usf) and its password") { onPick(Kind.KEYHAN) }
            AddOption("Import from clipboard", "Tunely, V2Ray or WireGuard links, one or many, or the text of an .ovpn or .conf file") { onImport() }
        }
    }
}

@Composable
private fun AddOption(title: String, subtitle: String, onClick: () -> Unit) {
    Panel(onClick = onClick, spacing = 1.dp, padding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)) {
        Text(title, fontWeight = FontWeight.Medium, fontSize = Ds.textBody)
        Text(subtitle, fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun EmptyState(onAdd: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(top = 72.dp, start = 32.dp, end = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(56.dp).background(Fill.active, RoundedCornerShape(16.dp)), contentAlignment = Alignment.Center) {
            Icon(
                painterResource(R.drawable.ic_stat_tunnel),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(28.dp),
            )
        }
        Text("No connections yet", fontWeight = FontWeight.Medium, fontSize = Ds.textTitle)
        Text(
            "Paste a V2Ray link, or add an OpenVPN or WireGuard file, or a server to sign in to. Tunely keeps the connection open, even after a reboot.",
            textAlign = TextAlign.Center,
            fontSize = Ds.textBody,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        PrimaryButton(onClick = onAdd, modifier = Modifier.padding(top = 6.dp)) { Text("Add a connection") }
    }
}

/**
 * One saved connection, as a compact row: name, kind and address on the left, start or stop on
 * the right. A running connection gets a stronger fill and one more line with its state.
 */
@Composable
private fun ProfileRow(
    p: Profile,
    st: TunnelStatus?,
    now: Long,
    hopNames: List<String>,
    /** Place in the running chain from 0, or -1 when not running. */
    position: Int,
    entryVpn: Boolean,
    closed: Boolean,
    /** The last "Test all" result for this connection, if any. */
    test: TestResult?,
    /** Where its traffic came out at the last "Check IP", if known. */
    exitIp: ExitIp?,
    ipChecking: Boolean,
    ipError: String?,
    /** The subscription this server was picked from, if any. */
    subName: String?,
    /** Packages of the apps that use this connection. */
    apps: List<String>,
    /** Running next to the chain, only for [apps] or for rules. */
    forApps: Boolean,
    onApps: () -> Unit,
    onClick: () -> Unit,
    onStart: (vpn: Boolean) -> Unit,
    onStop: () -> Unit,
) {
    val running = position >= 0
    val sv = statusView(st, running || forApps, now)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Panel(
        onClick = onClick,
        color = if (running || forApps) Fill.active else Fill.panel,
        spacing = 4.dp,
        padding = PaddingValues(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (running || forApps) StatusDot(sv.color)
                    Text(
                        p.displayName,
                        fontWeight = FontWeight.Medium,
                        fontSize = Ds.textName,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Tag(subName ?: p.kindLabel(), if (subName != null) Tone.Accent else Tone.Neutral)
                    when (test) {
                        TestResult.Running -> Tag("…", mono = true)
                        is TestResult.Ok -> Tag("${test.ms} ms", Tone.Good, mono = true)
                        is TestResult.Failed -> Tag("failed", Tone.Bad)
                        null -> {}
                    }
                }
                Text(
                    if (hopNames.isEmpty()) p.address else "${p.address}  via ${hopNames.joinToString(" › ")}",
                    fontFamily = Mono,
                    fontSize = Ds.textMono,
                    color = muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (exitIp != null || ipChecking || ipError != null) ExitIpLine(exitIp, ipChecking, ipError)
            }
            Spacer(Modifier.width(8.dp))
            if (running) {
                ModeChip(entryVpn, st)
                IconAction(TnIcons.Power, "Stop", onStop, tint = StatusColors.Bad, size = Ds.controlSmall)
            } else if (forApps) {
                // It starts and stops with the VPN, so there is nothing to press here.
                Tag(if (apps.isEmpty()) "For sites" else "For apps", Tone.Accent)
            } else {
                StartMini(closed = closed, onStart = onStart)
            }
        }
        if (running || forApps) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (forApps) sv.text else "#${position + 1} · ${sv.text}",
                    color = sv.color,
                    fontSize = Ds.textMeta,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (st?.phase == Phase.CONNECTED) {
                    Text(
                        "↑${formatBytes(st.sent)}  ↓${formatBytes(st.received)}",
                        fontFamily = Mono, fontSize = Ds.textMono, color = muted,
                        modifier = Modifier.padding(end = 4.dp),
                    )
                }
            }
        } else if (test is TestResult.Failed) {
            Text("Test: ${test.message}", color = StatusColors.Bad, fontSize = Ds.textMeta, maxLines = 2, overflow = TextOverflow.Ellipsis)
        } else if (st?.phase == Phase.ERROR) {
            Text(st.message, color = StatusColors.Bad, fontSize = Ds.textMeta, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (apps.isNotEmpty()) AppIconsLine(apps, onApps)
        val enabled = p.forwards.filter { it.enabled }
        if (enabled.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                enabled.forEach { MonoChip(it.chip()) }
            }
        }
    }
}

/** Flag, exit IP and country from the last check. The old address stays while a new check runs or fails. */
@Composable
private fun ExitIpLine(exit: ExitIp?, checking: Boolean, error: String?) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        if (exit != null) {
            if (exit.flag.isNotEmpty()) Text(exit.flag, fontSize = Ds.textBody)
            Text(exit.ip, fontFamily = Mono, fontSize = Ds.textMono, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        }
        val (note, color) = when {
            checking -> "Checking IP…" to muted
            error != null -> (if (exit == null) "IP: $error" else "check failed") to StatusColors.Bad
            else -> exit?.countryName.orEmpty() to muted
        }
        if (note.isNotEmpty()) Text(note, fontSize = Ds.textMeta, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * The big button at the bottom: stops everything, or starts the last session again exactly as it
 * was (the same connections in the same order and modes).
 */
@Composable
private fun SessionButton(
    running: Boolean,
    last: List<Pair<ChainEntry, Profile>>,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    val color = if (running) StatusColors.Bad else MaterialTheme.colorScheme.primary
    Column(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding()
            .padding(top = 8.dp, bottom = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            Modifier
                .size(64.dp)
                .background(color.copy(alpha = 0.16f), CircleShape)
                .clickable(role = Role.Button, onClickLabel = if (running) "Stop" else "Start") { if (running) onStop() else onStart() },
            contentAlignment = Alignment.Center,
        ) {
            Icon(TnIcons.Power, contentDescription = if (running) "Stop all" else "Start last session", tint = color, modifier = Modifier.size(28.dp))
        }
        Text(
            when {
                running -> "Stop"
                last.isEmpty() -> "Start"
                else -> "Start " + last.joinToString(" › ") { (e, p) -> p.displayName + if (e.vpn) " (VPN)" else "" }
            },
            fontSize = Ds.textMeta,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 24.dp),
        )
    }
}
