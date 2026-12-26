package app.tunely.mac.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tunely.data.Kind
import app.tunely.data.Profile
import app.tunely.data.ShareLinks
import app.tunely.data.Store
import app.tunely.data.newId
import app.tunely.mac.MacHost
import app.tunely.mac.Tunnels
import app.tunely.service.ConnectionTests
import app.tunely.service.IpChecks
import app.tunely.service.SubscriptionUpdater
import app.tunely.service.TestResult
import app.tunely.service.TunnelHub
import app.tunely.ui.Badge
import app.tunely.ui.TnIcons
import kotlinx.coroutines.launch
import java.awt.FileDialog
import java.awt.Frame
import java.io.File

/** Everything saved, to start, test and change. */
@Composable
fun ConnectionsPage(host: MacHost, actions: Actions) {
    val vault by Store.vault.collectAsState()
    val testing by ConnectionTests.running.collectAsState()
    val checking by IpChecks.checking.collectAsState()
    val updating by SubscriptionUpdater.updating.collectAsState()
    var search by remember { mutableStateOf("") }
    var sorting by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    val shown = vault.profiles.filter { p -> search.isBlank() || listOf(p.displayName, p.address, kindName(p)).any { it.contains(search.trim(), ignoreCase = true) } }
    val testable = vault.profiles.filter { Tunnels.supported(it) && !it.isKeyhan }
    val count = vault.profiles.size
    PageFrame(
        "VPN", if (count == 0) "" else "$count saved" + if (vault.running.isEmpty()) "" else ", ${vault.running.size} running",
        actions = {
            val on = vault.vpnEntry != null
            val plan = focus(vault, host, actions.chosen)?.let { orderOf(vault, host, it) }
            if (vault.running.isNotEmpty()) Action("Stop all", color = Status.Bad) { actions.tunnels.stopAll() }
            else if (vault.hasLast) Action("Connect again") { actions.tunnels.resume() }
            if (testable.isNotEmpty()) MenuOf({
                listOf(
                    MenuChoice(if (testing) "Testing…" else "Test all", "How fast each one answers", TnIcons.Pulse, enabled = !testing) { ConnectionTests.runFor(testable) },
                    MenuChoice(if (checking.isNotEmpty()) "Checking…" else "Check exit addresses", "Which country each one comes out in", TnIcons.Globe, enabled = checking.isEmpty()) { IpChecks.runFor(testable) },
                )
            }) { open -> Action("Test", icon = TnIcons.Pulse, onClick = open) }
            AddMenu(host, actions, strong = true) { adding = true }
            if (on || plan != null) Switch(on) { if (it) actions.run(plan.orEmpty()) else actions.tunnels.disconnect() }
        },
        scroll = false,
    ) {
        if (count == 0 && vault.subscriptions.isEmpty()) {
            Column(Modifier.fillMaxWidth().padding(top = 90.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(TnIcons.Servers, null, Modifier.size(40.dp), tint = accent)
                Heading("No connections yet")
                Note("Copy links on your phone or from your provider, and choose Paste links.")
                Box(Modifier.padding(top = 8.dp)) { Action("Paste links", strong = true, icon = TnIcons.Paste) { pasteLinks(actions) } }
                Action("Add a V2Ray subscription") { adding = true }
            }
            return@PageFrame
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (count > 0) item(key = "order") { OrderCard(host, actions) }
            if (count > 0) item(key = "saved") {
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) { Caption("Saved") }
                    if (count > 1) Action(if (sorting) "Done" else "Sort") { sorting = !sorting }
                }
            }
            if (sorting) item(key = "sort") { SortCard(vault, actions) }
            else {
                if (count > 6) item(key = "search") { Field("", search, { search = it }, Modifier.fillMaxWidth(), hint = "Search by name, server or kind", icon = TnIcons.Search) }
                items(shown, key = { it.id }) { ConnectionRow(it, host, actions) }
                if (shown.isEmpty() && count > 0) item { Note("Nothing matches \"${search.trim()}\"") }
            }
            subscriptions(vault, updating, actions) { adding = true }
        }
    }
    if (adding) NewSubscription(actions) { adding = false }
}

