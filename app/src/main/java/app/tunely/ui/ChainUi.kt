package app.tunely.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tunely.data.AppRoutes
import app.tunely.data.ChainEntry
import app.tunely.data.Kind
import app.tunely.data.Profile
import app.tunely.service.Phase
import app.tunely.service.TunnelStatus

/** "V2Ray", "SSH", "Keyhan", "OpenVPN", "AnyConnect", "L2TP", "SSTP", "WireGuard" or "IKEv2". */
fun Profile.kindLabel(): String = when (kind) {
    Kind.SSH -> "SSH"
    Kind.XRAY -> "V2Ray"
    Kind.KEYHAN -> "Keyhan"
    Kind.OPENVPN -> "OpenVPN"
    Kind.ANYCONNECT -> "AnyConnect"
    Kind.L2TP -> "L2TP"
    Kind.SSTP -> "SSTP"
    Kind.WIREGUARD -> "WireGuard"
    Kind.IKEV2 -> "IKEv2"
}

/** "Proxy · 127.0.0.1:10809" or "VPN". */
fun modeLabel(vpn: Boolean, st: TunnelStatus?): String =
    if (vpn) "VPN" else "Proxy" + (st?.proxyPort?.takeIf { it > 0 }?.let { " · 127.0.0.1:$it" } ?: "")

/**
 * The running chain, first to last. Each connection goes through the one above it in this list;
 * the last line says whether another one can be stacked on top, or whether a VPN closed the chain.
 */
@Composable
fun ChainCard(
    entries: List<Pair<ChainEntry, Profile>>,
    statuses: Map<String, TunnelStatus>,
    routes: AppRoutes,
    /** Connections running next to the chain, only for the apps or rules given to them. */
    forApps: List<Profile>,
    onOpen: (String) -> Unit,
    onStopAll: () -> Unit,
) {
    val closed = entries.lastOrNull()?.first?.vpn == true
    Panel(color = Fill.active, spacing = 0.dp, padding = PaddingValues(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Running", fontWeight = FontWeight.Medium, fontSize = Ds.textBody, color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(6.dp))
            Tag("${entries.size + forApps.size}", Tone.Solid)
            Spacer(Modifier.weight(1f))
            DsButton(onClick = onStopAll, kind = ButtonKind.Ghost, small = true) {
                Icon(TnIcons.Power, contentDescription = null, tint = StatusColors.Bad, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text("Stop all", color = StatusColors.Bad)
            }
        }
        ChainStep(
            first = true,
            last = false,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
            onClick = null,
        ) {
            Text("This phone", fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        }
        entries.forEachIndexed { i, (e, p) ->
            val st = statuses[p.id]
            ChainStep(first = false, last = i == entries.lastIndex, color = statusColor(st), onClick = { onOpen(p.id) }) {
                Text(
                    p.displayName,
                    fontWeight = FontWeight.Medium,
                    fontSize = Ds.textBody,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    statusText(st),
                    fontSize = Ds.textMeta,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                ModeChip(e.vpn, st)
            }
        }
        Row(Modifier.padding(top = 6.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (closed) TnIcons.Lock else TnIcons.Plus,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(13.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                if (closed && routes.onlyListed) "Closed by VPN: only the apps you gave a connection use it"
                else if (closed && routes.apps.isNotEmpty()) "Closed by VPN: apps without a connection of their own use this chain"
                else if (closed) "Closed by VPN: all phone traffic uses this chain"
                else "Open: the next connection goes through ${entries.lastOrNull()?.second?.displayName}",
                fontSize = Ds.textMeta,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
            )
        }
        forApps.forEachIndexed { i, p ->
            val st = statuses[p.id]
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = if (i == 0) 6.dp else 0.dp)
                    .height(30.dp)
                    .clickable { onOpen(p.id) }
                    .padding(end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.width(14.dp), contentAlignment = Alignment.Center) { StatusDot(statusColor(st)) }
                Spacer(Modifier.width(8.dp))
                Text(
                    p.displayName,
                    fontWeight = FontWeight.Medium,
                    fontSize = Ds.textBody,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    statusText(st),
                    fontSize = Ds.textMeta,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                AppIconStack(routes.appsOf(p.id), max = 4, size = 18.dp)
            }
        }
    }
}

/** One stop on the chain: a dot on a thin vertical line, then [content]. */
@Composable
private fun ChainStep(
    first: Boolean,
    last: Boolean,
    color: Color,
    onClick: (() -> Unit)?,
    content: @Composable RowScope.() -> Unit,
) {
    val line = MaterialTheme.colorScheme.primary.copy(alpha = 0.3f)
    Row(
        Modifier
            .fillMaxWidth()
            .height(30.dp)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(14.dp).fillMaxHeight(), contentAlignment = Alignment.Center) {
            Column(Modifier.fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.width(1.dp).weight(1f).background(if (first) Color.Transparent else line))
                Box(Modifier.width(1.dp).weight(1f).background(if (last) Color.Transparent else line))
            }
            Box(Modifier.size(7.dp).background(color, CircleShape))
        }
        Spacer(Modifier.width(8.dp))
        content()
    }
}

/**
 * The two ways to start a connection, or why it can't start now. [topName] is the connection it
 * would go through, if the chain is running.
 */
@Composable
fun StartButtons(closed: Boolean, topName: String?, onStart: (vpn: Boolean) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            when {
                closed -> "A VPN closes the chain. Stop it to start this one."
                topName != null -> "Starts on top of $topName"
                else -> "Proxy: other apps and connections can use it. VPN: the whole phone uses it."
            },
            fontSize = Ds.textMeta,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TonalButton(onClick = { onStart(false) }, enabled = !closed, modifier = Modifier.weight(1f)) { Text("Proxy") }
            PrimaryButton(onClick = { onStart(true) }, enabled = !closed, modifier = Modifier.weight(1f)) { Text("VPN") }
        }
    }
}

/** The two start buttons, small, for a connection row. */
@Composable
fun StartMini(closed: Boolean, onStart: (vpn: Boolean) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        DsButton(onClick = { onStart(false) }, enabled = !closed, kind = ButtonKind.Tonal, small = true) { Text("Proxy") }
        DsButton(onClick = { onStart(true) }, enabled = !closed, kind = ButtonKind.Primary, small = true) { Text("VPN") }
    }
}

@Composable
fun ModeChip(vpn: Boolean, st: TunnelStatus?) {
    // Short, so a row keeps its room for the name: "VPN" or "Proxy :10808".
    val port = st?.proxyPort?.takeIf { it > 0 }
    Tag(if (vpn) "VPN" else "Proxy" + (port?.let { " :$it" } ?: ""), tone = if (vpn) Tone.Solid else Tone.Accent)
}

@Composable
fun CountBadge(n: Int) {
    Tag("#$n", Tone.Solid)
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
