package app.tunely.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.Attention
import app.tunely.data.Kind
import app.tunely.data.RouteProfile
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.service.NewApps
import app.tunely.service.SpeedMeter
import app.tunely.service.SubscriptionUpdater
import app.tunely.service.TunnelHub
import app.tunely.service.TunnelService
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) NewApps.opened.value = intent.getStringExtra(NewApps.EXTRA_APP)
        setContent {
            val theme by Store.theme.collectAsState()
            TunelyTheme(theme) { AppRoot() }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(NewApps.EXTRA_APP)?.let { NewApps.opened.value = it }
    }

    override fun onStart() {
        super.onStart()
        Attention.watch(true)
    }

    override fun onResume() {
        super.onResume()
        // Also right after notifications were allowed.
        SpeedMeter.keepUp(this)
    }

    override fun onStop() {
        Attention.watch(false)
        super.onStop()
    }
}

/** The parts of the app, in the bar at the bottom. */
enum class Tab(val title: String, val icon: ImageVector) {
    HOME("Home", TnIcons.Home),
    VPN("VPN", TnIcons.Servers),
    FIREWALL("Firewall", TnIcons.Shield),
    REPORTS("Reports", TnIcons.Chart),
    SETTINGS("Settings", TnIcons.Settings),
}

/** Pages that open over the tabs. */
sealed interface Screen {
    /** Edit a saved connection, or add one of [kind] when [id] is null. */
    data class Edit(val id: String?, val kind: Kind = Kind.SSH) : Screen
    data class Detail(val id: String) : Screen
    data object Logs : Screen
    data object Dns : Screen
    /** Pick the apps of [target]: a connection's id, AppRoutes.DIRECT, AppRoutes.BLOCK, SiteRules.VPN, or what targetOf gives for a network. With [make], for this new profile. */
    data class PickApps(val target: String, val make: RouteProfile? = null) : Screen
    /** The rules that send sites to [target], as above. */
    data class Sites(val target: String) : Screen
    /** Name a new routing profile, and choose what it starts with. */
    data object NewProfile : Screen
    data class EditProfile(val id: String) : Screen
    /** Choose what a new rule is about. */
    data object AddRule : Screen
    /** Where the sites of [key] go (see SiteRules). */
    data class Rule(val key: String) : Screen
    /** A rule for addresses and sites the user types in; a new one when [id] is null. */
    data class OwnRule(val id: String?) : Screen
    data class Subscription(val id: String) : Screen
    /** Keyhan Enterprise VPN: its licence file, password and connection. */
    data object Keyhan : Screen
    data object Ads : Screen
    /** Where [app] connects to. */
    data class Requests(val app: String) : Screen
    /** Choose an app to look at its requests. */
    data object PickRequests : Screen
}

