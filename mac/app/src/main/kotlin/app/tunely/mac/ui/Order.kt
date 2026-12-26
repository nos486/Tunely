package app.tunely.mac.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.data.ChainEntry
import app.tunely.data.Store
import app.tunely.data.Vault
import app.tunely.mac.MacHost
import app.tunely.service.Phase
import app.tunely.service.TunnelHub
import app.tunely.ui.Badge
import app.tunely.ui.Reorderable
import app.tunely.ui.TnIcons

/**
 * The connections that this Mac's traffic goes through, in order, to move, add and remove. While it isn't
 * connected a change is saved at once; otherwise it waits for "Apply", because they have to connect again.
 */
@Composable
internal fun OrderCard(host: MacHost, actions: Actions) {
    val vault by Store.vault.collectAsState()
    val statuses by TunnelHub.status.collectAsState()
    val on = vault.vpnEntry != null
    var draft by remember(vault.chain, on) { mutableStateOf<List<ChainEntry>?>(null) }
    val focus = focus(vault, host, actions.chosen) ?: return
    val entries = vault.runnable(draft ?: orderOf(vault, host, focus))
    if (entries.isEmpty()) return
    fun profile(id: String) = vault.profiles.firstOrNull { it.id == id }

    fun change(new: List<ChainEntry>) {
        val next = new.mapIndexed { i, e -> e.copy(vpn = i == new.lastIndex) }
        if (on) draft = next.takeIf { it != vault.chain }
        else {
            actions.chosen = next.last().id
            actions.save { Store.setPlan(next) }
        }
    }

    Panel(padding = PaddingValues(0.dp)) {
        Column {
            Row(Modifier.padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Heading("Order")
                    Note(if (draft == null) "This Mac's traffic goes through these from top to bottom" else "Not in use yet: they have to connect again")
                }
                if (draft != null) {
                    Action("Undo") { draft = null }
                    Action("Apply and reconnect", strong = true) { actions.run(entries) }
                }
                val taken = entries.mapTo(HashSet()) { it.id }
                val more = vault.shownProfiles.filter { it.id !in taken && !it.isKeyhan && runnable(it, host) }
                // Keyhan goes directly, and carries no other connection.
                if (more.isNotEmpty() && entries.none { profile(it.id)?.isKeyhan == true }) MenuOf({
                    // Before the last one, which is where the traffic comes out: that stays as it was.
                    more.map { p -> MenuChoice(p.displayName, kindName(p)) { change(entries.dropLast(1) + ChainEntry(p.id) + entries.takeLast(1)) } }
                }) { open -> Action("Add", icon = TnIcons.Plus, onClick = open) }
            }
            Stop(TnIcons.Laptop, "This Mac")
            Reorderable(entries, { it.id }, { e -> profile(e.id)?.displayName.orEmpty() }, { change(it) }, 30.dp) { i, e, handle ->
                val p = profile(e.id) ?: return@Reorderable
                Column(Modifier.background(MaterialTheme.colorScheme.surface)) {
                    Box(Modifier.padding(start = 56.dp)) { Line() }
                    Row(Modifier.height(48.dp).padding(start = 16.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(26.dp).background(accent.copy(alpha = 0.13f), CircleShape), contentAlignment = Alignment.Center) {
                            Text("${i + 1}", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = accent)
                        }
                        Column(Modifier.weight(1f).padding(start = 14.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                                Text(p.displayName, Modifier.weight(1f, fill = false), fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Tag(kindName(p))
                                if (on && draft == null) Dot(phaseColor(statuses[p.id]?.phase))
                            }
                            Note(if (i == 0) "Connects directly" else "Goes through number $i", lines = 1)
                        }
                        if (entries.size > 1) {
                            IconAction(TnIcons.Close, "Take ${p.displayName} out") { change(entries.filter { it.id != e.id }) }
                            handle()
                        }
                    }
                }
            }
            Box(Modifier.padding(start = 56.dp)) { Line() }
            Stop(TnIcons.Globe, "Internet")
        }
    }
}

@Composable
private fun Stop(icon: ImageVector, name: String) {
    Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(Modifier.size(26.dp), contentAlignment = Alignment.Center) { Icon(icon, null, Modifier.size(17.dp), tint = muted) }
        Note(name)
    }
}

@Composable
private fun phaseColor(phase: Phase?): Color = when (phase) {
    Phase.CONNECTED -> Status.Good
    Phase.ERROR -> Status.Bad
    Phase.CONNECTING, Phase.RECONNECTING -> Status.Warn
    else -> Status.Off
}

/** The saved connections, to drag into another order. */
@Composable
internal fun SortCard(vault: Vault, actions: Actions) {
    Panel(padding = PaddingValues(0.dp)) {
        Reorderable(vault.profiles, { it.id }, { it.displayName }, { new -> actions.save { Store.setOrder(new.map { it.id }) } }, 30.dp) { i, p, handle ->
            Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)) {
                if (i > 0) Line()
                Row(Modifier.padding(start = 16.dp, end = 12.dp, top = 7.dp, bottom = 7.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Badge(p, vault.exitIps[p.id], 28.dp)
                    Text(p.displayName, Modifier.weight(1f), fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    handle()
                }
            }
        }
    }
}
