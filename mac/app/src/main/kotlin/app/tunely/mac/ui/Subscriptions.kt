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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tunely.data.Kind
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.data.SubNode
import app.tunely.data.Subscription
import app.tunely.data.Vault
import app.tunely.service.ConnectionTests
import app.tunely.service.SubscriptionUpdater
import app.tunely.service.TestResult
import app.tunely.ssh.formatBytes
import app.tunely.ui.TnIcons
import java.text.DateFormat
import java.util.Date

/** The V2Ray subscriptions, at the end of the connections. */
internal fun LazyListScope.subscriptions(vault: Vault, updating: Set<String>, actions: Actions, onAdd: () -> Unit) {
    item(key = "subs") {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.weight(1f)) { Caption("Subscriptions") }
            if (vault.subscriptions.isNotEmpty()) Action(if (updating.isEmpty()) "Update all" else "Updating…", enabled = updating.isEmpty()) { SubscriptionUpdater.updateAll() }
            Action("Add", onClick = onAdd)
        }
    }
    if (vault.subscriptions.isEmpty()) item(key = "nosubs") { Note("A link from your provider with all of its servers. You pick which of them are in your list.") }
    items(vault.subscriptions, key = { "sub-${it.id}" }) { sub ->
        val picked = vault.profiles.count { it.subId == sub.id }
        Panel(onClick = { actions.open(Over.Servers(sub.id)) }, padding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(TnIcons.Stack, null, Modifier.size(20.dp), tint = accent)
                Column(Modifier.weight(1f)) {
                    Text(sub.displayName, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (sub.id in updating) Note("Updating…", lines = 1)
                    else if (sub.error.isNotEmpty()) Note(sub.error, Status.Bad, lines = 1)
                    else Note(facts(sub, picked), lines = 1)
                }
                Icon(TnIcons.ChevronDown, null, Modifier.size(16.dp).rotate(-90f), tint = muted)
            }
        }
    }
}

/** Asks for a new subscription, and opens it. */
@Composable
internal fun NewSubscription(actions: Actions, onClose: () -> Unit) {
    val new = remember { Subscription(url = clipboard().trim().takeIf { it.startsWith("http") && '\n' !in it }.orEmpty()) }
    SubscriptionSheet(new, onClose) { name, url ->
        onClose()
        actions.save {
            val id = Store.addSubscription(name, url).id
            SubscriptionUpdater.update(id)
            actions.open(Over.Servers(id))
        }
    }
}

/** The servers of one subscription. Those picked are among the connections, and follow updates. */
@Composable
fun ServersPage(id: String, actions: Actions) {
    val vault by Store.vault.collectAsState()
    val updating by SubscriptionUpdater.updating.collectAsState()
    val tests by ConnectionTests.results.collectAsState()
    val testing by ConnectionTests.running.collectAsState()
    var editing by remember { mutableStateOf(false) }
    val sub = vault.subscriptions.firstOrNull { it.id == id }
    if (sub == null) {
        LaunchedEffect(Unit) { actions.back() }
        return
    }
    PageFrame(sub.displayName, facts(sub, vault.profiles.count { it.subId == id }), onBack = actions::back, actions = {
        Action("Test all", enabled = !testing && sub.nodes.isNotEmpty(), icon = TnIcons.Pulse) { ConnectionTests.runFor(sub.nodes.map { testProfile(sub, it) }) }
        Action(if (id in updating) "Updating…" else "Update", enabled = id !in updating, icon = TnIcons.Refresh) { SubscriptionUpdater.update(id) }
        MenuOf({
            listOf(
                MenuChoice("Edit", icon = TnIcons.Edit) { editing = true },
                MenuChoice("Copy link", icon = TnIcons.Copy) { actions.copy(sub.url) },
                null,
                MenuChoice("Delete", icon = TnIcons.Trash, color = Color(0xFFEF4444)) {
                    actions.confirm("Delete ${sub.displayName}?", "The servers picked from it leave your connections, and those that run stop.", "Delete") {
                        Store.subscriptionProfiles(id).filter { it.active }.forEach { actions.tunnels.stop(it.id) }
                        actions.save { Store.deleteSubscription(id) }
                    }
                },
            )
        }) { open -> IconAction(TnIcons.More, "More", onClick = open) }
    }, scroll = false) {
        if (sub.error.isNotEmpty()) Banner(sub.error, Status.Bad)
        if (sub.nodes.isEmpty()) Note(if (id in updating) "Getting its servers…" else "It has no servers yet")
        else Note("Switch on the servers that you want among your connections.")
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(sub.nodes, key = { it.link }) { n ->
                val picked = vault.profiles.firstOrNull { it.subId == sub.id && it.xrayLink == n.link }
                Panel(active = picked != null, padding = PaddingValues(horizontal = 14.dp, vertical = 9.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(n.name, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Note("${n.protocol.uppercase()}  ·  ${n.host}:${n.port}", lines = 1)
                        }
                        when (val t = tests[testId(sub, n)]) {
                            is TestResult.Ok -> Tag("${t.ms} ms", if (t.ms < 600) Status.Good else Status.Warn)
                            is TestResult.Failed -> Tag("No answer", Status.Bad)
                            TestResult.Running -> Note("Testing…")
                            null -> {}
                        }
                        Switch(picked != null) { on ->
                            if (on) actions.save { Store.pickNode(sub.id, n) }
                            else if (picked != null) {
                                if (picked.active) actions.tunnels.stop(picked.id)
                                actions.save { Store.delete(picked.id) }
                            }
                        }
                    }
                }
            }
        }
    }
    if (editing) SubscriptionSheet(sub, { editing = false }) { name, url ->
        editing = false
        actions.save {
            Store.editSubscription(id, name, url)
            SubscriptionUpdater.update(id)
        }
    }
}

@Composable
private fun SubscriptionSheet(sub: Subscription, onClose: () -> Unit, onSave: (String, String) -> Unit) {
    var name by remember { mutableStateOf(sub.name) }
    var url by remember { mutableStateOf(sub.url) }
    Sheet("V2Ray subscription", onClose, {
        Action("Cancel", onClick = onClose)
        Action("Save", strong = true, enabled = url.trim().startsWith("http")) { onSave(name, url) }
    }) {
        Field("Link", url, { url = it }, Modifier.fillMaxWidth(), hint = "https://")
        Field("Name", name, { name = it }, Modifier.fillMaxWidth(), hint = "Optional")
    }
}

private fun facts(s: Subscription, picked: Int): String {
    val date = DateFormat.getDateInstance(DateFormat.MEDIUM)
    return listOfNotNull(
        "${s.nodes.size} servers, $picked picked",
        if (s.total > 0) "${formatBytes(s.upload + s.download)} of ${formatBytes(s.total)} used" else null,
        if (s.expire > 0) "until ${date.format(Date(s.expire * 1000))}" else null,
        if (s.updatedAt > 0) "updated ${date.format(Date(s.updatedAt))}" else null,
    ).joinToString("  ·  ")
}

private fun testId(sub: Subscription, n: SubNode) = "sub:${sub.id}:${n.link.hashCode()}"

private fun testProfile(sub: Subscription, n: SubNode) = Profile(id = testId(sub, n), kind = Kind.XRAY, name = n.name, host = n.host, port = n.port, xrayLink = n.link)
