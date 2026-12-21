package app.tunely.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.data.ChainEntry
import app.tunely.data.Profile
import app.tunely.service.Phase
import app.tunely.service.TunnelStatus

/** "V2Ray" or "SSH". */
fun Profile.kindLabel(): String = if (isXray) "V2Ray" else "SSH"

/** "Proxy · 127.0.0.1:10809" or "VPN". */
fun modeLabel(vpn: Boolean, st: TunnelStatus?): String =
    if (vpn) "VPN" else "Proxy" + (st?.proxyPort?.takeIf { it > 0 }?.let { " · 127.0.0.1:$it" } ?: "")

/**
 * The running chain, first to last. Each connection goes through the one above it in this list;
 * the footer says whether another one can be stacked on top, or whether a VPN closed the chain.
 */
@Composable
fun ChainCard(
    entries: List<Pair<ChainEntry, Profile>>,
    statuses: Map<String, TunnelStatus>,
    onOpen: (String) -> Unit,
    onStopAll: () -> Unit,
) {
    val closed = entries.lastOrNull()?.first?.vpn == true
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Running chain", fontWeight = FontWeight.Bold, fontSize = 17.sp, modifier = Modifier.weight(1f))
                CountBadge(entries.size)
                Spacer(Modifier.width(4.dp))
                TextButton(onClick = onStopAll) { Text("Stop all", color = StatusColors.Bad) }
            }
            ChainStep("This phone", null, null, dim = true)
            entries.forEachIndexed { i, (e, p) ->
                Connector()
                val st = statuses[p.id]
                Row(
                    Modifier.fillMaxWidth().clickable { onOpen(p.id) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    NumberDot(i + 1, statusColor(st))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(p.displayName, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                        Text(
                            "${p.kindLabel()} · ${statusText(st)}",
                            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    ModeChip(e.vpn, st)
                }
            }
            Connector()
            if (closed) {
                Footer(
                    icon = { Icon(Icons.Default.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(18.dp)) },
                    title = "Closed by VPN",
                    text = "All phone traffic goes through this chain. Stop the VPN to start more connections.",
                    color = MaterialTheme.colorScheme.secondaryContainer,
                )
            } else {
                val top = entries.lastOrNull()?.second?.displayName
                Footer(
                    icon = { Icon(Icons.Default.Add, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(18.dp)) },
                    title = "Open for more",
                    text = "Start another connection as Proxy or VPN and it goes through $top.",
                    color = MaterialTheme.colorScheme.primaryContainer,
                )
            }
        }
    }
}

/**
 * The two ways to start a connection, or why it can't start now. [topName] is the connection it
 * would go through, if the chain is running.
 */
@Composable
fun StartButtons(closed: Boolean, topName: String?, onStart: (vpn: Boolean) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            when {
                closed -> "A VPN closes the chain. Stop it to start this one."
                topName != null -> "Starts on top of $topName"
                else -> "Proxy: other apps and connections can use it · VPN: the whole phone uses it"
            },
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { onStart(false) }, enabled = !closed, modifier = Modifier.weight(1f)) { Text("Proxy") }
            Button(onClick = { onStart(true) }, enabled = !closed, modifier = Modifier.weight(1f)) { Text("VPN") }
        }
    }
}

@Composable
fun ModeChip(vpn: Boolean, st: TunnelStatus?) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (vpn) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Text(
            modeLabel(vpn, st),
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            fontFamily = if (vpn) null else Mono,
            fontWeight = FontWeight.Bold,
            fontSize = 11.5.sp,
            color = if (vpn) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
fun CountBadge(n: Int) {
    Box(
        Modifier.size(24.dp).background(MaterialTheme.colorScheme.primary, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text("$n", color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.Bold, fontSize = 12.sp)
    }
}

@Composable
private fun NumberDot(n: Int, color: Color) {
    Box(
        Modifier.size(28.dp).background(color.copy(alpha = 0.16f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text("$n", color = color, fontWeight = FontWeight.Bold, fontSize = 13.sp, textAlign = TextAlign.Center)
    }
}

@Composable
private fun ChainStep(title: String, subtitle: String?, color: Color?, dim: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(28.dp).background(MaterialTheme.colorScheme.surfaceVariant, CircleShape),
            contentAlignment = Alignment.Center,
        ) { Box(Modifier.size(8.dp).background(color ?: MaterialTheme.colorScheme.onSurfaceVariant, CircleShape)) }
        Spacer(Modifier.width(12.dp))
        Column {
            Text(title, fontWeight = FontWeight.Medium, fontSize = 14.sp, color = if (dim) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
            if (subtitle != null) Text(subtitle, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The line between two steps of the chain. */
@Composable
private fun Connector() {
    Box(Modifier.padding(start = 13.dp).width(2.dp).height(10.dp).background(MaterialTheme.colorScheme.outlineVariant))
}

@Composable
private fun Footer(icon: @Composable () -> Unit, title: String, text: String, color: Color) {
    Surface(shape = RoundedCornerShape(14.dp), color = color, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            icon()
            Column {
                Text(title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Text(text, fontSize = 12.5.sp, lineHeight = 17.sp)
            }
        }
    }
}

private fun statusColor(st: TunnelStatus?): Color = when (st?.phase) {
    Phase.CONNECTED -> StatusColors.Good
    Phase.ERROR -> StatusColors.Bad
    Phase.CONNECTING, Phase.RECONNECTING -> StatusColors.Warn
    else -> StatusColors.Off
}

private fun statusText(st: TunnelStatus?): String = when (st?.phase) {
    Phase.CONNECTED -> if (st.latencyMs >= 0) "connected · ${st.latencyMs} ms" else "connected"
    Phase.CONNECTING -> "connecting…"
    Phase.RECONNECTING -> "reconnecting…"
    Phase.ERROR -> "error"
    else -> "starting…"
}
