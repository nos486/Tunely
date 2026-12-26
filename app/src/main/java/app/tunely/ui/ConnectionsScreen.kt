@file:OptIn(ExperimentalMaterial3Api::class)

package app.tunely.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tunely.data.ChainEntry
import app.tunely.data.Kind
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.data.Subscription
import app.tunely.data.Vault
import app.tunely.keyhan.KeyhanSupport
import app.tunely.service.ConnectionTests
import app.tunely.service.IpChecks
import app.tunely.service.Phase
import app.tunely.service.SubscriptionUpdater
import app.tunely.service.TestResult
import app.tunely.service.TunnelHub
import app.tunely.service.TunnelService
import app.tunely.service.TunnelStatus
import app.tunely.vpn.AppRouter

/** The order that traffic goes through connections in, then every saved one, then where they come from. */
@Composable
fun ConnectionsScreen(
    list: LazyListState = rememberLazyListState(),
    onDetails: (String) -> Unit,
    onAdd: (Kind) -> Unit,
    onSubscription: (String) -> Unit,
    onAddSubscription: () -> Unit,
    onKeyhan: () -> Unit,
) {
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val vault by Store.vault.collectAsState()
    val statuses by TunnelHub.status.collectAsState()
    val testing by ConnectionTests.running.collectAsState()
    val checking by IpChecks.checking.collectAsState()
    val updating by SubscriptionUpdater.updating.collectAsState()
    val now = rememberNow()
    val run = rememberRun()
    var adding by remember { mutableStateOf(false) }
    var testMenu by remember { mutableStateOf(false) }
    var sorting by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    // Keyhan has a section of its own; here it only gets a line that leads there.
    val profiles = vault.profiles.filterNot { it.isKeyhan }
    val keyhan = vault.shownProfiles.firstOrNull { it.isKeyhan }
    val shown = profiles.filter { p -> query.isBlank() || listOf(p.displayName, p.address, p.kindLabel()).any { it.contains(query.trim(), ignoreCase = true) } }
    val beside = AppRouter.beside(vault)
    val running = vault.chain.size + beside.size

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TabTopBar("VPN", if (vault.profiles.isEmpty()) "" else "${vault.shownProfiles.size} saved" + if (running > 0) ", $running running" else "") {
                if (profiles.isNotEmpty()) IconAction(TnIcons.Pulse, "Test", { testMenu = true })
                IconAction(TnIcons.Plus, "Add", { adding = true }, filled = true)
                if (vault.plan.isNotEmpty()) {
                    val on = vault.chain.isNotEmpty()
                    Toggle(on, { if (on) TunnelService.send(ctx, TunnelService.ACTION_STOP_ALL) else run(vault.plan) }, Modifier.padding(start = 6.dp).semantics { contentDescription = if (on) "Disconnect" else "Connect" })
                }
            }
        },
    ) { pad ->
        LazyColumn(
            state = list,
            contentPadding = PaddingValues(start = Ds.screen, end = Ds.screen, top = pad.calculateTopPadding() + 4.dp, bottom = pad.calculateBottomPadding() + 24.dp),
            verticalArrangement = Arrangement.spacedBy(Ds.gapM),
        ) {
            if (profiles.isEmpty()) item {
                Column(
                    Modifier.fillMaxWidth().padding(top = 56.dp, bottom = 24.dp, start = 24.dp, end = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(TnIcons.Servers, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.primary)
                    Text("No connections yet", fontWeight = FontWeight.SemiBold, fontSize = Ds.textTitle)
                    Muted("Copy a link from your provider and import it, or add a server.")
                    PrimaryButton(onClick = { adding = true }, modifier = Modifier.padding(top = 8.dp)) { Text("Add a connection") }
                }
            } else {
                item(key = "route") { RouteCard(vault, statuses) { run(it) } }
                item(key = "saved") {
                    Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Caption("Saved", Modifier.weight(1f))
                        if (testing || checking.isNotEmpty()) Muted(if (testing) "Testing…" else "Checking…", Modifier.padding(end = 8.dp))
                        if (profiles.size > 1) GhostButton(onClick = { sorting = !sorting }) { Text(if (sorting) "Done" else "Sort") }
                    }
                }
                if (sorting) item(key = "sort") {
                    Panel(padding = PaddingValues(0.dp)) {
                        Reorderable(profiles, { it.id }, { it.displayName }, { new -> Store.setOrder(new.map { it.id }) }) { i, p, handle ->
                            Column(Modifier.background(MaterialTheme.colorScheme.surface)) {
                                if (i > 0) Line()
                                Row(Modifier.padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Badge(p, vault.exitIps[p.id], 30.dp)
                                    Text(p.displayName, Modifier.weight(1f), fontWeight = FontWeight.Medium, fontSize = Ds.textName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    handle()
                                }
                            }
                        }
                    }
                } else {
                    if (profiles.size > 6) item(key = "search") { SearchField(query, "Search by name, server or kind") { query = it } }
                    items(shown, key = { it.id }) { p ->
                        ConnectionRow(p, vault, statuses[p.id], now, beside = p.id in beside, onClick = { onDetails(p.id) }) { run(vault.planWith(p.id)) }
                    }
                    if (shown.isEmpty()) item { Muted("Nothing matches \"${query.trim()}\"", Modifier.padding(start = 4.dp)) }
                }
            }
            if (keyhan != null) item(key = "keyhan") { KeyhanPanel(keyhan, statuses[keyhan.id], onKeyhan) }

            item(key = "subs") {
                Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Caption("Subscriptions", Modifier.weight(1f))
                    if (vault.subscriptions.isNotEmpty()) GhostButton(onClick = { SubscriptionUpdater.updateAll() }, enabled = updating.isEmpty()) {
                        Text(if (updating.isEmpty()) "Update all" else "Updating…")
                    }
                    GhostButton(onClick = onAddSubscription) { Text("Add") }
                }
            }
            if (vault.subscriptions.isEmpty()) item(key = "nosubs") {
                Muted("A link from your provider with all of its servers. You pick which of them are in your list.", Modifier.padding(horizontal = 4.dp))
            }
            items(vault.subscriptions, key = { "sub-${it.id}" }) { sub ->
                SubscriptionRow(sub, vault.profiles.count { it.subId == sub.id }, sub.id in updating, now) { onSubscription(sub.id) }
            }
        }
    }

    if (testMenu) MenuSheet("Test connections", { testMenu = false }) {
        MenuOption(TnIcons.Pulse, "Test all", "How fast each one answers") {
            testMenu = false
            ConnectionTests.runAll()
        }
        MenuOption(TnIcons.Globe, "Check exit addresses", "Which country each one comes out in") {
            testMenu = false
            IpChecks.runAll()
        }
    }
    if (adding) AddSheet(
        keyhan = KeyhanSupport.built && vault.keyhanOn,
        onDismiss = { adding = false },
        onSubscription = {
            adding = false
            onAddSubscription()
        },
        onPick = { kind ->
            adding = false
            if (kind == Kind.KEYHAN) onKeyhan() else onAdd(kind)
        },
        onImport = {
            adding = false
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

/**
 * The connections that traffic goes through, in order, to move, add and remove. While nothing runs a
 * change is saved at once; otherwise it waits for "Apply", because everything has to connect again.
 */
@Composable
private fun RouteCard(vault: Vault, statuses: Map<String, TunnelStatus>, onApply: (List<ChainEntry>) -> Unit) {
    val on = vault.chain.isNotEmpty()
    var draft by remember(vault.chain, on) { mutableStateOf<List<ChainEntry>?>(null) }
    var adding by remember { mutableStateOf(false) }
    val entries = vault.runnable(draft ?: vault.plan)
    val vpn = entries.lastOrNull()?.vpn ?: true

    fun change(new: List<ChainEntry>, asVpn: Boolean = vpn) {
        val next = new.mapIndexed { i, e -> e.copy(vpn = asVpn && i == new.lastIndex) }
        if (on) draft = next.takeIf { it != vault.chain } else Store.setPlan(next)
    }

    Panel(padding = PaddingValues(0.dp), spacing = 0.dp) {
        Row(Modifier.padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Order", fontWeight = FontWeight.SemiBold, fontSize = Ds.textName)
                Muted("Traffic goes through these from top to bottom")
            }
            GhostButton(onClick = { adding = true }) { Text("Add") }
        }
        Stop(TnIcons.Phone, "This phone")
        Reorderable(entries, { it.id }, { e -> vault.profiles.firstOrNull { it.id == e.id }?.displayName.orEmpty() }, { change(it) }) { i, e, handle ->
            val p = vault.profiles.firstOrNull { it.id == e.id } ?: return@Reorderable
            Column(Modifier.background(MaterialTheme.colorScheme.surface)) {
                Line(Modifier.padding(start = 56.dp))
                Row(Modifier.heightIn(min = 56.dp).padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(28.dp).background(Fill.active, CircleShape), contentAlignment = Alignment.Center) {
                        Text("${i + 1}", fontSize = Ds.textMeta, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
                    }
                    Column(Modifier.weight(1f).padding(start = 14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(p.displayName, Modifier.weight(1f, fill = false), fontWeight = FontWeight.Medium, fontSize = Ds.textName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Tag(p.kindLabel())
                            if (on && draft == null) StatusDot(phaseColor(statuses[p.id]?.phase))
                        }
                        Muted(if (i == 0) "Connects directly" else "Goes through number $i", lines = 1)
                    }
                    if (entries.size > 1) {
                        IconAction(TnIcons.Close, "Take ${p.displayName} out", { change(entries.filter { it.id != e.id }) }, size = Ds.controlSmall)
                        handle()
                    }
                }
            }
        }
        Line(Modifier.padding(start = 56.dp))
        Stop(TnIcons.Globe, "Internet")
        Line()
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Segmented(listOf("Whole phone (VPN)", "Proxy only"), if (vpn) 0 else 1, { change(entries, asVpn = it == 0) })
            if (!vpn) Muted("Only apps that you point at its SOCKS5 proxy use it. Its port is on the connection's page.")
            if (draft != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TonalButton(onClick = { draft = null }, modifier = Modifier.weight(1f)) { Text("Undo") }
                PrimaryButton(onClick = { onApply(entries) }, modifier = Modifier.weight(1f)) { Text("Apply and reconnect") }
            }
        }
    }

    if (adding) {
        val taken = entries.mapTo(HashSet()) { it.id }
        ConnectionSheet("Add to the order", { adding = false }, vault.shownProfiles.filter { !it.isKeyhan && it.id !in taken }, chosen = null) { p ->
            adding = false
            // Before the last one, which is where the traffic comes out: that stays as it was.
            change(entries.dropLast(1) + ChainEntry(p.id) + entries.takeLast(1))
        }
    }
}

@Composable
private fun Stop(icon: ImageVector, name: String) {
    Row(Modifier.padding(horizontal = 14.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) { Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
        Muted(name)
    }
}

fun phaseColor(phase: Phase?) = when (phase) {
    Phase.CONNECTED -> StatusColors.Good
    Phase.ERROR -> StatusColors.Bad
    Phase.CONNECTING, Phase.RECONNECTING -> StatusColors.Warn
    else -> StatusColors.Off
}

/** One saved connection. [onUse] connects it, in the place of the one that is last in the order. */
@Composable
private fun ConnectionRow(p: Profile, vault: Vault, st: TunnelStatus?, now: Long, beside: Boolean, onClick: () -> Unit, onUse: () -> Unit) {
    val tests by ConnectionTests.results.collectAsState()
    val checking by IpChecks.checking.collectAsState()
    val errors by IpChecks.errors.collectAsState()
    val place = vault.chain.indexOfFirst { it.id == p.id }
    val runs = place >= 0 || beside
    val exit = vault.exitIps[p.id]
    val apps = vault.appRoutes.appsOf(p.id)
    val test = tests[p.id]
    Panel(onClick = onClick, color = if (runs) Fill.active else Fill.panel, padding = PaddingValues(start = 12.dp, end = 10.dp, top = 10.dp, bottom = 10.dp), spacing = 6.dp) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Badge(p, exit, 36.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(p.displayName, Modifier.weight(1f, fill = false), fontWeight = FontWeight.Medium, fontSize = Ds.textName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    when (test) {
                        TestResult.Running -> Tag("…", mono = true)
                        is TestResult.Ok -> Tag("${test.ms} ms", if (test.ms < 600) Tone.Good else Tone.Warn, mono = true)
                        is TestResult.Failed -> Tag("No answer", Tone.Bad)
                        null -> {}
                    }
                    NetTag(p.net)
                }
                if (runs) statusView(st, true, now).let { Muted(it.text, color = it.color, lines = 1) }
                else Muted(p.address, lines = 1)
                when {
                    p.id in checking -> Muted("Checking the address…", lines = 1)
                    exit != null -> Muted(listOf(exit.ip, exit.countryName).filter { it.isNotEmpty() }.joinToString(" · "), lines = 1)
                    errors[p.id] != null -> Muted("Address not found: ${errors[p.id]}", color = StatusColors.Bad, lines = 1)
                }
            }
            when {
                beside -> Tag(if (apps.isEmpty()) "For sites" else "For apps", Tone.Accent)
                place >= 0 -> Tag(if (vault.chain[place].vpn) "VPN" else "Proxy", if (vault.chain[place].vpn) Tone.Solid else Tone.Accent)
                else -> DsButton(onClick = onUse, small = true) { Text(if (vault.chain.isEmpty()) "Connect" else "Switch") }
            }
        }
        if (!runs) {
            if (test is TestResult.Failed) Muted("Test: ${test.message}", color = StatusColors.Bad, lines = 2)
            else if (st?.phase == Phase.ERROR) Muted(st.message, color = StatusColors.Bad, lines = 2)
        }
        if (apps.isNotEmpty()) AppIconStack(apps, max = 8, size = 22.dp)
    }
}

