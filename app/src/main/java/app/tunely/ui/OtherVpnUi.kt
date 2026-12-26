package app.tunely.ui

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.tunely.data.LogBus
import app.tunely.data.Store
import app.tunely.vpn.OtherVpn
import kotlinx.coroutines.launch

/** Says so when another app's VPN is on. The button turns that one off, then connects what the big button would. */
@Composable
fun OtherVpnNote(onChange: (Boolean) -> Unit) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var other by remember { mutableStateOf<OtherVpn?>(null) }
    var refused by remember { mutableStateOf(false) }
    // Only while the page is on the screen.
    LaunchedEffect(owner) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            OtherVpn.watch(ctx).collect {
                other = it
                onChange(it != null)
                if (it == null) refused = false
            }
        }
    }

    val scope = rememberCoroutineScope()
    fun taken() {
        scope.launch {
            if (OtherVpn.gone(ctx)) {
                LogBus.i(null, "The other VPN was turned off")
                runNow(ctx, Store.vault.value.plan)
            } else refused = true
        }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) taken() else refused = true
    }

    val o = other ?: return
    if (refused) Notice("${otherVpnName(o.maybe)}, and Tunely could not turn it off. If it is set to always-on, change that in Android's settings.", "VPN settings") {
        runCatching { ctx.startActivity(Intent(Settings.ACTION_VPN_SETTINGS)) }
    } else Notice(
        "${otherVpnName(o.maybe)}. " + if (o.wholePhone) "This phone's traffic goes through it, not through Tunely." else "Apps that use it go through it, not through Tunely.",
        if (Store.vault.value.plan.isEmpty()) "Turn it off" else "Turn it off and connect",
    ) {
        // To be given the VPN is to take it from the app that has it. There is no other way to stop that one.
        val ask = runCatching { VpnService.prepare(ctx) }.getOrNull()
        if (ask != null) launcher.launch(ask) else taken()
    }
}

/** Never more than what is known: Android doesn't tell whose VPN it is. */
internal fun otherVpnName(maybe: List<String>): String = "Another VPN is on" + when (maybe.size) {
    1 -> ", probably ${maybe[0]}"
    2, 3 -> ": ${maybe.dropLast(1).joinToString(", ")} or ${maybe.last()}"
    else -> ""
}

/** The text over the button: together they are too long for one line. */
@Composable
private fun Notice(text: String, button: String, onClick: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().background(StatusColors.Warn.copy(alpha = 0.12f), RoundedCornerShape(Ds.radiusM)).padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(text, color = StatusColors.Warn, fontSize = Ds.textBody)
        PrimaryButton(onClick = onClick) { Text(button) }
    }
}
