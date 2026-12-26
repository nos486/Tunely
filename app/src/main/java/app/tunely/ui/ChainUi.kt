package app.tunely.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.tunely.data.Kind
import app.tunely.data.Profile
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

/**
 * The two ways to start a connection, [topName] is the connection it
 * would go through, if the chain is running.
 */
@Composable
fun StartButtons(topName: String?, onStart: (vpn: Boolean) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            when {
                topName != null -> "Starts on top of $topName"
                else -> "Proxy: other apps and connections can use it. VPN: the whole phone uses it."
            },
            fontSize = Ds.textMeta,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TonalButton(onClick = { onStart(false) }, modifier = Modifier.weight(1f)) { Text("Proxy") }
            PrimaryButton(onClick = { onStart(true) }, modifier = Modifier.weight(1f)) { Text("VPN") }
        }
    }
}

@Composable
fun ModeChip(vpn: Boolean, st: TunnelStatus?) {
    // Short, so a row keeps its room for the name: "VPN" or "Proxy :10808".
    val port = st?.proxyPort?.takeIf { it > 0 }
    Tag(if (vpn) "VPN" else "Proxy" + (port?.let { " :$it" } ?: ""), tone = if (vpn) Tone.Solid else Tone.Accent)
}
