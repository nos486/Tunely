package app.tunely.mac.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.tunely.data.AuthType
import app.tunely.data.Forward
import app.tunely.data.ForwardType
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.ssh.KeyTools
import app.tunely.ui.TnIcons
import app.tunely.xray.BadLinkException
import app.tunely.xray.XrayLinks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val KEY_COMMENT = "tunely@mac"

/** Saves [p] and, if it runs, connects it again with its new settings. */
fun saveConnection(p: Profile, actions: Actions, onDone: () -> Unit) = actions.save {
    Store.upsert(p)
    actions.tunnels.restart(p.id)
    onDone()
}

/** The form for a connection. */
@Composable
fun Editor(saved: Profile, actions: Actions, onClose: () -> Unit) {
    if (saved.isKeyhan) return KeyhanEditor(saved, actions, onClose)
    if (saved.isPacketVpn) return VpnEditor(saved, actions, onClose)
    var p by remember(saved.id) { mutableStateOf(saved) }
    var port by remember(saved.id) { mutableStateOf(saved.port.toString()) }
    var proxyPort by remember(saved.id) { mutableStateOf(if (saved.proxyPort > 0) saved.proxyPort.toString() else "") }
    var keepAlive by remember(saved.id) { mutableStateOf(saved.keepAliveSec.toString()) }
    val ownDns = remember(saved.id) { OwnDns(saved) }
    var problem by remember(saved.id) { mutableStateOf("") }
    val isNew = Store.profile(saved.id) == null

    /** The connection as typed, or null with [problem] set. */
    fun checked(): Profile? {
        problem = ""
        val own = if (proxyPort.isBlank()) 0 else proxyPort.trim().toIntOrNull()?.takeIf { it in 1024..65535 }
        if (own == null) problem = "The proxy port is a number from 1024 to 65535"
        val dns = ownDns.checked { problem = it }
        if (p.isXray) {
            val node = try {
                XrayLinks.parse(p.xrayLink.trim())
            } catch (e: BadLinkException) {
                problem = e.message ?: "The link could not be read"
                return null
            }
            if (problem.isNotEmpty()) return null
            return p.copy(xrayLink = p.xrayLink.trim(), host = node.host, port = node.port, name = p.name.trim().ifEmpty { node.name.ifBlank { node.host } }, proxyPort = own!!, dns = dns)
        }
        val number = port.trim().toIntOrNull()?.takeIf { it in 1..65535 }
        val alive = keepAlive.trim().toIntOrNull()?.takeIf { it in 1..600 }
        val twice = p.forwards.filter { it.enabled }.groupBy { Triple(it.listensOnServer, it.bindHost, it.bindPort) }.any { it.value.size > 1 }
        problem = when {
            p.host.isBlank() -> "Enter the server's address"
            number == null -> "The port is a number from 1 to 65535"
            p.username.isBlank() -> "Enter the username"
            p.authType == AuthType.KEY && p.privateKey.isBlank() -> "Add a private key, or choose Password"
            alive == null -> "Keepalive is a number of seconds from 1 to 600"
            twice -> "Two port forwards listen on the same port"
            else -> problem
        }
        if (problem.isNotEmpty()) return null
        return p.copy(host = p.host.trim(), port = number!!, username = p.username.trim(), name = p.name.trim(), proxyPort = own!!, keepAliveSec = alive!!, dns = dns)
    }

    PageFrame(if (isNew) (if (p.isXray) "New V2Ray connection" else "New SSH connection") else saved.displayName, if (isNew) "" else "Edit", onBack = onClose, actions = {
        Action("Cancel", onClick = onClose)
        Action("Save", strong = true) { checked()?.let { saveConnection(it, actions, onClose) } }
    }) {
        if (problem.isNotEmpty()) Banner(problem, Status.Bad)
        if (p.isXray) XrayForm(p) { p = it } else SshForm(p, port, { port = it }, actions) { p = it }

        Caption("More")
        if (p.isSsh) {
            JumpHosts(p) { p = it }
            Forwards(p) { p = it }
        }
        Rows(
            *listOfNotNull<@Composable () -> Unit>(
                {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Field("Port of its proxy on this Mac", proxyPort, { proxyPort = it }, Modifier.weight(1f), hint = "Any free one")
                        if (p.isSsh) Field("Keepalive, in seconds", keepAlive, { keepAlive = it }, Modifier.weight(1f))
                    }
                },
                if (p.isSsh) ({ Toggle("Compression", "Can help on slow links", p.compression) { p = p.copy(compression = it) } }) else null,
            ).toTypedArray(),
        )
        OwnDnsPanel(ownDns)
    }
}

