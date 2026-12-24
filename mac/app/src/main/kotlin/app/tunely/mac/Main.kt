package app.tunely.mac

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Notification
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberTrayState
import androidx.compose.ui.window.rememberWindowState
import app.tunely.Host
import app.tunely.data.LogBus
import app.tunely.data.Store
import app.tunely.mac.ui.App
import app.tunely.mac.ui.TunnelIcon
import app.tunely.service.Phase
import app.tunely.service.TunnelHub
import app.tunely.ssh.JschSetup
import java.awt.Desktop
import java.awt.Dimension
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import javax.swing.JOptionPane
import kotlin.system.exitProcess

/** From the build (mac/app/build.gradle.kts): 0.11.0 for a release, test-31 for others. */
private val version = System.getProperty("tunely.version").orEmpty()

/** Held until the program ends. */
private var only: FileLock? = null

fun main() {
    val files = File(System.getProperty("user.home"), "Library/Application Support/Tunely").apply { mkdirs() }
    // Two at once would overwrite each other's saved connections.
    only = RandomAccessFile(File(files, "lock"), "rw").channel.tryLock() ?: run {
        JOptionPane.showMessageDialog(null, "Quit the other one from its icon in the menu bar, then open this one again.", "Tunely is already open", JOptionPane.INFORMATION_MESSAGE)
        exitProcess(0)
    }

    JschSetup.init()
    val key = KeychainKey(File(files, "vault.bin"))
    val host = MacHost(files, File(System.getProperty("compose.application.resources.dir").orEmpty(), "xray"), { key.bytes })
    Host.current = host
    host.recover()
    val problem = runCatching { key.bytes }.exceptionOrNull()?.message
    if (problem != null) LogBus.e(null, problem)
    Store.init()
    app.tunely.geo.GeoRules.init()

    val tunnels = Tunnels(host)
    // Also when macOS shuts down or logs out.
    Runtime.getRuntime().addShutdownHook(Thread {
        tunnels.close()
        host.close()
    })
    if (Store.vault.value.running.isNotEmpty()) tunnels.resume()

    application(exitProcessOnExit = true) {
        var open by remember { mutableStateOf(true) }
        val vault by Store.vault.collectAsState()
        val status by TunnelHub.status.collectAsState()
        val tray = rememberTrayState()
        val updates = remember { Updates(files, version, Updates.runningApp(), quit = ::exitApplication) }
        LaunchedEffect(Unit) { updates.watch { host.alert(2, "Tunely ${it.version} is out", "Open Tunely to update") } }
        LaunchedEffect(Unit) { host.alerts.collect { tray.sendNotification(Notification(it.title, it.text, Notification.Type.Warning)) } }
        // A click on the Dock icon brings the window back.
        LaunchedEffect(Unit) {
            runCatching { Desktop.getDesktop().addAppEventListener(object : java.awt.desktop.AppReopenedListener {
                override fun appReopened(e: java.awt.desktop.AppReopenedEvent) { open = true }
            }) }
        }

        val up = vault.running.count { status[it]?.phase == Phase.CONNECTED }
        Tray(
            icon = TunnelIcon.painter(),
            state = tray,
            tooltip = "Tunely",
            menu = {
                Item(if (vault.running.isEmpty()) "Not connected" else "$up of ${vault.running.size} connected", enabled = false) {}
                Separator()
                Item("Open Tunely") { open = true }
                if (vault.running.isNotEmpty()) Item("Stop all") { tunnels.stopAll() }
                else if (vault.hasLast) Item("Connect again") { tunnels.resume() }
                Item("Quit Tunely", onClick = ::exitApplication)
            },
        )
        // Closing the window leaves the connections running, as usual on a Mac.
        Window(
            onCloseRequest = { open = false },
            visible = open,
            title = "Tunely $version".trim(),
            state = rememberWindowState(width = 880.dp, height = 640.dp),
        ) {
            LaunchedEffect(Unit) { window.minimumSize = Dimension(620, 420) }
            LaunchedEffect(open) { if (open) window.toFront() }
            App(host, tunnels, problem, updates = updates)
        }
    }
}
