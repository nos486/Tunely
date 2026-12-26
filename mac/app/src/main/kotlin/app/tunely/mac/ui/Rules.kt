package app.tunely.mac.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tunely.data.AppRoutes
import app.tunely.data.DnsRoute
import app.tunely.data.ExitIp
import app.tunely.data.OwnRule
import app.tunely.data.Profile
import app.tunely.data.SiteRules
import app.tunely.data.SiteText
import app.tunely.data.Store
import app.tunely.data.Vault
import app.tunely.geo.GeoRules
import app.tunely.geo.GeoStatus
import app.tunely.mac.MacApps
import app.tunely.mac.MacHost
import app.tunely.mac.Tunnels
import app.tunely.ui.TnIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.image.BufferedImage
import java.io.File
import javax.swing.filechooser.FileSystemView

private fun title(key: String): String = if (SiteRules.isCountry(key)) "${ExitIp("", key.uppercase()).flag}  ${SiteRules.name(key)}" else SiteRules.name(key)

private fun targetName(target: String, vault: Vault): String = when (target) {
    AppRoutes.DIRECT -> "Direct"
    AppRoutes.BLOCK -> "Blocked"
    SiteRules.VPN -> "Through the VPN"
    else -> vault.profiles.firstOrNull { it.id == target }?.displayName ?: "Deleted connection"
}

/** [own] is for a list the user typed in: only that can lead to Keyhan, a company network with its own DNS. */
private fun targets(vault: Vault, own: Boolean): List<Profile> = vault.shownProfiles.filter { Tunnels.supported(it) && (own || !it.isKeyhan) }

private fun targetChoices(vault: Vault, own: Boolean, chosen: String?, onChoose: (String) -> Unit): List<MenuChoice?> = listOf(
    MenuChoice("Direct", "Not through the VPN", chosen = chosen == AppRoutes.DIRECT) { onChoose(AppRoutes.DIRECT) },
    MenuChoice("Through the VPN", "The connection with this Mac's traffic", chosen = chosen == SiteRules.VPN) { onChoose(SiteRules.VPN) },
    MenuChoice("Blocked", "Goes nowhere while the VPN is on", chosen = chosen == AppRoutes.BLOCK) { onChoose(AppRoutes.BLOCK) },
    null,
) + targets(vault, own).map { p -> MenuChoice(p.displayName, "Runs next to the VPN for this", chosen = chosen == p.id) { onChoose(p.id) } }

