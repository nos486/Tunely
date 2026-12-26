package app.tunely.ui

import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.data.AdList
import app.tunely.data.AdSettings
import app.tunely.data.DnsRoute
import app.tunely.data.Store
import app.tunely.data.Vault
import app.tunely.geo.AdBlock
import app.tunely.geo.AdCount
import app.tunely.geo.NameSet
import app.tunely.vpn.AppRouter
import app.tunely.vpn.DnsResolver
import kotlinx.coroutines.delay
import java.time.LocalDate

private fun AdList.title() = when (this) {
    AdList.LIGHT -> "Light"
    AdList.NORMAL -> "Normal"
    AdList.PRO -> "Strong"
}

private fun number(n: Long) = "%,d".format(java.util.Locale.US, n)

/** For the rows that lead here. */
internal fun adsSummary(vault: Vault): String {
    if (!vault.ads.on) return "Off. Blocks ads and trackers in all apps, with a VPN and without it"
    val today = AdBlock.history().last(1, LocalDate.now().toEpochDay())
    return if (today.blocked == 0L) "On" else "On: ${number(today.blocked)} blocked today"
}

/** Says so if Android looks names up by itself, encrypted, where Tunely can't see them. */
@Composable
internal fun PrivateDnsNote() {
    val ctx = LocalContext.current
    val server = remember {
        runCatching {
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            if (Build.VERSION.SDK_INT >= 28) cm.getLinkProperties(cm.activeNetwork)?.privateDnsServerName else null
        }.getOrNull()
    } ?: return
    Note("Android's \"Private DNS\" is set to $server, so names don't come to Tunely. Set it to \"Off\" or \"Automatic\" in Android's network settings.") {
        TonalButton(onClick = { runCatching { ctx.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) } }) { Text("Open") }
    }
}

