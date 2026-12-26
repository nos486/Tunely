package app.tunely.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.tunely.data.Usage
import app.tunely.data.UsageHistory
import app.tunely.data.Used
import app.tunely.service.SpeedMeter
import app.tunely.vpn.PhoneUsage
import app.tunely.vpn.speedsOf
import kotlinx.coroutines.launch

/** Keeps what apps and the phone use up to date while this page is on the screen, and costs nothing the rest of the time. */
@Composable
fun WatchUsage(days: Int = 1) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, days) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch { Usage.watch() }
            launch { SpeedMeter.look(ctx) }
            launch { PhoneUsage.watch(ctx, days) }
        }
    }
}

/** What each app used, by the VPN's count and Android's. */
@Composable
fun usageHistory(): UsageHistory {
    val own by Usage.history.collectAsState()
    val phone by PhoneUsage.state.collectAsState()
    return remember(own, phone) { PhoneUsage.merge(own, phone) }
}

/** The apps that use the internet now, through the VPN or around it. */
@Composable
fun usageSpeeds(): List<Pair<String, Used>> {
    val vpn by Usage.speeds.collectAsState()
    val phone by PhoneUsage.state.collectAsState()
    val now by SpeedMeter.reading.collectAsState()
    return remember(vpn, phone, now) { speedsOf(vpn, phone.around, now.speed.total) }
}

/** Bytes a second that apps send and receive around the VPN, as far as Android tells. */
@Composable
fun speedAround(): Long {
    val vpn by Usage.speeds.collectAsState()
    return (usageSpeeds().sumOf { it.second.total } - vpn.sumOf { it.second.total }).coerceAtLeast(0)
}

/** Opens Android's page where Tunely gets "Usage access". */
fun askUsageAccess(ctx: Context) {
    // Some phones only have the list of all apps.
    val one = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.fromParts("package", ctx.packageName, null))
    runCatching { ctx.startActivity(one) }.onFailure { runCatching { ctx.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) } }
}

/** What to do when Android keeps the switch for "Usage access" locked. */
val restrictedHint: String get() =
    if (Build.VERSION.SDK_INT >= 35) " If Android says it is restricted, open Tunely's App info, then ⋮ and Allow restricted settings." else ""

/** Without "Usage access" only the VPN's traffic can be told apart by app. */
@Composable
fun CountAllNote(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    Note(
        "Only what goes through the VPN is counted by app now. Give Tunely Usage access to count direct apps too, also while not connected.$restrictedHint",
        action = { TonalButton(onClick = { askUsageAccess(ctx) }) { Text("Allow") } },
        modifier = modifier,
    )
}
