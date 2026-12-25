package app.tunely.mac.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.Attention
import app.tunely.data.ChainEntry
import app.tunely.data.ExitIp
import app.tunely.data.Kind
import app.tunely.data.Profile
import app.tunely.data.Vault
import app.tunely.mac.SystemRoute
import app.tunely.service.Phase
import app.tunely.service.TunnelStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/** The connection with this Mac's traffic. */
val Vault.vpnEntry: ChainEntry? get() = chain.lastOrNull()?.takeIf { it.vpn }

enum class Mood { OFF, BUSY, ON, BAD }

/** How a connection is doing, in words and a color. */
class StateView(val mood: Mood, val short: String, val text: String, val color: Color)

/** [p] null is a Mac without a VPN. */
@Composable
fun stateOf(p: Profile?, vault: Vault, statuses: Map<String, TunnelStatus>, route: SystemRoute, now: Long = System.currentTimeMillis()): StateView {
    val s = p?.let { statuses[it.id] }
    val runs = p != null && p.id in vault.running
    val system = p != null && vault.vpnEntry?.id == p.id
    val problem = p?.let { route.problems[it.id] }
    return when {
        s?.phase == Phase.ERROR && !runs -> StateView(Mood.BAD, "Stopped", s.message, Status.Bad)
        !runs -> StateView(Mood.OFF, "Not connected", "", Status.Off)
        problem != null -> StateView(Mood.BAD, "VPN problem", problem, Status.Bad)
        s?.phase == Phase.CONNECTED && system && route.ownerId != p?.id -> StateView(Mood.BUSY, "Starting the VPN", "Sending this Mac's traffic through it…", Status.Warn)
        s?.phase == Phase.CONNECTED -> StateView(Mood.ON, "Connected", if (system) "This Mac's traffic goes through it" else "Runs as a proxy", Status.Good)
        s?.phase == Phase.RECONNECTING -> StateView(Mood.BUSY, "Reconnecting", "Trying again in ${((s.nextRetryAt - now) / 1000).coerceAtLeast(0)} s. ${s.lastError}".trim(), Status.Warn)
        s?.phase == Phase.ERROR -> StateView(Mood.BAD, "Failed", s.message, Status.Bad)
        else -> StateView(Mood.BUSY, "Connecting", (s?.message?.ifBlank { null } ?: "Connecting") + "…", Status.Warn)
    }
}

/** The time, once a second while the window is open. */
@Composable
fun rememberNow(): State<Long> {
    val now = remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        // The window keeps its content while it is closed.
        Attention.watched.collectLatest { seen ->
            while (seen) {
                now.longValue = System.currentTimeMillis()
                delay(1_000)
            }
        }
    }
    return now
}

fun duration(ms: Long): String = (ms / 1000).coerceAtLeast(0).let { s ->
    if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

fun kindName(p: Profile): String = when (p.kind) {
    Kind.SSH -> "SSH"
    Kind.XRAY -> p.xrayLink.substringBefore("://").uppercase().let { if (it == "SS") "Shadowsocks" else it }
    Kind.KEYHAN -> "Keyhan"
    Kind.OPENVPN -> "OpenVPN"
    Kind.ANYCONNECT -> "AnyConnect"
    Kind.L2TP -> "L2TP"
    Kind.SSTP -> "SSTP"
    Kind.WIREGUARD -> "WireGuard"
    Kind.IKEV2 -> "IKEv2"
}

/** Two letters for the kind, each with its own tint, or the flag of where it comes out once that is known. */
@Composable
fun Badge(p: Profile, exit: ExitIp?, size: Dp = 34.dp) {
    val (letters, tint) = when (p.kind) {
        Kind.SSH -> ">_" to 0xFF10B981
        Kind.XRAY -> "V2" to 0xFF22A6D6
        Kind.KEYHAN -> "KH" to 0xFFF59E0B
        Kind.OPENVPN -> "OV" to 0xFFF97316
        Kind.ANYCONNECT -> "AC" to 0xFF6366F1
        Kind.L2TP -> "L2" to 0xFF8B5CF6
        Kind.SSTP -> "SS" to 0xFFEC4899
        Kind.WIREGUARD -> "WG" to 0xFFE11D48
        Kind.IKEV2 -> "IK" to 0xFF14B8A6
    }
    val color = Color(tint)
    Box(Modifier.size(size).background(color.copy(alpha = 0.15f), RoundedCornerShape(size * 0.28f)), contentAlignment = Alignment.Center) {
        if (exit != null && exit.flag.isNotEmpty()) Text(exit.flag, fontSize = (size.value * 0.5f).sp)
        else Text(letters, fontSize = (size.value * 0.35f).sp, fontWeight = FontWeight.SemiBold, color = color)
    }
}
