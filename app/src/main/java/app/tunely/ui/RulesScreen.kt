package app.tunely.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tunely.data.AppRoutes
import app.tunely.data.DnsRoute
import app.tunely.data.ExitIp
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.data.Vault
import app.tunely.geo.GeoRules
import app.tunely.geo.GeoStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import java.util.Locale

private fun ruleTitle(key: String): String {
    val flag = if (SiteRules.isCountry(key)) ExitIp("", key.uppercase(Locale.ROOT)).flag else ""
    return if (flag.isEmpty()) SiteRules.name(key) else "$flag ${SiteRules.name(key)}"
}

private fun targetName(target: String, vault: Vault): String = when (target) {
    AppRoutes.DIRECT -> "Direct"
    SiteRules.VPN -> "VPN connection"
    else -> vault.profiles.firstOrNull { it.id == target }?.displayName ?: "Deleted connection"
}

/** One line for Settings: "Iran direct", "Iran direct and 2 more" or that there are none. */
fun rulesSummary(rules: Map<String, String>): String {
    val (key, target) = rules.entries.firstOrNull() ?: return "None: every site uses the VPN"
    val first = SiteRules.name(key) + when (target) {
        AppRoutes.DIRECT -> " goes direct"
        SiteRules.VPN -> " uses the VPN"
        else -> " has its own connection"
    }
    return if (rules.size == 1) first else "$first, and ${rules.size - 1} more"
}

private fun listSummary(st: GeoStatus?): String = when {
    st == null -> "Loading…"
    st.updating -> "Downloading its list…"
    else -> listOfNotNull(
        "${st.ipRanges} IP ranges".takeIf { st.ipRanges > 0 },
        "${st.domains} domains".takeIf { st.domains > 0 },
    ).joinToString(" · ").ifEmpty { "No list yet" }
}

/** Every rule: a country or a service, and where its sites go. */
@Composable
fun RulesScreen(onBack: () -> Unit, onAdd: () -> Unit, onOpen: (String) -> Unit) {
    val vault by Store.vault.collectAsState()
    val status by GeoRules.status.collectAsState()
    val scope = rememberCoroutineScope()
    val rules = vault.rules
    val busy = rules.keys.any { status[it]?.updating == true }
    LaunchedEffect(Unit) { GeoRules.sync(onlyMissing = true) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            BackTopBar("Rules for sites", onBack) { IconAction(TnIcons.Plus, "Add a rule", onAdd, filled = true) }
        },
    ) { pad ->
        LazyColumn(
            contentPadding = PaddingValues(
                start = Ds.screen, end = Ds.screen,
                top = pad.calculateTopPadding() + 4.dp,
                bottom = pad.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(Ds.gapM),
        ) {
            item {
                Muted(
                    "While the VPN is on, sites of a country or a service can go direct, or through a connection of their own. " +
                        "All other sites use the VPN connection. Rules hold for every app in the VPN, except those using Keyhan.",
                )
            }
            if (rules.isEmpty()) item { Muted("No rules: every site uses the VPN.") }
            items(rules.keys.toList(), key = { it }) { key ->
                val target = rules.getValue(key)
                val st = status[key]
                Panel(onClick = { onOpen(key) }, spacing = 1.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(ruleTitle(key), fontWeight = FontWeight.Medium, fontSize = Ds.textName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(listSummary(st), fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Tag(targetName(target, vault), if (target == AppRoutes.DIRECT) Tone.Good else Tone.Accent, modifier = Modifier.padding(start = 8.dp).weight(0.6f, fill = false))
                        Icon(
                            TnIcons.ChevronDown, null,
                            modifier = Modifier.padding(start = 4.dp).size(16.dp).rotate(-90f),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (st?.error != null && !st.updating) Text("Download failed: ${st.error}", fontSize = Ds.textMeta, color = StatusColors.Bad)
                }
            }
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Ds.gapM)) {
                    TonalButton(onClick = onAdd, modifier = Modifier.weight(1f)) { Text("Add a rule") }
                    TonalButton(
                        onClick = { scope.launch(Dispatchers.IO) { runCatching { GeoRules.updateAll() } } },
                        enabled = !busy && rules.isNotEmpty(),
                        modifier = Modifier.weight(1f),
                    ) { Text(if (busy) "Updating…" else "Update lists") }
                }
            }
            item {
                Muted(
                    "If two rules match, a service wins over a country, and the narrower service wins (YouTube over Google). " +
                        "Lists on GitHub: bootmortis/iran-hosted-domains, v2fly/domain-list-community and Loyalsoldier/geoip. " +
                        "Updated weekly by themselves, through the running chain if there is one.",
                )
            }
        }
    }
}

@Composable
private fun Muted(text: String) = Text(
    text,
    fontSize = Ds.textMeta,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = Modifier.padding(horizontal = 4.dp),
)