/** Where addresses, sites, countries and services go while a connection has this Mac's traffic. */
@Composable
fun RulesPage(host: MacHost, actions: Actions) {
    val vault by Store.vault.collectAsState()
    val status by GeoRules.status.collectAsState()
    val scope = rememberCoroutineScope()
    var adding by remember { mutableStateOf(false) }
    var addingApp by remember { mutableStateOf(false) }
    val whole by host.wholeMac.collectAsState()
    LaunchedEffect(vault.rules.keys) { GeoRules.sync(onlyMissing = true) }
    val busy = vault.rules.keys.any { status[it]?.updating == true }

    PageFrame("Rules", "What goes through the VPN and what goes around it", actions = {
        MenuOf({
            listOf(
                MenuChoice("IP addresses or sites", "Ranges and names that you type in", TnIcons.Edit) { actions.open(Over.OwnList(null)) },
                MenuChoice("A service or a country", "Such as YouTube, or sites in Iran", TnIcons.Globe) { adding = true },
                MenuChoice("An app", "Such as Telegram, through a connection of its own", TnIcons.Laptop) { addingApp = true },
            )
        }) { open -> Action("Add a rule", strong = true, icon = TnIcons.Plus, onClick = open) }
    }) {
        Panel {
            Setting("Everything without a rule", if (vault.restDirect) "Only what a rule sends into the VPN uses it" else "All traffic uses the VPN, except what a rule sends elsewhere") {
                Choice(listOf(false to "Uses the VPN", true to "Goes direct"), vault.restDirect) { actions.save { Store.setRestDirect(it) } }
            }
        }

        Caption("Your IP addresses and sites")
        if (vault.ownRules.isEmpty()) Panel(onClick = { actions.open(Over.OwnList(null)) }) {
            Text("Add a list", fontWeight = FontWeight.Medium, color = accent)
            Note("For example, 10.20.0.0/16 and company.com only through your company's connection, or your bank's site around the VPN.")
        } else Rows(*vault.ownRules.map { r ->
            @Composable {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(r.displayName, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Note(ownSummary(r), lines = 1)
                    }
                    Target(vault, own = true, r.target, dim = !r.on) { actions.save { Store.putOwnRule(r.copy(target = it)) } }
                    IconAction(TnIcons.Edit, "Edit") { actions.open(Over.OwnList(r.id)) }
                    Switch(r.on) { actions.save { Store.putOwnRule(r.copy(on = it)) } }
                }
            }
        }.toTypedArray())

        Caption("Apps")
        Panel {
            val routes = vault.appRoutes
            Setting(
                "All other apps",
                when {
                    routes.othersBlocked -> "Only apps in this list have internet"
                    routes.onlyListed -> "Only apps in this list use the VPN"
                    routes.othersDirect -> "Add an app that uses the VPN. Until then all apps do"
                    else -> "Apps that are not in this list"
                },
            ) {
                Choice(listOf(SiteRules.VPN to "VPN", AppRoutes.DIRECT to "Direct", AppRoutes.BLOCK to "Blocked"), routes.others) { actions.save { Store.setOthers(it) } }
            }
        }
        val apps = vault.appRoutes.apps.toList().sortedBy { MacApps.name(it.first).lowercase() }
        if (apps.isEmpty()) Panel(onClick = { addingApp = true }) {
            Text("Add an app", fontWeight = FontWeight.Medium, color = accent)
            Note("For example, your browser through one connection, your mail through another, and games around the VPN.")
        } else Rows(*apps.map { (app, target) ->
            @Composable {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    AppIcon(app)
                    Text(MacApps.name(app), Modifier.weight(1f), fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Target(vault, own = true, target) { actions.save { Store.setApp(app, it) } }
                    IconAction(TnIcons.Trash, "Remove") { actions.save { Store.setApp(app, null) } }
                }
            }
        }.toTypedArray())
        if ((apps.isNotEmpty() || vault.appRoutes.others != SiteRules.VPN) && !whole) Note("Rules for apps only work while this Mac's traffic goes through the VPN. Choose that in Settings.", Status.Warn)
        if (apps.any { MacApps.name(it.first) == "Safari" }) Note("macOS loads Safari's pages together with those that other apps show, so this rule holds for some of them too.")

        Caption("Services and countries")
        if (vault.rules.isEmpty()) Note("None")
        else Rows(*vault.rules.toList().map { (key, target) ->
            @Composable {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(title(key), fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val st = status[key]
                        Note(summary(st), if (st?.error != null && !st.updating) Status.Bad else muted)
                    }
                    Target(vault, own = false, target) { actions.save { Store.setRule(key, it) } }
                    IconAction(TnIcons.Trash, "Remove") { actions.save { Store.setRule(key, null) } }
                }
            }
        }.toTypedArray())
        if (vault.rules.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) { Note("The lists are updated once a week by themselves.") }
            Action(if (busy) "Updating…" else "Update lists", enabled = !busy) { scope.launch(Dispatchers.IO) { runCatching { GeoRules.updateAll() } } }
        }
        if (vault.effectiveDns.route == DnsRoute.REMOTE && vault.rules.keys.any { SiteRules.isCountry(it) && it != SiteRules.IRAN }) {
            Note("With DNS at the other end, sites of a country under names like .com are missed. Choose DNS servers of your own on the DNS page to catch them.")
        }
        Note("If two rules match, your own lists win, then the app's, then services, then countries. An app that goes direct or is blocked is so for everything. Of two lists, the narrower range or the longer name wins. A connection chosen for a rule runs next to the VPN, and if it is down, its traffic is blocked rather than sent another way.")
    }
    if (addingApp) AppSheet(vault, actions) { addingApp = false }
    if (adding) AddSheet(vault, { adding = false }) { key, target ->
        adding = false
        actions.save { Store.setRule(key, target) }
    }
}

