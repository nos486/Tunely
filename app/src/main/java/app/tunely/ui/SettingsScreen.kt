@file:OptIn(ExperimentalMaterial3Api::class)

package app.tunely.ui

import android.Manifest
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.tunely.BuildConfig
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.ui.draw.rotate
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import app.tunely.geo.IranRules
import app.tunely.vpn.VpnBridge
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.tunely.data.DnsRoute
import app.tunely.data.DnsSettings
import app.tunely.data.ShareLinks
import app.tunely.data.Store
import app.tunely.keyhan.KeyhanSupport
import app.tunely.service.TunnelService
import app.tunely.update.UpdateController
import app.tunely.update.UpdateState
import app.tunely.update.Updater

private const val SERVER_HELP = """# /etc/ssh/sshd_config on the server
GatewayPorts clientspecified
AllowTcpForwarding yes
ClientAliveInterval 30
ClientAliveCountMax 3

# then
sudo systemctl restart ssh
sudo ufw allow 8080/tcp   # if the port must be public"""

@Composable
fun SettingsScreen(onBack: () -> Unit, onDns: () -> Unit, onKeyhan: () -> Unit) {
    val ctx = LocalContext.current
    val theme by Store.theme.collectAsState()
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        tick++
        onPauseOrDispose { }
    }
    val notifOk = remember(tick) { SystemChecks.notificationsAllowed(ctx) }
    val batteryOk = remember(tick) { SystemChecks.ignoringBattery(ctx) }
    var helpOpen by remember { mutableStateOf(false) }
    var advancedOpen by remember { mutableStateOf(false) }

    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) {
            val ok = runCatching {
                val text = ShareLinks.encodeAll(Store.profiles) + "\n"
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
            }.isSuccess
            Toast.makeText(ctx, if (ok) "${Store.profiles.count { !it.isKeyhan }} connection(s) exported" else "Export failed", Toast.LENGTH_SHORT).show()
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val msg = runCatching {
                val text = ctx.contentResolver.openInputStream(uri)?.use { String(it.readBytes()) }.orEmpty()
                val (added, bad) = Store.importText(text)
                "Imported $added connection(s)" + if (bad > 0) ", skipped $bad line(s) that weren't links" else ""
            }.getOrElse { "That file isn't a Tunely export" }
            Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { BackTopBar("Settings", onBack) },
    ) { pad ->
        Column(
            Modifier.padding(pad).verticalScroll(rememberScrollState()).padding(horizontal = Ds.screen),
            verticalArrangement = Arrangement.spacedBy(Ds.gapL),
        ) {
            val dns by Store.vault.collectAsState()
            Panel(onClick = onDns, spacing = 1.dp) {
                ListRow(
                    "DNS server",
                    dnsSummary(dns.dns),
                    leading = { Icon(TnIcons.Globe, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp)) },
                    trailing = { Icon(TnIcons.ChevronDown, null, modifier = Modifier.size(18.dp).rotate(-90f), tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                )
            }

            SectionCard("Network") {
                SwitchRow(
                    "Use IPv6",
                    if (dns.ipv6) "On: servers and apps may use IPv6."
                    else "Off: servers are reached over IPv4 only, the DNS server gives no IPv6 addresses, " +
                        "and IPv6 traffic in the VPN is refused at once so apps use IPv4. Reconnect to apply.",
                    dns.ipv6,
                ) { Store.setIpv6(it) }
            }

            IranSection(bypass = dns.bypassIran, lan = dns.bypassLan)

            if (KeyhanSupport.built) KeyhanSection(dns.keyhanOn, onKeyhan)

            SectionCard("Keep running") {
                CheckRow(
                    ok = notifOk, title = "Notifications",
                    subtitle = if (notifOk) "Allowed" else "Needed for the always-on service",
                    button = if (notifOk) null else "Allow",
                ) {
                    if (Build.VERSION.SDK_INT >= 33) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
                CheckRow(
                    ok = batteryOk, title = "Battery optimization off",
                    subtitle = if (batteryOk) "Android won't pause the tunnel" else "Android may pause the tunnel in the background",
                    button = if (batteryOk) null else "Fix",
                ) { SystemChecks.requestIgnoreBattery(ctx) }
                CheckRow(
                    ok = null, title = "Autostart (${Build.MANUFACTURER})",
                    subtitle = "Some phones block apps from starting after a reboot. Allow Tunely there.",
                    button = "Open",
                ) { SystemChecks.openAutostart(ctx) }
                GhostButton(onClick = { SystemChecks.openHelpSite(ctx) }) { Text("Phone-specific tips (dontkillmyapp.com)") }
            }

            SectionCard("Theme") {
                Segmented(listOf("System", "Light", "Dark"), theme, { Store.setTheme(it) })
            }

            if (Updater.supported) UpdateSection()

            SectionCard("About") {
                Text("Tunely", fontWeight = FontWeight.Medium)
                Text("${BuildConfig.VERSION_NAME} · ${BuildConfig.BUILD_TYPE}", fontFamily = Mono, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            AdvancedSection(
                summary = "Export and import connections, server setup help",
                expanded = advancedOpen,
                onExpandedChange = { advancedOpen = it },
            ) {
                ActionRow(
                    "Export all connections",
                    "One tunely:// link per line, for every kind of connection. Includes passwords, keys and links: keep the file private.",
                    "Export",
                ) {
                    exportLauncher.launch("tunely-connections.txt")
                }
                ActionRow("Import connections", "A Tunely export, a file of V2Ray links, or an .ovpn file", "Import") {
                    importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                }
                ActionRow("Server setup help", "GatewayPorts, keepalive, firewall", if (helpOpen) "Hide" else "Show") { helpOpen = !helpOpen }
                if (helpOpen) {
                    Text(
                        "Remote forwards listen only on the server's localhost unless GatewayPorts allows more. " +
                            "ClientAlive settings free the port quickly when the phone changes network.",
                        fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SelectionContainer { Text(SERVER_HELP, fontFamily = Mono, fontSize = 11.sp) }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** Keyhan is for the few who have a company licence, so it is off, and out of sight, until turned on here. */
@Composable
private fun KeyhanSection(on: Boolean, onOpen: () -> Unit) {
    val ctx = LocalContext.current
    SectionCard("Keyhan VPN") {
        SwitchRow(
            "Use Keyhan",
            if (on) "Turning it off disconnects Keyhan and gives its apps back to the VPN. Your licence stays saved."
            else "Only for people with a Keyhan licence file (.usf) from their company. Everything else works without it.",
            on,
        ) {
            // The id first: once off, nothing else leads to it.
            val id = Store.keyhan?.id
            Store.setKeyhanOn(it)
            if (!it && id != null && TunnelService.running) TunnelService.send(ctx, TunnelService.ACTION_STOP, id)
        }
        if (on) ActionRow("Licence and connection", "Choose the file, enter its password, connect", "Open", onOpen)
    }
}

/** "Iran without VPN": the switch, the lists' size and age, and an update button. */
@Composable
private fun IranSection(bypass: Boolean, lan: Boolean) {
    val geo by IranRules.status.collectAsState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { IranRules.ensureLoaded() } }
    SectionCard("Direct, outside the VPN") {
        SwitchRow(
            "Local network goes direct",
            "While the VPN is on, 10.x, 172.16–31.x, 192.168.x, link-local and multicast addresses stay off it: " +
                "printers, routers and other devices at home are reached directly and never through the chain. " +
                "Wireless display, casting and sending files over Wi-Fi stay off it too. " +
                "For that, an app that asks Android for the Wi-Fi or mobile network itself can go around the VPN.",
            lan,
        ) {
            Store.setBypassLan(it)
            VpnBridge.reloadDns()
        }
        SwitchRow(
            "Iran goes direct",
            "While the VPN is on, Iranian sites and addresses (GeoIP and GeoSite lists) skip the chain and use the phone's own internet.",
            bypass,
        ) {
            Store.setBypassIran(it)
            VpnBridge.reloadDns()
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("${geo.ipRanges} IP ranges · ${geo.domains} domains", fontSize = Ds.textBody)
                Text(
                    if (geo.updatedAt == 0L) "Copy that came with the app"
                    else "Updated " + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(geo.updatedAt)),
                    fontSize = Ds.textMeta,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            GhostButton(
                onClick = { scope.launch(Dispatchers.IO) { runCatching { IranRules.update() } } },
                enabled = !geo.updating,
            ) { Text(if (geo.updating) "Updating…" else "Update") }
        }
        geo.error?.let { Text("Update failed: $it", fontSize = Ds.textMeta, color = StatusColors.Bad) }
        Text(
            "Lists on GitHub: bootmortis/iran-hosted-domains (domains) and Loyalsoldier/geoip (addresses). Updated weekly by themselves, through the running chain if there is one.",
            fontSize = Ds.textMeta,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun dnsSummary(d: DnsSettings): String {
    val way = when (d.route) {
        DnsRoute.REMOTE -> return "Names are resolved at the far end of the chain"
        DnsRoute.TUNNEL -> "through the whole chain"
        DnsRoute.FIRST_HOP -> "through the first connection"
        DnsRoute.DIRECT -> "direct, outside the VPN"
    }
    val first = d.servers.firstOrNull().orEmpty()
    val more = if (d.servers.size > 1) " +${d.servers.size - 1}" else ""
    return "$first$more, $way"
}

@Composable
private fun UpdateSection() {
    val ctx = LocalContext.current
    val state by UpdateController.state.collectAsState()
    LaunchedEffect(Unit) { UpdateController.checkIfIdle() }

    fun label(r: Updater.Remote) = r.versionName.ifBlank { "build ${r.versionCode}" }

    SectionCard("Updates") {
        when (val s = state) {
            UpdateState.Idle -> ActionRow("Check for updates", "Latest test build on GitHub", "Check") { UpdateController.check() }
            UpdateState.Checking -> {
                Text("Checking GitHub…", fontWeight = FontWeight.Medium, fontSize = 13.5.sp)
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            is UpdateState.UpToDate -> ActionRow("You're up to date", "Newest on GitHub: ${label(s.remote)}", "Check again") { UpdateController.check() }
            is UpdateState.Available -> ActionRow("Update available", label(s.remote), "Update") { UpdateController.download(ctx, s.remote) }
            is UpdateState.Downloading -> {
                Text("Downloading ${label(s.remote)}", fontWeight = FontWeight.Medium, fontSize = 13.5.sp)
                if (s.progress < 0f) LinearProgressIndicator(Modifier.fillMaxWidth())
                else LinearProgressIndicator(progress = { s.progress }, modifier = Modifier.fillMaxWidth())
            }
            is UpdateState.Ready -> ActionRow(
                "Ready to install", "${label(s.remote)}. Your servers and settings are kept.", "Install",
            ) { UpdateController.install(ctx) }
            is UpdateState.Failed -> ActionRow(
                "Update failed", s.message, "Retry",
            ) { if (s.remote != null) UpdateController.download(ctx, s.remote) else UpdateController.check() }
        }
        if (!Updater.canInstall(ctx)) {
            Text(
                "The first time, Android asks you to let Tunely install apps. Turn it on, come back, and tap Install.",
                fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun CheckRow(ok: Boolean?, title: String, subtitle: String, button: String?, onClick: () -> Unit) {
    ListRow(
        title, subtitle,
        leading = { StatusDot(when (ok) { true -> StatusColors.Good; false -> StatusColors.Warn; null -> StatusColors.Off }) },
        trailing = if (button != null) { { GhostButton(onClick = onClick) { Text(button) } } } else null,
    )
}

@Composable
private fun ActionRow(title: String, subtitle: String, button: String, onClick: () -> Unit) {
    ListRow(title, subtitle, trailing = { GhostButton(onClick = onClick) { Text(button) } })
}