/** Pick the service or country of a new rule. */
@Composable
fun AddRuleScreen(onBack: () -> Unit, onPick: (String) -> Unit) {
    val vault by Store.vault.collectAsState()
    var tab by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    val keys = remember(tab, query) {
        val q = query.trim()
        (if (tab == 0) SiteRules.SERVICES.map { it.key } else SiteRules.countries)
            .filter { SiteRules.name(it).contains(q, ignoreCase = true) || SiteRules.isCountry(it) && it.equals(q, ignoreCase = true) }
    }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { BackTopBar("Add a rule", onBack) },
    ) { pad ->
        Column(Modifier.padding(top = pad.calculateTopPadding()).imePadding()) {
            Column(Modifier.padding(horizontal = Ds.screen, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(Ds.gapM)) {
                Segmented(listOf("Services", "Countries"), tab, { tab = it })
                Field(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text(if (tab == 0) "Search services" else "Search countries") },
                    trailingIcon = {
                        if (query.isNotEmpty()) IconAction(TnIcons.Close, "Clear", { query = "" }, size = Ds.controlSmall)
                        else Icon(TnIcons.Search, null, modifier = Modifier.size(18.dp))
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            LazyColumn(
                contentPadding = PaddingValues(start = Ds.screen, end = Ds.screen, top = 2.dp, bottom = pad.calculateBottomPadding() + 24.dp),
                verticalArrangement = Arrangement.spacedBy(Ds.gapS),
            ) {
                items(keys, key = { it }) { key ->
                    val target = vault.rules[key]
                    Panel(onClick = { onPick(key) }, color = if (target != null) Fill.active else Fill.panel) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(ruleTitle(key), fontSize = Ds.textName, modifier = Modifier.weight(1f))
                            if (target != null) Tag(targetName(target, vault), Tone.Accent, modifier = Modifier.weight(0.6f, fill = false))
                        }
                    }
                }
                if (keys.isEmpty()) item { Muted("Nothing matches \"$query\"") }
            }
        }
    }
}

/** Where the sites of [key] go. A tap is saved at once; the VPN picks it up by itself. */
@Composable
fun RuleScreen(key: String, onBack: () -> Unit, onDns: () -> Unit) {
    val vault by Store.vault.collectAsState()
    val status by GeoRules.status.collectAsState()
    val current = vault.rules[key]
    val st = status[key]
    // Keyhan leads to a company network with its own DNS, so it takes apps but not sites.
    val profiles = vault.shownProfiles.filterNot { it.isKeyhan }

    fun choose(target: String) {
        if (target == current) return
        Store.setRule(key, target)
        GeoRules.sync(onlyMissing = true)
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            BackTopBar(ruleTitle(key), onBack) {
                if (current != null) IconAction(TnIcons.Trash, "Remove this rule", {
                    Store.setRule(key, null)
                    onBack()
                }, tint = StatusColors.Bad)
            }
        },
    ) { pad ->
        LazyColumn(
            contentPadding = PaddingValues(
                start = Ds.screen, end = Ds.screen,
                top = pad.calculateTopPadding() + 4.dp,
                bottom = pad.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(Ds.gapM),
        ) {
            item { Muted(if (current == null) "Choose where its sites go while the VPN is on." else "Where its sites go while the VPN is on.") }
            item { TargetRow("Direct", "The phone's own internet, without the VPN", current == AppRoutes.DIRECT) { choose(AppRoutes.DIRECT) } }
            item { TargetRow("VPN connection", "The connection started as VPN, even if a wider rule says otherwise", current == SiteRules.VPN) { choose(SiteRules.VPN) } }
            if (profiles.isNotEmpty()) item { Caption("A connection of its own", Modifier.padding(start = 4.dp, top = 6.dp)) }
            items(profiles, key = { it.id }) { p ->
                TargetRow(p.displayName, p.kindLabel(), current == p.id) { choose(p.id) }
            }
            if (profiles.isNotEmpty()) item {
                Muted("It starts and stops with the VPN and runs next to it. If it is down, these sites are blocked rather than sent another way.")
            }
            if (SiteRules.isCountry(key) && key != SiteRules.IRAN && vault.dnsIsRemote) item {
                Note(
                    "With DNS at the far end, only the names of sites are known, not their addresses, so this country's sites under " +
                        "names like .com are missed. Choose DNS servers of your own to catch them.",
                    action = { GhostButton(onClick = onDns) { Text("DNS") } },
                )
            }
            if (current != null) item {
                Muted(
                    listSummary(st) + if (st != null && st.updatedAt > 0 && !st.updating) {
                        " · updated " + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(st.updatedAt))
                    } else "",
                )
            }
            if (current != null && st?.error != null && !st.updating) item {
                Note("The list could not be downloaded: ${st.error}", Tone.Bad, action = {
                    GhostButton(onClick = { GeoRules.sync() }) { Text("Try again") }
                })
            }
        }
    }
}

private val Vault.dnsIsRemote: Boolean
    get() = (chain.lastOrNull()?.takeIf { it.vpn }?.let { e -> profiles.firstOrNull { it.id == e.id }?.dns } ?: dns).route == DnsRoute.REMOTE

@Composable
private fun TargetRow(title: String, subtitle: String, on: Boolean, onClick: () -> Unit) {
    Panel(onClick = onClick, color = if (on) Fill.active else Fill.panel, padding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
        ListRow(title, subtitle, trailing = { CheckMark(on) })
    }
}
