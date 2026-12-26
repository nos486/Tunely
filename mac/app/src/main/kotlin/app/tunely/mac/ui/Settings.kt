package app.tunely.mac.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import app.tunely.data.ShareLinks
import app.tunely.data.Store
import app.tunely.mac.LoginItem
import app.tunely.mac.MacHost
import app.tunely.mac.Updates
import app.tunely.ui.TnIcons
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

@Composable
fun SettingsPage(host: MacHost, actions: Actions, updates: Updates?, login: LoginItem?) {
    val vault by Store.vault.collectAsState()
    val theme by Store.theme.collectAsState()
    val whole by host.wholeMac.collectAsState()
    var atLogin by remember { mutableStateOf(login?.on == true) }
    PageFrame("Settings") {
        Rows(
            { Lead(TnIcons.Globe, "DNS server", dnsSummary(vault.dns)) { actions.open(Over.Dns) } },
            { Lead(TnIcons.Logs, "Logs", "What each connection did, and why it failed") { actions.open(Over.Log) } },
        )
        Caption("General")
        Rows(
            *listOfNotNull<@Composable () -> Unit>(
                { Setting("Appearance") { Choice(listOf(0 to "Like the Mac", 1 to "Light", 2 to "Dark"), theme) { Store.setTheme(it) } } },
                if (login?.supported == true) ({
                    Toggle("Open at login", "Tunely opens in the menu bar with the Mac, and connects what ran before. macOS asks for your password once for the VPN.", atLogin) { on ->
                        actions.save {
                            login.on = on
                            atLogin = on
                        }
                    }
                }) else null,
            ).toTypedArray(),
        )
        Caption("Connecting this Mac")
        Rows(
            {
                Setting(
                    "What it covers",
                    if (whole) "All traffic of this Mac. macOS asks for an administrator's password the first time after Tunely opens."
                    else "Only programs that follow the Mac's proxy settings, such as Safari and Chrome. It needs no password.",
                ) {
                    Choice(listOf(true to "Every program", false to "Browsers"), whole) { if (vault.running.isEmpty()) host.setWholeMac(it) else actions.say("Stop the connections first") }
                }
            },
            { Toggle("Local network goes direct", "Printers, routers and other devices near you", vault.bypassLan) { on -> actions.save { Store.setBypassLan(on) } } },
            { Toggle("IPv6", "Off, Tunely uses IPv4 only", vault.ipv6) { on -> actions.save { Store.setIpv6(on) } } },
        )
        Caption("Your connections")
        Rows({
            Setting("Move or back up", "One link for each connection, with its passwords and keys, for Tunely on any device. Keyhan's licence stays out.") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Action("Import") { importFile(actions) }
                    Action("Export", enabled = vault.profiles.any { !it.isKeyhan }) { exportAll(actions) }
                }
            }
        })
        if (updates != null) {
            Caption("Updates")
            UpdatePanel(updates)
        }
    }
}

private fun exportAll(actions: Actions) {
    val file = pickFile("Export connections", save = "tunely-connections.txt") ?: return
    actions.say(
        try {
            // Nobody else on this Mac may read it: it has the passwords.
            Files.deleteIfExists(file.toPath())
            Files.createFile(file.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            file.writeText(ShareLinks.encodeAll(Store.profiles) + "\n")
            "Exported. Keep the file private: it has passwords and keys"
        } catch (e: Exception) {
            "Not exported: ${e.message}"
        },
    )
}
