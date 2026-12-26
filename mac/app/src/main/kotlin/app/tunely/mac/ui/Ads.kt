package app.tunely.mac.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.Attention
import app.tunely.data.AdList
import app.tunely.data.AdSettings
import app.tunely.data.Store
import app.tunely.geo.AdBlock
import app.tunely.geo.AdCount
import app.tunely.geo.NameSet
import app.tunely.mac.MacHost
import app.tunely.ui.TnIcons
import app.tunely.vpn.DnsResolver
import kotlinx.coroutines.delay
import java.time.LocalDate

private const val TOP_NAMES = 10

/** The ad blocker: on or off, what it did, how strict it is, and what it leaves alone. */
@Composable
fun AdsPage(host: MacHost, actions: Actions) {
    val vault by Store.vault.collectAsState()
    val whole by host.wholeMac.collectAsState()
    val ads = vault.ads
    val status by AdBlock.status.collectAsState()
    val seen by Attention.watched.collectAsState()
    var counts by remember { mutableStateOf(AdBlock.history()) }
    if (seen) LaunchedEffect(Unit) {
        while (true) {
            counts = AdBlock.history()
            delay(1_000)
        }
    }
    fun set(next: AdSettings) = actions.save { Store.setAds(next) }

    /** What was answered before may be another thing now. */
    fun allow(next: Set<String>) {
        set(ads.copy(allowed = next))
        DnsResolver.clearCache()
    }

    PageFrame("Ad blocker", "In all apps, with the VPN and without it", onBack = actions::back, actions = { Switch(ads.on) { set(ads.copy(on = it)) } }) {
        if (!whole) AppsNeedVpn(actions) else if (ads.on) WallHint(vault, actions)
        status.error?.takeIf { ads.on }?.let { e ->
            Banner(if (status.names == 0) "The list could not be downloaded, so nothing is blocked yet: $e" else "The list was not updated: $e", if (status.names == 0) Status.Bad else Status.Warn) {
                Action("Try again", enabled = !status.updating) { AdBlock.sync(all = true) }
            }
        }

        val today = LocalDate.now().toEpochDay()
        if (ads.on || counts.days.isNotEmpty()) {
            Panel {
                Row {
                    for ((title, days) in listOf("Today" to 1, "Last 7 days" to 7, "Last 30 days" to 30)) Column(Modifier.weight(1f)) { Counted(title, counts.last(days, today)) }
                }
                Note("A request here is a name that an app asked for, such as ads.example.com.")
            }
        }

        val top = counts.top(TOP_NAMES)
        if (top.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { Caption("Blocked most") }
                IconAction(TnIcons.Trash, "Clear all counts") {
                    AdBlock.clearCounts()
                    counts = AdBlock.history()
                }
            }
            Rows(*top.map { (name, n) ->
                @Composable {
                    val allowed = name in ads.allowed
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(name, Modifier.weight(1f), fontFamily = Mono, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Note(if (n == 1L) "1 time" else "${number(n)} times", lines = 1)
                        Action(if (allowed) "Block" else "Allow") { allow(if (allowed) ads.allowed - name else ads.allowed + name) }
                    }
                }
            }.toTypedArray())
        }

        Caption("How strict")
        Panel {
            Setting(
                "Ads and trackers",
                when (ads.list) {
                    AdList.LIGHT -> "Only the most common ones. Nothing should stop working"
                    AdList.NORMAL -> "Most of them. Something rarely stops working"
                    AdList.PRO -> "More trackers, also in apps. Now and then you may have to allow a site"
                },
            ) { Choice(AdList.entries.zip(listOf("Light", "Normal", "Strong")), ads.list) { set(ads.copy(list = it)) } }
            Line()
            Toggle("Persian sites and apps", "Also a list for Iranian ads and trackers", ads.iran) { set(ads.copy(iran = it)) }
            if (ads.on) {
                Line()
                Setting(
                    when {
                        status.updating -> "Downloading the list…"
                        status.names == 0 -> "No list yet"
                        else -> "${number(status.names.toLong())} names on the list"
                    },
                    if (status.updatedAt > 0) "Updated ${ago(System.currentTimeMillis() - status.updatedAt)}" else "",
                ) { Action("Update", enabled = !status.updating) { AdBlock.sync(all = true) } }
            }
        }

        var typed by remember { mutableStateOf("") }
        Caption("Never blocked")
        Panel {
            Note("If a site or an app stops working, allow its name here. That holds for all names under it too.")
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Field("", typed, { typed = it }, Modifier.weight(1f), hint = "example.com")
                val name = NameSet.nameIn(typed.substringAfter("://").substringBefore('/'))
                Action("Add", enabled = name != null) {
                    if (name != null) allow(ads.allowed + name)
                    typed = ""
                }
            }
            ads.allowed.sorted().forEach { name ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(name, Modifier.weight(1f), fontFamily = Mono, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    IconAction(TnIcons.Trash, "Remove $name") { allow(ads.allowed - name) }
                }
            }
        }

        Note("Battery: without a VPN connection, only the names that apps look up go through Tunely, which costs little.")
        Note("Ads that come from the same address as the rest of an app can't be told apart, such as those in YouTube. Browsers with a DNS server of their own are only caught while the VPN is on or the firewall looks at all traffic.")
        Note("Lists: HaGeZi's DNS blocklists (GPL-3.0) and PersianBlocker (AGPL-3.0), updated every week.")
    }
}

@Composable
private fun Counted(title: String, c: AdCount) {
    Text(number(c.blocked) + " blocked", Modifier.fillMaxWidth(), fontSize = 16.sp, lineHeight = 21.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    Note("$title, of ${number(c.asked)}" + if (c.asked > 0) " · ${c.blocked * 100 / c.asked}%" else "", lines = 1)
}
