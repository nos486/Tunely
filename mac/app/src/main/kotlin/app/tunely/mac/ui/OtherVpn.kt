package app.tunely.mac.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import app.tunely.Attention
import app.tunely.data.LogBus
import app.tunely.mac.OtherVpn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Says so when another program's VPN has this Mac's traffic. As on Android, but macOS often tells whose it is. */
@Composable
fun OtherVpnNote(onChange: (Boolean) -> Unit, connect: () -> Unit) {
    val seen by Attention.watched.collectAsState()
    var other by remember { mutableStateOf<OtherVpn?>(null) }
    if (seen) LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            var before: Set<String>? = null
            var settled = false
            while (true) {
                val now = OtherVpn.trace()
                // Once more after a change: the VPN gets the traffic a moment after its interface is there.
                if (now != before || !settled) other = OtherVpn.read()
                settled = now == before
                before = now
                delay(LOOK_MS)
            }
        }
    }
    LaunchedEffect(other == null) { onChange(other != null) }
    other?.let { OtherVpnBanner(it, connect) { other = null } }
}

@Composable
internal fun OtherVpnBanner(vpn: OtherVpn, connect: () -> Unit, gone: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember(vpn) { mutableStateOf(false) }
    var stayed by remember(vpn) { mutableStateOf(false) }
    Banner(
        when {
            stayed -> "${vpn.name} is still on. Turn it off in its own app, then connect here."
            vpn.id == null -> "Another VPN is on, and this Mac's traffic goes through it. Turn it off in its own app, then connect here."
            vpn.sure -> "${vpn.name} is on. This Mac's traffic goes through it, not through Tunely."
            else -> "Another VPN is on, probably ${vpn.name}. This Mac's traffic goes through it, not through Tunely."
        },
        Status.Warn,
        if (vpn.id == null || stayed) null else ({
            Action(if (busy) "Turning it off…" else "Turn it off and connect", strong = true, enabled = !busy) {
                busy = true
                scope.launch {
                    val off = withContext(Dispatchers.IO) { OtherVpn.turnOff(vpn) }
                    busy = false
                    if (off) {
                        LogBus.i(null, "${vpn.name} was turned off")
                        gone()
                        connect()
                    } else stayed = true
                }
            }
        }),
    )
}

private const val LOOK_MS = 3_000L
