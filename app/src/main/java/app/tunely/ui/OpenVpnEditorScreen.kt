@file:OptIn(ExperimentalMaterial3Api::class)

package app.tunely.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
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
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.data.Kind
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.openvpn.OvpnConfig
import app.tunely.openvpn.at
import app.tunely.openvpn.openVpnLink
import app.tunely.service.Phase
import app.tunely.service.TunnelHub
import app.tunely.service.TunnelRunner
import app.tunely.service.TunnelService
import app.tunely.tunnel.VpnConfigException
import app.tunely.vpn.AppRouter
import app.tunely.xray.XrayEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/** Larger than any .ovpn file, or a certificate it names. */
private const val MAX_FILE = 1 shl 20

/** Add or edit an OpenVPN connection: choose the .ovpn file, sign in if it asks for that. */
@Composable
fun OpenVpnEditorScreen(id: String?, onBack: () -> Unit, onDeleted: () -> Unit, onDetails: (String) -> Unit, onOpenDns: () -> Unit, onApps: (String) -> Unit) {
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val isNew = id == null || Store.profile(id) == null

    var p by remember(id) { mutableStateOf(Store.profile(id) ?: Profile(kind = Kind.OPENVPN)) }
    var error by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var showPassword by remember { mutableStateOf(false) }
    var advancedOpen by remember(id) { mutableStateOf(false) }
    var ownDns by remember(id) { mutableStateOf(p.dns != null) }
    val dnsDraft = remember(id) { DnsDraft(p.dns ?: Store.vault.value.dns) }
    var proxyPortText by remember(id) { mutableStateOf(if (p.proxyPort > 0) p.proxyPort.toString() else "") }

    val parsed: Result<OvpnConfig>? = remember(p.vpnConfig) {
        if (p.vpnConfig.isBlank()) null else runCatching { OvpnConfig.parse(p.vpnConfig) }
    }
    val config = parsed?.getOrNull()
    val missing = remember(p.vpnConfig) { OvpnConfig.missingFiles(p.vpnConfig).map(OvpnConfig::baseName).distinct() }
    val keyLocked = config?.keyLocked == true

    /** Takes [text] as the file, and what it says about the name and login unless the user typed those. */
    fun use(text: String, fileName: String) {
        val c = runCatching { OvpnConfig.parse(text) }.getOrNull()
        p = p.copy(
            vpnConfig = text,
            name = p.name.ifBlank { fileName.removeSuffix(".ovpn").removeSuffix(".conf").take(60) },
            username = p.username.ifBlank { c?.username.orEmpty() },
            password = p.password.ifBlank { c?.password.orEmpty() },
        )
        error = null
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val files = withContext(Dispatchers.IO) { uris.associate { readFile(ctx, it) } }
                val chosen = files.entries.firstOrNull { OvpnConfig.looksLikeConfig(it.value.decodeToString()) }
                val base = chosen?.value?.decodeToString() ?: p.vpnConfig.takeIf { missing.isNotEmpty() }
                if (base == null) error = "This is not an .ovpn file"
                else use(OvpnConfig.inline(base, files), chosen?.key.orEmpty())
            } catch (e: Exception) {
                error = (e as? VpnConfigException)?.message ?: "The file could not be read"
            }
        }
    }

    fun current(): Profile? {
        val proxyPort = proxyPortText.toIntOrNull() ?: 0
        error = when {
            p.vpnConfig.isBlank() -> "Choose an .ovpn file"
            config == null -> parsed?.exceptionOrNull()?.message ?: "The file could not be read"
            config.needsLogin && (p.username.isBlank() || p.password.isEmpty()) -> "This server needs a username and password"
            // A PKCS#12 file may have none, which shows only when it is opened.
            keyLocked && config.pkcs12.isEmpty() && p.passphrase.isEmpty() -> "The private key in this file needs its password"
            proxyPort != 0 && proxyPort !in 1024..65535 -> "Proxy port must be between 1024 and 65535 (Advanced settings)"
            else -> null
        }
        if (error != null || config == null) return null
        return p.copy(name = p.name.trim().ifBlank { config.host }.take(60), username = p.username.trim(), proxyPort = proxyPort).at(config)
    }

    fun save() {
        val final = current()
        if (error?.contains("Advanced settings") == true) advancedOpen = true
        if (final == null) return
        if (ownDns) dnsDraft.problem()?.let { error = "DNS: $it"; return }
        applyDns(Store.effectiveDns()) { Store.upsert(final.copy(dns = if (ownDns) dnsDraft.value() else null)) }
        if (final.active || final.id in AppRouter.extras(Store.vault.value)) TunnelService.send(ctx, TunnelService.ACTION_START, final.id)
        onBack()
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            BackTopBar(if (isNew) "New OpenVPN connection" else p.displayName, onBack) {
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

            SectionCard("OpenVPN file", action = {
                Row {
                    GhostButton(onClick = {
                        val clip = clipboard.getText()?.text.orEmpty()
                        if (OvpnConfig.looksLikeConfig(clip)) use(clip, "") else error = "There is no .ovpn file on the clipboard"
                    }) { Text("Paste") }
                    GhostButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text(if (p.vpnConfig.isBlank()) "Choose file" else "Replace") }
                }
            }) {
                when {
                    parsed == null -> Text(
                        "The .ovpn file from your provider. If it came with other files, such as ca.crt, choose them all together.",
                        fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    missing.isNotEmpty() -> Note("This file needs ${missing.joinToString(", ")} too.", Tone.Warn) {
                        GhostButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text("Add") }
                    }
                    config != null -> ListRow("${config.host}:${config.port}", summary(config))
                    else -> Note(parsed.exceptionOrNull()?.message ?: "The file could not be read", Tone.Bad)
                }
            }

            if (config != null && (config.needsLogin || keyLocked)) SectionCard("Sign in") {
                val hidden = if (showPassword) VisualTransformation.None else PasswordVisualTransformation()
                val show: @Composable () -> Unit = {
                    GhostButton(onClick = { showPassword = !showPassword }) { Text(if (showPassword) "Hide" else "Show") }
                }
                if (config.needsLogin) {
                    Field(
                        p.username, { p = p.copy(username = it) }, label = { Text("Username") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Field(
                        p.password, { p = p.copy(password = it) }, label = { Text("Password") }, singleLine = true,
                        visualTransformation = hidden,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        trailingIcon = show,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (keyLocked) Field(
                    p.passphrase, { p = p.copy(passphrase = it) }, label = { Text("Password of the private key") }, singleLine = true,
                    visualTransformation = hidden,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = show,
                    modifier = Modifier.fillMaxWidth(),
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

            ConnectionDnsSection(ownDns, { ownDns = it }, dnsDraft, onOpenDns)

            TonalButton(
                onClick = {
                    val draft = current() ?: return@TonalButton
                    testing = true
                    scope.launch {
                        testResult = withContext(Dispatchers.IO) { runTest(draft) }
                        testing = false
                    }
                },
                enabled = !testing,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (testing) "Testing…" else "Test connection") }

            Spacer(Modifier.height(24.dp))
        }
    }

    testResult?.let { r ->
        AlertDialog(
            onDismissRequest = { testResult = null },
            properties = SafeDialog,
            title = { Text("Test connection") },
            text = { SelectionContainer { Text(r, fontSize = 13.sp) } },
            confirmButton = { GhostButton(onClick = { testResult = null }) { Text("OK") } },
        )
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            properties = SafeDialog,
            title = { Text("Delete ${p.displayName}?") },
            text = { Text("The connection stops, and its file and password are removed from Tunely." + appsFreedNote(p.id)) },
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

/** "UDP", or "TCP · 3 servers". */
private fun summary(c: OvpnConfig): String = listOfNotNull(
    c.remotes.map { if (it.tcp) "TCP" else "UDP" }.distinct().joinToString(" and "),
    if (c.remotes.size > 1) "${c.remotes.size} servers, tried in turn" else null,
).joinToString(" · ")

/**
 * One-off: sign in, then close. If the chain is running and open (its last connection is a proxy),
 * the test goes through it, like starting this connection would.
 */
private fun runTest(p: Profile): String {
    if (TunnelHub.get(p.id)?.phase == Phase.CONNECTED) return "This connection is running now. Many servers allow one sign-in at a time, so stop it first to test it."
    val top = Store.chain.lastOrNull()?.takeIf { !it.vpn && it.id != p.id }
    val below = Store.profile(top?.id)
    val viaPort = top?.let { TunnelHub.get(it.id)?.proxyPort } ?: 0
    val link = openVpnLink(p, XrayEngine.freePort(), viaPort, viaSsh = viaPort > 0 && below?.isSsh == true)
    val start = System.currentTimeMillis()
    return try {
        link.connect()
        val route = if (viaPort > 0) " through ${below?.displayName}" else ""
        "✓ Signed in after ${System.currentTimeMillis() - start} ms$route."
    } catch (e: Throwable) {
        "✗ ${TunnelRunner.friendly(e)}"
    } finally {
        link.close()
    }
}

/** The name and content of a file the user chose. */
private fun readFile(ctx: Context, uri: Uri): Pair<String, ByteArray> {
    val name = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    } ?: uri.lastPathSegment.orEmpty()
    val bytes = ctx.contentResolver.openInputStream(uri)?.use { s ->
        val buf = ByteArray(MAX_FILE + 1)
        var n = 0
        while (n < buf.size) {
            val r = s.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        buf.copyOf(n)
    } ?: throw IOException("The file could not be opened")
    if (bytes.size > MAX_FILE) throw VpnConfigException("$name is too large for an OpenVPN file")
    return name to bytes
}
