package app.tunely.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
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
import androidx.compose.ui.text.style.TextAlign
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
import app.tunely.service.TunnelService
import app.tunely.xray.XrayLinks

/**
 * One subscription's servers. Each one can be put in the list of connections (or taken out) with a tap;
 * only those become saved connections. "Test" checks them all first, to help pick.
 */
@Composable
fun SubscriptionScreen(id: String, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val vault by Store.vault.collectAsState()
    val updating by SubscriptionUpdater.updating.collectAsState()
    val tests by ConnectionTests.results.collectAsState()
    val testing by ConnectionTests.running.collectAsState()
    val now = rememberNow()
    val sub = vault.subscriptions.firstOrNull { it.id == id }
    var editOpen by remember { mutableStateOf(false) }
    var deleteOpen by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }

    if (sub == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val busy = id in updating
    val picked = vault.profiles.filter { it.subId == id }
    val pickedLinks = picked.map { it.xrayLink }.toSet()
    // Picked earlier, but the server is gone from the subscription since.
    val orphans = picked.filter { p -> sub.nodes.none { it.link == p.xrayLink } }
    val shown = if (query.isBlank()) sub.nodes else sub.nodes.filter {
        it.name.contains(query, ignoreCase = true) || it.host.contains(query, ignoreCase = true)
    }

    fun unpick(p: Profile) {
        if (p.active) TunnelService.send(ctx, TunnelService.ACTION_STOP, p.id)
        Store.delete(p.id)
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            BackTopBar(sub.displayName, onBack) {
                if (busy) Box(Modifier.size(Ds.control), contentAlignment = Alignment.Center) { Spinner() }
                else IconAction(TnIcons.Refresh, "Update", { SubscriptionUpdater.update(id) })
                IconAction(TnIcons.Edit, "Edit", { editOpen = true })
                IconAction(TnIcons.Trash, "Delete", { deleteOpen = true })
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
            item { InfoPanel(sub, picked.size, busy, now) }
            if (sub.error.isNotBlank() && !busy) item {
                Note(
                    "Update failed: ${sub.error}",
                    Tone.Bad,
                    action = { GhostButton(onClick = { SubscriptionUpdater.update(id) }) { Text("Retry") } },
                )
            }

            if (sub.nodes.isEmpty()) item {
                Text(
                    if (busy) "Downloading the server list…" else "No servers yet. Tap update to download them.",
                    fontSize = Ds.textBody,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 40.dp),
                )
            } else {
                item {
                    Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Caption("Servers")
                        Spacer(Modifier.width(6.dp))
                        Caption("${sub.nodes.size}", color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f))
                        Spacer(Modifier.weight(1f))
                        GhostButton(onClick = { ConnectionTests.runFor(sub.nodes.map { testProfile(sub, it) }) }, enabled = !testing) {
                            Text(if (testing) "Testing…" else "Test all")
                        }
                    }
                }
                item {
                    Text(
                        "Tap a server to add it to your connections. Only the ones you pick are listed there.",
                        fontSize = Ds.textMeta,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp, bottom = 2.dp),
                    )
                }
                if (sub.nodes.size > 8) item {
                    Field(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = { Text("Search servers") },
                        trailingIcon = {
                            if (query.isNotEmpty()) IconAction(TnIcons.Close, "Clear", { query = "" }, size = Ds.controlSmall)
                            else Icon(TnIcons.Search, null, modifier = Modifier.size(18.dp))
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                items(shown, key = { it.link }) { node ->
                    val on = node.link in pickedLinks
                    NodeRow(
                        node = node,
                        on = on,
                        test = tests[testId(sub, node)],
                        onToggle = {
                            if (on) Store.pickedProfile(id, node)?.let { unpick(it) }
                            else Store.pickNode(id, node)
                        },
                    )
                }
                if (shown.isEmpty()) item {
                    Text(
                        "No server matches \"$query\"",
                        fontSize = Ds.textMeta,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                    )
                }
            }

            if (orphans.isNotEmpty()) {
                item { Caption("No longer in this subscription", Modifier.padding(start = 4.dp, top = 10.dp)) }
                items(orphans, key = { "orphan-" + it.id }) { p ->
                    Panel(color = Fill.inset, spacing = 1.dp, padding = PaddingValues(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(p.displayName, fontWeight = FontWeight.Medium, fontSize = Ds.textName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("Still in your connections, with its old link", fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            GhostButton(onClick = { unpick(p) }) { Text("Remove", color = StatusColors.Bad) }
                        }
                    }
                }
            }
        }
    }

    if (editOpen) {
        SubscriptionDialog(
            initial = sub,
            onDismiss = { editOpen = false },
            onSave = { name, url ->
                editOpen = false
                val changed = url != sub.url
                Store.editSubscription(id, name, url)
                if (changed) SubscriptionUpdater.update(id)
            },
        )
    }

    if (deleteOpen) {
        AlertDialog(
            onDismissRequest = { deleteOpen = false },
            properties = SafeDialog,
            title = { Text("Delete ${sub.displayName}?") },
            text = {
                Text(
                    if (picked.isEmpty()) "The subscription link and its server list are removed."
                    else "Its ${picked.size} server(s) in your connections are removed too, and stopped if running.",
                )
            },
            confirmButton = {
                GhostButton(onClick = {
                    deleteOpen = false
                    picked.filter { it.active }.forEach { TunnelService.send(ctx, TunnelService.ACTION_STOP, it.id) }
                    Store.deleteSubscription(id)
                    Toast.makeText(ctx, "Subscription deleted", Toast.LENGTH_SHORT).show()
                }) { Text("Delete", color = StatusColors.Bad) }
            },
            dismissButton = { GhostButton(onClick = { deleteOpen = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun InfoPanel(sub: Subscription, picked: Int, busy: Boolean, now: Long) {
    Panel(spacing = 8.dp) {
        Text(
            sub.url,
            fontFamily = Mono,
            fontSize = Ds.textMono,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(Ds.gapS), verticalAlignment = Alignment.CenterVertically) {
            Tag("${sub.nodes.size} servers")
            Tag("$picked picked", if (picked > 0) Tone.Accent else Tone.Neutral)
            Spacer(Modifier.weight(1f))
            Text(
                when {
                    busy -> "Updating…"
                    sub.updatedAt == 0L -> "Never updated"
                    else -> "Updated ${formatAgo(sub.updatedAt, now)}"
                },
                fontSize = Ds.textMeta,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (sub.total > 0) UsageBar(sub, now)
    }
}

@Composable
private fun NodeRow(node: SubNode, on: Boolean, test: TestResult?, onToggle: () -> Unit) {
    val summary = remember(node.link) { runCatching { XrayLinks.parse(node.link).summary() }.getOrDefault(node.protocol.uppercase()) }
    Panel(
        onClick = onToggle,
        color = if (on) Fill.active else Fill.panel,
        spacing = 1.dp,
        padding = PaddingValues(start = 12.dp, end = 12.dp, top = 9.dp, bottom = 9.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        node.name,
                        fontWeight = FontWeight.Medium,
                        fontSize = Ds.textName,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    when (test) {
                        TestResult.Running -> Tag("…", mono = true)
                        is TestResult.Ok -> Tag("${test.ms} ms", Tone.Good, mono = true)
                        is TestResult.Failed -> Tag("failed", Tone.Bad)
                        null -> {}
                    }
                }
                Text(
                    "$summary · ${node.host}:${node.port}",
                    fontFamily = Mono,
                    fontSize = Ds.textMono,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(10.dp))
            CheckMark(on)
        }
    }
}

private fun testId(sub: Subscription, node: SubNode) = "sub:${sub.id}:${node.link.hashCode()}"

/** A throwaway connection for testing [node] without saving it. */
private fun testProfile(sub: Subscription, node: SubNode) = Profile(
    id = testId(sub, node),
    kind = Kind.XRAY,
    name = node.name,
    host = node.host,
    port = node.port,
    xrayLink = node.link,
)