@Composable
private fun SubscriptionRow(sub: Subscription, picked: Int, updating: Boolean, now: Long, onClick: () -> Unit) {
    val failed = !updating && sub.error.isNotBlank()
    Panel(onClick = onClick, padding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(TnIcons.Stack, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f)) {
                Text(sub.displayName, fontWeight = FontWeight.Medium, fontSize = Ds.textName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Muted(
                    when {
                        updating -> "Updating…"
                        failed -> sub.error
                        sub.nodes.isEmpty() -> "Not updated yet"
                        else -> "${sub.nodes.size} servers, $picked picked · updated ${formatAgo(sub.updatedAt, now)}"
                    },
                    color = if (failed) StatusColors.Bad else MaterialTheme.colorScheme.onSurfaceVariant, lines = 1,
                )
            }
            if (updating) Spinner()
            else Icon(TnIcons.ChevronDown, null, Modifier.size(18.dp).rotate(-90f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (sub.total > 0) UsageBar(sub, now, compact = true)
    }
}

@Composable
fun SearchField(query: String, hint: String, onQuery: (String) -> Unit) = Field(
    value = query,
    onValueChange = onQuery,
    placeholder = { Text(hint) },
    trailingIcon = {
        if (query.isNotEmpty()) IconAction(TnIcons.Close, "Clear", { onQuery("") }, size = Ds.controlSmall)
        else Icon(TnIcons.Search, null, modifier = Modifier.size(18.dp))
    },
    singleLine = true,
    modifier = Modifier.fillMaxWidth(),
)

@Composable
private fun MenuSheet(title: String, onDismiss: () -> Unit, content: @Composable () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = Ds.screen, end = Ds.screen, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(Ds.gapM),
        ) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = Ds.textTitle, modifier = Modifier.padding(start = 2.dp, bottom = 2.dp))
            content()
        }
    }
}