/** The ad blocker: on or off, what it did, how strict it is, and what it leaves alone. */
@Composable
fun AdBlockScreen(onBack: () -> Unit, onDns: () -> Unit) {
    val vault by Store.vault.collectAsState()
    val ads = vault.ads
    val status by AdBlock.status.collectAsState()
    var counts by remember { mutableStateOf(AdBlock.history()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            counts = AdBlock.history()
        }
    }
    fun set(next: AdSettings) {
        Store.setAds(next)
        // Without a VPN nothing else would fetch them.
        AdBlock.sync()
    }

    /** What was answered before may be another thing now. */
    fun allow(next: Set<String>) {
        set(ads.copy(allowed = next))
        DnsResolver.clearCache()
    }

    Scaffold(containerColor = MaterialTheme.colorScheme.background, topBar = { BackTopBar("Ad blocker", onBack) }) { pad ->
        Column(
            Modifier.fillMaxSize().padding(top = pad.calculateTopPadding()).imePadding().verticalScroll(rememberScrollState())
                .padding(start = Ds.screen, end = Ds.screen, top = 4.dp, bottom = pad.calculateBottomPadding() + 24.dp),
            verticalArrangement = Arrangement.spacedBy(Ds.gapXl),
        ) {
            Panel {
                ListRow("Block ads and trackers", "In all apps, with a VPN connection and without one", trailing = {
                    Toggle(ads.on, { set(ads.copy(on = it)) }, Modifier.semantics { contentDescription = "Block ads and trackers" })
                })
            }
            if (ads.on) {
                if (AppRouter.supported) FirewallHint(vault) else Note("Without a VPN connection, this needs Android 10 or newer.")
                PrivateDnsNote()
                status.error?.let { e ->
                    Note(if (status.names == 0) "The list could not be downloaded, so nothing is blocked yet: $e" else "The list was not updated: $e", if (status.names == 0) Tone.Bad else Tone.Warn) {
                        TonalButton(onClick = { AdBlock.sync(all = true) }, enabled = !status.updating) { Text("Try again") }
                    }
                }
            }

            val today = LocalDate.now().toEpochDay()
            if (ads.on || counts.days.isNotEmpty()) SectionCard("Requests") {
                CountRow("Today", counts.last(1, today))
                Line()
                CountRow("Last 7 days", counts.last(7, today))
                Line()
                CountRow("Last 30 days", counts.last(30, today))
                Muted("A request here is a name that an app asked for, such as ads.example.com.")
            }

            val top = counts.top(10)
            if (top.isNotEmpty()) SectionCard("Blocked most") {
                top.forEach { (name, n) ->
                    val allowed = name in ads.allowed
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(name, fontFamily = Mono, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Muted(if (n == 1L) "1 time" else "${number(n)} times")
                        }
                        GhostButton(onClick = { allow(if (allowed) ads.allowed - name else ads.allowed + name) }) { Text(if (allowed) "Block" else "Allow") }
                    }
                }
                GhostButton(onClick = {
                    AdBlock.clearCounts()
                    counts = AdBlock.history()
                }) { Text("Clear all counts") }
            }

            SectionCard("How strict") {
                Segmented(AdList.entries.map { it.title() }, ads.list.ordinal, { set(ads.copy(list = AdList.entries[it])) })
                Muted(
                    when (ads.list) {
                        AdList.LIGHT -> "Only the most common ads and trackers. Nothing should stop working."
                        AdList.NORMAL -> "Most ads and trackers. Something rarely stops working."
                        AdList.PRO -> "More trackers, also in apps. Now and then you may have to allow a site."
                    },
                )
                SwitchRow("Persian sites and apps", "Also a list for Iranian ads and trackers.", ads.iran) { set(ads.copy(iran = it)) }
                if (ads.on) Row(verticalAlignment = Alignment.CenterVertically) {
                    val now = rememberNow()
                    Muted(
                        when {
                            status.updating -> "Downloading the list…"
                            status.names == 0 -> "No list yet"
                            else -> "${number(status.names.toLong())} names" + if (status.updatedAt > 0) ", updated ${formatAgo(status.updatedAt, now)}" else ""
                        },
                        Modifier.weight(1f),
                    )
                    GhostButton(onClick = { AdBlock.sync(all = true) }, enabled = !status.updating) { Text("Update") }
                }
            }

            var typed by remember { mutableStateOf("") }
            SectionCard("Never blocked") {
                Muted("If a site or an app stops working, allow its name here. That holds for all names under it too.")
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Field(
                        value = typed, onValueChange = { typed = it }, label = { Text("Site, such as example.com") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.weight(1f),
                    )
                    val name = NameSet.nameIn(typed.substringAfter("://").substringBefore('/'))
                    TonalButton(enabled = name != null, onClick = {
                        allow(ads.allowed + name!!)
                        typed = ""
                    }) { Text("Add") }
                }
                ads.allowed.sorted().forEach { name ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(name, Modifier.weight(1f), fontFamily = Mono, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        GhostButton(onClick = { allow(ads.allowed - name) }) { Text("Remove") }
                    }
                }
            }

            Panel(onClick = onDns) {
                ListRow("DNS server", if (vault.dns.route == DnsRoute.REMOTE && !vault.dns.alone) "Choose your own, also encrypted (DoH), through the VPN or directly" else "Your own servers are in use. Change them, or the way to them")
            }

            Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Muted("Battery: without a VPN connection, only the names that apps look up go through Tunely, which costs little. If the firewall also has apps to stop then, all traffic has to go through it, and that takes more.")
                Muted("Ads that come from the same address as the rest of an app can't be told apart, such as those in YouTube.")
                Muted("Apps that you send direct are left alone.")
                Muted("Lists: HaGeZi's DNS blocklists (GPL-3.0) and PersianBlocker (AGPL-3.0), updated every week.")
            }
        }
    }
}

@Composable
private fun CountRow(title: String, c: AdCount) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = Ds.textBody, fontWeight = FontWeight.Medium)
            Muted("${number(c.asked)} requests")
        }
        Column(horizontalAlignment = Alignment.End) {
            Text("${number(c.blocked)} blocked", fontSize = Ds.textBody, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
            if (c.asked > 0) Muted("${c.blocked * 100 / c.asked}%")
        }
    }
}
