package app.tunely.mac.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import app.tunely.Attention
import app.tunely.data.ChainEntry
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

/** [Vault.plan] with [p] at its end, as what has the Mac's traffic. Keyhan carries no other connection, and goes through none. */
fun Vault.planTo(p: Profile): List<ChainEntry> {
    val before = if (p.isKeyhan) emptyList() else plan.dropLast(1).filter { e -> e.id != p.id && shownProfiles.any { it.id == e.id && !it.isKeyhan } }
    return before.map { it.copy(vpn = false) } + ChainEntry(p.id, vpn = true)
}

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
