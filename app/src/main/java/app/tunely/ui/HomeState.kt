package app.tunely.ui

import androidx.compose.ui.graphics.Color
import app.tunely.data.Vault
import app.tunely.service.Phase
import app.tunely.service.TunnelStatus
import app.tunely.vpn.AppRouter
import app.tunely.vpn.VpnState

enum class Mood { OFF, BUSY, ON, BAD }

/** How the phone's connection is doing, in words and a color. */
class StateView(val mood: Mood, val short: String, val text: String, val color: Color)

/** The state of the whole chain: it is only as good as its worst connection. */
fun stateOf(vault: Vault, statuses: Map<String, TunnelStatus>, vpn: VpnState, now: Long): StateView {
    fun name(id: String) = vault.profiles.firstOrNull { it.id == id }?.displayName.orEmpty()
    val top = vault.chain.lastOrNull()
    if (top == null) {
        val failed = vault.plan.firstOrNull { statuses[it.id]?.phase == Phase.ERROR }
        return if (failed == null) StateView(Mood.OFF, if (vault.plan.lastOrNull()?.vpn == false) "Not connected" else "VPN not connected", "", StatusColors.Off)
        else StateView(Mood.BAD, "Stopped", "${name(failed.id)}: ${statuses[failed.id]?.message.orEmpty()}", StatusColors.Bad)
    }
    val waiting = vault.chain.firstOrNull { statuses[it.id]?.phase != Phase.CONNECTED }
    val s = waiting?.let { statuses[it.id] }
    val problem = vpn.problems[top.id]
    // Said because it looks as if the internet were broken.
    val held = if (top.vpn && AppRouter.supported) " Until then, nothing goes out." else ""
    return when {
        waiting != null && s?.phase == Phase.ERROR -> StateView(Mood.BAD, "Failed", "${name(waiting.id)}: ${s.message}", StatusColors.Bad)
        waiting != null && s?.phase == Phase.RECONNECTING && s.message.isNotEmpty() -> StateView(Mood.BUSY, s.message, "${name(waiting.id)} may not use another network", StatusColors.Warn)
        waiting != null && s?.phase == Phase.RECONNECTING -> StateView(
            Mood.BUSY, "Reconnecting", "${name(waiting.id)}: again in ${((s.nextRetryAt - now) / 1000).coerceAtLeast(0)} s.$held ${s.lastError}".trim(), StatusColors.Warn,
        )
        waiting != null -> StateView(Mood.BUSY, "Connecting", "To ${name(waiting.id)}…$held", StatusColors.Warn)
        !top.vpn -> StateView(Mood.ON, "Proxy is on", "Only for apps that you point at it", StatusColors.Good)
        problem != null -> StateView(Mood.BAD, "VPN problem", problem, StatusColors.Bad)
        vpn.ownerId != top.id || !vpn.up -> StateView(Mood.BUSY, "Starting the VPN", "Sending the phone's traffic through it…", StatusColors.Warn)
        else -> StateView(Mood.ON, "Connected", "", StatusColors.Good)
    }
}