fun pasteLinks(actions: Actions) {
    val text = clipboard()
    vpnFile(text, "")?.let(actions::edit) ?: add(text, "The clipboard is empty", actions)
}

private fun add(text: String, empty: String, actions: Actions) = actions.save {
    val (added, bad) = if (text.isBlank()) 0 to 0 else Store.importText(text)
    actions.say(
        when {
            text.isBlank() -> empty
            added == 0 -> "There is no link or connection in it that Tunely knows"
            else -> "Added $added" + if (bad > 0) ", skipped $bad line(s)" else ""
        },
    )
}

/** Lets the user choose a file, and adds the connections in it. */
fun importFile(actions: Actions) {
    val file = pickFile("Choose a file with connections") ?: return
    val text = runCatching { if (file.length() > MAX_IMPORT) "" else file.readText() }.getOrDefault("")
    vpnFile(text, file.name)?.let(actions::edit) ?: add(text, "The file could not be read", actions)
}

private const val MAX_IMPORT = 8L shl 20

/** macOS's own dialog. It waits for the user, while the window goes on. */
fun pickFile(title: String, save: String? = null): File? = pickFiles(title, save, several = false).firstOrNull()

fun pickFiles(title: String, save: String? = null, several: Boolean = true): List<File> {
    val d = FileDialog(null as Frame?, title, if (save == null) FileDialog.LOAD else FileDialog.SAVE)
    if (save != null) d.file = save
    d.isMultipleMode = several
    d.isVisible = true
    return d.files.toList()
}

@Composable
private fun AddMenu(host: MacHost, actions: Actions, strong: Boolean, onSubscription: () -> Unit) {
    val scope = rememberCoroutineScope()
    MenuOf({
        listOfNotNull(
            MenuChoice("Paste links", "From the clipboard: V2Ray, WireGuard, Tunely", TnIcons.Paste) { pasteLinks(actions) },
            MenuChoice("Open a file", "An .ovpn or .conf file, or an export from Tunely", TnIcons.Export) { importFile(actions) },
            MenuChoice("V2Ray subscription", "A link from your provider with all of its servers", TnIcons.Stack, onClick = onSubscription),
        ) + null + listOfNotNull(
            MenuChoice("V2Ray", "VLESS, VMess, Trojan, Shadowsocks") { actions.edit(Profile(kind = Kind.XRAY, xrayLink = clipboard().trim().takeIf(app.tunely.xray.XrayLinks::looksLikeLink).orEmpty())) },
            MenuChoice("SSH", "With a password or a key") { actions.edit(Profile(kind = Kind.SSH)) },
        ) + (if (!Tunnels.hasNetstack) emptyList() else listOf(
            MenuChoice("OpenVPN", "With an .ovpn file") { actions.edit(Profile(kind = Kind.OPENVPN)) },
            MenuChoice("WireGuard", "Or AmneziaWG, with a .conf file") { actions.edit(Profile(kind = Kind.WIREGUARD)) },
            MenuChoice("AnyConnect", "Cisco AnyConnect and OpenConnect") { actions.edit(Profile(kind = Kind.ANYCONNECT)) },
            MenuChoice("IKEv2") { actions.edit(Profile(kind = Kind.IKEV2)) },
            MenuChoice("L2TP") { actions.edit(Profile(kind = Kind.L2TP)) },
            MenuChoice("SSTP") { actions.edit(Profile(kind = Kind.SSTP)) },
        )) + listOfNotNull(
            if (host.hasKeyhan && Store.keyhan == null) MenuChoice("Keyhan", "With your company's licence file") { scope.launch { chooseLicence(null, actions)?.let(actions::edit) } } else null,
        )
    }) { open -> Action("Add", strong = strong, icon = TnIcons.Plus, onClick = open) }
}

