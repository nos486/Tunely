package app.tunely.ui

import android.app.Activity
import android.net.VpnService
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import app.tunely.data.LogBus
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.service.TunnelService

/**
 * Connects a server. If its VPN is on and Android has not allowed Tunely's VPN yet,
 * asks first; the tunnel connects either way, without the VPN if the answer was no.
 */
@Composable
fun rememberConnect(): (Profile) -> Unit {
    val ctx = LocalContext.current
    var pending by remember { mutableStateOf<String?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val id = pending ?: return@rememberLauncherForActivityResult
        pending = null
        if (r.resultCode != Activity.RESULT_OK) LogBus.w(Store.profile(id), "VPN permission not given, connecting without VPN")
        TunnelService.send(ctx, TunnelService.ACTION_START, id)
    }
    return { p ->
        val ask = if (p.vpn) runCatching { VpnService.prepare(ctx) }.getOrNull() else null
        if (ask != null) {
            pending = p.id
            launcher.launch(ask)
        } else {
            TunnelService.send(ctx, TunnelService.ACTION_START, p.id)
        }
    }
}

/** Asks Android for VPN permission now, if it is not given yet. */
@Composable
fun rememberVpnConsent(): () -> Unit {
    val ctx = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {}
    return {
        runCatching { VpnService.prepare(ctx) }.getOrNull()?.let { launcher.launch(it) }
    }
}
