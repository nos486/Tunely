@file:OptIn(ExperimentalMaterial3Api::class)

package app.tunely.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.anyconnect.AnyConnectServer
import app.tunely.data.Kind
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.service.TunnelService
import app.tunely.service.VpnTestResult
import app.tunely.service.testVpn
import app.tunely.tunnel.VpnConfigException
import app.tunely.vpn.AppRouter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Add or edit a connection to a VPN server with a sign-in of its own: an address, a username and a password. */
@Composable
fun VpnServerEditorScreen(id: String?, newKind: Kind, onBack: () -> Unit, onDeleted: () -> Unit, onDetails: (String) -> Unit, onOpenDns: () -> Unit, onApps: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val isNew = id == null || Store.profile(id) == null

    var p by remember(id) { mutableStateOf(Store.profile(id) ?: Profile(kind = newKind)) }
    var address by remember(id) { mutableStateOf(if (isNew) "" else AnyConnectServer(p.host, if (p.kind.fixedPorts) 443 else p.port, p.serverPath.ifEmpty { "/" }).toString()) }
    var error by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<VpnTestResult?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    val kind = p.kind
    var showPassword by remember { mutableStateOf(false) }
    var advancedOpen by remember(id) { mutableStateOf(false) }
    var ownDns by remember(id) { mutableStateOf(p.dns != null) }
    val dnsDraft = remember(id) { DnsDraft(p.dns ?: Store.vault.value.dns) }
    var proxyPortText by remember(id) { mutableStateOf(if (p.proxyPort > 0) p.proxyPort.toString() else "") }

    fun current(): Profile? {
        val proxyPort = proxyPortText.toIntOrNull() ?: 0
        val server = try {
            AnyConnectServer.parse(address)
        } catch (e: VpnConfigException) {
            error = e.message
            return null
        }
        error = when {
            kind != Kind.ANYCONNECT && server.path != "/" -> "The server's address is only a name or an IP address"
            kind.fixedPorts && server.port != 443 -> "${p.kindLabel()} always uses the same ports, so leave the port out"
            p.username.isBlank() && (kind != Kind.IKEV2 || p.psk.isEmpty()) -> "Enter your username"
            proxyPort != 0 && proxyPort !in 1024..65535 -> "Proxy port must be between 1024 and 65535 (Advanced settings)"
            else -> null
        }
        if (error != null) return null
        val moved = p.serverPin.isNotEmpty() && (server.host != p.host || !kind.fixedPorts && server.port != p.port)
        return p.copy(
            name = p.name.trim().ifBlank { server.host }.take(60),
            host = server.host,
            port = if (kind == Kind.L2TP) 1701 else if (kind == Kind.IKEV2) 500 else server.port,
            serverPath = server.path.takeIf { it != "/" }.orEmpty(),
            // A certificate was accepted for one server only.
            serverPin = if (moved) "" else p.serverPin,
            username = p.username.trim(),
            group = p.group.trim(),
            serverId = p.serverId.trim(),
            proxyPort = proxyPort,
        )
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

            SectionCard("Server") {
                Field(
                    address, { address = it }, label = { Text("Server address") }, singleLine = true,
                    placeholder = { Text("vpn.example.com") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    when (kind) {
                        Kind.ANYCONNECT -> "As your provider gave it, with a port or a secret if it has one: vpn.example.com:4443 or https://vpn.example.com/?secret"
                        Kind.SSTP -> "With a port if it isn't 443: vpn.example.com:4443"
                        else -> "A name or an IP address. ${p.kindLabel()} uses UDP, so it can't go through an SSH connection"
                    },
                    fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (p.serverPin.isNotEmpty()) ListRow("You accepted this server's certificate", readable(p.serverPin)) {
                    GhostButton(onClick = { p = p.copy(serverPin = "") }) { Text("Forget") }
                }
            }

            SectionCard("Sign in") {
                Field(
                    p.username, { p = p.copy(username = it) }, label = { Text("Username") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Field(
                    p.password, { p = p.copy(password = it) }, label = { Text("Password") }, singleLine = true,
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = { GhostButton(onClick = { showPassword = !showPassword }) { Text(if (showPassword) "Hide" else "Show") } },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (kind == Kind.L2TP) {
                    Field(
                        p.psk, { p = p.copy(psk = it) }, label = { Text("Pre-shared key") }, singleLine = true,
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (p.psk.isEmpty()) Text(
                        "Also called the IPsec secret. Leave it empty only if your server has none: then nothing on this connection is encrypted.",
                        fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (kind == Kind.IKEV2) {
                    Field(
                        p.psk, { p = p.copy(psk = it) }, label = { Text("Pre-shared key (optional)") }, singleLine = true,
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "Only for a server that uses a key instead of the password. The username is then the name the server knows this phone by, and may be empty.",
                        fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Field(
                        p.serverId, { p = p.copy(serverId = it) }, label = { Text("Server ID (optional)") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "Also called the remote ID. Fill it in if your provider gave you one that differs from the address.",
                        fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (kind == Kind.ANYCONNECT) Field(
                    p.group, { p = p.copy(group = it) }, label = { Text("Group (optional)") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (kind == Kind.ANYCONNECT) Text(
                    "If the server also wants a one-time code, Tunely asks for it when connecting. With no password saved, it asks for that too.",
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
        val stranger = r.untrusted
        if (stranger == null) AlertDialog(
            onDismissRequest = { testResult = null },
            properties = SafeDialog,
            title = { Text("Test connection") },
            text = { SelectionContainer { Text(r.text, fontSize = 13.sp) } },
            confirmButton = { GhostButton(onClick = { testResult = null }) { Text("OK") } },
        )
        else AlertDialog(
            onDismissRequest = { testResult = null },
            properties = SafeDialog,
            title = { Text("Trust this server?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Its certificate could not be verified: ${stranger.reason}. That is normal for a server that made its own, " +
                            "but it could also be someone else who wants your password. If you can, compare this with what your provider says:",
                        fontSize = 13.sp,
                    )
                    SelectionContainer { Text("SHA-256 ${readable(stranger.fingerprint)}", fontFamily = Mono, fontSize = 11.sp) }
                }
            },
            confirmButton = {
                GhostButton(onClick = {
                    testResult = null
                    // For the address as it is now, so that saving doesn't take it for another server's.
                    current()?.let { p = it.copy(name = p.name, serverPin = stranger.fingerprint) }
                    test()
                }) { Text("Trust it") }
            },
            dismissButton = { GhostButton(onClick = { testResult = null }) { Text("Cancel") } },
        )
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            properties = SafeDialog,
            title = { Text("Delete ${p.displayName}?") },
            text = { Text("The connection stops, and its password is removed from Tunely." + appsFreedNote(p.id)) },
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

/** Whether the protocol has ports of its own that nobody changes. */
private val Kind.fixedPorts: Boolean get() = this == Kind.L2TP || this == Kind.IKEV2

/** "E3:0E:4C:…", the way other programs show a fingerprint. */
private fun readable(fingerprint: String): String = fingerprint.uppercase().chunked(2).joinToString(":")