@Composable
private fun XrayForm(p: Profile, onChange: (Profile) -> Unit) {
    val node = remember(p.xrayLink) { if (p.xrayLink.isBlank()) null else runCatching { XrayLinks.parse(p.xrayLink.trim()) } }
    Panel {
        Field("Link", p.xrayLink, { onChange(p.copy(xrayLink = it)) }, Modifier.fillMaxWidth(), hint = "vless://, vmess://, trojan:// or ss://", lines = 5)
        node?.onSuccess { n ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Dot(Status.Good)
                Note(listOf(n.summary(), "${n.host}:${n.port}", if (n.sni.isNotBlank()) "SNI ${n.sni}" else "").filter { it.isNotEmpty() }.joinToString("  ·  "))
            }
        }?.onFailure { Note(it.message ?: "The link could not be read", Status.Bad) }
        Field("Name", p.name, { onChange(p.copy(name = it)) }, Modifier.fillMaxWidth(), hint = node?.getOrNull()?.name?.ifBlank { null } ?: "Optional")
    }
}

@Composable
private fun SshForm(p: Profile, port: String, onPort: (String) -> Unit, actions: Actions, onChange: (Profile) -> Unit) {
    val scope = rememberCoroutineScope()
    val key = remember(p.privateKey, p.passphrase) { if (p.privateKey.isBlank()) null else runCatching { KeyTools.inspect(p.privateKey, p.passphrase, KEY_COMMENT) } }
    Panel {
        Field("Name", p.name, { onChange(p.copy(name = it)) }, Modifier.fillMaxWidth(), hint = "Optional")
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Field("Server", p.host, { onChange(p.copy(host = it)) }, Modifier.weight(3f), hint = "Name or address")
            Field("Port", port, onPort, Modifier.weight(1f))
        }
        Field("Username", p.username, { onChange(p.copy(username = it)) }, Modifier.fillMaxWidth())
    }
    Caption("Sign in")
    Panel {
        Row { Choice(listOf(AuthType.PASSWORD to "Password", AuthType.KEY to "Private key"), p.authType) { onChange(p.copy(authType = it)) } }
        if (p.authType == AuthType.PASSWORD) {
            Field("Password", p.password, { onChange(p.copy(password = it)) }, Modifier.fillMaxWidth(), secret = true)
            return@Panel
        }
        Field("Private key", p.privateKey, { onChange(p.copy(privateKey = it, keyLabel = "")) }, Modifier.fillMaxWidth(), hint = "-----BEGIN OPENSSH PRIVATE KEY-----", lines = 5)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Action("Choose a file") {
                val file = pickFile("Choose a private key, such as ~/.ssh/id_ed25519") ?: return@Action
                val text = runCatching { if (file.length() > 1 shl 16) "" else file.readText() }.getOrDefault("")
                if (text.isBlank()) actions.say("The file could not be read") else onChange(p.copy(privateKey = text.trim() + "\n", keyLabel = file.name))
            }
            Action("Make a new one") {
                scope.launch {
                    runCatching { withContext(Dispatchers.IO) { KeyTools.generate(KEY_COMMENT) } }.onSuccess {
                        onChange(p.copy(privateKey = it.privateKey, passphrase = "", keyLabel = "Tunely ${it.type} key"))
                        actions.copy(it.publicLine, "Copied its public key. Add it to ~/.ssh/authorized_keys on the server")
                    }.onFailure { actions.say("No key was made: ${it.message}") }
                }
            }
            key?.getOrNull()?.publicLine?.let { line -> Action("Copy public key") { actions.copy(line) } }
        }
        when {
            key == null -> {}
            key.isFailure -> Note("This is not a private key that Tunely can read", Status.Bad)
            else -> key.getOrThrow().let { k ->
                Note(if (k.unlocked) "${k.type} key  ·  ${k.fingerprint.orEmpty()}" else "${k.type} key, locked: enter its passphrase", if (k.unlocked) Status.Good else Status.Warn)
            }
        }
        if (key?.getOrNull()?.encrypted == true || p.passphrase.isNotEmpty()) Field("Its passphrase", p.passphrase, { onChange(p.copy(passphrase = it)) }, Modifier.fillMaxWidth(), secret = true)
    }
}

