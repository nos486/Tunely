package app.tunely.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import app.tunely.data.Store
import app.tunely.service.IpChecks
import app.tunely.service.Phase
import app.tunely.service.TunnelHub
import kotlinx.coroutines.delay

/**
 * Finds out where the connections come out, so that each [Badge] has its flag: again whenever one
 * connects, is added or gets another server. One that doesn't answer is asked a few more times.
 */
@Composable
fun KeepFlags() {
    val vault by Store.vault.collectAsState()
    val statuses by TunnelHub.status.collectAsState()
    val up = statuses.filterValues { it.phase == Phase.CONNECTED && it.proxyPort > 0 }.mapValues { it.value.since }
    val servers = vault.profiles.map { it.id to it.exitKey }
    LaunchedEffect(up, servers) {
        for (wait in listOf(1_000L, 20_000L, 60_000L, 300_000L)) {
            delay(wait)
            IpChecks.keepUp()
        }
    }
}
