package app.tunely.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.Attention
import app.tunely.data.Kind
import app.tunely.data.Store
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.rememberCoroutineScope
import app.tunely.service.SubscriptionUpdater
import app.tunely.service.TunnelHub
import kotlinx.coroutines.launch
import app.tunely.service.TunnelService

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val theme by Store.theme.collectAsState()
            TunelyTheme(theme) { AppRoot() }
        }
    }

    override fun onStart() {
        super.onStart()
        Attention.watch(true)
    }

    override fun onStop() {
        Attention.watch(false)
        super.onStop()
    }
}

sealed interface Screen {
    data object Home : Screen
    /** Edit a saved connection, or add one of [kind] when [id] is null. */
    data class Edit(val id: String?, val kind: Kind = Kind.SSH) : Screen
    data class Detail(val id: String) : Screen
    data object Logs : Screen
    data object Settings : Screen
    data object Dns : Screen
    /** Which connection each app uses. */
    data object Apps : Screen
    /** Pick the apps of [target]: a connection's id, or AppRoutes.DIRECT. */
    data class PickApps(val target: String) : Screen
    /** Where countries' and services' sites go. */
    data object Rules : Screen
    /** What each app uses, now and before. */
    data object Usage : Screen
    /** Choose what a new rule is about. */
    data object AddRule : Screen
    /** Where the sites of [key] go (see SiteRules). */
    data class Rule(val key: String) : Screen
    /** A rule for addresses and sites the user types in; a new one when [id] is null. */
    data class OwnRule(val id: String?) : Screen
    data class Subscription(val id: String) : Screen
    /** Keyhan Enterprise VPN: its licence file, password and connection. */
    data object Keyhan : Screen
}

@Composable
fun AppRoot() {
    val stack = remember { mutableStateListOf<Screen>(Screen.Home) }
    val go: (Screen) -> Unit = { stack.add(it) }
    val back: () -> Unit = { if (stack.size > 1) stack.removeAt(stack.lastIndex) }
    BackHandler(enabled = stack.size > 1) { back() }

    when (val s = stack.last()) {
        Screen.Home -> HomeWithMenu(go)
        is Screen.Edit -> {
            val onDeleted: () -> Unit = {
                stack.clear()
                stack.add(Screen.Home)
            }
            // Editor and status page open each other; going back and forth doesn't pile them up.
            val onDetails: (String) -> Unit = { id ->
                if (stack.getOrNull(stack.lastIndex - 1) == Screen.Detail(id)) back() else go(Screen.Detail(id))
            }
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
        is Screen.Detail -> DetailScreen(id = s.id, onBack = back, onUsage = { go(Screen.Usage) }, onEdit = {
            if (Store.profile(s.id)?.isKeyhan == true) {
                if (stack.getOrNull(stack.lastIndex - 1) == Screen.Keyhan) back() else go(Screen.Keyhan)
            } else if (stack.getOrNull(stack.lastIndex - 1) == Screen.Edit(s.id)) back() else go(Screen.Edit(s.id))
        })
        Screen.Logs -> LogsScreen(onBack = back)
        Screen.Settings -> SettingsScreen(onBack = back, onDns = { go(Screen.Dns) }, onRules = { go(Screen.Rules) }, onKeyhan = { go(Screen.Keyhan) })
        Screen.Dns -> DnsScreen(onBack = back)
        Screen.Usage -> UsageScreen(onBack = back)
        Screen.Apps -> AppsScreen(onBack = back, onPick = { go(Screen.PickApps(it)) })
        is Screen.PickApps -> PickAppsScreen(target = s.target, onBack = back)
        Screen.Rules -> RulesScreen(onBack = back, onAdd = { go(Screen.AddRule) }, onOpen = { go(Screen.Rule(it)) }, onOwn = { go(Screen.OwnRule(it)) })
        // Its place is taken by the rule's own page, so "back" from there leads to the list.
        Screen.AddRule -> AddRuleScreen(onBack = back, onPick = { stack[stack.lastIndex] = Screen.Rule(it) }, onOwn = { stack[stack.lastIndex] = Screen.OwnRule(null) })
        is Screen.OwnRule -> OwnRuleScreen(id = s.id, onBack = back)
        is Screen.Rule -> RuleScreen(key = s.key, onBack = back, onDns = { go(Screen.Dns) })
        is Screen.Subscription -> SubscriptionScreen(id = s.id, onBack = back)
        Screen.Keyhan -> KeyhanScreen(onBack = back, onDetails = { go(Screen.Detail(it)) }, onApps = { go(Screen.PickApps(it)) })
    }

    HostKeyAlertHost()
    KeyhanPromptHost()
}

/** The home screen inside the side menu, and the "Add subscription" dialog both of them open. */
@Composable
private fun HomeWithMenu(go: (Screen) -> Unit) {
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var addSubOpen by remember { mutableStateOf(false) }
    // Shut the menu as we leave, so it is closed when the user comes back.
    val fromMenu: (() -> Unit) -> Unit = { action ->
        scope.launch { drawer.snapTo(DrawerValue.Closed) }
        action()
    }
    BackHandler(enabled = drawer.isOpen) { scope.launch { drawer.close() } }

    ModalNavigationDrawer(
        drawerState = drawer,
        drawerContent = {
            SideMenu(
                onSubscription = { id -> fromMenu { go(Screen.Subscription(id)) } },
                onAddSubscription = { fromMenu { addSubOpen = true } },
                onSettings = { fromMenu { go(Screen.Settings) } },
                onLogs = { fromMenu { go(Screen.Logs) } },
                onDns = { fromMenu { go(Screen.Dns) } },
                onApps = { fromMenu { go(Screen.Apps) } },
                onRules = { fromMenu { go(Screen.Rules) } },
                onUsage = { fromMenu { go(Screen.Usage) } },
                onKeyhan = { fromMenu { go(Screen.Keyhan) } },
            )
        },
    ) {
        HomeScreen(
            onOpen = { go(Screen.Edit(it)) },
            onDetails = { go(Screen.Detail(it)) },
            onAdd = { kind -> go(Screen.Edit(null, kind)) },
            onLogs = { go(Screen.Logs) },
            onSettings = { go(Screen.Settings) },
            onDns = { go(Screen.Dns) },
            onApps = { go(Screen.PickApps(it)) },
            onMenu = { scope.launch { drawer.open() } },
            onAddSubscription = { addSubOpen = true },
            onKeyhan = { go(Screen.Keyhan) },
        )
    }

    if (addSubOpen) {
        SubscriptionDialog(
            initial = null,
            onDismiss = { addSubOpen = false },
            onSave = { name, url ->
                addSubOpen = false
                val sub = Store.addSubscription(name, url)
                SubscriptionUpdater.update(sub.id)
                go(Screen.Subscription(sub.id))
            },
        )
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