/** Saved SSH servers to go through first, like ssh -J. */
@Composable
private fun JumpHosts(p: Profile, onChange: (Profile) -> Unit) {
    val hops = p.jumpIds.mapNotNull(Store::profile)
    val others = Store.profiles.filter { it.isSsh && it.id != p.id && it.id !in p.jumpIds }
    Panel {
        Setting("Jump hosts", if (hops.isEmpty()) "Connects straight to the server. Add saved SSH servers to go through first." else "Goes through each in order, with its own login") {
            MenuOf({ others.map { o -> MenuChoice(o.displayName, o.address) { onChange(p.copy(jumpIds = p.jumpIds + o.id)) } }.ifEmpty { listOf(MenuChoice("Save another SSH server first", enabled = false) {}) } }) { open ->
                Action("Add", icon = TnIcons.Plus, onClick = open)
            }
        }
        hops.forEachIndexed { i, h ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Tag("${i + 1}", accent)
                Column(Modifier.weight(1f)) {
                    Text(h.displayName)
                    Note(h.address)
                }
                IconAction(TnIcons.Close, "Remove") { onChange(p.copy(jumpIds = p.jumpIds - h.id)) }
            }
        }
    }
}

private val ForwardType.title: String
    get() = when (this) {
        ForwardType.LOCAL -> "This Mac to the server's side"
        ForwardType.REMOTE -> "The server to this Mac's side"
        ForwardType.DYNAMIC -> "SOCKS5 proxy on this Mac"
        ForwardType.REMOTE_SOCKS -> "SOCKS5 proxy on the server"
    }

private val ForwardType.about: String
    get() = when (this) {
        ForwardType.LOCAL -> "A port here reaches something the server sees (ssh -L)"
        ForwardType.REMOTE -> "A port on the server reaches something this Mac sees (ssh -R)"
        ForwardType.DYNAMIC -> "Programs here come out at the server (ssh -D)"
        ForwardType.REMOTE_SOCKS -> "Programs on the server come out at this Mac (ssh -R)"
    }

fun forwardTitle(f: Forward): String {
    val at = "${if (f.listensOnServer) "Server" else "This Mac"} ${f.bindHost}:${f.bindPort}"
    return if (f.hasTarget) "$at  →  ${f.targetHost}:${f.targetPort}" else "$at  (SOCKS5)"
}