/** Services and countries without a rule, and where to send the one that is picked. */
@Composable
private fun AddSheet(vault: Vault, onClose: () -> Unit, onAdd: (String, String) -> Unit) {
    var search by remember { mutableStateOf("") }
    var countries by remember { mutableStateOf(false) }
    val found = remember(search, countries) {
        val q = search.trim()
        (if (countries) SiteRules.countries else SiteRules.SERVICES.map { it.key }).filter { it !in vault.rules && (q.isEmpty() || SiteRules.name(it).contains(q, ignoreCase = true)) }
    }
    Sheet("A rule for a service or a country", onClose, { Action("Cancel", onClick = onClose) }) {
        Choice(listOf(false to "Services", true to "Countries"), countries) { countries = it }
        Field("", search, { search = it }, Modifier.fillMaxWidth(), hint = "Search", icon = TnIcons.Search)
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 300.dp)) {
            items(found, key = { it }) { key ->
                Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(title(key), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    MenuOf({ targetChoices(vault, own = false, chosen = null) { onAdd(key, it) } }) { open -> Action("Send it…", onClick = open) }
                }
            }
        }
    }
}

/** The apps on this Mac without a rule, and where to send the one that is picked. */
@Composable
private fun AppSheet(vault: Vault, actions: Actions, onClose: () -> Unit) {
    var search by remember { mutableStateOf("") }
    val all by produceState<List<String>?>(null) { value = withContext(Dispatchers.IO) { runCatching { MacApps.installed() }.getOrDefault(emptyList()) } }
    val found = all.orEmpty().filter { it !in vault.appRoutes.apps && MacApps.name(it).contains(search.trim(), ignoreCase = true) }
    fun add(app: String, target: String) {
        onClose()
        actions.save { Store.setApp(app, target) }
    }
    Sheet("A rule for an app", onClose, { Action("Cancel", onClick = onClose) }) {
        Field("", search, { search = it }, Modifier.fillMaxWidth(), hint = "Search", icon = TnIcons.Search)
        LazyColumn(Modifier.fillMaxWidth().height(300.dp)) {
            if (found.isEmpty()) item { Note(if (all == null) "Looking for apps…" else "Nothing found") }
            items(found, key = { it }) { app ->
                Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    AppIcon(app)
                    Text(MacApps.name(app), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    MenuOf({ targetChoices(vault, own = true, chosen = null) { add(app, it) } }) { open -> Action("Send it…", onClick = open) }
                }
            }
        }
    }
}

/** The app's own icon, as Finder shows it. */
@Composable
internal fun AppIcon(app: String) {
    val image by produceState<ImageBitmap?>(null, app) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val icon = FileSystemView.getFileSystemView().getSystemIcon(File(app), 32, 32) ?: return@runCatching null
                BufferedImage(icon.iconWidth, icon.iconHeight, BufferedImage.TYPE_INT_ARGB).also { b ->
                    b.createGraphics().apply { icon.paintIcon(null, this, 0, 0) }.dispose()
                }.toComposeImageBitmap()
            }.getOrNull()
        }
    }
    Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
        image?.let { Image(it, null, Modifier.size(24.dp)) } ?: Icon(TnIcons.Laptop, null, Modifier.size(18.dp), tint = muted)
    }
}

private fun ownSummary(r: OwnRule): String {
    val ranges = r.sites.count { SiteText.range(it) != null }
    val names = r.sites.size - ranges
    return listOfNotNull(
        "$ranges IP ${if (ranges == 1) "range" else "ranges"}".takeIf { ranges > 0 },
        "$names ${if (names == 1) "site" else "sites"}".takeIf { names > 0 },
        r.sites.take(4).joinToString(", ").takeIf { r.name.isNotBlank() },
    ).joinToString("  ·  ")
}

