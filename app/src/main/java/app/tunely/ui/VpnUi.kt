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
import app.tunely.data.ChainEntry
import app.tunely.data.LogBus
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.service.TunnelService

/**
 * Starts a connection on top of the running chain, as a proxy or as the VPN. For a VPN, asks
 * Android's permission first if it is not given yet; if the answer is no, nothing starts.
 */
@Composable
fun rememberConnect(): (Profile, Boolean) -> Unit {
    val ctx = LocalContext.current
    var pending by remember { mutableStateOf<String?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val id = pending ?: return@rememberLauncherForActivityResult
        pending = null
        if (r.resultCode == Activity.RESULT_OK) TunnelService.start(ctx, id, vpn = true)
        else LogBus.w(Store.profile(id), "VPN permission not given, so the VPN was not started")
    }
    return { p, vpn ->
        val ask = if (vpn) runCatching { VpnService.prepare(ctx) }.getOrNull() else null
        if (ask != null) {
            pending = p.id
            launcher.launch(ask)
        } else {
            TunnelService.start(ctx, p.id, vpn)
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

/**
 * Runs a chain of connections, in the place of the one that runs: each through the one before it. Asks
 * for VPN permission first if it ends in a VPN; if the answer is no, nothing changes.
 */
@Composable
fun rememberRun(): (List<ChainEntry>) -> Unit {
    val ctx = LocalContext.current
    var pending by remember { mutableStateOf<List<ChainEntry>?>(null) }
    fun start(entries: List<ChainEntry>) {
        val ok = Store.vault.value.runnable(entries)
        if (ok.isEmpty()) return
        Store.setPlan(ok)
        Store.setChain(ok)
        TunnelService.send(ctx, TunnelService.ACTION_RESTART)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val entries = pending ?: return@rememberLauncherForActivityResult
        pending = null
        if (r.resultCode == Activity.RESULT_OK) start(entries)
        else LogBus.w(null, "VPN permission not given, so nothing was started")
    }
    return { entries ->
        val ask = if (entries.lastOrNull()?.vpn == true) runCatching { VpnService.prepare(ctx) }.getOrNull() else null
        if (ask != null) {
            pending = entries
            launcher.launch(ask)
        } else {
            start(entries)
        }
    }
}
