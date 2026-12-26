package app.tunely.vpn

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.Process
import android.os.SystemClock
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * A VPN that is on and is not Tunely's. Android doesn't tell whose it is, so [maybe] has the names of
 * the apps that it can be, as far as they can be narrowed down. [wholePhone] is false when it leaves
 * out some apps: Tunely, at least.
 */
data class OtherVpn(val maybe: List<String>, val wholePhone: Boolean) {
    companion object {
        /** Android says when the VPN comes or goes, so this costs nothing in between. */
        @OptIn(FlowPreview::class)
        fun watch(ctx: Context): Flow<OtherVpn?> = callbackFlow {
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            fun callback() = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { trySend(Unit) }
                override fun onLost(network: Network) { trySend(Unit) }
            }
            val vpns = callback()
            val main = callback()
            val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
            runCatching { cm.registerNetworkCallback(request, vpns) }
            runCatching { cm.registerDefaultNetworkCallback(main) }
            launch { VpnBridge.state.collect { trySend(Unit) } }
            trySend(Unit)
            awaitClose { listOf(vpns, main).forEach { runCatching { cm.unregisterNetworkCallback(it) } } }
        }
            // Tunely's own is still there for a moment after it was turned off.
            .conflate().debounce(SETTLE_MS).map { read(ctx) }.distinctUntilChanged().flowOn(Dispatchers.IO)

        private fun read(ctx: Context): OtherVpn? {
            if (!VpnBridge.othersVpn(ctx)) return null
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            val whole = cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            val apps = installed(ctx)
            val running = if (apps.size > 1 && Build.VERSION.SDK_INT >= 29) inForeground(ctx) else emptySet()
            return OtherVpn(narrow(apps, running), whole)
        }

        /** [apps] are names by package. An app that keeps a VPN up runs a service with a notification. */
        fun narrow(apps: Map<String, String>, running: Set<String>): List<String> =
            apps.filterKeys { it in running }.ifEmpty { apps }.values.distinct().sorted()

        /** The other apps that can be a VPN. One that was never opened, or was stopped in Android's settings, is none now. */
        private fun installed(ctx: Context): Map<String, String> = runCatching {
            val pm = ctx.packageManager
            pm.queryIntentServices(Intent(VpnService.SERVICE_INTERFACE), 0).mapNotNull { it.serviceInfo }
                .filter { it.permission == android.Manifest.permission.BIND_VPN_SERVICE && it.packageName != ctx.packageName }
                .map { it.applicationInfo }.filter { it.enabled && it.flags and ApplicationInfo.FLAG_STOPPED == 0 }
                .distinctBy { it.packageName }.associate { it.packageName to it.loadLabel(pm).toString() }
        }.getOrDefault(emptyMap())

        /** The apps with such a service, if the user gave Tunely "Usage access". */
        @RequiresApi(29)
        private fun inForeground(ctx: Context): Set<String> {
            val access = ctx.getSystemService(AppOpsManager::class.java).unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
            if (access != AppOpsManager.MODE_ALLOWED) return emptySet()
            val services = mutableSetOf<Pair<String, String?>>()
            runCatching {
                val now = System.currentTimeMillis()
                val events = ctx.getSystemService(UsageStatsManager::class.java)
                    .queryEvents(now - SystemClock.elapsedRealtime().coerceAtMost(LOOK_BACK_MS), now)
                val e = UsageEvents.Event()
                while (events.getNextEvent(e)) when (e.eventType) {
                    UsageEvents.Event.FOREGROUND_SERVICE_START -> services += e.packageName to e.className
                    UsageEvents.Event.FOREGROUND_SERVICE_STOP -> services -= e.packageName to e.className
                }
            }
            return services.mapTo(mutableSetOf()) { it.first }
        }

        /** Waits until the other VPN is gone, after Android gave the VPN to Tunely. False if it stays. */
        suspend fun gone(ctx: Context): Boolean {
            repeat(50) {
                if (!VpnBridge.othersVpn(ctx)) return true
                delay(100)
            }
            return false
        }

        private const val SETTLE_MS = 600L
        private const val LOOK_BACK_MS = 2 * 24 * 3600_000L
    }
}
