package app.tunely

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import app.tunely.data.AppRoutes
import app.tunely.data.Kind
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.data.Usage
import app.tunely.service.SpeedMeter
import app.tunely.service.TunnelService
import app.tunely.vpn.PhoneUsage
import app.tunely.vpn.VpnBridge
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking

class TmpReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        when (i.getStringExtra("do")) {
            "connect" -> {
                val p = Profile(kind = Kind.SSH, name = "Runner", host = "10.0.2.2", username = "tt", password = "pw12345")
                Store.upsert(p)
                TunnelService.start(ctx, p.id, true)
            }
            "direct" -> Store.setApp("com.android.shell", AppRoutes.DIRECT)
            "stop" -> TunnelService.send(ctx, TunnelService.ACTION_STOP_ALL)
        }
        val done = goAsync()
        thread {
            val t = System.nanoTime()
            runBlocking { PhoneUsage.load(ctx, if (i.getStringExtra("do") == "days") 30 else 1) }
            val ms = (System.nanoTime() - t) / 1_000_000
            val s = PhoneUsage.state.value
            val day = s.days.keys.maxOrNull()
            fun top(m: Map<String, app.tunely.data.Used>?) = m.orEmpty().toList().sortedByDescending { it.second.total }.take(4)
            Log.i("TMP", "${i.getStringExtra("do")} vpn=${VpnBridge.state.value.up} allowed=${s.allowed} days=${s.days.size} ms=$ms")
            Log.i("TMP", "  android=${top(s.days[day])}")
            Log.i("TMP", "  engine=${top(Usage.history.value.days[day])} speeds=${Usage.speeds.value.take(3)}")
            Log.i("TMP", "  around=${s.around} phone=${SpeedMeter.reading.value}")
            done.finish()
        }
    }
}