private fun summary(st: GeoStatus?): String = when {
    st == null -> "Loading its list…"
    st.updating -> "Downloading its list…"
    st.error != null -> "Its list could not be downloaded: ${st.error}"
    else -> listOfNotNull("${st.domains} domains".takeIf { st.domains > 0 }, "${st.ipRanges} IP ranges".takeIf { st.ipRanges > 0 }).joinToString(", ").ifEmpty { "No list yet" }
}

@Composable
private fun Target(vault: Vault, own: Boolean, chosen: String, dim: Boolean = false, onChoose: (String) -> Unit) {
    val color: Color = if (dim) muted else if (chosen == AppRoutes.DIRECT) Status.Good else if (chosen == AppRoutes.BLOCK) Status.Bad else accent
    MenuOf({ targetChoices(vault, own, chosen, onChoose) }) { open -> Action(targetName(chosen, vault) + "  ▾", color = color, onClick = open) }
}

/** Addresses and sites that the user types in, and where they go. */
@Composable
fun OwnListPage(id: String?, actions: Actions) {
    val vault by Store.vault.collectAsState()
    val saved = remember { vault.ownRules.firstOrNull { it.id == id } }
    var name by remember { mutableStateOf(saved?.name.orEmpty()) }
    var text by remember { mutableStateOf(saved?.sites.orEmpty().joinToString("\n")) }
    var target by remember { mutableStateOf(saved?.target ?: if (vault.restDirect) SiteRules.VPN else AppRoutes.DIRECT) }
    val parsed = remember(text) { SiteText.parse(text) }

    PageFrame(if (saved == null) "New list" else saved.displayName, "IP addresses and sites", onBack = actions::back, actions = {
        if (saved != null) IconAction(TnIcons.Trash, "Delete", Status.Bad) {
            actions.confirm("Delete ${saved.displayName}?", "Its addresses then go where everything without a rule goes.", "Delete") {
                actions.save { Store.deleteOwnRule(saved.id) }
                actions.back()
            }
        }
        Action("Cancel") { actions.back() }
        Action("Save", strong = true, enabled = parsed.sites.isNotEmpty() && parsed.bad.isEmpty()) {
            actions.save {
                Store.putOwnRule((saved ?: OwnRule()).copy(name = name.trim(), sites = parsed.sites, target = target))
                actions.back()
            }
        }
    }) {
        Panel {
            Field("Name", name, { name = it }, Modifier.fillMaxWidth(), hint = "Optional, such as Office network")
            Field("IP addresses, ranges and sites", text, { text = it }, Modifier.fillMaxWidth(), hint = "10.20.0.0/16\n5.6.7.8-5.6.7.20\ncompany.com", lines = 7)
            if (parsed.bad.isNotEmpty()) Note("Not an IPv4 address, a range or a site: ${parsed.bad.take(5).joinToString(", ")}", Status.Bad)
            else if (parsed.sites.isNotEmpty()) Note(ownSummary(OwnRule(sites = parsed.sites)), Status.Good)
            Note("Separate them with new lines, spaces or commas. A site stands for everything under it too: company.com is also mail.company.com.")
        }
        Caption("Where they go")
        Panel {
            Option("Through the VPN", "The connection with this Mac's traffic", target == SiteRules.VPN) { target = SiteRules.VPN }
            Option("Direct", "Around the VPN, over this Mac's own network", target == AppRoutes.DIRECT) { target = AppRoutes.DIRECT }
            Option("Blocked", "Nobody gets there while the VPN is on", target == AppRoutes.BLOCK) { target = AppRoutes.BLOCK }
            targets(vault, own = true).forEach { p -> Option("Through ${p.displayName}", "${p.address}. Runs next to the VPN for this", target == p.id) { target = p.id } }
        }
    }
}
