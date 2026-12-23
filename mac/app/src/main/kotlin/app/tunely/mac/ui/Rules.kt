package app.tunely.mac.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.ui.unit.dp
import app.tunely.data.AppRoutes
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.geo.GeoRules
import app.tunely.geo.GeoStatus
import app.tunely.mac.Tunnels

/** Where the sites of a country or a service go, while a connection has this Mac's traffic. */
@Composable
fun RulesPage(actions: Actions) {
    val vault by Store.vault.collectAsState()
    val status by GeoRules.status.collectAsState()
    var search by remember { mutableStateOf("") }
    LaunchedEffect(vault.rules.keys) { GeoRules.sync(onlyMissing = true) }

    val targets = listOf(AppRoutes.DIRECT to "Direct", SiteRules.VPN to "This Mac's connection") +
        vault.profiles.filter(Tunnels::supported).map { it.id to it.displayName }
    val found = remember(search, vault.rules.keys) {
        val q = search.trim()
        (SiteRules.SERVICES.map { it.key } + SiteRules.countries).filter { it !in vault.rules && (q.isEmpty() || SiteRules.name(it).contains(q, ignoreCase = true)) }
    }

    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item { Note("Sites with no rule use this Mac's connection. A connection chosen for a rule runs next to it, and if it is down, its sites are blocked rather than sent another way.") }
        items(vault.rules.toList(), key = { it.first }) { (key, target) ->
            Panel(active = true) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(SiteRules.name(key), fontWeight = FontWeight.Medium)
                        val st = status[key]
                        Note(summary(st), if (st?.error != null) Status.Bad else muted)
                    }
                    Target(targets, target) { actions.save { Store.setRule(key, it) } }
                    Action("Remove", color = Status.Bad) { actions.save { Store.setRule(key, null) } }
                }
            }
        }
        item {
            Column(Modifier.padding(top = 10.dp)) { Field("Add a rule", search, { search = it }, hint = "Search services and countries") }
        }
        items(found, key = { "add-$it" }) { key ->
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(SiteRules.name(key), Modifier.weight(1f))
                    Target(targets, null) { actions.save { Store.setRule(key, it) } }
                }
            }
        }
        item { Spacer(Modifier.size(12.dp)) }
    }
}

private fun summary(st: GeoStatus?): String = when {
    st == null -> "Loading its list…"
    st.updating -> "Downloading its list…"
    st.error != null -> "Its list could not be downloaded: ${st.error}"
    else -> "${st.domains} domains, ${st.ipRanges} IP ranges"
}

@Composable
private fun Target(targets: List<Pair<String, String>>, chosen: String?, onChoose: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Action(if (chosen == null) "Add ▾" else (targets.firstOrNull { it.first == chosen }?.second ?: "Deleted connection") + " ▾") { open = true }
        DropdownMenu(open, { open = false }) {
            targets.forEach { (id, name) ->
                DropdownMenuItem(text = { Text(name) }, onClick = {
                    open = false
                    onChoose(id)
                })
            }
        }
    }
}
