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
import app.tunely.data.Kind
import app.tunely.data.Store
import app.tunely.service.TunnelHub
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
}

sealed interface Screen {
    data object Home : Screen
    /** Edit a saved connection, or add one of [kind] when [id] is null. */
    data class Edit(val id: String?, val kind: Kind = Kind.SSH) : Screen
    data class Detail(val id: String) : Screen
    data object Logs : Screen
    data object Settings : Screen
    data object Dns : Screen
}

@Composable
fun AppRoot() {
    val stack = remember { mutableStateListOf<Screen>(Screen.Home) }
    val go: (Screen) -> Unit = { stack.add(it) }
    val back: () -> Unit = { if (stack.size > 1) stack.removeAt(stack.lastIndex) }
    BackHandler(enabled = stack.size > 1) { back() }

    when (val s = stack.last()) {
        Screen.Home -> HomeScreen(
            onOpen = { go(Screen.Edit(it)) },
            onDetails = { go(Screen.Detail(it)) },
            onAdd = { kind -> go(Screen.Edit(null, kind)) },
            onLogs = { go(Screen.Logs) },
            onSettings = { go(Screen.Settings) },
            onDns = { go(Screen.Dns) },
        )
        is Screen.Edit -> {
            val onDeleted: () -> Unit = {
                stack.clear()
                stack.add(Screen.Home)
            }
            // Editor and status page open each other; going back and forth doesn't pile them up.
            val onDetails: (String) -> Unit = { id ->
                if (stack.getOrNull(stack.lastIndex - 1) == Screen.Detail(id)) back() else go(Screen.Detail(id))
            }
            val isXray = Store.profile(s.id)?.isXray ?: (s.kind == Kind.XRAY)
            val onOpenDns: () -> Unit = { go(Screen.Dns) }
            if (isXray) XrayEditorScreen(id = s.id, onBack = back, onDeleted = onDeleted, onDetails = onDetails, onOpenDns = onOpenDns)
            else EditorScreen(id = s.id, onBack = back, onDeleted = onDeleted, onDetails = onDetails, onOpenDns = onOpenDns)
        }
        is Screen.Detail -> DetailScreen(id = s.id, onBack = back, onEdit = {
            if (stack.getOrNull(stack.lastIndex - 1) == Screen.Edit(s.id)) back() else go(Screen.Edit(s.id))
        })
        Screen.Logs -> LogsScreen(onBack = back)
        Screen.Settings -> SettingsScreen(onBack = back, onDns = { go(Screen.Dns) })
        Screen.Dns -> DnsScreen(onBack = back)
    }

    HostKeyAlertHost()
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
