package app.tunely.mac.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import app.tunely.anyconnect.AnyConnectServer
import app.tunely.data.Kind
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.openvpn.OvpnConfig
import app.tunely.service.VpnTestResult
import app.tunely.service.testVpn
import app.tunely.tunnel.VpnConfigException
import app.tunely.tunnel.at
import app.tunely.wireguard.WgConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Larger than any .ovpn file, a certificate it names, or a WireGuard file. */
private const val MAX_FILE = 1L shl 20

/** Whether the protocol has ports of its own that nobody changes. */
private val Kind.fixedPorts: Boolean get() = this == Kind.L2TP || this == Kind.IKEV2

/** "E3:0E:4C:…", the way other programs show a fingerprint. */
private fun readable(fingerprint: String): String = fingerprint.uppercase().chunked(2).joinToString(":")

/** The connection of an OpenVPN or WireGuard file, or a WireGuard link, not saved yet. Null if [text] is something else. */
fun vpnFile(text: String, fileName: String): Profile? = try {
    when {
        WgConfig.looksLikeLink(text) || WgConfig.looksLikeConfig(text) -> Profile(kind = Kind.WIREGUARD).withWireGuard(text, fileName)
        OvpnConfig.looksLikeConfig(text) -> Profile(kind = Kind.OPENVPN).withOpenVpn(text, fileName)
        else -> null
    }
} catch (_: VpnConfigException) {
    null
}

/** With the WireGuard file or link in [text], and its name unless there is one. Throws [VpnConfigException]. */
private fun Profile.withWireGuard(text: String, fileName: String): Profile {
    val (file, found) = when {
        WgConfig.looksLikeLink(text) -> WgConfig.fromLink(text)
        WgConfig.looksLikeConfig(text) -> text to fileName.removeSuffix(".conf")
        else -> throw VpnConfigException("This is not a WireGuard file or link")
    }
    WgConfig.parse(file)
    return copy(vpnConfig = file, name = name.ifBlank { found.take(60) })
}

/** With the .ovpn file [text], and what it says about the name and login unless there are some. */
private fun Profile.withOpenVpn(text: String, fileName: String): Profile {
    val c = runCatching { OvpnConfig.parse(text) }.getOrNull()
    return copy(
        vpnConfig = text,
        name = name.ifBlank { fileName.removeSuffix(".ovpn").removeSuffix(".conf").take(60) },
        username = username.ifBlank { c?.username.orEmpty() },
        password = password.ifBlank { c?.password.orEmpty() },
    )
}

private fun read(f: File): Pair<String, ByteArray> {
    if (f.length() > MAX_FILE) throw VpnConfigException("${f.name} is too large")
    return f.name to f.readBytes()
}

/** The form for a connection over one of the VPN protocols: a file, or a server with a sign-in. */
@Composable
fun VpnEditor(saved: Profile, actions: Actions, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var p by remember(saved.id) { mutableStateOf(saved) }
    val kind = saved.kind
    val isNew = Store.profile(saved.id) == null
    var address by remember(saved.id) {
        mutableStateOf(if (saved.host.isEmpty()) "" else AnyConnectServer(saved.host, if (kind.fixedPorts) 443 else saved.port, saved.serverPath.ifEmpty { "/" }).toString())
    }
    var proxyPort by remember(saved.id) { mutableStateOf(if (saved.proxyPort > 0) saved.proxyPort.toString() else "") }
    val ownDns = remember(saved.id) { OwnDns(saved) }
    var problem by remember(saved.id) { mutableStateOf("") }
    var testing by remember(saved.id) { mutableStateOf(false) }
    var result by remember(saved.id) { mutableStateOf<VpnTestResult?>(null) }

    /** The connection as typed, or null with [problem] set. */
    fun checked(): Profile? {
        problem = ""
        val own = if (proxyPort.isBlank()) 0 else proxyPort.trim().toIntOrNull()?.takeIf { it in 1024..65535 }
        if (own == null) problem = "The proxy port is a number from 1024 to 65535"
        val dns = ownDns.checked { problem = it }
        val done = try {
            when (kind) {
                Kind.WIREGUARD -> {
                    if (p.vpnConfig.isBlank()) throw VpnConfigException("Choose or paste a WireGuard file")
                    val c = WgConfig.parse(p.vpnConfig)
                    p.copy(name = p.name.trim().ifBlank { c.host }.take(60), host = c.host, port = c.port)
                }
                Kind.OPENVPN -> p.checkedOpenVpn()
                else -> p.checkedServer(AnyConnectServer.parse(address))
            }
        } catch (e: VpnConfigException) {
            problem = e.message.orEmpty()
            null
        }
        return if (problem.isEmpty() && done != null) done.copy(proxyPort = own!!, dns = dns) else null
    }

    fun test() {
        val draft = checked() ?: return
        testing = true
        scope.launch {
            result = withContext(Dispatchers.IO) { testVpn(draft) }
            testing = false
        }
    }

    PageFrame(if (isNew) "New ${kindName(p)} connection" else saved.displayName, if (isNew) "" else "Edit", onBack = onClose, actions = {
        Action(if (testing) "Testing…" else "Test", enabled = !testing) { test() }
        Action("Cancel", onClick = onClose)
        Action("Save", strong = true) { checked()?.let { saveConnection(it, actions, onClose) } }
    }) {
        if (problem.isNotEmpty()) Banner(problem, Status.Bad)
        when (kind) {
            Kind.WIREGUARD -> WireGuardForm(p, { problem = it }) { p = it }
            Kind.OPENVPN -> OpenVpnForm(p, { problem = it }) { p = it }
            else -> ServerForm(p, address, { address = it }) { p = it }
        }
        Caption("More")
        Panel {
            Field("Name", p.name, { p = p.copy(name = it) }, Modifier.fillMaxWidth(), hint = "Optional")
            Field("Port of its proxy on this Mac", proxyPort, { proxyPort = it }, Modifier.fillMaxWidth(), hint = "Any free one")
        }
        OwnDnsPanel(ownDns)
    }

    result?.let { r ->
        val stranger = r.untrusted
        if (stranger == null) Sheet("Test", { result = null }, { Action("OK", strong = true) { result = null } }) { SelectionContainer { Text(r.text) } }
        else Sheet("Trust this server?", { result = null }, {
            Action("Trust it", color = Status.Bad) {
                result = null
                // For the address as it is now, so that saving doesn't take it for another server's.
                checked()?.let { p = it.copy(name = p.name, serverPin = stranger.fingerprint) }
                test()
            }
            Action("Cancel", strong = true) { result = null }
        }) {
            Text(
                "Its certificate could not be verified: ${stranger.reason}. That is normal for a server that made its own, " +
                    "but it could also be someone else who wants your password. If you can, compare this with what your provider says:",
            )
            SelectionContainer { Note("SHA-256 ${readable(stranger.fingerprint)}") }
        }
    }
}