@Composable
private fun MenuOption(icon: ImageVector, title: String, text: String, onClick: () -> Unit) {
    Panel(color = Fill.inset, padding = PaddingValues(0.dp)) {
        ListRow(
            title, text, Modifier.clickable(role = Role.Button, onClick = onClick).padding(horizontal = 14.dp, vertical = 9.dp),
            leading = { Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary) },
        )
    }
}

/** Asks what to add: a link (most people), a file, or a server to sign in to. */
@Composable
private fun AddSheet(keyhan: Boolean, onDismiss: () -> Unit, onSubscription: () -> Unit, onPick: (Kind) -> Unit, onImport: () -> Unit) {
    MenuSheet("Add a connection", onDismiss) {
        MenuOption(TnIcons.Paste, "Import from clipboard", "Links of any kind, one or many, or the text of an .ovpn or .conf file") { onImport() }
        MenuOption(TnIcons.Stack, "V2Ray subscription", "A link from your provider with all of its servers") { onSubscription() }
        Caption("One connection", Modifier.padding(start = 2.dp, top = 4.dp))
        val kinds = listOf(
            Triple(Kind.XRAY, "V2Ray", "A vless://, vmess://, trojan:// or ss:// link"),
            Triple(Kind.OPENVPN, "OpenVPN", "Choose or paste an .ovpn file"),
            Triple(Kind.WIREGUARD, "WireGuard or AmneziaWG", "A .conf file or a wireguard:// link"),
            Triple(Kind.ANYCONNECT, "Cisco AnyConnect or ocserv", "With a username and password"),
            Triple(Kind.IKEV2, "IKEv2", "With a password or a pre-shared key"),
            Triple(Kind.L2TP, "L2TP or L2TP/IPsec", "With a password, and usually a pre-shared key"),
            Triple(Kind.SSTP, "SSTP", "Microsoft's VPN over HTTPS"),
            Triple(Kind.SSH, "SSH server", "Your own server, with a password or key"),
        ) + if (keyhan) listOf(Triple(Kind.KEYHAN, "Keyhan VPN", "Your company's licence file (.usf)")) else emptyList()
        Rows(
            kinds.map { (kind, title, text) ->
                @Composable {
                    ListRow(
                        title, text, Modifier.clickable(role = Role.Button) { onPick(kind) }.padding(horizontal = 12.dp, vertical = 8.dp),
                        leading = { Badge(Profile(kind = kind), null, 32.dp) },
                    )
                }
            },
        )
    }
}