@Composable
fun AppRoot(start: Tab = Tab.HOME) {
    var tab by rememberSaveable { mutableStateOf(start) }
    /** The part of the Firewall tab that is open. */
    var part by rememberSaveable { mutableStateOf(FirewallPart.OVERVIEW) }
    val stack = remember { mutableStateListOf<Screen>() }
    val kept = rememberSaveableStateHolder()
    /** The app whose connection is being chosen. */
    var app by rememberSaveable { mutableStateOf<String?>(null) }
    var addingSub by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        NewApps.opened.collect {
            if (it == null) return@collect
            app = it
            NewApps.opened.value = null
        }
    }
    val go: (Screen) -> Unit = { stack.add(it) }
    val back: () -> Unit = { if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex) }
    /** Opens a routing profile, or with null makes one. */
    val onProfile: (String?) -> Unit = { go(if (it == null) Screen.NewProfile else Screen.EditProfile(it)) }
    val show: (Tab) -> Unit = {
        stack.clear()
        tab = it
    }
    BackHandler(enabled = stack.isNotEmpty() || tab != Tab.HOME) { if (stack.isNotEmpty()) back() else tab = Tab.HOME }

    // The speeds on the home and status pages. Nobody sees them while the app is behind another one.
    LaunchedEffect(Unit) {
        Attention.watched.collectLatest { seen ->
            if (seen) Traffic.restart()
            while (seen) {
                Traffic.sample(TunnelHub.status.value)
                SpeedMeter.reading.value.speed.let { Traffic.sampleAll(Speed(it.up, it.down)) }
                delay(1000)
            }
        }
    }

    val page = stack.lastOrNull()
    if (page != null) Page(page, stack, go, back, show)
    else Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        // The bar below already keeps clear of the phone's own buttons.
        Box(Modifier.weight(1f).consumeWindowInsets(WindowInsets.navigationBars)) {
            kept.SaveableStateProvider(tab) {
                when (tab) {
                    Tab.HOME -> HomeScreen(
                        onDetails = { go(Screen.Detail(it)) }, onApp = { app = it }, onPickApps = { go(Screen.PickApps(it)) }, onSites = { go(Screen.Sites(it)) },
                        onConnections = { show(Tab.VPN) }, onApps = { show(Tab.REPORTS) }, onSettings = { show(Tab.SETTINGS) }, onLogs = { go(Screen.Logs) }, onProfile = onProfile,
                        onFirewall = {
                            part = FirewallPart.OVERVIEW
                            show(Tab.FIREWALL)
                        },
                    )
                    Tab.VPN -> ConnectionsScreen(
                        onDetails = { go(Screen.Detail(it)) }, onAdd = { go(Screen.Edit(null, it)) },
                        onSubscription = { go(Screen.Subscription(it)) }, onAddSubscription = { addingSub = true }, onKeyhan = { go(Screen.Keyhan) },
                    )
                    Tab.FIREWALL -> FirewallScreen(
                        part, { part = it },
                        FirewallLinks(
                            onApp = { app = it }, onPickApps = { go(Screen.PickApps(it)) },
                            onAddRule = { go(Screen.AddRule) }, onRule = { go(Screen.Rule(it)) }, onOwnRule = { go(Screen.OwnRule(it)) },
                            onRequests = { go(Screen.Requests(it)) }, onPickRequests = { go(Screen.PickRequests) },
                            onAds = { go(Screen.Ads) }, onDns = { go(Screen.Dns) }, onProfile = onProfile,
                        ),
                    )
                    Tab.REPORTS -> ReportsScreen(onApp = { app = it }, onLogs = { go(Screen.Logs) })
                    Tab.SETTINGS -> SettingsScreen(onKeyhan = { go(Screen.Keyhan) })
                }
            }
        }
        TabBar(tab) { tab = it }
    }

    app?.let {
        AppSheet(it, onRequests = {
            app = null
            go(Screen.Requests(it))
        }) { app = null }
    }
    if (addingSub) SubscriptionDialog(
        initial = null,
        onDismiss = { addingSub = false },
        onSave = { name, url ->
            addingSub = false
            val sub = Store.addSubscription(name, url)
            SubscriptionUpdater.update(sub.id)
            go(Screen.Subscription(sub.id))
        },
    )
    FirewallHost()
    KeepFlags()
    HostKeyAlertHost()
    KeyhanPromptHost()
}

@Composable
private fun Page(s: Screen, stack: MutableList<Screen>, go: (Screen) -> Unit, back: () -> Unit, show: (Tab) -> Unit) {
    fun before() = stack.getOrNull(stack.lastIndex - 1)
    when (s) {
        is Screen.Edit -> {
            val onDeleted: () -> Unit = { stack.clear() }
            // Editor and status page open each other; going back and forth doesn't pile them up.
            val onDetails: (String) -> Unit = { id -> if (before() == Screen.Detail(id)) back() else go(Screen.Detail(id)) }
            val onOpenDns: () -> Unit = { go(Screen.Dns) }
            val onApps: (String) -> Unit = { id -> go(Screen.PickApps(id)) }
            when (Store.profile(s.id)?.kind ?: s.kind) {
                Kind.XRAY -> XrayEditorScreen(id = s.id, onBack = back, onDeleted = onDeleted, onDetails = onDetails, onOpenDns = onOpenDns, onApps = onApps)
                Kind.OPENVPN -> OpenVpnEditorScreen(id = s.id, onBack = back, onDeleted = onDeleted, onDetails = onDetails, onOpenDns = onOpenDns, onApps = onApps)
                Kind.WIREGUARD -> WireGuardEditorScreen(id = s.id, onBack = back, onDeleted = onDeleted, onDetails = onDetails, onOpenDns = onOpenDns, onApps = onApps)
                Kind.ANYCONNECT, Kind.L2TP, Kind.SSTP, Kind.IKEV2 -> VpnServerEditorScreen(id = s.id, newKind = s.kind, onBack = back, onDeleted = onDeleted, onDetails = onDetails, onOpenDns = onOpenDns, onApps = onApps)
                else -> EditorScreen(id = s.id, onBack = back, onDeleted = onDeleted, onDetails = onDetails, onOpenDns = onOpenDns, onApps = onApps)
            }
        }
        is Screen.Detail -> DetailScreen(id = s.id, onBack = back, onUsage = { show(Tab.REPORTS) }, onEdit = {
            val editor = if (Store.profile(s.id)?.isKeyhan == true) Screen.Keyhan else Screen.Edit(s.id)
            if (before() == editor) back() else go(editor)
        })
        Screen.Logs -> LogsScreen(onBack = back)
        Screen.Dns -> DnsScreen(onBack = back)
        is Screen.PickApps -> PickAppsScreen(
            target = s.target, make = s.make,
            // Not from the connection's own pages, which would open each other without end.
            onDetails = if (before() == null || before() is Screen.Sites) ({ go(Screen.Detail(it)) }) else null,
            onSites = if (before() is Screen.Sites) null else ({ go(Screen.Sites(s.target)) }),
            onBack = { if (s.make != null && before() == Screen.NewProfile && Store.vault.value.routeProfile == s.make.id) stack.clear() else back() },
        )
        is Screen.Sites -> SitesScreen(
            target = s.target, onBack = back, onOpen = { go(Screen.Rule(it)) }, onOwn = { go(Screen.OwnRule(it)) }, onAdd = { go(Screen.AddRule) },
            onApps = if (before() is Screen.PickApps) null else ({ go(Screen.PickApps(s.target)) }),
        )
        is Screen.EditProfile -> EditProfileScreen(id = s.id, onBack = back)
        Screen.NewProfile -> NewProfileScreen(onBack = back, onPick = { go(Screen.PickApps(SiteRules.VPN, it)) })
        // Its place is taken by the rule's own page, so "back" from there leads to the list.
        Screen.AddRule -> AddRuleScreen(onBack = back, onPick = { stack[stack.lastIndex] = Screen.Rule(it) }, onOwn = { stack[stack.lastIndex] = Screen.OwnRule(null) })
        is Screen.OwnRule -> OwnRuleScreen(id = s.id, onBack = back)
        is Screen.Rule -> RuleScreen(key = s.key, onBack = back, onDns = { go(Screen.Dns) })
        is Screen.Subscription -> SubscriptionScreen(id = s.id, onBack = back)
        is Screen.Requests -> RequestsScreen(app = s.app, onBack = back, onApp = { go(Screen.Requests(it)) }, onPick = { go(Screen.PickRequests) })
        // Its place is taken by the app's page.
        Screen.PickRequests -> PickRequestsScreen(onBack = back, onPick = { stack[stack.lastIndex] = Screen.Requests(it) })
        Screen.Ads -> AdBlockScreen(onBack = back, onDns = { go(Screen.Dns) })
        Screen.Keyhan -> KeyhanScreen(onBack = back, onDetails = { go(Screen.Detail(it)) }, onApps = { go(Screen.PickApps(it)) })
    }
}