private fun Profile.checkedOpenVpn(): Profile {
    if (vpnConfig.isBlank()) throw VpnConfigException("Choose an .ovpn file")
    val c = OvpnConfig.parse(vpnConfig)
    if (c.needsLogin && (username.isBlank() || password.isEmpty())) throw VpnConfigException("This server needs a username and password")
    // A PKCS#12 file may have none, which shows only when it is opened.
    if (c.keyLocked && c.pkcs12.isEmpty() && passphrase.isEmpty()) throw VpnConfigException("The private key in this file needs its password")
    return copy(name = name.trim().ifBlank { c.host }.take(60), username = username.trim()).at(c)
}

private fun Profile.checkedServer(server: AnyConnectServer): Profile {
    if (kind != Kind.ANYCONNECT && server.path != "/") throw VpnConfigException("The server's address is only a name or an IP address")
    if (kind.fixedPorts && server.port != 443) throw VpnConfigException("${kindName(this)} always uses the same ports, so leave the port out")
    if (username.isBlank() && (kind != Kind.IKEV2 || psk.isEmpty())) throw VpnConfigException("Enter your username")
    val moved = server.host != host || !kind.fixedPorts && server.port != port
    return copy(
        name = name.trim().ifBlank { server.host }.take(60),
        host = server.host,
        port = if (kind == Kind.L2TP) 1701 else if (kind == Kind.IKEV2) 500 else server.port,
        serverPath = server.path.takeIf { it != "/" }.orEmpty(),
        // A certificate was accepted for one server only.
        serverPin = if (moved) "" else serverPin,
        username = username.trim(),
        group = group.trim(),
        serverId = serverId.trim(),
    )
}

/** Runs [act], and tells in words what was wrong with a file. */
private fun trying(onProblem: (String) -> Unit, act: () -> Unit) = try {
    onProblem("")
    act()
} catch (e: Exception) {
    onProblem((e as? VpnConfigException)?.message ?: "The file could not be read")
}

@Composable
private fun WireGuardForm(p: Profile, onProblem: (String) -> Unit, onChange: (Profile) -> Unit) {
    val config = remember(p.vpnConfig) { runCatching { WgConfig.parse(p.vpnConfig) }.getOrNull() }
    Panel {
        Setting(
            if (config == null) "WireGuard file" else "${config.host}:${config.port}",
            if (config == null) "The .conf file from your provider, for WireGuard or AmneziaWG, or a wireguard:// link"
            else (if (config.disguise.active) "AmneziaWG" else "WireGuard") + "  ·  ${config.address}",
        ) {
            Action("Paste") { trying(onProblem) { onChange(p.withWireGuard(clipboard(), "")) } }
            Action(if (config == null) "Choose a file" else "Replace", strong = config == null) {
                pickFile("Choose a WireGuard file")?.let { f -> trying(onProblem) { read(f).let { (name, bytes) -> onChange(p.withWireGuard(bytes.decodeToString(), name)) } } }
            }
        }
    }
}

