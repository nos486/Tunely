package app.tunely.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tunely.data.Store
import app.tunely.service.Phase
import app.tunely.service.TunnelHub
import app.tunely.ssh.formatBytes
import app.tunely.vpn.AppRouter

/** Top bar buttons of a saved connection's settings: its status page, delete, then [save]. */
@Composable
fun RowScope.EditorActions(isNew: Boolean, onStatus: () -> Unit, onDelete: () -> Unit, save: @Composable () -> Unit) {
    if (!isNew) {
        IconAction(TnIcons.Pulse, "Status", onStatus)
        IconAction(TnIcons.Trash, "Delete", onDelete, tint = StatusColors.Bad)
    }
    save()
}

/**
 * One line at the top of a connection's settings while it runs: its state and traffic.
 * Tapping it opens the status page.
 */
@Composable
fun RunningStrip(id: String, onClick: () -> Unit) {
    val vault by Store.vault.collectAsState()
    val statuses by TunnelHub.status.collectAsState()
    val position = vault.chain.indexOfFirst { it.id == id }
    val forApps = id in AppRouter.beside(vault)
    if (position < 0 && !forApps) return
    val st = statuses[id]
    val now = rememberNow()
    val sv = statusView(st, true, now)
    Panel(onClick = onClick, color = Fill.active, padding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatusDot(sv.color)
            Text(
                (if (forApps) (if (vault.chain.isEmpty()) "Only for some apps" else "Next to the VPN") else "#${position + 1}") + " · ${sv.text}",
                color = sv.color,
                fontSize = Ds.textMeta,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (st?.phase == Phase.CONNECTED) {
                Text(
                    "↑${formatBytes(st.sent)}  ↓${formatBytes(st.received)}",
                    fontFamily = Mono, fontSize = Ds.textMono, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