@Composable
private fun Forwards(p: Profile, onChange: (Profile) -> Unit) {
    var editing by remember { mutableStateOf<Forward?>(null) }
    Panel {
        Setting("Port forwards", if (p.forwards.isEmpty()) "Open a port on this Mac or on the server" else "") {
            Action("Add", icon = TnIcons.Plus) { editing = Forward(type = ForwardType.LOCAL, bindHost = "127.0.0.1") }
        }
        p.forwards.forEach { f ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(forwardTitle(f))
                    Note(f.type.about)
                }
                Switch(f.enabled) { on -> onChange(p.copy(forwards = p.forwards.map { if (it.id == f.id) it.copy(enabled = on) else it })) }
                IconAction(TnIcons.Edit, "Edit") { editing = f }
                IconAction(TnIcons.Trash, "Remove") { onChange(p.copy(forwards = p.forwards.filterNot { it.id == f.id })) }
            }
        }
    }
    editing?.let { f ->
        ForwardSheet(f, { editing = null }) { done ->
            editing = null
            onChange(p.copy(forwards = if (p.forwards.any { it.id == done.id }) p.forwards.map { if (it.id == done.id) done else it } else p.forwards + done))
        }
    }
}

@Composable
private fun ForwardSheet(first: Forward, onClose: () -> Unit, onSave: (Forward) -> Unit) {
    var f by remember { mutableStateOf(first) }
    var bindPort by remember { mutableStateOf(first.bindPort.toString()) }
    var targetPort by remember { mutableStateOf(first.targetPort.toString()) }
    var problem by remember { mutableStateOf("") }
    fun pick(t: ForwardType) {
        val socks = t == ForwardType.DYNAMIC || t == ForwardType.REMOTE_SOCKS
        f = f.copy(type = t, bindHost = if (t == ForwardType.REMOTE) "0.0.0.0" else "127.0.0.1")
        if (socks && bindPort == "8080") bindPort = "1080" else if (!socks && bindPort == "1080") bindPort = "8080"
    }
    Sheet("Port forward", onClose, {
        Action("Cancel", onClick = onClose)
        Action("Done", strong = true) {
            val b = bindPort.trim().toIntOrNull()?.takeIf { it in 1..65535 }
            val t = targetPort.trim().toIntOrNull()?.takeIf { it in 1..65535 }
            problem = when {
                f.bindHost.isBlank() -> "Enter the address to listen on"
                b == null || f.hasTarget && t == null -> "Ports are numbers from 1 to 65535"
                f.hasTarget && f.targetHost.isBlank() -> "Enter where to send traffic"
                else -> ""
            }
            if (problem.isEmpty()) onSave(f.copy(bindHost = f.bindHost.trim(), bindPort = b!!, targetHost = f.targetHost.trim(), targetPort = t ?: f.targetPort))
        }
    }) {
        listOf(ForwardType.LOCAL, ForwardType.REMOTE, ForwardType.DYNAMIC, ForwardType.REMOTE_SOCKS).forEach { t -> Option(t.title, t.about, f.type == t) { pick(t) } }
        Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Field(if (f.listensOnServer) "Listen on the server at" else "Listen on this Mac at", f.bindHost, { f = f.copy(bindHost = it) }, Modifier.weight(2f))
            Field("Port", bindPort, { bindPort = it }, Modifier.weight(1f))
        }
        if (f.hasTarget) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Field(if (f.listensOnServer) "Send to, as this Mac sees it" else "Send to, as the server sees it", f.targetHost, { f = f.copy(targetHost = it) }, Modifier.weight(2f))
            Field("Port", targetPort, { targetPort = it }, Modifier.weight(1f))
        }
        val open = f.bindHost.trim() in listOf("0.0.0.0", "::", "*")
        when {
            open && f.type == ForwardType.REMOTE -> Note("It can be reached from outside the server only if sshd has GatewayPorts set to yes or clientspecified.", Status.Warn)
            open && f.type == ForwardType.REMOTE_SOCKS -> Note("This opens the proxy to the internet with no password. Use 127.0.0.1 unless a firewall protects the port.", Status.Warn)
            open -> Note("Other devices on your network can use this port, with no password.", Status.Warn)
        }
        if (problem.isNotEmpty()) Note(problem, Status.Bad)
    }
}
