package app.tunely

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.util.Log
import app.tunely.data.ChainEntry
import app.tunely.data.Kind
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.service.TunnelHub
import app.tunely.vpn.VpnBridge

class TmpReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val what = intent.getStringExtra("do")
        if (what == "add") {
            val p = Profile(kind = Kind.SSH, name = "Test server", host = "10.0.2.2", username = "tt", password = "pw12345")
            Store.upsert(p)
            Store.setPlan(listOf(ChainEntry(p.id, vpn = true)))
        }
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        Log.i("TMP", "== $what api=${android.os.Build.VERSION.SDK_INT} me=${android.os.Process.myUid()} active=${cm.activeNetwork}")
        cm.allNetworks.forEach { n ->
            val c = cm.getNetworkCapabilities(n)
            Log.i("TMP", "net $n owner=${if (android.os.Build.VERSION.SDK_INT >= 30) c?.ownerUid else "?"} info=${if (android.os.Build.VERSION.SDK_INT >= 29) c?.transportInfo else "?"} link=${cm.getLinkProperties(n)?.interfaceName} $c")
        }
        Log.i("TMP", "state ${VpnBridge.state.value} others=${VpnBridge.othersVpn(ctx)} chain=${Store.chain.size} ${TunnelHub.status.value.values.map { it.phase to it.lastError }}")
        app.tunely.data.LogBus.lines.value.takeLast(8).forEach { Log.i("TMP", "log $it") }
    }
}