@Composable
private fun TabBar(tab: Tab, onTab: (Tab) -> Unit) {
    val cs = MaterialTheme.colorScheme
    Column(Modifier.background(cs.surface)) {
        Line()
        Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 4.dp).selectableGroup()) {
            Tab.entries.forEach { t ->
                val on = t == tab
                val color = if (on) cs.primary else cs.onSurfaceVariant
                Column(
                    Modifier.weight(1f).selectable(on, interactionSource = null, indication = null, role = Role.Tab) { onTab(t) }.padding(top = 7.dp, bottom = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Box(Modifier.size(width = 52.dp, height = 28.dp).background(if (on) Fill.active else Color.Transparent, CircleShape), contentAlignment = Alignment.Center) {
                        Icon(t.icon, null, Modifier.size(20.dp), tint = color)
                    }
                    Text(t.title, fontSize = 11.sp, lineHeight = 14.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium, color = color, maxLines = 1)
                }
            }
        }
    }
}

/** Shown when a server's identity key no longer matches the one we trusted. */
@Composable
fun HostKeyAlertHost() {
    val ctx = LocalContext.current
    val alerts by TunnelHub.hostKeyAlerts.collectAsState()
    val alert = alerts.firstOrNull() ?: return
    var typed by remember(alert.keyId) { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = {},
        properties = BlockingDialog,
        title = { Text("Server identity changed") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "${alert.profileName} (${alert.alias}) is showing a different host key than before. " +
                        "This happens after a server reinstall, or when someone is intercepting the connection. " +
                        "Tunely stopped connecting."
                )
                Text("Trusted: ${alert.oldFingerprint}", fontFamily = Mono, fontSize = 11.5.sp)
                Text("Shown now: ${alert.newFingerprint}", fontFamily = Mono, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.error)
                Field(
                    value = typed,
                    onValueChange = { typed = it },
                    label = { Text("Type trust to accept the new key") },
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            GhostButton(
                enabled = typed.trim().equals("trust", ignoreCase = true),
                onClick = {
                    Store.putKnownHost(alert.keyId, alert.newKeyBase64)
                    TunnelHub.dismissHostKey(alert)
                    TunnelService.send(ctx, TunnelService.ACTION_START, alert.profileId)
                },
            ) { Text("Accept new key") }
        },
        dismissButton = {
            PrimaryButton(onClick = { TunnelHub.dismissHostKey(alert) }) { Text("Keep blocked") }
        },
    )
}
