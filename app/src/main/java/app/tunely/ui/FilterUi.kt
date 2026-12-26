@file:OptIn(ExperimentalMaterial3Api::class)

package app.tunely.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tunely.data.AppRoutes
import app.tunely.data.Filter
import app.tunely.data.Protocol
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.data.Vault
import app.tunely.vpn.AppRouter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private fun filterTarget(target: String, vault: Vault): String = when (target) {
    AppRoutes.BLOCK -> "Block"
    Filter.ALLOW -> "Allow"
    SiteRules.VPN -> "VPN"
    else -> targetName(target, vault)
}

private fun filterTone(target: String): Tone = when (target) {
    AppRoutes.BLOCK -> Tone.Bad
    Filter.ALLOW, AppRoutes.DIRECT -> Tone.Good
    else -> Tone.Accent
}

private fun whatItDoes(target: String, vault: Vault): String = when (target) {
    AppRoutes.BLOCK -> "Nothing gets there, with the VPN and without it."
    Filter.ALLOW -> "Goes its usual way: an exception from a wider filter that blocks it."
    AppRoutes.DIRECT -> "Uses the phone's own internet while the VPN is on."
    SiteRules.VPN -> "Goes through the VPN connection while the VPN is on, also from an app that goes direct."
    else -> "Goes through ${targetName(target, vault)} while the VPN is on. If that is down, it is blocked rather than sent another way."
}

/** Everything that can happen to a filter's traffic, as pills, with a line about the one that is [chosen]. */
@Composable
internal fun FilterTargets(chosen: String?, vault: Vault, onPick: (String) -> Unit) {
    val all = listOf(AppRoutes.BLOCK, Filter.ALLOW, AppRoutes.DIRECT, SiteRules.VPN) + vault.shownProfiles.map { it.id }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        all.forEach { t -> Pill(filterTarget(t, vault), t == chosen) { onPick(t) } }
    }
    if (chosen != null) Muted(whatItDoes(chosen, vault), Modifier.padding(horizontal = 2.dp))
}

/** What is said in the filters about [filter]'s traffic, for a row that is about something else. */
@Composable
internal fun FilterTag(target: String, vault: Vault) = Tag(filterTarget(target, vault), filterTone(target), modifier = Modifier.widthIn(max = 120.dp))

/** The user's filters: those of [app] and the ones that hold for it, or with null all there are. Each can be changed here. */
@Composable
fun FilterList(app: String?, modifier: Modifier = Modifier) {
    val vault by Store.vault.collectAsState()
    /** The one that is being changed, and whose it is. With a null filter, a new one. */
    var opened by remember { mutableStateOf<Pair<String, Filter?>?>(null) }
    val all = vault.appRoutes.filters
    val everyone = all[AppRoutes.EVERY].orEmpty()
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Ds.gapM)) {
        if (app != null && !isNoApp(app)) {
            FilterRows("For this app", app, all[app].orEmpty(), vault) { opened = app to it }
        }
        if (everyone.isNotEmpty()) FilterRows("For all apps", AppRoutes.EVERY, everyone, vault) { opened = AppRoutes.EVERY to it }
        if (app == null) all.filterKeys { it != AppRoutes.EVERY }.forEach { (a, list) -> FilterRows(appName(a), a, list, vault) { opened = a to it } }
        if (if (app == null) all.isEmpty() else all[app] == null && everyone.isEmpty())
            Muted("No filters yet. Tap a request to make one, or type in a site, an address or a port.", Modifier.padding(start = 4.dp))
        TonalButton(onClick = { opened = (app?.takeUnless(::isNoApp) ?: AppRoutes.EVERY) to null }, modifier = Modifier.fillMaxWidth()) { Text("Add a filter") }
    }
    opened?.let { (who, f) -> FilterSheet(who, f) { opened = null } }
}

@Composable
private fun FilterRows(title: String, who: String, list: List<Filter>, vault: Vault, onOpen: (Filter) -> Unit) {
    if (list.isEmpty()) return
    Caption(title, Modifier.padding(start = 4.dp, top = 6.dp))
    Rows(list.map { f ->
        {
            Row(
                Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "Change this filter") { onOpen(f) }.heightIn(min = 52.dp).padding(start = 14.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (who != AppRoutes.EVERY) AppIcon(who, 24.dp)
                Text(f.label, Modifier.weight(1f), fontSize = Ds.textBody, fontFamily = Mono, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (f.on) FilterTag(f.target, vault) else Tag("Off")
                Toggle(f.on, { Store.putFilter(who, f.copy(on = it)) }, Modifier.semantics { contentDescription = "Use ${f.label}" })
            }
        }
    })
}

/** The part of the Rules page about single places and apps. */
@Composable
fun FilterSection(modifier: Modifier = Modifier) {
    if (!AppRouter.supported) return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Ds.gapM)) {
        Caption("Filters, for one app or for all", Modifier.padding(start = 4.dp, top = 6.dp))
        FilterList(null)
        Muted("A filter wins over all other rules. An app's own filters win over those for all apps, and then the narrower one wins.", Modifier.padding(start = 4.dp))
    }
}

