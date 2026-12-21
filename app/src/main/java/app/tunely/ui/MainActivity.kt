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
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
}

@Composable
fun AppRoot() {
    val stack = remember { mutableStateListOf<Screen>(Screen.Home) }
    val go: (Screen) -> Unit = { stack.add(it) }
    val back: () -> Unit = { if (stack.size > 1) stack.removeAt(stack.lastIndex) }
    BackHandler(enabled = stack.size > 1) { back() }

    when (val s = stack.last()) {
        Screen.Home -> HomeScreen(
            onOpen = { go(Screen.Detail(it)) },
            onAdd = { kind -> go(Screen.Edit(null, kind)) },
            onLogs = { go(Screen.Logs) },
            onSettings = { go(Screen.Settings) },
        )
        is Screen.Edit -> {
            val onDeleted: () -> Unit = {
                stack.clear()
                stack.add(Screen.Home)
            }
            val isXray = Store.profile(s.id)?.isXray ?: (s.kind == Kind.XRAY)
            if (isXray) XrayEditorScreen(id = s.id, onBack = back, onDeleted = onDeleted)
            else EditorScreen(id = s.id, onBack = back, onDeleted = onDeleted)
        }
        is Screen.Detail -> DetailScreen(id = s.id, onBack = back, onEdit = { go(Screen.Edit(s.id)) })
        Screen.Logs -> LogsScreen(onBack = back)
        Screen.Settings -> SettingsScreen(onBack = back)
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
                Text("Trusted: ${alert.oldFingerprint}", fontFamily = Mono, fontSize = 12.sp)
                Text("Shown now: ${alert.newFingerprint}", fontFamily = Mono, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                OutlinedTextField(
                    value = typed,
                    onValueChange = { typed = it },
                    label = { Text("Type trust to accept the new key") },
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = typed.trim().equals("trust", ignoreCase = true),
                onClick = {
                    Store.putKnownHost(alert.keyId, alert.newKeyBase64)
                    TunnelHub.dismissHostKey(alert)
                    TunnelService.send(ctx, TunnelService.ACTION_START, alert.profileId)
                },
            ) { Text("Accept new key") }
        },
        dismissButton = {
            Button(onClick = { TunnelHub.dismissHostKey(alert) }) { Text("Keep blocked") }
        },
    )
}
