@file:OptIn(ExperimentalMaterial3Api::class)

package app.tunely.ui

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.provider.Settings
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tunely.data.KeyhanLogin
import app.tunely.data.Kind
import app.tunely.data.NetPin
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.keyhan.KeyhanException
import app.tunely.keyhan.KeyhanMode
import app.tunely.keyhan.KeyhanPrompt
import app.tunely.keyhan.KeyhanPrompts
import app.tunely.keyhan.KeyhanSupport
import app.tunely.service.Phase
import app.tunely.service.TunnelHub
import app.tunely.service.TunnelService
import app.tunely.service.TunnelStatus
import app.tunely.ssh.formatBytes
import app.tunely.vpn.AppRouter
import app.tunely.vpn.Socks5Client
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.random.Random

/**
 * The Keyhan section: choose the licence file, type its password, connect. Keyhan runs for the
 * whole phone, or next to another connection (such as V2Ray) for the apps chosen here.
 */
@Composable
fun KeyhanScreen(onBack: () -> Unit, onDetails: (String) -> Unit, onApps: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val connect = rememberConnect()
    val vault by Store.vault.collectAsState()
    val statuses by TunnelHub.status.collectAsState()
    val saved = vault.profiles.firstOrNull { it.isKeyhan }

    // Kept for the whole visit, so a licence that is not saved yet has the id it will be saved under.
    val fresh = remember { Profile(kind = Kind.KEYHAN) }
    val id = saved?.id ?: fresh.id
    var login by remember(id) { mutableStateOf(saved?.keyhan) }
    var password by remember(id) { mutableStateOf(saved?.password.orEmpty()) }
    var showPassword by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var advancedOpen by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var dnsText by remember(id) { mutableStateOf(saved?.keyhan?.dnsServers.orEmpty().joinToString(", ")) }
    var portText by remember(id) { mutableStateOf(saved?.keyhan?.clientPort?.toString().orEmpty()) }
    // Each of these tracks the licence on screen, so a freshly picked file shows its own values and an
    // edit here is kept. Every one defaults to what the licence or the library would use anyway.
    // The device ID (machineId) the server binds the licence to. Its default is this device's real ID.
    val realDeviceId = remember(ctx) { formatDeviceId(deviceDefaultId(ctx)) }
    var deviceIdText by remember(login?.machineId) { mutableStateOf(login?.machineId?.let(::formatDeviceId).orEmpty()) }
    // The user (account) ID the licence signs in as.
    var userIdText by remember(login?.userId) { mutableStateOf(login?.userId?.toString().orEmpty()) }
    // The client version reported to the server, as major.minor.patch.build.
    var versionText by remember(login?.clientVersion) { mutableStateOf(login?.clientVersion ?: KeyhanLogin.DEFAULT_VERSION) }
    // This device's address inside the tunnel; blank lets the server (or a random 10.2.0.x) set it.
    var addressText by remember(login?.localIp) { mutableStateOf(login?.localIp.orEmpty()) }
    var autoStart by remember(id) { mutableStateOf(saved?.autoStart ?: true) }
    var net by remember(id) { mutableStateOf(saved?.net ?: NetPin.ANY) }
    var addingServer by remember { mutableStateOf(false) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val c = withContext(Dispatchers.IO) {
                    val (name, bytes) = readFile(ctx, uri)
                    KeyhanSupport.read(name, bytes)
                }
                // A new file for the same licence holder: keep the choices that are the device's, not the file's.
                // A brand-new licence starts from this device's real ID, which "Default" also restores.
                login = login?.let { old ->
                    c.login.copy(machineId = old.machineId, dnsServers = old.dnsServers, clientVersion = old.clientVersion, localIp = old.localIp)
                } ?: c.login.copy(machineId = deviceDefaultId(ctx))
                portText = c.login.clientPort.toString()
                password = c.password
                error = null
            } catch (e: Exception) {
                error = if (e is KeyhanException) e.message else "The file could not be read"
            }
        }
    }

    val mode = KeyhanMode.of(vault, id)
    val top = vault.chain.lastOrNull()?.let { e -> vault.profiles.firstOrNull { it.id == e.id } }
    val running = mode == KeyhanMode.RUNNING || (mode == KeyhanMode.FOR_APPS && AppRouter.supported)

    /** Saves what is on screen. Null, with [error] set, when something is missing. */
    fun save(): Profile? {
        val file = login
        val dns = dnsText.split(',', ' ', '\n').map { it.trim() }.filter { it.isNotEmpty() }
        val port = portText.toIntOrNull() ?: 0
        val deviceId = deviceIdText.trim().takeIf { it.isNotEmpty() }?.let(::parseDeviceId)
        val userId = userIdText.trim().takeIf { it.isNotEmpty() }?.toLongOrNull()
        val address = addressText.trim()
        error = when {
            file == null -> "Choose your licence file first"
            password.isEmpty() -> "Enter the licence password"
            port !in 1..65535 -> "Client port must be between 1 and 65535 (Advanced settings)"
            dns.any { !Socks5Client.isIpLiteral(it) || ':' in it } -> "DNS servers are IPv4 addresses, separated by commas (Advanced settings)"
            deviceIdText.isNotBlank() && deviceId == null -> "Device ID is up to 16 hex digits (Advanced settings)"
            userIdText.isNotBlank() && (userId == null || userId < 0) -> "User ID is a number (Advanced settings)"
            !isVersion(versionText) -> "Client version is four numbers, like 6.11.1.44903 (Advanced settings)"
            address.isNotEmpty() && (!Socks5Client.isIpLiteral(address) || ':' in address) -> "In-tunnel address is an IPv4 address (Advanced settings)"
            else -> null
        }
        if (error?.contains("Advanced settings") == true) advancedOpen = true
        if (error != null || file == null) return null
        // The server may have changed these since the screen opened.
        val current = Store.profile(id)?.keyhan?.takeIf { it.params == file.params } ?: file
        val p = (Store.profile(id) ?: fresh).copy(
            password = password,
            autoStart = autoStart,
            net = net,
            keyhan = current.copy(
                clientPort = port,
                dnsServers = dns,
                machineId = deviceId ?: current.machineId,
                userId = userId ?: current.userId,
                clientVersion = versionText.trim(),
                localIp = address,
                // The server list as edited on screen wins over the stored one.
                servers = file.servers,
            ),
        )
        if (p != Store.profile(id)) Store.upsert(p)
        return p
    }

    fun start() {
        val p = save() ?: return
        when (mode) {
            KeyhanMode.READY -> connect(p, true)
            // Running already: start again with what is on screen now.
            KeyhanMode.RUNNING, KeyhanMode.FOR_APPS, KeyhanMode.PAUSED -> {
                Store.setPaused(id, false)
                TunnelService.send(ctx, TunnelService.ACTION_START, id)
            }
            KeyhanMode.NEEDS_APPS -> onApps(id)
            KeyhanMode.BLOCKED -> {}
        }
    }

    fun stop() {
        if (mode == KeyhanMode.FOR_APPS) Store.setPaused(id, true)
        TunnelService.send(ctx, TunnelService.ACTION_STOP, id)
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            BackTopBar("Keyhan VPN", onBack) {
                if (saved != null) {
                    IconAction(TnIcons.Pulse, "Status", { onDetails(id) })
                    IconAction(TnIcons.Trash, "Remove", { confirmDelete = true }, tint = StatusColors.Bad)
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
            if (!KeyhanSupport.built) Note("This build of Tunely does not include Keyhan.", Tone.Bad)
            error?.let { Note(it, Tone.Bad) }

            val st = statuses[id]
            if (saved != null) KeyhanStatus(st, running, mode, vault.appRoutes.appsOf(id).size, top?.displayName)

            SectionCard("Licence file", action = {
                GhostButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = KeyhanSupport.built) {
                    Text(if (login == null) "Choose file" else "Replace")
                }
            }) {
                val file = login
                if (file == null) {
                    Text(
                        "The .usf file your company gave you, the same one the Keyhan app uses. It stays on this phone, encrypted.",
                        fontSize = Ds.textMeta,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    val servers = file.servers.size
                    ListRow(file.fileName.ifBlank { "Licence" }, if (servers == 1) "1 server" else "$servers servers")
                }
                Field(
                    password, { password = it }, label = { Text("Password") }, singleLine = true,
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = { GhostButton(onClick = { showPassword = !showPassword }) { Text(if (showPassword) "Hide" else "Show") } },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (running) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TonalButton(onClick = { start() }, modifier = Modifier.weight(1f)) { Text("Reconnect") }
                    DangerButton(onClick = { stop() }, modifier = Modifier.weight(1f)) { Text("Disconnect") }
                }
            } else {
                PrimaryButton(
                    onClick = { start() },
                    enabled = KeyhanSupport.built && mode != KeyhanMode.BLOCKED && (mode == KeyhanMode.READY || AppRouter.supported),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (mode == KeyhanMode.NEEDS_APPS) "Choose apps and connect" else "Connect") }
            }
            Text(
                modeHelp(mode, top?.displayName ?: "The other connection"),
                fontSize = Ds.textMeta,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )

            login?.let { file ->
                if (file.servers.isNotEmpty() || saved != null) {
                    val connectedAddress = vault.profiles.firstOrNull { it.id == id }?.keyhan
                        ?.takeIf { running }?.lastServerAddress.orEmpty()
                    SectionCard("Servers", action = {
                        GhostButton(onClick = { addingServer = true }) { Text("Add") }
                    }) {
                        if (file.servers.isEmpty()) {
                            Text(
                                "No servers yet. They are read from the licence file; you can also add one.",
                                fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            Text(
                                "Turn a server off to skip it when connecting. The one in use shows as connected.",
                                fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        file.servers.forEachIndexed { index, server ->
                            ServerRow(
                                server = server,
                                connected = connectedAddress.isNotBlank() && server.address == connectedAddress,
                                onToggle = {
                                    login = file.copy(servers = file.servers.mapIndexed { i, s -> if (i == index) s.copy(enabled = it) else s })
                                },
                                onDelete = {
                                    login = file.copy(servers = file.servers.filterIndexed { i, _ -> i != index })
                                },
                            )
                        }
                    }
                }
            }

            if (saved != null && AppRouter.supported) ConnectionAppsSection(id) { onApps(id) }

            NetworkSection(net) { net = it }

            AdvancedSection(
                summary = if (dnsText.isBlank()) "DNS from the server" else "DNS $dnsText",
                expanded = advancedOpen,
                onExpandedChange = { advancedOpen = it },
            ) {
                SwitchRow("Start on boot", "Connect after the phone restarts", autoStart) { autoStart = it }
                Field(
                    dnsText, { dnsText = it }, label = { Text("DNS servers") },
                    placeholder = { Text("From the server") },
                    supportingText = { Text("Used inside Keyhan. Leave blank for the ones the server gives") },
                    singleLine = true,
                    trailingIcon = { DefaultButton(enabled = dnsText.isNotBlank()) { dnsText = "" } },
                    modifier = Modifier.fillMaxWidth(),
                )
                Field(
                    portText, { portText = it.filter(Char::isDigit).take(5) }, label = { Text("Client port") },
                    supportingText = { Text("From the licence file. Change it only if your company asks you to") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    trailingIcon = {
                        val fromFile = (login?.fileClientPort ?: 999).toString()
                        DefaultButton(enabled = portText != fromFile) { portText = fromFile }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Field(
                    deviceIdText,
                    { deviceIdText = it.filter { c -> c.isDigit() || c in 'a'..'f' || c in 'A'..'F' }.lowercase().take(16) },
                    label = { Text("Device ID") },
                    supportingText = { Text("What the server uses to tell one device from another. Default is this device's real ID; set it to log in as a registered device") },
                    singleLine = true,
                    trailingIcon = {
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            DefaultButton(enabled = deviceIdText != realDeviceId) { deviceIdText = realDeviceId }
                            GhostButton(onClick = { deviceIdText = formatDeviceId(Random.nextLong()) }) { Text("New") }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Field(
                    userIdText, { userIdText = it.filter(Char::isDigit).take(19) }, label = { Text("User ID") },
                    supportingText = { Text("The account the licence signs in as. From the licence file; change it only to sign in as another") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    trailingIcon = {
                        val fromFile = login?.fileUserId?.toString().orEmpty()
                        DefaultButton(enabled = fromFile.isNotEmpty() && userIdText != fromFile) { userIdText = fromFile }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Field(
                    versionText, { versionText = it.filter { c -> c.isDigit() || c == '.' }.take(23) }, label = { Text("Client version") },
                    supportingText = { Text("The app version sent to the server, as major.minor.patch.build") },
                    singleLine = true,
                    trailingIcon = { DefaultButton(enabled = versionText != KeyhanLogin.DEFAULT_VERSION) { versionText = KeyhanLogin.DEFAULT_VERSION } },
                    modifier = Modifier.fillMaxWidth(),
                )
                Field(
                    addressText, { addressText = it.filter { c -> c.isDigit() || c == '.' }.take(15) }, label = { Text("In-tunnel address") },
                    placeholder = { Text("From the server") },
                    supportingText = { Text("This device's IPv4 address inside the tunnel. Leave blank to let the server assign it") },
                    singleLine = true,
                    trailingIcon = { DefaultButton(enabled = addressText.isNotBlank()) { addressText = "" } },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (saved != null) TonalButton(onClick = { if (save() != null) onBack() }, modifier = Modifier.fillMaxWidth()) { Text("Save") }
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    if (addingServer) {
        var name by remember { mutableStateOf("") }
        var address by remember { mutableStateOf("") }
        var serverId by remember { mutableStateOf("") }
        val ok = address.isNotBlank() && serverId.toLongOrNull() != null
        AlertDialog(
            onDismissRequest = { addingServer = false },
            properties = SafeDialog,
            title = { Text("Add a server") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Field(name, { name = it }, label = { Text("Name (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Field(address, { address = it.trim() }, label = { Text("Address") }, placeholder = { Text("host or IPv4") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Field(
                        serverId, { serverId = it.filter(Char::isDigit).take(19) }, label = { Text("Server ID") },
                        supportingText = { Text("The number your company gave for this server") },
                        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                PrimaryButton(onClick = {
                    login?.let { f -> login = f.copy(servers = f.servers + app.tunely.data.KeyhanServer(address, serverId.toLong(), name.trim())) }
                    addingServer = false
                }, enabled = ok) { Text("Add") }
            },
            dismissButton = { GhostButton(onClick = { addingServer = false }) { Text("Cancel") } },
        )
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            properties = SafeDialog,
            title = { Text("Remove Keyhan?") },
            text = { Text("It disconnects, and its licence and password are deleted from Tunely. Your licence file itself stays where it is." + appsFreedNote(id)) },
            confirmButton = {
                GhostButton(onClick = {
                    TunnelService.send(ctx, TunnelService.ACTION_STOP, id)
                    Store.delete(id)
                    confirmDelete = false
                    onBack()
                }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { GhostButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

private fun modeHelp(mode: KeyhanMode, other: String): String = when (mode) {
    KeyhanMode.READY -> "The whole phone uses Keyhan. To use it together with V2Ray, start V2Ray as VPN first, then choose the apps for Keyhan here."
    KeyhanMode.RUNNING -> "To use Keyhan together with V2Ray, disconnect it, start V2Ray as VPN, then choose the apps for Keyhan here."
    KeyhanMode.FOR_APPS -> "The apps below use Keyhan. The others use $other."
    KeyhanMode.PAUSED -> "While Keyhan is disconnected, the apps below have no internet. The others use $other."
    KeyhanMode.NEEDS_APPS ->
        if (AppRouter.supported) "$other is the VPN now. Choose which apps use Keyhan; the others stay on $other."
        else "$other is the VPN now. Using Keyhan next to it needs Android 10 or newer; stop it to connect Keyhan."
    KeyhanMode.BLOCKED -> "$other runs as a proxy, and Keyhan can't go through it. Stop it, or start it as VPN to use both."
}

/** One line: what Keyhan is doing, and its traffic or its last problem. */
@Composable
private fun KeyhanStatus(st: TunnelStatus?, running: Boolean, mode: KeyhanMode, apps: Int, other: String?) {
    val sv = statusView(st, running, rememberNow())
    Panel(color = if (running) Fill.active else Fill.panel, spacing = 4.dp) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatusDot(sv.color)
            Text(sv.text, color = sv.color, fontSize = Ds.textBody, fontWeight = FontWeight.Medium, maxLines = 2, modifier = Modifier.weight(1f))
            if (st?.phase == Phase.CONNECTED) Text(
                "↑${formatBytes(st.sent)}  ↓${formatBytes(st.received)}",
                fontFamily = Mono, fontSize = Ds.textMono, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (mode == KeyhanMode.FOR_APPS) Text(
            (if (apps == 1) "1 app" else "$apps apps") + ", next to $other",
            fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val problem = st?.lastError.orEmpty()
        if (problem.isNotBlank() && st?.phase != Phase.CONNECTED) Text(problem, fontSize = Ds.textMeta, color = StatusColors.Bad)
    }
}

/** Keyhan's line among the connections; everything else about it is in its own section. */
@Composable
fun KeyhanPanel(p: Profile, st: TunnelStatus?, onClick: () -> Unit) {
    val vault by Store.vault.collectAsState()
    val mode = KeyhanMode.of(vault, p.id)
    val running = mode == KeyhanMode.RUNNING || (mode == KeyhanMode.FOR_APPS && AppRouter.supported)
    val sv = statusView(st, running, rememberNow())
    Panel(onClick = onClick, color = if (running) Fill.active else Fill.panel) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(TnIcons.Lock, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
            Column(Modifier.weight(1f)) {
                Text(p.displayName, fontWeight = FontWeight.Medium, fontSize = Ds.textName)
                Text(
                    if (running || st?.phase == Phase.ERROR) sv.text else "Not connected",
                    fontSize = Ds.textMeta,
                    color = if (running || st?.phase == Phase.ERROR) sv.color else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text("Open", fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.primary)
        }
    }
}

/** What Keyhan's server asks while signing in, over whatever screen is open. */
@Composable
fun KeyhanPromptHost() {
    val open by KeyhanPrompts.open.collectAsState()
    when (val prompt = open.firstOrNull()) {
        is KeyhanPrompt.Text -> TextPrompt(prompt)
        is KeyhanPrompt.Method -> MethodPrompt(prompt)
        is KeyhanPrompt.Info -> InfoPrompt(prompt)
        null -> {}
    }
}

@Composable
private fun TextPrompt(prompt: KeyhanPrompt.Text) {
    var text by remember(prompt) { mutableStateOf("") }
    fun finish(answer: String?) {
        KeyhanPrompts.done(prompt)
        prompt.answer(answer)
    }
    AlertDialog(
        onDismissRequest = {},
        properties = BlockingDialog,
        title = { Text(prompt.title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (prompt.hint.isNotBlank()) Text(prompt.hint)
                Field(
                    text, { text = it }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = if (prompt.isCode) KeyboardType.Number else KeyboardType.Text),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = { PrimaryButton(onClick = { finish(text.trim()) }, enabled = text.isNotBlank()) { Text("Continue") } },
        dismissButton = { GhostButton(onClick = { finish(null) }) { Text("Cancel") } },
    )
}

@Composable
private fun MethodPrompt(prompt: KeyhanPrompt.Method) {
    fun finish(answer: Int?) {
        KeyhanPrompts.done(prompt)
        prompt.answer(answer)
    }
    AlertDialog(
        onDismissRequest = {},
        properties = BlockingDialog,
        title = { Text("Confirm the sign-in") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                prompt.choices.forEach { (method, name) ->
                    TonalButton(onClick = { finish(method) }, modifier = Modifier.fillMaxWidth()) { Text(name) }
                }
            }
        },
        confirmButton = { GhostButton(onClick = { finish(null) }) { Text("Cancel") } },
    )
}

@Composable
private fun InfoPrompt(prompt: KeyhanPrompt.Info) {
    val clipboard = LocalClipboardManager.current
    AlertDialog(
        onDismissRequest = { KeyhanPrompts.done(prompt) },
        properties = SafeDialog,
        title = { Text(prompt.title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(prompt.text)
                prompt.copy?.let { Text(it, fontFamily = Mono, fontSize = Ds.textMono) }
            }
        },
        confirmButton = { GhostButton(onClick = { KeyhanPrompts.done(prompt) }) { Text("OK") } },
        dismissButton = prompt.copy?.let { code ->
            { GhostButton(onClick = { clipboard.setText(AnnotatedString(code)) }) { Text("Copy") } }
        },
    )
}

/** The name and content of the file the user chose. */
private fun readFile(ctx: Context, uri: Uri): Pair<String, ByteArray> {
    val name = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    } ?: "licence.usf"
    val bytes = ctx.contentResolver.openInputStream(uri)?.use { s ->
        val buf = ByteArray(KeyhanSupport.MAX_FILE + 1)
        var n = 0
        while (n < buf.size) {
            val r = s.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        buf.copyOf(n)
    } ?: throw KeyhanException("The file could not be opened")
    if (bytes.size > KeyhanSupport.MAX_FILE) throw KeyhanException("This is not a Keyhan licence file")
    return name to bytes
}

/** One server in the Keyhan list: its name and address, whether it is used, and a way to remove it. */
@Composable
private fun ServerRow(server: app.tunely.data.KeyhanServer, connected: Boolean, onToggle: (Boolean) -> Unit, onDelete: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    server.name.ifBlank { server.address },
                    fontWeight = FontWeight.Medium, fontSize = Ds.textBody,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (connected) Text("Connected", fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.primary)
            }
            Text(
                "${server.address} · ID ${server.id}",
                fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Toggle(checked = server.enabled, onCheckedChange = onToggle)
        IconAction(TnIcons.Trash, "Remove server", onDelete, tint = StatusColors.Bad)
    }
}

/** Puts an Advanced field back to its default. Disabled when the field is already at it. */
@Composable
private fun DefaultButton(enabled: Boolean, onClick: () -> Unit) {
    GhostButton(onClick = onClick, enabled = enabled) { Text("Default") }
}

/**
 * This device's own ID, the default Keyhan device ID. Taken from ANDROID_ID so it is the same on
 * every run and can always be restored, with a stable fall-back for the rare device that has none.
 */
@SuppressLint("HardwareIds")
internal fun deviceDefaultId(ctx: Context): Long {
    val androidId = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
    val hex = androidId.filter { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }.takeLast(16)
    hex.takeIf { it.isNotEmpty() }?.let { runCatching { java.lang.Long.parseUnsignedLong(it, 16) }.getOrNull() }?.let { return it }
    return (android.os.Build.FINGERPRINT + android.os.Build.MODEL).hashCode().toLong() and 0xFFFFFFFFL
}

/** The device ID (machineId) as 16 hex digits, the way it is shown and typed in Advanced settings. */
internal fun formatDeviceId(id: Long): String = "%016x".format(id)

/** A device ID typed as up to 16 hex digits (an optional 0x is allowed), or null when it isn't one. */
internal fun parseDeviceId(text: String): Long? {
    val t = text.trim().removePrefix("0x").removePrefix("0X")
    if (t.isEmpty() || t.length > 16 || t.any { !(it.isDigit() || it in 'a'..'f' || it in 'A'..'F') }) return null
    return runCatching { java.lang.Long.parseUnsignedLong(t, 16) }.getOrNull()
}

/** True when [text] is a client version of four non-negative numbers, like 6.11.1.44903. */
internal fun isVersion(text: String): Boolean {
    val parts = text.trim().split('.')
    return parts.size == 4 && parts.all { it.toIntOrNull()?.let { n -> n >= 0 } == true }
}
