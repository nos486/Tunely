package app.tunely.ui

import android.app.Activity
import android.content.Context
import android.net.VpnService
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import app.tunely.data.ChainEntry
import app.tunely.data.LogBus
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.service.TunnelService
import app.tunely.service.keepFirewall
import app.tunely.vpn.AppRouter
import app.tunely.vpn.OtherVpn
import app.tunely.vpn.VpnBridge
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.withIndex
import kotlinx.coroutines.launch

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

/** Starts the firewall as the user's own wish: asks for VPN permission if it isn't given, and takes the VPN from another app. */
@Composable
fun rememberFirewallStart(): () -> Unit {
    val ctx = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) TunnelService.syncWall(ctx, asked = true)
        // The home page says so too, for as long as it is so.
        else LogBus.w(null, "VPN permission not given, so the firewall is not working")
    }
    return {
        val ask = runCatching { VpnService.prepare(ctx) }.getOrNull()
        if (ask != null) launcher.launch(ask) else TunnelService.syncWall(ctx, asked = true)
    }
}

/** Starts the firewall once Tunely is on and there is something for it to do. The service that runs then sees to the rest. */
@Composable
fun FirewallHost() {
    val ctx = LocalContext.current
    val start = rememberFirewallStart()
    LaunchedEffect(Unit) {
        Store.vault.map { it.guards }.distinctUntilChanged().withIndex().collect { (i, on) ->
            if (!on || !AppRouter.supported) return@collect
            // From before: nobody asked just now, so another VPN app keeps the VPN.
            if (i == 0) {
                keepFirewall(ctx)
                return@collect
            }
            start()
        }
    }
}

/** Runs [entries] in the place of what runs. Without VPN permission it can't become the VPN. */
internal fun runNow(ctx: Context, entries: List<ChainEntry>) {
    val ok = Store.vault.value.runnable(entries)
    if (ok.isEmpty()) return
    Store.setPlan(ok)
    Store.setChain(ok)
    TunnelService.send(ctx, TunnelService.ACTION_RESTART)
}

/**
 * Runs a chain of connections, in the place of the one that runs: each through the one before it. Asks
 * for VPN permission first if it ends in a VPN; if the answer is no, nothing changes.
 */
@Composable
fun rememberRun(): (List<ChainEntry>) -> Unit {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<List<ChainEntry>?>(null) }
    fun start(entries: List<ChainEntry>) {
        // Another app's VPN ends now. Until it has, a connection would still go through it.
        if (entries.lastOrNull()?.vpn == true && VpnBridge.othersVpn(ctx)) scope.launch {
            OtherVpn.gone(ctx)
            runNow(ctx, entries)
        } else runNow(ctx, entries)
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