@Composable
private fun ConnectionRow(p: Profile, host: MacHost, actions: Actions) {
    val vault by Store.vault.collectAsState()
    val statuses by TunnelHub.status.collectAsState()
    val route by host.route.collectAsState()
    val tests by ConnectionTests.results.collectAsState()
    val checking by IpChecks.checking.collectAsState()
    val now by rememberNow()
    val runs = p.id in vault.running
    val state = stateOf(p, vault, statuses, route, now)
    val exit = vault.exitIps[p.id]
    Panel(active = runs, onClick = { actions.open(Over.Details(p.id)) }, padding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Badge(p, exit)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(p.displayName, Modifier.weight(1f, fill = false), fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (vault.vpnEntry?.id == p.id) Tag("This Mac", accent) else if (runs) Tag("Proxy", accent)
                }
                if (state.mood == Mood.OFF) Note(listOfNotNull(p.address, exit?.ip).joinToString("  ·  "), lines = 1)
                else {
                    val via = vault.pathOf(p.id).dropLast(1).lastOrNull()?.let(Store::profile)
                    Note(
                        if (state.mood == Mood.ON) listOfNotNull("Connected", via?.let { "through ${it.displayName}" }).joinToString(" ") + "  ·  " + duration(now - (statuses[p.id]?.since ?: now)) else state.text,
                        state.color, lines = 1,
                    )
                }
            }
            when (val t = tests[p.id]) {
                is TestResult.Ok -> Tag("${t.ms} ms", if (t.ms < 600) Status.Good else Status.Warn)
                is TestResult.Failed -> Tag("No answer", Status.Bad)
                TestResult.Running -> Note("Testing…")
                null -> if (p.id in checking) Note("Checking…")
            }
            when {
                !runnable(p, host) -> Tag("Not in this build")
                runs -> Action("Stop", color = Status.Bad) { actions.tunnels.stop(p.id) }
                else -> Action(if (vault.vpnEntry == null) "Connect" else "Switch", color = accent) { actions.use(p) }
            }
            MenuOf({ choices(p, host, actions, runs) }) { open -> IconAction(TnIcons.More, "More", onClick = open) }
        }
        val apps = vault.appRoutes.appsOf(p.id)
        if (apps.isNotEmpty()) AppIconStack(apps, max = 10, size = 22.dp)
    }
}

/** All that can be done with a connection. */
fun choices(p: Profile, host: MacHost, actions: Actions, runs: Boolean, details: Boolean = true): List<MenuChoice?> {
    val can = runnable(p, host)
    val hasMac = Store.vault.value.vpnEntry?.id == p.id
    return listOfNotNull(
        if (can && !runs) MenuChoice("Start as a proxy only", "Nothing changes on this Mac", TnIcons.Servers) { actions.start(p, system = false) } else null,
        if (can && runs && !hasMac) MenuChoice("Use for this Mac", "All traffic goes through it", TnIcons.Laptop) { actions.start(p, system = true) } else null,
        MenuChoice("Choose apps for it", "They always use it while the VPN is on", TnIcons.Apps) { actions.picking = p.id }.takeIf { can && host.wholeMac.value },
        if (runs) MenuChoice("Reconnect", icon = TnIcons.Refresh) { actions.tunnels.kick(p.id) } else null,
        if (can && !p.isKeyhan) MenuChoice("Test", icon = TnIcons.Pulse) { ConnectionTests.runFor(listOf(p)) } else null,
    ) + null + listOfNotNull(
        if (details) MenuChoice("Details", icon = TnIcons.Logs) { actions.open(Over.Details(p.id)) } else null,
        MenuChoice("Edit", icon = TnIcons.Edit) { actions.edit(p) },
        if (p.isKeyhan) null else MenuChoice("Duplicate", icon = TnIcons.Copy) {
            actions.save { Store.upsert(p.copy(id = newId(), name = "${p.displayName} copy", active = false, proxyPort = 0, subId = "")) }
        },
        if (p.isKeyhan) null else MenuChoice("Copy Tunely link", "Has the password or key in it", TnIcons.Export) {
            actions.copy(ShareLinks.encode(p), "Copied. Send it only to people you trust: the password or key is in it")
        },
        if (p.isXray) MenuChoice("Copy V2Ray link", "For other V2Ray programs", TnIcons.Export) { actions.copy(p.xrayLink) } else null,
    ) + null + MenuChoice("Delete", icon = TnIcons.Trash, color = androidx.compose.ui.graphics.Color(0xFFEF4444)) { actions.delete(p) }
}
