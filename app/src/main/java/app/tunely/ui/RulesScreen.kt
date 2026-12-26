package app.tunely.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.data.AppRoutes
import app.tunely.data.DnsRoute
import app.tunely.data.ExitIp
import app.tunely.data.OwnRule
import app.tunely.data.SiteRules
import app.tunely.data.SiteText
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

fun targetName(target: String, vault: Vault): String = when (target) {
    AppRoutes.DIRECT -> "Direct"
    AppRoutes.BLOCK -> "Blocked"
    SiteRules.VPN -> "VPN connection"
    else -> vault.profiles.firstOrNull { it.id == target }?.displayName ?: "Deleted connection"
}

private fun targetTone(target: String): Tone = when (target) {
    AppRoutes.DIRECT -> Tone.Good
    AppRoutes.BLOCK -> Tone.Bad
    else -> Tone.Accent
}

private fun listSummary(st: GeoStatus?): String = when {
    st == null -> "Loading…"
    st.updating -> "Downloading its list…"
    else -> listOfNotNull(
        "${st.ipRanges} IP ranges".takeIf { st.ipRanges > 0 },
        "${st.domains} domains".takeIf { st.domains > 0 },
    ).joinToString(" · ").ifEmpty { "No list yet" }
}

/** Every rule: the user's own lists, then countries and services, and where each goes. */
@Composable
fun RulesScreen(onAdd: () -> Unit, onOpen: (String) -> Unit, onOwn: (String?) -> Unit, onProfile: (String?) -> Unit) {
    val vault by Store.vault.collectAsState()
    val status by GeoRules.status.collectAsState()
    val scope = rememberCoroutineScope()
    val rules = vault.rules
    val busy = rules.keys.any { status[it]?.updating == true }
    LaunchedEffect(Unit) { GeoRules.sync(onlyMissing = true) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TabTopBar("Rules", "Where sites and addresses go") {
                ProfileButton(onProfile)
                IconAction(TnIcons.Plus, "Add a rule", onAdd, filled = true)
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
            item {
                Muted(
                    "While the VPN is on, addresses you list and sites of a country or a service can go direct, be blocked, or go through a " +
                        "connection of their own. Rules hold for every app in the VPN. Of these, only your own lists hold for apps that use Keyhan.",
                )
            }
            item {
                Panel {
                    Text("Everything without a rule", fontWeight = FontWeight.Medium, fontSize = Ds.textName)
                    Segmented(listOf("Uses the VPN", "Goes direct"), if (vault.restDirect) 1 else 0, { Store.setRestDirect(it == 1) })
                    if (vault.restDirect) Text(
                        "Only what a rule below sends into the VPN uses it.",
                        fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            item(key = "iran") {
                val target = rules[SiteRules.IRAN]
                val st = status[SiteRules.IRAN]
                Panel(onClick = { onOpen(SiteRules.IRAN) }, spacing = 1.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(ruleTitle(SiteRules.IRAN) + ": every .ir site", fontWeight = FontWeight.Medium, fontSize = Ds.textName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                if (target == null) "Off: they go like all other sites" else "And other Iranian sites: " + listSummary(st),
                                fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (target != null) Tag(targetName(target, vault), targetTone(target), modifier = Modifier.padding(horizontal = 8.dp).widthIn(max = 130.dp))
                        Toggle(target != null, {
                            Store.setRule(SiteRules.IRAN, if (it) AppRoutes.DIRECT else null)
                            GeoRules.sync(onlyMissing = true)
                        })
                    }
                    if (st?.error != null && !st.updating) Text("Download failed: ${st.error}", fontSize = Ds.textMeta, color = StatusColors.Bad)
                }
            }
            if (vault.ownRules.isNotEmpty()) item { Caption("IP addresses and sites of your own", Modifier.padding(start = 4.dp, top = 6.dp)) }
            items(vault.ownRules, key = { "own-${it.id}" }) { r ->
                Panel(onClick = { onOwn(r.id) }, spacing = 1.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(r.displayName, fontWeight = FontWeight.Medium, fontSize = Ds.textName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(ownSummary(r), fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Tag(
                            if (r.on) targetName(r.target, vault) else "Off",
                            if (r.on) targetTone(r.target) else Tone.Neutral,
                            modifier = Modifier.padding(horizontal = 8.dp).widthIn(max = 130.dp),
                        )
                        Toggle(r.on, { Store.putOwnRule(r.copy(on = it)) })
                    }
                }
            }
            val listed = rules.keys - SiteRules.IRAN
            if (listed.isNotEmpty()) item { Caption("Countries and services", Modifier.padding(start = 4.dp, top = 6.dp)) }
            items(listed.toList(), key = { it }) { key ->
                val target = rules.getValue(key)
                val st = status[key]
                Panel(onClick = { onOpen(key) }, spacing = 1.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(ruleTitle(key), fontWeight = FontWeight.Medium, fontSize = Ds.textName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(listSummary(st), fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Tag(targetName(target, vault), targetTone(target), modifier = Modifier.padding(start = 8.dp).widthIn(max = 130.dp))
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
                    "If two rules match, your own lists win, then services, then countries. Of two lists of your own, the narrower range or the " +
                        "longer name wins, and of two services the narrower one (YouTube over Google). " +
                        "Lists on GitHub: bootmortis/iran-hosted-domains, v2fly/domain-list-community and Loyalsoldier/geoip. " +
                        "Updated weekly by themselves, through the running chain if there is one.",
                )
            }
        }
    }
}

/** The rules that send sites to [target]: a connection's id, or what [AppRoutes] and [SiteRules] have for it. [onApps] opens the apps that go there. */
@Composable
fun SitesScreen(target: String, onBack: () -> Unit, onOpen: (String) -> Unit, onOwn: (String) -> Unit, onAdd: () -> Unit, onApps: (() -> Unit)?) {
    val vault by Store.vault.collectAsState()
    val own = vault.ownRulesTo(target)
    val listed = vault.rulesTo(target)
    val title = when (target) {
        AppRoutes.DIRECT -> "Sites that go direct"
        AppRoutes.BLOCK -> "Blocked sites"
        SiteRules.VPN -> "Sites that use the VPN"
        else -> "Sites for ${targetName(target, vault)}"
    }
    Scaffold(containerColor = MaterialTheme.colorScheme.background, topBar = { BackTopBar(title, onBack) }) { pad ->
        LazyColumn(
            contentPadding = PaddingValues(start = Ds.screen, end = Ds.screen, top = pad.calculateTopPadding() + 4.dp, bottom = pad.calculateBottomPadding() + 24.dp),
            verticalArrangement = Arrangement.spacedBy(Ds.gapM),
        ) {
            item { Muted(if (own.isEmpty() && listed.isEmpty()) "No rule sends sites here." else "Tap one to change where its sites go. This holds while the VPN is on.") }
            items(own, key = { "own-${it.id}" }) { r -> LinkRow(r.displayName, ownSummary(r)) { onOwn(r.id) } }
            items(listed, key = { it }) { key -> LinkRow(ruleTitle(key), if (SiteRules.isCountry(key)) "Country" else "Service") { onOpen(key) } }
            item { TonalButton(onClick = onAdd, modifier = Modifier.fillMaxWidth()) { Text("Add a rule") } }
            if (onApps != null) item { LinkRow("Apps", "Choose apps that go this way as well", onApps) }
        }
    }
}

/** Pick the service or country of a new rule, or go on to type addresses in. */
@Composable
fun AddRuleScreen(onBack: () -> Unit, onPick: (String) -> Unit, onOwn: () -> Unit) {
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
                Panel(onClick = onOwn, color = Fill.active) {
                    ListRow("IP addresses or sites of your own", "Ranges like 10.20.0.0/16, addresses and names you type in")
                }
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
                            if (target != null) Tag(targetName(target, vault), targetTone(target), modifier = Modifier.widthIn(max = 130.dp))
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
            item { TargetRow("Blocked", "Nobody gets there while the VPN is on", current == AppRoutes.BLOCK) { choose(AppRoutes.BLOCK) } }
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

private fun ownSummary(r: OwnRule): String {
    val ranges = r.sites.count { SiteText.range(it) != null }
    val names = r.sites.size - ranges
    return listOfNotNull(
        "$ranges IP ${if (ranges == 1) "range" else "ranges"}".takeIf { ranges > 0 },
        "$names ${if (names == 1) "site" else "sites"}".takeIf { names > 0 },
        r.sites.take(3).joinToString(", ").takeIf { r.name.isNotBlank() },
    ).joinToString(" · ")
}

/** Addresses and sites that the user types in, and where they go. */
@Composable
fun OwnRuleScreen(id: String?, onBack: () -> Unit) {
    val vault by Store.vault.collectAsState()
    val saved = remember { vault.ownRules.firstOrNull { it.id == id } }
    var name by remember { mutableStateOf(saved?.name.orEmpty()) }
    var text by remember { mutableStateOf(saved?.sites.orEmpty().joinToString("\n")) }
    var target by remember { mutableStateOf(saved?.target ?: if (vault.restDirect) SiteRules.VPN else AppRoutes.DIRECT) }
    val parsed = remember(text) { SiteText.parse(text) }

    fun save() {
        Store.putOwnRule((saved ?: OwnRule()).copy(name = name.trim(), sites = parsed.sites, target = target))
        onBack()
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            BackTopBar(if (saved == null) "New list" else saved.displayName, onBack) {
                if (saved != null) IconAction(TnIcons.Trash, "Delete this list", {
                    Store.deleteOwnRule(saved.id)
                    onBack()
                }, tint = StatusColors.Bad)
                PrimaryButton(onClick = { save() }, enabled = parsed.sites.isNotEmpty() && parsed.bad.isEmpty()) { Text("Save") }
            }
        },
    ) { pad ->
        LazyColumn(
            modifier = Modifier.imePadding(),
            contentPadding = PaddingValues(
                start = Ds.screen, end = Ds.screen,
                top = pad.calculateTopPadding() + 4.dp,
                bottom = pad.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(Ds.gapM),
        ) {
            item { Field(name, { name = it }, label = { Text("Name (optional)") }, placeholder = { Text("Office network") }, singleLine = true, modifier = Modifier.fillMaxWidth()) }
            item {
                Field(
                    text, { text = it },
                    label = { Text("IP addresses, ranges and sites") },
                    placeholder = { Text("10.20.0.0/16\n5.6.7.8-5.6.7.20\nexample.com") },
                    textStyle = TextStyle(fontFamily = Mono, fontSize = 13.sp),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp),
                )
            }
            if (parsed.bad.isNotEmpty()) item {
                Note("Not an IPv4 address, a range or a site: " + parsed.bad.take(5).joinToString(", "), Tone.Bad)
            }
            item { Muted("Separate them with new lines, spaces or commas. A site stands for everything under it too: example.com is also www.example.com.") }
            item { Caption("Where they go while the VPN is on", Modifier.padding(start = 4.dp, top = 6.dp)) }
            item { TargetRow("VPN connection", "The connection started as VPN", target == SiteRules.VPN) { target = SiteRules.VPN } }
            item { TargetRow("Direct", "Not through the VPN: the phone's own internet", target == AppRoutes.DIRECT) { target = AppRoutes.DIRECT } }
            item { TargetRow("Blocked", "Nobody gets there while the VPN is on", target == AppRoutes.BLOCK) { target = AppRoutes.BLOCK } }
            if (vault.shownProfiles.isNotEmpty()) item { Caption("A connection of its own", Modifier.padding(start = 4.dp, top = 6.dp)) }
            items(vault.shownProfiles, key = { it.id }) { p -> TargetRow(p.displayName, p.kindLabel(), target == p.id) { target = p.id } }
            if (vault.shownProfiles.isNotEmpty()) item {
                Muted("It starts and stops with the VPN and runs next to it. If it is down, these addresses are blocked rather than sent another way.")
            }
        }
    }
}

private val Vault.dnsIsRemote: Boolean
    get() = effectiveDns.route == DnsRoute.REMOTE

@Composable
private fun TargetRow(title: String, subtitle: String, on: Boolean, onClick: () -> Unit) {
    Panel(onClick = onClick, color = if (on) Fill.active else Fill.panel, padding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
        ListRow(title, subtitle, trailing = { CheckMark(on) })
    }
}
