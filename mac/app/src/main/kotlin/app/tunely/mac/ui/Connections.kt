package app.tunely.mac.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tunely.data.AuthType
import app.tunely.data.Kind
import app.tunely.data.Profile
import app.tunely.data.ShareLinks
import app.tunely.data.Store
import app.tunely.data.Vault
import app.tunely.mac.MacHost
import app.tunely.mac.Tunnels
import app.tunely.service.ConnectionTests
import app.tunely.service.Phase
import app.tunely.service.TestResult
import app.tunely.service.TunnelHub
import app.tunely.service.TunnelStatus
import app.tunely.ssh.formatBytes
import app.tunely.xray.BadLinkException
import app.tunely.xray.XrayLinks
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun Connections(host: MacHost, actions: Actions) {
    val vault by Store.vault.collectAsState()
    val statuses by TunnelHub.status.collectAsState()
    val route by host.route.collectAsState()
    val tests by ConnectionTests.results.collectAsState()
    val testing by ConnectionTests.running.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            now = System.currentTimeMillis()
        }
    }
    val shown = vault.profiles
    val scope = rememberCoroutineScope()

    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item {
            Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Action("Paste links", strong = shown.isEmpty()) {
                    val text = clipboard()
                    actions.save {
                        val (added, bad) = if (text.isBlank()) 0 to 0 else Store.importText(text)
                        actions.say(
                            when {
                                text.isBlank() -> "The clipboard is empty"
                                added == 0 -> "No links that Tunely knows on the clipboard"
                                else -> "Added $added" + if (bad > 0) ", skipped $bad line(s)" else ""
                            },
                        )
                    }
                }
                Action("New V2Ray") { actions.edit(Profile(kind = Kind.XRAY)) }
                Action("New SSH") { actions.edit(Profile(kind = Kind.SSH)) }
                if (host.hasKeyhan && shown.none { it.isKeyhan }) Action("Keyhan licence") {
                    scope.launch { chooseLicence(null, actions)?.let(actions.edit) }
                }
                Spacer(Modifier.weight(1f))
                val testable = shown.filter { Tunnels.supported(it) && !it.isKeyhan }
                if (testable.isNotEmpty()) Action(if (testing) "Testing…" else "Test all", enabled = !testing) { ConnectionTests.runFor(testable) }
                if (vault.running.isNotEmpty()) Action("Stop all", color = Status.Bad) { actions.tunnels.stopAll() }
                else if (vault.hasLast) Action("Connect again", strong = true) { actions.tunnels.resume() }
            }
        }
        if (shown.isEmpty()) item {
            Column(Modifier.fillMaxWidth().padding(top = 90.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Heading("No connections yet")
                Note("Copy links on your phone or from your provider, and choose Paste links. In Tunely on Android, Share gives you a link for any connection.")
            }
        }
        vault.chain.lastOrNull()?.takeIf { it.vpn }?.let { top ->
            item { Note((listOf("This Mac") + vault.pathOf(top.id).mapNotNull { Store.profile(it)?.displayName } + "Internet").joinToString(" → ")) }
        }
        items(shown, key = { it.id }) { p ->
            Connection(p, vault, !p.isKeyhan || host.hasKeyhan, statuses[p.id], tests[p.id], route.ownerId == p.id, route.problems[p.id], now, actions)
        }
        item { Spacer(Modifier.size(12.dp)) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Connection(
    p: Profile,
    vault: Vault,
    included: Boolean,
    status: TunnelStatus?,
    test: TestResult?,
    hasTraffic: Boolean,
    problem: String?,
    now: Long,
    actions: Actions,
) {
    val runs = p.id in vault.running
    val taken = vault.chain.isNotEmpty()
    val via = vault.pathOf(p.id).dropLast(1).lastOrNull()?.let(Store::profile)
    var sure by remember { mutableStateOf(false) }
    // The user chose to start it, as a proxy (false) or for this Mac (true), and is asked for the way.
    var asking by remember { mutableStateOf<Boolean?>(null) }
    fun ways(system: Boolean) = if (p.isKeyhan) emptyList() else
        (if (system) vault.proxies.map { it.id } else vault.running).mapNotNull(Store::profile).filterNot { it.isKeyhan }
    fun go(system: Boolean) {
        if (ways(system).isEmpty()) actions.tunnels.start(p, system) else asking = system
    }
    Panel(active = runs) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Dot(
                when (status?.phase) {
                    Phase.CONNECTED -> Status.Good
                    Phase.CONNECTING, Phase.RECONNECTING -> Status.Warn
                    Phase.ERROR -> Status.Bad
                    else -> Status.Off
                },
            )
            Column(Modifier.weight(1f)) {
                Text(p.displayName, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Note(p.address)
            }
            when (test) {
                is TestResult.Ok -> Note("${test.ms} ms", Status.Good)
                is TestResult.Failed -> Note("No answer", Status.Bad)
                TestResult.Running -> Note("…")
                null -> {}
            }
            when {
                runs -> {
                    if (!taken) Action("Connect this Mac") { actions.tunnels.start(p, system = true) }
                    Action("Stop", color = Status.Bad) { actions.tunnels.stop(p.id) }
                }
                !Tunnels.supported(p) -> Note("Not on the Mac yet")
                !included -> Note("This build has no Keyhan")
                asking != null -> Action("Cancel", color = muted) { asking = null }
                else -> {
                    Action("Proxy only") { go(system = false) }
                    if (!taken) Action("Connect this Mac", strong = true) { go(system = true) }
                }
            }
        }
        val system = asking
        if (system != null && !runs) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Action("Directly", strong = true) {
                asking = null
                actions.tunnels.start(p, system)
            }
            ways(system).forEach { w ->
                Action("Through ${w.displayName}") {
                    asking = null
                    actions.tunnels.start(p, system, via = w.id)
                }
            }
        }
        if (runs || status?.phase == Phase.ERROR) state(status, now, hasTraffic, via?.displayName).let { (text, color) -> Note(text, color) }
        if (runs && problem != null) Note(problem, Status.Bad)
        if (test is TestResult.Failed) Note(test.message, Status.Bad)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            val port = status?.proxyPort ?: 0
            if (runs && port > 0) Action("Copy 127.0.0.1:$port") {
                copy("socks5h://127.0.0.1:$port")
                actions.say("Copied. For Terminal: export ALL_PROXY=socks5h://127.0.0.1:$port")
            }
            if (Tunnels.supported(p)) Action("Edit") { actions.edit(p) }
            if (!p.isKeyhan) Action("Copy link") {
                copy(ShareLinks.encode(p))
                actions.say("Copied. The link has the password or key in it, so send it only to people you trust")
            }
            if (!runs) Action(if (sure) "Really delete?" else "Delete", color = if (sure) Status.Bad else muted) {
                if (sure) actions.save { Store.delete(p.id) } else sure = true
            }
        }
    }
}

