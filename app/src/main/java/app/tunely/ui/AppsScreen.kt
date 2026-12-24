package app.tunely.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tunely.data.AppRoutes
import app.tunely.data.Store
import app.tunely.vpn.AppRouter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val DIRECT_TITLE = "Direct, without VPN"

/** Every connection with the apps that use it, the apps that skip the VPN, and what the rest do. */
@Composable
fun AppsScreen(onBack: () -> Unit, onPick: (String) -> Unit) {
    val vault by Store.vault.collectAsState()
    val routes = vault.appRoutes
    // Connections that already have apps come first. Fixed while the screen is open, so rows don't jump.
    val order = remember { routes.connections.toSet() }
    val profiles = vault.shownProfiles.sortedBy { it.id !in order }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { BackTopBar("Connection per app", onBack) },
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
                Text(
                    "Give apps a connection of their own. It is used while the VPN is on: the connections you choose here " +
                        "start and stop with it, side by side.",
                    fontSize = Ds.textMeta,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
            if (AppRouter.supported) {
                item { Caption("Connections", Modifier.padding(start = 4.dp, top = 6.dp)) }
                if (profiles.isEmpty()) item {
                    Text(
                        "No connections yet. Add one on the home screen first.",
                        fontSize = Ds.textMeta,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                }
                items(profiles, key = { it.id }) { p ->
                    TargetPanel(p.displayName, p.kindLabel(), routes.appsOf(p.id)) { onPick(p.id) }
                }
            } else item {
                Note("Choosing a connection for an app needs Android 10 or newer. On this phone, apps can only be kept out of the VPN.")
            }

            item { Caption("No connection", Modifier.padding(start = 4.dp, top = 6.dp)) }
            item { TargetPanel(DIRECT_TITLE, null, routes.appsOf(AppRoutes.DIRECT)) { onPick(AppRoutes.DIRECT) } }

            // Means nothing until some app has a connection.
            if (AppRouter.supported && routes.connections.isNotEmpty()) item {
                SectionCard("All other apps", modifier = Modifier.padding(top = 6.dp)) {
                    Segmented(
                        listOf("VPN connection", "Direct"),
                        if (routes.onlyListed) 1 else 0,
                        { Store.setOthersDirect(it == 1) },
                    )
                    Text(
                        if (routes.onlyListed) "Apps you didn't choose stay out of the VPN and use the phone's own internet."
                        else "Apps you didn't choose use the connection you started as VPN.",
                        fontSize = Ds.textMeta,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun TargetPanel(title: String, tag: String?, apps: List<String>, onClick: () -> Unit) {
    Panel(
        onClick = onClick,
        color = if (apps.isNotEmpty()) Fill.active else Fill.panel,
        spacing = 8.dp,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    title,
                    fontWeight = FontWeight.Medium,
                    fontSize = Ds.textName,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (tag != null) Tag(tag)
            }
            if (apps.isEmpty()) Text("Choose apps", fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Icon(
                TnIcons.ChevronDown, null,
                modifier = Modifier.padding(start = 4.dp).size(16.dp).rotate(-90f),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (apps.isNotEmpty()) AppIconStack(apps, max = 8, size = 28.dp)
    }
}

/** Tick the apps that use [target] (a connection's id, or [AppRoutes.DIRECT]). Nothing changes until Save. */
@Composable
fun PickAppsScreen(target: String, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val vault by Store.vault.collectAsState()
    val routes = vault.appRoutes
    val direct = target == AppRoutes.DIRECT
    val profile = vault.profiles.firstOrNull { it.id == target }
    if (!direct && profile == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }

    val before = remember(target) { routes.appsOf(target).toSet() }
    var chosen by remember(target) { mutableStateOf(before) }
    var query by remember { mutableStateOf("") }
    val apps by produceState<List<AppInfo>?>(null) {
        // The ones already chosen come first, and stay there while ticks change.
        value = withContext(Dispatchers.IO) { InstalledApps.list(ctx).sortedBy { it.pkg !in before } }
    }
    val shown = apps.orEmpty().filter { query.isBlank() || it.label.contains(query.trim(), ignoreCase = true) }

    fun save() {
        val installed = apps ?: return
        val pick = installed.map { it.pkg }.filter { it in chosen }
        if (pick.toSet() != before) Store.setApps(target, pick)
        onBack()
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            BackTopBar(if (direct) DIRECT_TITLE else "Apps for ${profile?.displayName}", onBack) {
                PrimaryButton(onClick = { save() }, enabled = apps != null && (direct || AppRouter.supported)) { Text("Save") }
            }
        },
    ) { pad ->
        Column(Modifier.padding(top = pad.calculateTopPadding()).imePadding()) {
            Column(
                Modifier.padding(horizontal = Ds.screen, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(Ds.gapM),
            ) {
                if (!direct && !AppRouter.supported) Note("Choosing a connection for an app needs Android 10 or newer.")
                Field(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("Search apps") },
                    trailingIcon = {
                        if (query.isNotEmpty()) IconAction(TnIcons.Close, "Clear", { query = "" }, size = Ds.controlSmall)
                        else Icon(TnIcons.Search, null, modifier = Modifier.size(18.dp))
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Caption(
                    if (chosen.isEmpty()) "Tap the apps that should " + (if (direct) "skip the VPN" else "use this connection")
                    else "${chosen.size} chosen",
                    Modifier.padding(start = 4.dp),
                )
            }
            if (apps == null) Box(Modifier.fillMaxWidth().padding(top = 40.dp), contentAlignment = Alignment.Center) { Spinner() }
            LazyColumn(
                contentPadding = PaddingValues(start = Ds.screen, end = Ds.screen, top = 2.dp, bottom = pad.calculateBottomPadding() + 24.dp),
                verticalArrangement = Arrangement.spacedBy(Ds.gapS),
            ) {
                items(shown, key = { it.pkg }) { app ->
                    val other = routes.apps[app.pkg]?.takeIf { it != target }?.let { t ->
                        if (t == AppRoutes.DIRECT) "Direct" else vault.profiles.firstOrNull { it.id == t }?.displayName
                    } ?: "Direct".takeIf { !direct && app.pkg !in routes.apps && app.pkg in routes.outside(vault.bypassLan) }
                    AppRow(app, on = app.pkg in chosen, other = other) {
                        chosen = if (app.pkg in chosen) chosen - app.pkg else chosen + app.pkg
                    }
                }
                if (apps != null && shown.isEmpty()) item {
                    Text(
                        "No app matches \"$query\"",
                        fontSize = Ds.textMeta,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                    )
                }
            }
        }
    }
}

/** [other] is what the app uses now, when that isn't the connection being edited. */
@Composable
private fun AppRow(app: AppInfo, on: Boolean, other: String?, onClick: () -> Unit) {
    Panel(
        onClick = onClick,
        color = if (on) Fill.active else Fill.panel,
        padding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AppIcon(app.pkg, 36.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(app.label, fontWeight = FontWeight.Medium, fontSize = Ds.textName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (other != null) Text(
                    if (on) "Moves here from $other" else "Uses $other",
                    fontSize = Ds.textMeta,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(10.dp))
            CheckMark(on)
        }
    }
}

/** A connection's own apps, in its settings. */
@Composable
fun ConnectionAppsSection(id: String, onClick: () -> Unit) {
    val vault by Store.vault.collectAsState()
    val apps = vault.appRoutes.appsOf(id)
    Panel(onClick = onClick, spacing = 8.dp) {
        ListRow(
            "Apps",
            if (apps.isEmpty()) "Choose apps that always use this connection while the VPN is on" else "Always use this connection while the VPN is on",
            trailing = {
                Icon(TnIcons.ChevronDown, null, modifier = Modifier.size(18.dp).rotate(-90f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            },
        )
        if (apps.isNotEmpty()) AppIconStack(apps, max = 8, size = 28.dp)
    }
}

/** For the "Delete?" dialogs: what happens to the connection's apps and rules. Empty when it has none. */
fun appsFreedNote(id: String): String {
    val n = Store.vault.value.appRoutes.appsOf(id).size
    val rules = if (id in Store.vault.value.ruleConnections) " Its rules for sites are removed, and lists of your own that use it are switched off." else ""
    return rules + when (n) {
        0 -> ""
        1 -> " The app that uses it goes back to the VPN's connection."
        else -> " The $n apps that use it go back to the VPN's connection."
    }
}
