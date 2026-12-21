@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package app.tunely.ui

import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.data.AuthType
import app.tunely.data.Forward
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.service.TunnelService
import app.tunely.ssh.KeyTools
import app.tunely.ssh.TunnelSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun EditorScreen(id: String?, onBack: () -> Unit, onDeleted: () -> Unit) {
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val isNew = id == null || Store.profile(id) == null

    var p by remember(id) { mutableStateOf(Store.profile(id) ?: Profile()) }
    var portText by remember(id) { mutableStateOf(p.port.toString()) }
    var keepAliveText by remember(id) { mutableStateOf(p.keepAliveSec.toString()) }
    var proxyPortText by remember(id) { mutableStateOf(if (p.proxyPort > 0) p.proxyPort.toString() else "") }
    var error by remember { mutableStateOf<String?>(null) }
    var editingForward by remember { mutableStateOf<Forward?>(null) }
    var pasteOpen by remember { mutableStateOf(false) }
    var publicKeyShown by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var showPassword by remember { mutableStateOf(false) }
    var advancedOpen by remember(id) { mutableStateOf(false) }

    val keyInfo = remember(p.privateKey, p.passphrase) {
        if (p.privateKey.isBlank()) null
        else runCatching { KeyTools.inspect(p.privateKey, p.passphrase, "tunely@${Build.MODEL}") }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val text = runCatching {
                ctx.contentResolver.openInputStream(uri)?.use { String(it.readBytes()) }
            }.getOrNull()
            if (text.isNullOrBlank()) error = "Could not read that file"
            else p = p.copy(privateKey = text.trim() + "\n", keyLabel = "Imported key")
        }
    }

    fun current(): Profile = p.copy(
        port = portText.toIntOrNull() ?: -1,
        keepAliveSec = keepAliveText.toIntOrNull() ?: 15,
        proxyPort = proxyPortText.toIntOrNull() ?: 0,
        name = p.name.trim(),
        host = p.host.trim(),
        username = p.username.trim(),
    )

    fun save() {
        val final = current()
        error = validate(final)
        if (error?.contains("Advanced settings") == true) advancedOpen = true
        if (error != null) return
        Store.upsert(final)
        if (final.active) TunnelService.send(ctx, TunnelService.ACTION_START, final.id)
        onBack()
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            BackTopBar(if (isNew) "New server" else p.displayName, onBack) {
                Button(onClick = { save() }, modifier = Modifier.padding(end = 8.dp)) { Text("Save") }
            }
        },
    ) { pad ->
        Column(
            Modifier
                .padding(pad)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold) }

            SectionCard("Server") {
                OutlinedTextField(p.name, { p = p.copy(name = it) }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        p.host, { p = p.copy(host = it) }, label = { Text("Host or IP") }, singleLine = true,
                        textStyle = TextStyle(fontFamily = Mono), modifier = Modifier.weight(2f),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    )
                    OutlinedTextField(
                        portText, { portText = it.filter(Char::isDigit).take(5) }, label = { Text("Port") }, singleLine = true,
                        textStyle = TextStyle(fontFamily = Mono), modifier = Modifier.weight(1f),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )
                }
                OutlinedTextField(
                    p.username, { p = p.copy(username = it) }, label = { Text("Username") }, singleLine = true,
                    textStyle = TextStyle(fontFamily = Mono), modifier = Modifier.fillMaxWidth(),
                )
            }

            SectionCard("Sign in") {
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    SegmentedButton(
                        selected = p.authType == AuthType.PASSWORD,
                        onClick = { p = p.copy(authType = AuthType.PASSWORD) },
                        shape = SegmentedButtonDefaults.itemShape(0, 2),
                    ) { Text("Password") }
                    SegmentedButton(
                        selected = p.authType == AuthType.KEY,
                        onClick = { p = p.copy(authType = AuthType.KEY) },
                        shape = SegmentedButtonDefaults.itemShape(1, 2),
                    ) { Text("SSH key") }
                }
                if (p.authType == AuthType.PASSWORD) {
                    OutlinedTextField(
                        p.password, { p = p.copy(password = it) }, label = { Text("Password") }, singleLine = true,
                        visualTransformation = if (showPassword) androidx.compose.ui.text.input.VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        trailingIcon = { TextButton(onClick = { showPassword = !showPassword }) { Text(if (showPassword) "Hide" else "Show") } },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    KeyCard(p, keyInfo, onCopyPublic = { line ->
                        clipboard.setText(AnnotatedString(line))
                        publicKeyShown = line
                    })
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { pasteOpen = true }, modifier = Modifier.weight(1f)) { Text("Paste") }
                        OutlinedButton(onClick = { filePicker.launch(arrayOf("*/*")) }, modifier = Modifier.weight(1f)) { Text("File") }
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    val g = withContext(Dispatchers.IO) {
                                        runCatching { KeyTools.generate("tunely@${Build.MODEL.replace(' ', '-')}") }
                                    }
                                    g.onSuccess {
                                        p = p.copy(privateKey = it.privateKey, passphrase = "", keyLabel = "Tunely ${it.type} key")
                                        publicKeyShown = it.publicLine
                                    }.onFailure { error = "Could not generate a key: ${it.message}" }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("Generate") }
                    }
                    OutlinedTextField(
                        p.passphrase, { p = p.copy(passphrase = it) }, label = { Text("Passphrase (optional)") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            AdvancedSection(
                summary = advancedSummary(p.copy(proxyPort = proxyPortText.toIntOrNull() ?: 0), keepAliveText),
                expanded = advancedOpen,
                onExpandedChange = { advancedOpen = it },
            ) {
                RouteSection(p) { p = it }

                SectionCard("Port forwards", action = {
                    TextButton(onClick = { editingForward = Forward() }) { Text("+ Add forward") }
                }) {
                    if (p.forwards.isEmpty()) {
                        Text("No forwards. Add one to open a port on the phone or the server.", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
                    }
                    p.forwards.forEach { f ->
                        ForwardRow(
                            f = f,
                            server = p.host.ifBlank { "server" },
                            onToggle = { on -> p = p.copy(forwards = p.forwards.map { if (it.id == f.id) it.copy(enabled = on) else it }) },
                            onEdit = { editingForward = f },
                            onDelete = { p = p.copy(forwards = p.forwards.filterNot { it.id == f.id }) },
                        )
                    }
                }

                SectionCard("Connection") {
                    SwitchRow("Start on boot", "Connect after the phone restarts", p.autoStart) { p = p.copy(autoStart = it) }
                    SwitchRow("Compression", "Can help on slow mobile links", p.compression) { p = p.copy(compression = it) }
                    OutlinedTextField(
                        keepAliveText, { keepAliveText = it.filter(Char::isDigit).take(3) },
                        label = { Text("Keepalive (seconds)") },
                        supportingText = { Text("A dead link is noticed after about 3 × this value") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    ProxyPortField(proxyPortText) { proxyPortText = it }
                }
            }

            OutlinedButton(
                onClick = {
                    val final = current()
                    error = validate(final)
                    if (error?.contains("Advanced settings") == true) advancedOpen = true
                    if (error == null) {
                        testing = true
                        scope.launch {
                            testResult = withContext(Dispatchers.IO) { runTest(final) }
                            testing = false
                        }
                    }
                },
                enabled = !testing,
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text(if (testing) "Testing…" else "Test connection") }

            if (!isNew) {
                TextButton(onClick = { confirmDelete = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("Delete server", color = MaterialTheme.colorScheme.error)
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    editingForward?.let { f ->
        ForwardSheet(
            initial = f,
            server = p.host.ifBlank { "server" },
            isNew = p.forwards.none { it.id == f.id },
            onDismiss = { editingForward = null },
            onSave = { nf ->
                val exists = p.forwards.any { it.id == nf.id }
                p = p.copy(forwards = if (exists) p.forwards.map { if (it.id == nf.id) nf else it } else p.forwards + nf)
                editingForward = null
            },
        )
    }

    if (pasteOpen) {
        var text by remember { mutableStateOf("") }
        FullScreenEditor(
            title = "Paste private key",
            confirmText = "Use key",
            confirmEnabled = text.isNotBlank(),
            onDismiss = { pasteOpen = false },
            onConfirm = {
                p = p.copy(privateKey = text.trim() + "\n", keyLabel = "Pasted key")
                pasteOpen = false
            },
        ) {
            Text(
                "Paste the whole private key, including the BEGIN and END lines.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                onClick = { clipboard.getText()?.text?.let { text = it } },
                modifier = Modifier.fillMaxWidth().height(48.dp),
            ) { Text("Paste from clipboard") }
            OutlinedTextField(
                text, { text = it },
                placeholder = { Text("-----BEGIN OPENSSH PRIVATE KEY-----") },
                textStyle = TextStyle(fontFamily = Mono, fontSize = 11.sp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp),
            )
        }
    }

    publicKeyShown?.let { line ->
        AlertDialog(
            onDismissRequest = { publicKeyShown = null },
            properties = SafeDialog,
            title = { Text("Public key") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Add this line to ~/.ssh/authorized_keys on the server. It was copied to the clipboard.")
                    SelectionContainer { Text(line, fontFamily = Mono, fontSize = 11.sp) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString(line))
                    publicKeyShown = null
                }) { Text("Copy") }
            },
            dismissButton = {
                TextButton(onClick = {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, line)
                    SystemChecks.tryStart(ctx, Intent.createChooser(send, "Share public key"))
                }) { Text("Share") }
            },
        )
        // Copy as soon as a key is generated.
        remember(line) { clipboard.setText(AnnotatedString(line)); true }
    }

    testResult?.let { r ->
        AlertDialog(
            onDismissRequest = { testResult = null },
            properties = SafeDialog,
            title = { Text("Test connection") },
            text = { SelectionContainer { Text(r, fontFamily = Mono, fontSize = 12.sp) } },
            confirmButton = { TextButton(onClick = { testResult = null }) { Text("OK") } },
        )
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            properties = SafeDialog,
            title = { Text("Delete ${p.displayName}?") },
            text = { Text("The tunnel stops and this server's settings, password and key are removed from the phone.") },
            confirmButton = {
                TextButton(onClick = {
                    TunnelService.send(ctx, TunnelService.ACTION_STOP, p.id)
                    Store.delete(p.id)
                    confirmDelete = false
                    onDeleted()
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun RouteSection(p: Profile, onChange: (Profile) -> Unit) {
    var menuOpen by remember { mutableStateOf(false) }
    val all = Store.profiles
    val hops = p.jumpIds.mapNotNull { id -> all.firstOrNull { it.id == id } }
    // Only SSH servers can be jump hosts for now; going through a V2Ray connection comes later.
    val candidates = all.filter { it.id != p.id && it.id !in p.jumpIds && !it.isXray }

    SectionCard("Route · jump hosts (-J)", action = {
        Box {
            TextButton(onClick = { menuOpen = true }) { Text("+ Add hop") }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                if (candidates.isEmpty()) {
                    DropdownMenuItem(text = { Text("Save another server first") }, onClick = { menuOpen = false }, enabled = false)
                }
                candidates.forEach { c ->
                    DropdownMenuItem(
                        text = { Text("${c.displayName}  ·  ${c.address}") },
                        onClick = {
                            onChange(p.copy(jumpIds = p.jumpIds + c.id))
                            menuOpen = false
                        },
                    )
                }
            }
        }
    }) {
        RouteChips(hops.map { it.displayName } + p.displayName.ifBlank { "this server" })
        hops.forEachIndexed { i, h ->
            Surface(
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                color = MaterialTheme.colorScheme.surface,
            ) {
                Row(Modifier.padding(start = 14.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("${i + 1}", fontWeight = FontWeight.Bold, modifier = Modifier.padding(end = 12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(h.displayName, fontWeight = FontWeight.SemiBold)
                        Text(h.address, fontFamily = Mono, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = { onChange(p.copy(jumpIds = p.jumpIds - h.id)) }) {
                        Icon(Icons.Default.Close, contentDescription = "Remove hop ${h.displayName}")
                    }
                }
            }
        }
        Text(
            if (hops.isEmpty()) "Direct connection. Add a hop to go through other saved servers first, like ssh -J."
            else "Tunely connects through each hop in order, each with its own login.",
            fontSize = 12.5.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun KeyCard(p: Profile, info: Result<KeyTools.KeyInfo>?, onCopyPublic: (String) -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    when {
        info == null -> Text("No key yet. Paste one, pick a file, or generate a new key.", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
        info.isFailure -> Surface(shape = shape, color = MaterialTheme.colorScheme.error.copy(alpha = 0.1f)) {
            Text("This doesn't look like a private key Tunely can read.", Modifier.padding(12.dp), color = MaterialTheme.colorScheme.error)
        }
        else -> {
            val k = info.getOrThrow()
            Surface(shape = shape, color = MaterialTheme.colorScheme.primaryContainer) {
                Row(Modifier.padding(start = 14.dp, top = 10.dp, bottom = 10.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${p.keyLabel.ifBlank { "Private key" }} · ${k.type}", fontWeight = FontWeight.SemiBold)
                        Text(
                            when {
                                !k.unlocked -> "Encrypted: enter the passphrase"
                                else -> k.fingerprint ?: "Key loaded"
                            },
                            fontFamily = Mono, fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    k.publicLine?.let { line -> TextButton(onClick = { onCopyPublic(line) }) { Text("Copy public") } }
                }
            }
        }
    }
}

@Composable
private fun ForwardRow(f: Forward, server: String, onToggle: (Boolean) -> Unit, onEdit: () -> Unit, onDelete: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.padding(start = 14.dp, top = 8.dp, bottom = 12.dp, end = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TypeTag(f)
                Spacer(Modifier.padding(4.dp))
                Text(f.label().substringAfter(' ').removePrefix("phone ").removePrefix("server "), fontFamily = Mono, fontSize = 12.5.sp, modifier = Modifier.weight(1f))
                IconButton(onClick = onEdit) { Icon(Icons.Default.Edit, contentDescription = "Edit forward") }
                IconButton(onClick = onDelete) { Icon(Icons.Default.Delete, contentDescription = "Delete forward") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(f.explain(server), fontSize = 13.sp, lineHeight = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                Switch(checked = f.enabled, onCheckedChange = onToggle, modifier = Modifier.padding(start = 8.dp, end = 8.dp))
            }
        }
    }
}

@Composable
fun TypeTag(f: Forward) {
    val (label, strong) = when (f.type) {
        app.tunely.data.ForwardType.REMOTE -> "REMOTE" to true
        app.tunely.data.ForwardType.LOCAL -> "LOCAL" to false
        app.tunely.data.ForwardType.REMOTE_SOCKS -> "SOCKS · SERVER" to true
        app.tunely.data.ForwardType.DYNAMIC -> "SOCKS · PHONE" to false
    }
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = if (strong) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            color = if (strong) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** The port of this connection's SOCKS5 proxy on the phone. Blank: any free port. */
@Composable
fun ProxyPortField(text: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        text, { onChange(it.filter(Char::isDigit).take(5)) },
        label = { Text("Proxy port on this phone") },
        placeholder = { Text("Automatic") },
        supportingText = { Text("Other apps and the next connection in the chain use 127.0.0.1 on this port. Leave blank for any free port") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
fun SwitchRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium, fontSize = 15.sp)
            Text(subtitle, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

private fun validate(p: Profile): String? {
    if (p.name.isBlank()) return "Give the server a name"
    if (p.host.isBlank()) return "Enter the host or IP"
    if (p.username.isBlank()) return "Enter the username"
    if (p.port !in 1..65535) return "Port must be between 1 and 65535"
    if (p.proxyPort != 0 && p.proxyPort !in 1024..65535) return "Proxy port must be between 1024 and 65535 (Advanced settings)"
    if (p.authType == AuthType.KEY && p.privateKey.isBlank()) return "Add a private key, or switch to password"
    if (p.authType == AuthType.PASSWORD && p.password.isEmpty()) return "Enter the password"
    val dupes = p.forwards.filter { it.enabled }.groupBy { Triple(it.listensOnServer, it.bindHost, it.bindPort) }.filter { it.value.size > 1 }
    if (dupes.isNotEmpty()) return FORWARD_CLASH
    return null
}

private const val FORWARD_CLASH = "Two forwards listen on the same port (Advanced settings)"

/** What is set under Advanced settings, in a few words, so it shows while the section is folded. */
private fun advancedSummary(p: Profile, keepAliveText: String): String {
    val parts = mutableListOf<String>()
    if (p.jumpIds.isNotEmpty()) parts += if (p.jumpIds.size == 1) "1 jump host" else "${p.jumpIds.size} jump hosts"
    val on = p.forwards.count { it.enabled }
    if (p.forwards.isNotEmpty()) {
        val count = if (p.forwards.size == 1) "1 port forward" else "${p.forwards.size} port forwards"
        parts += if (on < p.forwards.size) "$count ($on on)" else count
    }
    if (!p.autoStart) parts += "no start on boot"
    if (p.proxyPort > 0) parts += "proxy port ${p.proxyPort}"
    if (p.compression) parts += "compression"
    if (keepAliveText.toIntOrNull() != 15) parts += "keepalive ${keepAliveText.ifBlank { "?" }} s"
    return if (parts.isEmpty()) "Jump hosts, port forwards, keepalive" else parts.joinToString(" · ")
}

/** One-off connect, open all forwards, report, disconnect. */
private fun runTest(p: Profile): String {
    val chain = p.jumpIds.mapNotNull { Store.profile(it) } + p
    val sb = StringBuilder()
    val session = TunnelSession(p, chain) { n -> sb.appendLine("✓ Connected to ${chain[n - 1].displayName}") }
    try {
        session.connect()
        val fw = session.startForwards()
        p.forwards.filter { it.enabled }.forEach { f ->
            val st = fw[f.id]
            sb.appendLine((if (st?.ok == true) "✓ " else "✗ ") + f.label() + if (st?.ok == false) "\n   ${st.message}" else "")
        }
        sb.appendLine()
        sb.append(if (fw.values.all { it.ok }) "All good." else "Connected, but some forwards failed. If this server's tunnel is already running, its ports are in use.")
    } catch (e: Exception) {
        sb.appendLine("✗ ${app.tunely.service.TunnelRunner.friendly(e)}")
    } finally {
        session.close()
    }
    return sb.toString()
}
