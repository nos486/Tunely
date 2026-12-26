@file:OptIn(ExperimentalMaterial3Api::class)

package app.tunely.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.data.Kind
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.service.TunnelService
import app.tunely.service.VpnTestResult
import app.tunely.service.testVpn
import app.tunely.tunnel.VpnConfigException
import app.tunely.vpn.AppRouter
import app.tunely.wireguard.WgConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Add or edit a WireGuard connection: all it needs is in its file. */
@Composable
fun WireGuardEditorScreen(id: String?, onBack: () -> Unit, onDeleted: () -> Unit, onDetails: (String) -> Unit, onOpenDns: () -> Unit, onApps: (String) -> Unit) {
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val isNew = id == null || Store.profile(id) == null

    var p by remember(id) { mutableStateOf(Store.profile(id) ?: Profile(kind = Kind.WIREGUARD)) }
    var error by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<VpnTestResult?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var advancedOpen by remember(id) { mutableStateOf(false) }
    var ownDns by remember(id) { mutableStateOf(p.dns != null) }
    val dnsDraft = remember(id) { DnsDraft(p.dns ?: Store.vault.value.dns) }
    var proxyPortText by remember(id) { mutableStateOf(if (p.proxyPort > 0) p.proxyPort.toString() else "") }

    val config = remember(p.vpnConfig) { runCatching { WgConfig.parse(p.vpnConfig) }.getOrNull() }

    /** Takes [text], a file or a link, and its name unless the user typed one. */
    fun use(text: String, fileName: String, otherwise: String) {
        error = try {
            val (file, name) = when {
                WgConfig.looksLikeLink(text) -> WgConfig.fromLink(text)
                WgConfig.looksLikeConfig(text) -> text to fileName.removeSuffix(".conf")
                else -> throw VpnConfigException(otherwise)
            }
            WgConfig.parse(file)
            p = p.copy(vpnConfig = file, name = p.name.ifBlank { name.take(60) })
            null
        } catch (e: VpnConfigException) {
            e.message
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            try {
                val (name, bytes) = withContext(Dispatchers.IO) { readConfigFile(ctx, uri) }
                use(bytes.decodeToString(), name, "This is not a WireGuard file")
            } catch (e: Exception) {
                error = (e as? VpnConfigException)?.message ?: "The file could not be read"
            }
        }
    }

    fun current(): Profile? {
        val proxyPort = proxyPortText.toIntOrNull() ?: 0
        error = when {
            config == null -> "Choose or paste a WireGuard file"
            proxyPort != 0 && proxyPort !in 1024..65535 -> "Proxy port must be between 1024 and 65535 (Advanced settings)"
            else -> null
        }
        if (error != null || config == null) return null
        return p.copy(name = p.name.trim().ifBlank { config.host }.take(60), host = config.host, port = config.port, proxyPort = proxyPort)
    }

    fun save() {
        val final = current()
        if (error?.contains("Advanced settings") == true) advancedOpen = true
        if (final == null) return
        if (ownDns) dnsDraft.problem()?.let { error = "DNS: $it"; return }
        applyDns(Store.effectiveDns()) { Store.upsert(final.copy(dns = if (ownDns) dnsDraft.value() else null)) }
        if (final.active || final.id in AppRouter.beside(Store.vault.value)) TunnelService.send(ctx, TunnelService.ACTION_START, final.id)
        onBack()
    }

    fun test() {
        val draft = current() ?: return
        testing = true
        scope.launch {
            testResult = withContext(Dispatchers.IO) { testVpn(draft) }
            testing = false
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            BackTopBar(if (isNew) "New ${p.kindLabel()} connection" else p.displayName, onBack) {
                EditorActions(isNew, onStatus = { onDetails(p.id) }, onDelete = { confirmDelete = true }) {
                    PrimaryButton(onClick = { save() }) { Text("Save") }
                }
            }
        },
    ) { pad ->
        Column(
            Modifier
                .padding(pad)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Ds.screen, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(Ds.gapL),
        ) {
            if (!isNew) RunningStrip(p.id) { onDetails(p.id) }
            error?.let { Note(it, Tone.Bad) }

            SectionCard("WireGuard file", action = {
                Row {
                    GhostButton(onClick = { use(clipboard.getText()?.text.orEmpty(), "", "There is no WireGuard file or link on the clipboard") }) { Text("Paste") }
                    GhostButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text(if (p.vpnConfig.isBlank()) "Choose file" else "Replace") }
                }
            }) {
                if (config != null) ListRow(
                    "${config.host}:${config.port}",
                    (if (config.disguise.active) "AmneziaWG" else "WireGuard") + " · ${config.address}",
                )
                else Text(
                    "The .conf file from your provider, for WireGuard or AmneziaWG, or a wireguard:// link.",
                    fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            SectionCard(null) {
                Field(
                    p.name, { p = p.copy(name = it) }, label = { Text("Name") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            AdvancedSection(
                summary = listOfNotNull(
                    if (p.autoStart) "Start on boot" else "No start on boot",
                    proxyPortText.takeIf { it.isNotBlank() }?.let { "proxy port $it" },
                ).joinToString(" · "),
                expanded = advancedOpen,
                onExpandedChange = { advancedOpen = it },
            ) {
                SwitchRow("Start on boot", "Connect after the phone restarts", p.autoStart) { p = p.copy(autoStart = it) }
                ProxyPortField(proxyPortText) { proxyPortText = it }
            }

            if (!isNew) ConnectionAppsSection(p.id) { onApps(p.id) }

            NetworkSection(p.net) { p = p.copy(net = it) }

            ConnectionDnsSection(ownDns, { ownDns = it }, dnsDraft, onOpenDns)

            TonalButton(onClick = { test() }, enabled = !testing, modifier = Modifier.fillMaxWidth()) {
                Text(if (testing) "Testing…" else "Test connection")
            }

            Spacer(Modifier.height(24.dp))
        }
    }

    testResult?.let { r ->
        AlertDialog(
            onDismissRequest = { testResult = null },
            properties = SafeDialog,
            title = { Text("Test connection") },
            text = { SelectionContainer { Text(r.text, fontSize = 13.sp) } },
            confirmButton = { GhostButton(onClick = { testResult = null }) { Text("OK") } },
        )
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            properties = SafeDialog,
            title = { Text("Delete ${p.displayName}?") },
            text = { Text("The connection stops, and its file is removed from Tunely." + appsFreedNote(p.id)) },
            confirmButton = {
                GhostButton(onClick = {
                    TunnelService.send(ctx, TunnelService.ACTION_STOP, p.id)
                    Store.delete(p.id)
                    confirmDelete = false
                    onDeleted()
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { GhostButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

