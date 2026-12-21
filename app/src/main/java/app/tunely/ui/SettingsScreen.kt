@file:OptIn(ExperimentalMaterial3Api::class)

package app.tunely.ui

import android.Manifest
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.tunely.BuildConfig
import app.tunely.data.ShareLinks
import app.tunely.data.Store
import app.tunely.update.UpdateController
import app.tunely.update.UpdateState
import app.tunely.update.Updater

private const val SERVER_HELP = """# /etc/ssh/sshd_config on the server
GatewayPorts clientspecified
AllowTcpForwarding yes
ClientAliveInterval 30
ClientAliveCountMax 3

# then
sudo systemctl restart ssh
sudo ufw allow 8080/tcp   # if the port must be public"""

@Composable
fun SettingsScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val theme by Store.theme.collectAsState()
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        tick++
        onPauseOrDispose { }
    }
    val notifOk = remember(tick) { SystemChecks.notificationsAllowed(ctx) }
    val batteryOk = remember(tick) { SystemChecks.ignoringBattery(ctx) }
    var helpOpen by remember { mutableStateOf(false) }
    var advancedOpen by remember { mutableStateOf(false) }

    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) {
            val ok = runCatching {
                val text = ShareLinks.encodeAll(Store.profiles) + "\n"
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
            }.isSuccess
            Toast.makeText(ctx, if (ok) "${Store.profiles.size} connection(s) exported" else "Export failed", Toast.LENGTH_SHORT).show()
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val msg = runCatching {
                val text = ctx.contentResolver.openInputStream(uri)?.use { String(it.readBytes()) }.orEmpty()
                val (added, bad) = Store.importText(text)
                "Imported $added connection(s)" + if (bad > 0) ", skipped $bad line(s) that weren't links" else ""
            }.getOrElse { "That file isn't a Tunely export" }
            Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { BackTopBar("Settings", onBack) },
    ) { pad ->
        Column(
            Modifier.padding(pad).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SectionCard("Keep running") {
                CheckRow(
                    ok = notifOk, title = "Notifications",
                    subtitle = if (notifOk) "Allowed" else "Needed for the always-on service",
                    button = if (notifOk) null else "Allow",
                ) {
                    if (Build.VERSION.SDK_INT >= 33) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
                CheckRow(
                    ok = batteryOk, title = "Battery optimization off",
                    subtitle = if (batteryOk) "Android won't pause the tunnel" else "Android may pause the tunnel in the background",
                    button = if (batteryOk) null else "Fix",
                ) { SystemChecks.requestIgnoreBattery(ctx) }
                CheckRow(
                    ok = null, title = "Autostart (${Build.MANUFACTURER})",
                    subtitle = "Some phones block apps from starting after a reboot. Allow Tunely there.",
                    button = "Open",
                ) { SystemChecks.openAutostart(ctx) }
                TextButton(onClick = { SystemChecks.openHelpSite(ctx) }) { Text("Phone-specific tips (dontkillmyapp.com)") }
            }

            SectionCard("Appearance") {
                Text("Theme", fontWeight = FontWeight.Medium)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    listOf("System", "Light", "Dark").forEachIndexed { i, label ->
                        SegmentedButton(
                            selected = theme == i,
                            onClick = { Store.setTheme(i) },
                            shape = SegmentedButtonDefaults.itemShape(i, 3),
                        ) { Text(label) }
                    }
                }
            }

            if (Updater.supported) UpdateSection()

            SectionCard("About") {
                Text("Tunely", fontWeight = FontWeight.SemiBold)
                Text("${BuildConfig.VERSION_NAME} · ${BuildConfig.BUILD_TYPE}", fontFamily = Mono, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            AdvancedSection(
                summary = "Export and import connections, server setup help",
                expanded = advancedOpen,
                onExpandedChange = { advancedOpen = it },
            ) {
                ActionRow(
                    "Export all connections",
                    "One tunely:// link per line, SSH and V2Ray alike. Includes passwords, keys and links: keep the file private.",
                    "Export",
                ) {
                    exportLauncher.launch("tunely-connections.txt")
                }
                ActionRow("Import connections", "A Tunely export, or a file of V2Ray links", "Import") {
                    importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                }
                ActionRow("Server setup help", "GatewayPorts, keepalive, firewall", if (helpOpen) "Hide" else "Show") { helpOpen = !helpOpen }
                if (helpOpen) {
                    Text(
                        "Remote forwards listen only on the server's localhost unless GatewayPorts allows more. " +
                            "ClientAlive settings free the port quickly when the phone changes network.",
                        fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SelectionContainer { Text(SERVER_HELP, fontFamily = Mono, fontSize = 11.5.sp) }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun UpdateSection() {
    val ctx = LocalContext.current
    val state by UpdateController.state.collectAsState()
    LaunchedEffect(Unit) { UpdateController.checkIfIdle() }

    fun label(r: Updater.Remote) = r.versionName.ifBlank { "build ${r.versionCode}" }

    SectionCard("Updates") {
        when (val s = state) {
            UpdateState.Idle -> ActionRow("Check for updates", "Latest test build on GitHub", "Check") { UpdateController.check() }
            UpdateState.Checking -> {
                Text("Checking GitHub…", fontWeight = FontWeight.Medium, fontSize = 15.sp)
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            is UpdateState.UpToDate -> ActionRow("You're up to date", "Newest on GitHub: ${label(s.remote)}", "Check again") { UpdateController.check() }
            is UpdateState.Available -> ActionRow("Update available", label(s.remote), "Update") { UpdateController.download(ctx, s.remote) }
            is UpdateState.Downloading -> {
                Text("Downloading ${label(s.remote)}", fontWeight = FontWeight.Medium, fontSize = 15.sp)
                if (s.progress < 0f) LinearProgressIndicator(Modifier.fillMaxWidth())
                else LinearProgressIndicator(progress = { s.progress }, modifier = Modifier.fillMaxWidth())
            }
            is UpdateState.Ready -> ActionRow(
                "Ready to install", "${label(s.remote)}. Your servers and settings are kept.", "Install",
            ) { UpdateController.install(ctx) }
            is UpdateState.Failed -> ActionRow(
                "Update failed", s.message, "Retry",
            ) { if (s.remote != null) UpdateController.download(ctx, s.remote) else UpdateController.check() }
        }
        if (!Updater.canInstall(ctx)) {
            Text(
                "The first time, Android asks you to let Tunely install apps. Turn it on, come back, and tap Install.",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun CheckRow(ok: Boolean?, title: String, subtitle: String, button: String?, onClick: () -> Unit) {
    Row(Modifier.heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            when (ok) { true -> "✓"; false -> "!"; null -> "•" },
            color = when (ok) { true -> StatusColors.Good; false -> StatusColors.Warn; null -> Color.Gray },
            fontWeight = FontWeight.Bold, fontSize = 18.sp,
            modifier = Modifier.padding(end = 14.dp),
        )
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium, fontSize = 15.sp)
            Text(subtitle, fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (button != null) TextButton(onClick = onClick) { Text(button) }
    }
}

@Composable
private fun ActionRow(title: String, subtitle: String, button: String, onClick: () -> Unit) {
    Row(Modifier.heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium, fontSize = 15.sp)
            Text(subtitle, fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton(onClick = onClick) { Text(button) }
    }
}
