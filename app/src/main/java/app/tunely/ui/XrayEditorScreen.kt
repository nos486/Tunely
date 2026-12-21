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
import androidx.compose.material3.ExperimentalMaterial3Api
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
import app.tunely.service.TunnelHub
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
    val isNew = id == null || Store.profile(id) == null

    var p by remember(id) { mutableStateOf(Store.profile(id) ?: Profile(kind = Kind.XRAY)) }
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
    var proxyPortText by remember(id) { mutableStateOf(if (p.proxyPort > 0) p.proxyPort.toString() else "") }

    val parsed: Result<XrayNode>? = remember(link) {
        if (link.isBlank()) null else runCatching { XrayLinks.parse(link) }
    }
    // Name a new connection after the link, until the user types a name.
    LaunchedEffect(parsed) {
        if (isNew && p.name.isBlank()) parsed?.getOrNull()?.name?.takeIf { it.isNotBlank() }?.let { p = p.copy(name = it.take(60)) }
    }

    fun current(): Profile? {
        val node = parsed?.getOrNull()
        val proxyPort = proxyPortText.toIntOrNull() ?: 0
        error = when {
            link.isBlank() -> "Paste a V2Ray link"
            proxyPort != 0 && proxyPort !in 1024..65535 -> "Proxy port must be between 1024 and 65535 (Advanced settings)"
            node == null -> parsed?.exceptionOrNull()?.message ?: "The link could not be read"
            else -> null
        }
        if (node == null) return null
        return p.copy(
            name = p.name.trim().ifBlank { node.name.ifBlank { node.host } }.take(60),
            xrayLink = link.trim(),
            proxyPort = proxyPort,
            host = node.host,
            port = node.port,
        )
    }

    fun save() {
        val final = current()
        if (error?.contains("Advanced settings") == true) advancedOpen = true
        if (final == null) return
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
 * One-off: start Xray for this link, measure a real delay, stop. If the chain is running and open
 * (its last connection is a proxy), the test goes through it, like starting this connection would.
 */
private fun runXrayTest(ctx: android.content.Context, p: Profile): String {
    val top = Store.chain.lastOrNull()?.takeIf { !it.vpn && it.id != p.id }
    val viaPort = top?.let { TunnelHub.get(it.id)?.proxyPort } ?: 0
    val link = XrayLink(ctx, p, XrayEngine.freePort(), viaPort)
    return try {
        link.connect()
        val route = if (viaPort > 0) " through ${Store.profile(top?.id)?.displayName}" else ""
        if (link.latencyMs >= 0) "✓ The server answered in ${link.latencyMs} ms$route."
        else "✗ Xray started$route, but no answer through the V2Ray server.\n\n${link.lastProbeError.orEmpty()}"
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