@Composable
private fun OpenVpnForm(p: Profile, onProblem: (String) -> Unit, onChange: (Profile) -> Unit) {
    val parsed = remember(p.vpnConfig) { if (p.vpnConfig.isBlank()) null else runCatching { OvpnConfig.parse(p.vpnConfig) } }
    val config = parsed?.getOrNull()
    val missing = remember(p.vpnConfig) { OvpnConfig.missingFiles(p.vpnConfig).map(OvpnConfig::baseName).distinct() }

    fun choose() {
        val chosen = pickFiles("Choose the .ovpn file, and the files that came with it")
        if (chosen.isEmpty()) return
        trying(onProblem) {
            val files = chosen.associate(::read)
            val main = files.entries.firstOrNull { OvpnConfig.looksLikeConfig(it.value.decodeToString()) }
            val base = main?.value?.decodeToString() ?: p.vpnConfig.takeIf { missing.isNotEmpty() } ?: throw VpnConfigException("This is not an .ovpn file")
            onChange(p.withOpenVpn(OvpnConfig.inline(base, files), main?.key.orEmpty()))
        }
    }
    Panel {
        Setting(
            if (config == null) "OpenVPN file" else "${config.host}:${config.port}",
            if (config == null) "The .ovpn file from your provider. If it came with other files, such as ca.crt, choose them all together"
            else config.remotes.map { if (it.tcp) "TCP" else "UDP" }.distinct().joinToString(" and ") + if (config.remotes.size > 1) "  ·  ${config.remotes.size} servers, tried in turn" else "",
        ) {
            Action("Paste") {
                trying(onProblem) {
                    val text = clipboard()
                    if (!OvpnConfig.looksLikeConfig(text)) throw VpnConfigException("There is no .ovpn file on the clipboard")
                    onChange(p.withOpenVpn(text, ""))
                }
            }
            Action(if (parsed == null) "Choose a file" else "Replace", strong = parsed == null, onClick = ::choose)
        }
        if (missing.isNotEmpty()) Setting("This file needs ${missing.joinToString(", ")} too", color = Status.Warn) { Action("Add", onClick = ::choose) }
        else parsed?.onFailure { Note(it.message ?: "The file could not be read", Status.Bad) }
    }
    if (config == null || !config.needsLogin && !config.keyLocked) return
    Caption("Sign in")
    Panel {
        if (config.needsLogin) {
            Field("Username", p.username, { onChange(p.copy(username = it)) }, Modifier.fillMaxWidth())
            Field("Password", p.password, { onChange(p.copy(password = it)) }, Modifier.fillMaxWidth(), secret = true)
        }
        if (config.keyLocked) Field("Password of the private key", p.passphrase, { onChange(p.copy(passphrase = it)) }, Modifier.fillMaxWidth(), secret = true)
    }
}

@Composable
private fun ServerForm(p: Profile, address: String, onAddress: (String) -> Unit, onChange: (Profile) -> Unit) {
    Panel {
        Field("Server", address, onAddress, Modifier.fillMaxWidth(), hint = "vpn.example.com")
        Note(
            when (p.kind) {
                Kind.ANYCONNECT -> "As your provider gave it, with a port or a secret if it has one: vpn.example.com:4443 or https://vpn.example.com/?secret"
                Kind.SSTP -> "With a port if it isn't 443: vpn.example.com:4443"
                else -> "A name or an IP address. ${kindName(p)} uses UDP, so it can't go through an SSH connection"
            },
        )
        if (p.serverPin.isNotEmpty()) Setting("You accepted this server's certificate", readable(p.serverPin)) { Action("Forget") { onChange(p.copy(serverPin = "")) } }
    }
    Caption("Sign in")
    Panel {
        Field("Username", p.username, { onChange(p.copy(username = it)) }, Modifier.fillMaxWidth())
        Field("Password", p.password, { onChange(p.copy(password = it)) }, Modifier.fillMaxWidth(), secret = true)
        when (p.kind) {
            Kind.L2TP -> {
                Field("Pre-shared key", p.psk, { onChange(p.copy(psk = it)) }, Modifier.fillMaxWidth(), secret = true)
                if (p.psk.isEmpty()) Note("Also called the IPsec secret. Leave it empty only if your server has none: then nothing on this connection is encrypted.")
            }
            Kind.IKEV2 -> {
                Field("Pre-shared key", p.psk, { onChange(p.copy(psk = it)) }, Modifier.fillMaxWidth(), hint = "Optional", secret = true)
                Note("Only for a server that uses a key instead of the password. The username is then the name the server knows this Mac by, and may be empty.")
                Field("Server ID", p.serverId, { onChange(p.copy(serverId = it)) }, Modifier.fillMaxWidth(), hint = "Optional")
                Note("Also called the remote ID. Fill it in if your provider gave you one that differs from the address.")
            }
            Kind.ANYCONNECT -> {
                Field("Group", p.group, { onChange(p.copy(group = it)) }, Modifier.fillMaxWidth(), hint = "Optional")
                Note("If the server also wants a one-time code, Tunely asks for it when connecting. With no password saved, it asks for that too.")
            }
            else -> {}
        }
    }
}
