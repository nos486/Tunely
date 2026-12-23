package app.tunely.mac.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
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
import app.tunely.data.KeyhanLogin
import app.tunely.data.Kind
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.keyhan.KeyhanException
import app.tunely.keyhan.UsfReader
import app.tunely.vpn.Socks5Client
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.FileDialog
import java.awt.Frame

/** Larger than any licence file. */
private const val MAX_FILE = 1 shl 20

/**
 * Lets the user pick a licence file, for [saved] or for a new connection. The choices that are this
 * Mac's and not the file's stay. Null if none was picked, or it could not be read.
 */
suspend fun chooseLicence(saved: Profile?, actions: Actions): Profile? {
    // Shows macOS's own dialog and waits for it, while the window goes on.
    val dialog = FileDialog(null as Frame?, "Choose your Keyhan licence file", FileDialog.LOAD)
    dialog.isVisible = true
    val file = dialog.files.firstOrNull() ?: return null
    return try {
        val read = withContext(Dispatchers.IO) {
            if (file.length() > MAX_FILE) throw KeyhanException("This is not a Keyhan licence file")
            UsfReader().read(file.name, file.readBytes())
        }
        val old = saved?.keyhan
        val login = if (old == null) read.login
        else read.login.copy(machineId = old.machineId, dnsServers = old.dnsServers, clientVersion = old.clientVersion, localIp = old.localIp)
        (saved ?: Profile(kind = Kind.KEYHAN)).copy(keyhan = login, password = read.password)
    } catch (e: Exception) {
        actions.say(if (e is KeyhanException) e.message.orEmpty() else "The file could not be read")
        null
    }
}

/** The licence, its password, and what the server is told about this Mac. */
@Composable
fun KeyhanEditor(saved: Profile, actions: Actions, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var p by remember { mutableStateOf(saved) }
    val login = p.keyhan ?: KeyhanLogin()
    var dns by remember { mutableStateOf(login.dnsServers.joinToString(", ")) }
    var clientPort by remember(login.params) { mutableStateOf(login.clientPort.toString()) }
    var user by remember(login.params) { mutableStateOf(login.userId.toString()) }
    var device by remember { mutableStateOf("%016x".format(login.machineId)) }
    var version by remember { mutableStateOf(login.clientVersion) }
    var address by remember { mutableStateOf(login.localIp) }
    var more by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf("") }

    fun isIpv4(s: String) = Socks5Client.isIpLiteral(s) && ':' !in s

    /** The connection as typed, or null with [problem] set. */
    fun checked(): Profile? {
        val servers = dns.split(',', ' ').map { it.trim() }.filter { it.isNotEmpty() }
        val port = clientPort.trim().toIntOrNull()?.takeIf { it in 1..65535 }
        val id = device.trim().removePrefix("0x").takeIf { it.length in 1..16 }?.let { runCatching { java.lang.Long.parseUnsignedLong(it, 16) }.getOrNull() }
        val account = user.trim().toLongOrNull()?.takeIf { it >= 0 }
        val parts = version.trim().split('.')
        problem = when {
            login.params.isEmpty() -> "Choose your licence file"
            p.password.isEmpty() -> "Enter the licence password"
            servers.any { !isIpv4(it) } -> "DNS servers are IPv4 addresses, separated by commas"
            port == null -> "The client port is a number from 1 to 65535"
            id == null -> "The device ID is up to 16 hex digits"
            account == null -> "The user ID is a number"
            parts.size != 4 || parts.any { (it.toIntOrNull() ?: -1) < 0 } -> "The client version is four numbers, like ${KeyhanLogin.DEFAULT_VERSION}"
            address.isNotBlank() && !isIpv4(address.trim()) -> "The address in the tunnel is an IPv4 address"
            else -> ""
        }
        if (problem.isNotEmpty()) return null
        return p.copy(
            name = p.name.trim(),
            keyhan = login.copy(dnsServers = servers, clientPort = port!!, machineId = id!!, userId = account!!, clientVersion = version.trim(), localIp = address.trim()),
        )
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Heading("Keyhan connection")
        Panel {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(login.fileName.ifBlank { "Licence" }, fontWeight = FontWeight.Medium)
                    Note(if (login.servers.size == 1) "1 server" else "${login.servers.size} servers")
                }
                Action("Another file") { scope.launch { chooseLicence(p, actions)?.let { p = it } } }
            }
            Field("Licence password", p.password, { p = p.copy(password = it) }, secret = true)
            Field("Name", p.name, { p = p.copy(name = it) }, hint = "Keyhan VPN")
        }
        Panel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Advanced", fontWeight = FontWeight.Medium)
                    Note("What the licence file and the server set by themselves")
                }
                Action(if (more) "Hide" else "Show") { more = !more }
            }
            if (more) {
                Field("Device ID", device, { device = it })
                Note("Tells the server one device from another. To use one that is registered already, such as your phone's, copy it from Tunely there.")
                Field("DNS servers", dns, { dns = it }, hint = "From the server")
                Field("Address in the tunnel", address, { address = it }, hint = "From the server")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Field("User ID", user, { user = it }, Modifier.weight(1f))
                    Field("Client port", clientPort, { clientPort = it }, Modifier.weight(1f))
                    Field("Client version", version, { version = it }, Modifier.weight(1f))
                }
            }
        }
        if (problem.isNotEmpty()) Note(problem, MaterialTheme.colorScheme.error)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Action("Save", strong = true) {
                val done = checked() ?: return@Action
                actions.save {
                    Store.setKeyhanOn(true)
                    Store.upsert(done)
                    // Running already: with the new settings from now on.
                    if (Store.chain.any { it.id == done.id }) actions.tunnels.start(done, system = false)
                    onClose()
                }
            }
            Action("Cancel", onClick = onClose)
        }
    }
}