@Composable
private fun state(s: TunnelStatus?, now: Long, hasTraffic: Boolean, via: String?): Pair<String, androidx.compose.ui.graphics.Color> = when (s?.phase) {
    Phase.CONNECTED -> listOfNotNull(
        (if (hasTraffic) "This Mac is connected" else "Connected as a proxy") + if (via != null) " through $via" else "",
        ((now - s.since) / 1000).coerceAtLeast(0).let { "%d:%02d:%02d".format(it / 3600, it / 60 % 60, it % 60) },
        "↑ ${formatBytes(s.sent)}  ↓ ${formatBytes(s.received)}",
        if (s.latencyMs >= 0) "${s.latencyMs} ms" else null,
    ).joinToString("  ·  ") to Status.Good
    Phase.RECONNECTING -> "Trying again in ${((s.nextRetryAt - now) / 1000).coerceAtLeast(0)} s. ${s.lastError}" to Status.Warn
    Phase.ERROR -> s.message to MaterialTheme.colorScheme.error
    else -> (s?.message?.ifBlank { null } ?: "Connecting") + "…" to Status.Warn
}

/** The form for a connection. */
@Composable
fun Editor(saved: Profile, actions: Actions, onClose: () -> Unit) {
    if (saved.isKeyhan) return KeyhanEditor(saved, actions, onClose)
    var p by remember { mutableStateOf(saved) }
    var port by remember { mutableStateOf(saved.port.toString()) }
    var proxyPort by remember { mutableStateOf(if (saved.proxyPort > 0) saved.proxyPort.toString() else "") }
    var problem by remember { mutableStateOf("") }

    /** The connection as typed, or null with [problem] set. */
    fun checked(): Profile? {
        problem = ""
        val own = if (proxyPort.isBlank()) 0 else proxyPort.trim().toIntOrNull()?.takeIf { it in 1024..65535 }
        if (own == null) problem = "The proxy port is a number from 1024 to 65535"
        if (p.isXray) {
            val node = try {
                XrayLinks.parse(p.xrayLink.trim())
            } catch (e: BadLinkException) {
                problem = e.message ?: "The link could not be read"
                return null
            }
            return p.copy(xrayLink = p.xrayLink.trim(), host = node.host, port = node.port, name = p.name.trim().ifEmpty { node.name.ifBlank { node.host } }, proxyPort = own ?: return null)
        }
        val number = port.trim().toIntOrNull()?.takeIf { it in 1..65535 }
        problem = when {
            p.host.isBlank() -> "Enter the server's address"
            number == null -> "The port is a number from 1 to 65535"
            p.username.isBlank() -> "Enter the username"
            p.authType == AuthType.KEY && p.privateKey.isBlank() -> "Paste the private key"
            else -> problem
        }
        return if (problem.isEmpty()) p.copy(host = p.host.trim(), port = number!!, username = p.username.trim(), name = p.name.trim(), proxyPort = own!!) else null
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Heading(if (p.isXray) "V2Ray connection" else "SSH connection")
        Panel {
            Field("Name", p.name, { p = p.copy(name = it) }, hint = "Optional")
            if (p.isXray) Field("Link", p.xrayLink, { p = p.copy(xrayLink = it) }, hint = "vless://, vmess://, trojan:// or ss://", lines = 6)
            else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Field("Server", p.host, { p = p.copy(host = it) }, Modifier.weight(3f), hint = "Name or address")
                    Field("Port", port, { port = it }, Modifier.weight(1f))
                }
                Field("Username", p.username, { p = p.copy(username = it) })
                Choice(listOf(AuthType.PASSWORD to "Password", AuthType.KEY to "Private key"), p.authType) { p = p.copy(authType = it) }
                if (p.authType == AuthType.PASSWORD) Field("Password", p.password, { p = p.copy(password = it) }, secret = true)
                else {
                    Field("Private key", p.privateKey, { p = p.copy(privateKey = it) }, hint = "-----BEGIN OPENSSH PRIVATE KEY-----", lines = 8)
                    Field("Its passphrase", p.passphrase, { p = p.copy(passphrase = it) }, hint = "Only if it has one", secret = true)
                }
            }
            Field("Port of its SOCKS5 proxy on this Mac", proxyPort, { proxyPort = it }, hint = "Any free one")
        }
        if (problem.isNotEmpty()) Note(problem, MaterialTheme.colorScheme.error)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Action("Save", strong = true) {
                val done = checked() ?: return@Action
                actions.save {
                    Store.upsert(done)
                    // Running already: with the new settings from now on.
                    if (done.id in Store.vault.value.running) actions.tunnels.restart(done.id)
                    onClose()
                }
            }
            Action("Cancel", onClick = onClose)
        }
    }
}
