@file:OptIn(ExperimentalMaterial3Api::class)

package app.tunely.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.data.Kind
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.service.TunnelRunner
import app.tunely.service.TunnelService
import app.tunely.service.XrayLink
import app.tunely.xray.XrayEngine
import app.tunely.xray.XrayLinks
import app.tunely.xray.XrayNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Add or edit a V2Ray connection: paste a share link, name it, choose VPN. */
@Composable
fun XrayEditorScreen(id: String?, onBack: () -> Unit, onDeleted: () -> Unit) {
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val askVpn = rememberVpnConsent()
    val isNew = id == null || Store.profile(id) == null

    var p by remember(id) { mutableStateOf(Store.profile(id) ?: Profile(kind = Kind.XRAY, vpn = true)) }
    var link by remember(id) {
        // A new connection starts with the link on the clipboard, if there is one.
        val clip = if (isNew) clipboard.getText()?.text?.trim().orEmpty() else ""
        mutableStateOf(p.xrayLink.ifBlank { if (XrayLinks.looksLikeLink(clip)) clip else "" })
    }
    var error by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var advancedOpen by remember(id) { mutableStateOf(false) }

    val parsed: Result<XrayNode>? = remember(link) {
        if (link.isBlank()) null else runCatching { XrayLinks.parse(link) }
    }
    // Name a new connection after the link, until the user types a name.
    LaunchedEffect(parsed) {
        if (isNew && p.name.isBlank()) parsed?.getOrNull()?.name?.takeIf { it.isNotBlank() }?.let { p = p.copy(name = it.take(60)) }
    }

    fun current(): Profile? {
        val node = parsed?.getOrNull()
        error = when {
            link.isBlank() -> "Paste a V2Ray link"
            node == null -> parsed?.exceptionOrNull()?.message ?: "The link could not be read"
            else -> null
        }
        if (node == null) return null
        return p.copy(
            name = p.name.trim().ifBlank { node.name.ifBlank { node.host } }.take(60),
            xrayLink = link.trim(),
            host = node.host,
            port = node.port,
        )
    }

    fun save() {
        val final = current() ?: return
        Store.upsert(final)
        if (final.active) TunnelService.send(ctx, TunnelService.ACTION_START, final.id)
        onBack()
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            BackTopBar(if (isNew) "New V2Ray connection" else p.displayName, onBack) {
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

            SectionCard("V2Ray link", action = {
                TextButton(onClick = {
                    val clip = clipboard.getText()?.text?.trim().orEmpty()
                    if (clip.isBlank()) error = "The clipboard is empty" else link = clip
                }) { Text("Paste") }
            }) {
                OutlinedTextField(
                    link, { link = it.trim() },
                    placeholder = { Text("vless://…  vmess://…  trojan://…  ss://…") },
                    textStyle = TextStyle(fontFamily = Mono, fontSize = 12.sp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp),
                )
                when {
                    parsed == null -> Text(
                        "Copy the link from your provider and tap Paste.",
                        fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    parsed.isSuccess -> NodeSummary(parsed.getOrThrow())
                    else -> Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.error.copy(alpha = 0.1f)) {
                        Text(
                            parsed.exceptionOrNull()?.message ?: "The link could not be read",
                            Modifier.padding(12.dp), color = MaterialTheme.colorScheme.error, fontSize = 14.sp,
                        )
                    }
                }
            }

            SectionCard(null) {
                OutlinedTextField(
                    p.name, { p = p.copy(name = it) }, label = { Text("Name") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                ViaPicker(p) { p = p.copy(viaId = it) }
                SwitchRow(
                    "Use as VPN",
                    "Send every app's traffic through this server while connected",
                    p.vpn,
                ) {
                    p = p.copy(vpn = it)
                    if (it) askVpn()
                }
            }

            AdvancedSection(
                summary = if (p.autoStart) "Start on boot" else "No start on boot",
                expanded = advancedOpen,
                onExpandedChange = { advancedOpen = it },
            ) {
                SwitchRow("Start on boot", "Connect after the phone restarts", p.autoStart) { p = p.copy(autoStart = it) }
            }

            OutlinedButton(
                onClick = {
                    val draft = current() ?: return@OutlinedButton
                    testing = true
                    scope.launch {
                        testResult = withContext(Dispatchers.IO) { runXrayTest(ctx, draft) }
                        testing = false
                    }
                },
                enabled = !testing,
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text(if (testing) "Testing…" else "Test connection") }

            if (!isNew) {
                TextButton(onClick = { confirmDelete = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("Delete connection", color = MaterialTheme.colorScheme.error)
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    testResult?.let { r ->
        AlertDialog(
            onDismissRequest = { testResult = null },
            properties = SafeDialog,
            title = { Text("Test connection") },
            text = { SelectionContainer { Text(r, fontSize = 14.sp) } },
            confirmButton = { TextButton(onClick = { testResult = null }) { Text("OK") } },
        )
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            properties = SafeDialog,
            title = { Text("Delete ${p.displayName}?") },
            text = { Text("The connection stops and its link is removed from the phone.") },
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

/**
 * "Connect through": Direct, or another saved connection. An SSH server makes this V2Ray over SSH
 * (for a V2Ray server you can only reach from that SSH server); a V2Ray connection makes it V2Ray
 * over V2Ray. Connections whose own route already goes through this one are left out.
 */
@Composable
private fun ViaPicker(p: Profile, onChange: (String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val all = Store.profiles
    val via = p.viaId?.let { id -> all.firstOrNull { it.id == id } }
    val candidates = all.filter { c ->
        c.id != p.id && Store.chainFor(c)?.none { it.id == p.id } == true
    }
    val route = buildList {
        add("Phone")
        via?.let { v -> Store.chainFor(v)?.forEach { add(it.displayName) } }
        add(p.displayName.ifBlank { "this server" })
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Connect through", fontWeight = FontWeight.Medium, fontSize = 15.sp)
        ExposedDropdownMenuBox(expanded = open, onExpandedChange = { open = it }) {
            OutlinedTextField(
                value = when {
                    p.viaId == null -> "Direct"
                    via == null -> "Deleted connection"
                    else -> "${via.displayName} · ${if (via.isXray) "V2Ray" else "SSH"}"
                },
                onValueChange = {},
                readOnly = true,
                singleLine = true,
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = open) },
                modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryNotEditable),
            )
            ExposedDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                DropdownMenuItem(
                    text = { Text("Direct") },
                    onClick = { onChange(null); open = false },
                )
                candidates.forEach { c ->
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(c.displayName)
                                Text(
                                    if (c.isXray) "V2Ray over V2Ray" else "V2Ray over SSH · ${c.address}",
                                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        },
                        onClick = { onChange(c.id); open = false },
                    )
                }
            }
        }
        if (p.viaId != null) RouteChips(route)
        Text(
            when {
                p.viaId == null -> "Connects straight to the V2Ray server."
                via?.isXray == false -> "Tunely connects to the SSH server first, then reaches the V2Ray server from there. Use this when the V2Ray server can't be reached directly."
                else -> "Tunely goes through each connection in order."
            },
            fontSize = 12.5.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** One-off: connect the whole route, measure a real delay through it, disconnect. */
private fun runXrayTest(ctx: android.content.Context, p: Profile): String {
    val via = p.viaId?.let { id ->
        val v = Store.profile(id) ?: return "✗ The connection to go through was deleted. Pick another one."
        Store.chainFor(v) ?: return "✗ The route of ${v.displayName} is broken."
    }.orEmpty()
    val chain = via + p
    val link = XrayLink(ctx, p, chain, XrayEngine.freePort())
    return try {
        link.connect()
        val route = if (via.isEmpty()) "" else " through ${via.joinToString(" → ") { it.displayName }}"
        if (link.latencyMs >= 0) "✓ The server answered in ${link.latencyMs} ms$route."
        else "✗ Connected$route, but no answer through the V2Ray server.\n\n${link.lastProbeError.orEmpty()}"
    } catch (e: Throwable) {
        "✗ ${TunnelRunner.friendly(e)}"
    } finally {
        link.close()
    }
}

@Composable
private fun NodeSummary(n: XrayNode) {
    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.primaryContainer) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(n.summary(), fontWeight = FontWeight.SemiBold)
            Row {
                Text("${n.host}:${n.port}", fontFamily = Mono, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (n.sni.isNotBlank()) {
                Text("SNI ${n.sni}", fontFamily = Mono, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
