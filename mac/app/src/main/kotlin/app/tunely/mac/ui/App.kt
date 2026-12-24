package app.tunely.mac.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.data.Level
import app.tunely.data.LogBus
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.mac.MacHost
import app.tunely.mac.Tunnels
import app.tunely.mac.Updates
import app.tunely.service.SubscriptionUpdater
import app.tunely.service.TunnelHub
import kotlinx.coroutines.delay
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.text.SimpleDateFormat
import java.util.Date

enum class Page(val title: String) { CONNECTIONS("Connections"), SUBSCRIPTIONS("Subscriptions"), RULES("Rules"), LOG("Log"), SETTINGS("Settings") }

/** What a page can do besides showing itself. */
class Actions(
    val tunnels: Tunnels,
    /** Opens the form for a connection, saved or new. */
    val edit: (Profile) -> Unit,
    /** Shows a short message for a moment. */
    val say: (String) -> Unit,
) {
    /** Runs a change of the saved data. Saving can fail, when the keychain is locked for example. */
    fun save(change: () -> Unit) = try {
        change()
    } catch (e: Exception) {
        say("Not saved: ${e.message ?: e.javaClass.simpleName}")
    }
}

@Composable
fun App(host: MacHost, tunnels: Tunnels, problem: String? = null, first: Page = Page.CONNECTIONS, updates: Updates? = null) {
    val theme by Store.theme.collectAsState()
    var page by remember { mutableStateOf(first) }
    var editing by remember { mutableStateOf<Profile?>(null) }
    var message by remember { mutableStateOf("") }
    val actions = remember { Actions(tunnels, edit = { editing = it }, say = { message = it }) }
    LaunchedEffect(message) {
        if (message.isNotEmpty()) {
            delay(5_000)
            message = ""
        }
    }

    Look(theme) {
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
                Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Image(TunnelIcon.painter(MaterialTheme.colorScheme.primary), null, Modifier.size(20.dp))
                    Heading("Tunely")
                    Spacer(Modifier.weight(1f))
                    Choice(Page.entries.map { it to it.title }, page) {
                        page = it
                        editing = null
                    }
                }
                if (problem != null) Box(Modifier.padding(bottom = 8.dp)) {
                    Note("Saved connections can't be opened, and new ones can't be saved. $problem", MaterialTheme.colorScheme.error)
                }
                if (updates != null && page != Page.SETTINGS) UpdateNote(updates)
                val now = editing
                when {
                    now != null -> Editor(now, actions) { editing = null }
                    page == Page.CONNECTIONS -> Connections(host, actions)
                    page == Page.SUBSCRIPTIONS -> SubscriptionsPage(actions)
                    page == Page.RULES -> RulesPage(actions)
                    page == Page.LOG -> LogPage(actions)
                    page == Page.SETTINGS -> SettingsPage(host, actions, updates)
                }
            }
            if (message.isNotEmpty()) Box(
                Modifier.align(Alignment.BottomCenter).padding(16.dp).background(MaterialTheme.colorScheme.onSurface, RoundedCornerShape(10.dp)).padding(horizontal = 14.dp, vertical = 8.dp),
            ) { Text(message, color = MaterialTheme.colorScheme.surface, fontSize = 12.sp) }
        }
        Questions(host, actions)
    }
}

/** What a server asks while signing in, and a server that is not the one it was. */
@Composable
private fun Questions(host: MacHost, actions: Actions) {
    val questions by host.questions.collectAsState()
    val q = questions.firstOrNull()
    when {
        q == null -> {}
        q.told -> AlertDialog(
            onDismissRequest = {},
            title = { Text(q.title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(q.hint)
                    if (q.copy.isNotEmpty()) SelectionContainer { Text(q.copy, fontFamily = FontFamily.Monospace) }
                }
            },
            confirmButton = { Action("OK", strong = true) { q.answer(null) } },
            dismissButton = {
                if (q.copy.isNotEmpty()) Action("Copy") {
                    copy(q.copy)
                    actions.say("Copied")
                }
            },
        )
        q.choices.isNotEmpty() -> AlertDialog(
            onDismissRequest = {},
            title = { Text(q.title) },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { q.choices.forEach { c -> Action(c) { q.answer(c) } } } },
            confirmButton = {},
            dismissButton = { Action("Cancel") { q.answer(null) } },
        )
        else -> {
            var text by remember(q) { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = {},
                title = { Text(q.profile.displayName) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (q.hint.isNotBlank()) Text(q.hint)
                        Field(q.title, text, { text = it })
                    }
                },
                confirmButton = { Action("OK", strong = true) { q.answer(text) } },
                dismissButton = { Action("Cancel") { q.answer(null) } },
            )
        }
    }
    val keys by TunnelHub.hostKeyAlerts.collectAsState()
    keys.firstOrNull()?.let { k ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("${k.profileName}: the server's identity changed") },
            text = {
                Text(
                    "${k.alias} has another key than last time. If you did not set the server up again, someone may be in between.\n\n" +
                        "Before: ${k.oldFingerprint}\nNow: ${k.newFingerprint}",
                )
            },
            confirmButton = { Action("Keep blocked", strong = true) { TunnelHub.dismissHostKey(k) } },
            dismissButton = {
                Action("Trust the new key", color = Status.Bad) {
                    actions.save { Store.putKnownHost(k.keyId, k.newKeyBase64) }
                    TunnelHub.dismissHostKey(k)
                }
            },
        )
    }
}