/** Makes a filter for [who], an app or [AppRoutes.EVERY], or changes the [saved] one. [place] is typed in already. */
@Composable
internal fun FilterSheet(who: String, saved: Filter?, place: String = "", onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface) {
        FilterEditor(who, saved, place, onDismiss)
    }
}

@Composable
private fun FilterEditor(who: String, saved: Filter?, place: String, onDone: () -> Unit) {
    val vault by Store.vault.collectAsState()
    /** Null while an app is still to be picked. */
    var whose by remember { mutableStateOf<String?>(who) }
    var app by remember { mutableStateOf(who.takeIf { it != AppRoutes.EVERY }) }
    var text by remember { mutableStateOf(saved?.copy(protocol = Protocol.ANY)?.let { if (it.site.isEmpty()) if (it.port > 0) ":${it.port}" else "*" else it.label } ?: place) }
    var protocol by remember { mutableStateOf(saved?.protocol ?: Protocol.ANY) }
    var target by remember { mutableStateOf(saved?.target ?: AppRoutes.BLOCK) }
    val typed = Filter.parse(text)?.copy(protocol = protocol, target = target)

    fun save() {
        val to = whose ?: return
        val f = typed ?: return
        if (saved != null) Store.removeFilter(who, saved)
        Store.putFilter(to, f)
        onDone()
    }

    Column(
        Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(start = Ds.screen, end = Ds.screen, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(Ds.gapM),
    ) {
        Text(if (saved == null) "New filter" else "Change the filter", fontWeight = FontWeight.SemiBold, fontSize = Ds.textTitle)
        Field(
            value = text, onValueChange = { text = it }, modifier = Modifier.fillMaxWidth(), singleLine = true,
            label = { Text("Site, address or port") }, placeholder = { Text("example.com, 1.2.3.4 or :25") },
            supportingText = { Text(if (text.isNotBlank() && typed == null) "Not a site, an address or a port" else "Also a range like 1.2.3.0/24, a port with it like example.com:443, or * for everything") },
        )
        Segmented(listOf("TCP and UDP", "Only TCP", "Only UDP"), protocol.ordinal, { protocol = Protocol.entries[it] })

        Caption("What happens to it", Modifier.padding(start = 2.dp, top = 6.dp))
        FilterTargets(target, vault) { target = it }

        Caption("For", Modifier.padding(start = 2.dp, top = 6.dp))
        Segmented(listOf("All apps", "One app"), if (whose == AppRoutes.EVERY) 0 else 1, { whose = if (it == 0) AppRoutes.EVERY else app })
        if (whose != AppRoutes.EVERY) {
            whose?.let { a ->
                ListRow(appName(a), leading = { AppIcon(a, 28.dp) }, trailing = { TonalButton(onClick = { whose = null }) { Text("Change") } })
            } ?: PickOne {
                app = it
                whose = it
            }
        } else Muted("All traffic passes through Tunely for this, and that takes more battery. Apps that go direct are left out.", Modifier.padding(horizontal = 2.dp))
        if (target == AppRoutes.BLOCK) FirewallHint(vault)

        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(Ds.gapM)) {
            if (saved != null) DangerButton(onClick = {
                Store.removeFilter(who, saved)
                onDone()
            }) { Text("Delete") }
            PrimaryButton(onClick = ::save, enabled = typed != null && whose != null, modifier = Modifier.weight(1f)) { Text("Save") }
        }
    }
}

private const val MAX_APPS = 8

/** Finds one app by its name. */
@Composable
private fun PickOne(onPick: (String) -> Unit) {
    val ctx = LocalContext.current
    var query by remember { mutableStateOf("") }
    val apps by produceState<List<AppInfo>?>(null) { value = withContext(Dispatchers.IO) { InstalledApps.list(ctx) } }
    SearchField(query, "Search apps") { query = it }
    val shown = apps.orEmpty().filter { query.isBlank() || it.label.contains(query.trim(), ignoreCase = true) }
    if (shown.isNotEmpty()) Rows(shown.take(MAX_APPS).map { a ->
        {
            Row(
                Modifier.fillMaxWidth().clickable(role = Role.Button) { onPick(a.pkg) }.heightIn(min = 48.dp).padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                AppIcon(a.pkg, 28.dp)
                Text(a.label, fontSize = Ds.textBody, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    })
    if (shown.size > MAX_APPS) Muted("${shown.size - MAX_APPS} more. Type a part of the name.", Modifier.padding(horizontal = 2.dp))
}
