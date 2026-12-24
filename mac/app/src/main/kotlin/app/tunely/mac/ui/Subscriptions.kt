package app.tunely.mac.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tunely.data.Kind
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.data.SubNode
import app.tunely.data.Subscription
import app.tunely.service.ConnectionTests
import app.tunely.service.SubscriptionUpdater
import app.tunely.service.TestResult
import app.tunely.ssh.formatBytes
import app.tunely.ui.TnIcons
import java.text.DateFormat
import java.util.Date

/** V2Ray subscriptions and their servers. Those picked are among the connections, and follow updates. */
@Composable
fun SubscriptionsPage(actions: Actions) {
    val vault by Store.vault.collectAsState()
    val updating by SubscriptionUpdater.updating.collectAsState()
    val tests by ConnectionTests.results.collectAsState()
    val testing by ConnectionTests.running.collectAsState()
    var editing by remember { mutableStateOf<Subscription?>(null) }
    PageFrame("Subscriptions", "Servers from your V2Ray provider", actions = {
        if (vault.subscriptions.isNotEmpty()) Action("Update all", enabled = updating.isEmpty(), icon = TnIcons.Refresh) { SubscriptionUpdater.updateAll() }
        Action("Add", strong = true, icon = TnIcons.Plus) { editing = Subscription(url = clipboard().trim().takeIf { it.startsWith("http") && '\n' !in it }.orEmpty()) }
    }, scroll = false) {
        if (vault.subscriptions.isEmpty()) Note("Add the link your provider gave you. Tunely lists its servers here, and you choose the ones to keep among your connections.")
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            vault.subscriptions.forEach { sub ->
                item(key = sub.id) {
                    Row(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Heading(sub.displayName)
                            if (sub.error.isNotEmpty()) Note(sub.error, Status.Bad) else Note(facts(sub))
                        }
                        Action("Test all", enabled = !testing && sub.nodes.isNotEmpty()) { ConnectionTests.runFor(sub.nodes.map { testProfile(sub, it) }) }
                        Action(if (sub.id in updating) "Updating…" else "Update", enabled = sub.id !in updating) { SubscriptionUpdater.update(sub.id) }
                        MenuOf({
                            listOf(
                                MenuChoice("Edit", icon = TnIcons.Edit) { editing = sub },
                                MenuChoice("Copy link", icon = TnIcons.Copy) { actions.copy(sub.url) },
                                null,
                                MenuChoice("Delete", icon = TnIcons.Trash, color = androidx.compose.ui.graphics.Color(0xFFEF4444)) {
                                    actions.confirm("Delete ${sub.displayName}?", "The servers picked from it leave your connections, and those that run stop.", "Delete") {
                                        Store.subscriptionProfiles(sub.id).filter { it.active }.forEach { actions.tunnels.stop(it.id) }
                                        actions.save { Store.deleteSubscription(sub.id) }
                                    }
                                },
                            )
                        }) { open -> IconAction(TnIcons.More, "More", onClick = open) }
                    }
                }
                items(sub.nodes, key = { sub.id + it.link }) { n ->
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
    }
    editing?.let { sub -> SubscriptionSheet(sub, { editing = null }) { name, url ->
        editing = null
        actions.save {
            val id = if (Store.subscription(sub.id) == null) Store.addSubscription(name, url).id else sub.id.also { Store.editSubscription(it, name, url) }
            SubscriptionUpdater.update(id)
        }
    } }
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

private fun facts(s: Subscription): String {
    val date = DateFormat.getDateInstance(DateFormat.MEDIUM)
    return listOfNotNull(
        "${s.nodes.size} servers",
        if (s.total > 0) "${formatBytes(s.upload + s.download)} of ${formatBytes(s.total)} used" else null,
        if (s.expire > 0) "until ${date.format(Date(s.expire * 1000))}" else null,
        if (s.updatedAt > 0) "updated ${date.format(Date(s.updatedAt))}" else null,
    ).joinToString("  ·  ")
}

private fun testId(sub: Subscription, n: SubNode) = "sub:${sub.id}:${n.link.hashCode()}"

private fun testProfile(sub: Subscription, n: SubNode) = Profile(id = testId(sub, n), kind = Kind.XRAY, name = n.name, host = n.host, port = n.port, xrayLink = n.link)