@Composable
private fun SubscriptionsPage(actions: Actions) {
    val vault by Store.vault.collectAsState()
    val updating by SubscriptionUpdater.updating.collectAsState()
    var url by remember { mutableStateOf("") }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item {
            Panel {
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Field("V2Ray subscription link", url, { url = it }, Modifier.weight(1f), hint = "https://")
                    Action("Add", strong = true, enabled = url.trim().startsWith("http")) {
                        actions.save {
                            SubscriptionUpdater.update(Store.addSubscription("", url).id)
                            url = ""
                        }
                    }
                }
            }
        }
        vault.subscriptions.forEach { sub ->
            item(key = sub.id) {
                Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Heading(sub.displayName)
                        if (sub.error.isNotEmpty()) Note(sub.error, Status.Bad)
                        else Note("${sub.nodes.size} servers. Choose the ones to show with your connections")
                    }
                    Action(if (sub.id in updating) "Updating…" else "Update", enabled = sub.id !in updating) { SubscriptionUpdater.update(sub.id) }
                    Action("Delete", color = Status.Bad, enabled = Store.subscriptionProfiles(sub.id).none { it.active }) {
                        actions.save { Store.deleteSubscription(sub.id) }
                    }
                }
            }
            items(sub.nodes, key = { sub.id + it.link }) { n ->
                val picked = vault.profiles.firstOrNull { it.subId == sub.id && it.xrayLink == n.link }
                Panel(active = picked != null) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(n.name, fontWeight = FontWeight.Medium)
                            Note("${n.protocol.uppercase()} · ${n.host}:${n.port}")
                        }
                        if (picked == null) Action("Add") { actions.save { Store.pickNode(sub.id, n) } }
                        else Action("Remove", enabled = !picked.active) { actions.save { Store.delete(picked.id) } }
                    }
                }
            }
        }
        item { Spacer(Modifier.size(12.dp)) }
    }
}

@Composable
private fun LogPage(actions: Actions) {
    val lines by LogBus.lines.collectAsState()
    val clock = remember { SimpleDateFormat("HH:mm:ss") }
    fun text() = lines.joinToString("\n") { "${clock.format(Date(it.time))} ${it.profileName?.let { n -> "$n: " }.orEmpty()}${it.text}" }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            Action("Copy", enabled = lines.isNotEmpty()) {
                copy(text())
                actions.say("Copied")
            }
            Action("Clear", enabled = lines.isNotEmpty()) { LogBus.clear() }
        }
        SelectionContainer {
            LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                items(lines.asReversed()) { l ->
                    val color = when (l.level) {
                        Level.OK -> Status.Good
                        Level.WARN -> Status.Warn
                        Level.ERROR -> Status.Bad
                        Level.INFO -> MaterialTheme.colorScheme.onSurface
                    }
                    Text("${clock.format(Date(l.time))}  ${l.profileName?.let { "$it: " }.orEmpty()}${l.text}", fontFamily = FontFamily.Monospace, fontSize = 11.5.sp, lineHeight = 16.sp, color = color)
                }
            }
        }
    }
}

@Composable
private fun SettingsPage(host: MacHost, actions: Actions, updates: Updates?) {
    val vault by Store.vault.collectAsState()
    val theme by Store.theme.collectAsState()
    val whole by host.wholeMac.collectAsState()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Panel {
            Text("Appearance", fontWeight = FontWeight.Medium)
            Choice(listOf(0 to "Like the Mac", 1 to "Light", 2 to "Dark"), theme) { Store.setTheme(it) }
        }
        Panel {
            Text("Connect this Mac means", fontWeight = FontWeight.Medium)
            Choice(listOf(true to "VPN for every program", false to "Proxy for browsers"), whole) {
                if (vault.running.isEmpty()) host.setWholeMac(it) else actions.say("Stop the connections first")
            }
            Note(
                if (whole) "All of this Mac's traffic goes through the connection. macOS asks for an administrator's password the first time after Tunely opens."
                else "Only programs that follow the Mac's proxy settings, such as Safari and Chrome. It needs no password.",
            )
        }
        Panel {
            Text("While a connection has this Mac's traffic", fontWeight = FontWeight.Medium)
            Toggle("Local network goes direct", "Printers, routers and other devices near you", vault.bypassLan) { on -> actions.save { Store.setBypassLan(on) } }
        }
        Panel {
            Toggle("IPv6", "Off, Tunely uses IPv4 only", vault.ipv6) { on -> actions.save { Store.setIpv6(on) } }
        }
        if (updates != null) UpdatePanel(updates)
        Note("Tunely for the Mac runs V2Ray, SSH and Keyhan connections so far.")
    }
}

fun copy(text: String) = Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)

fun clipboard(): String = runCatching { Toolkit.getDefaultToolkit().systemClipboard.getData(DataFlavor.stringFlavor) as String }.getOrDefault("")
