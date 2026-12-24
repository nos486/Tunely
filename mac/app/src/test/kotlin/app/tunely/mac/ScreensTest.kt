package app.tunely.mac

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import app.tunely.Host
import app.tunely.data.KeyhanLogin
import app.tunely.data.KeyhanServer
import app.tunely.data.Kind
import app.tunely.data.LogBus
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.geo.GeoRules
import app.tunely.mac.ui.Actions
import app.tunely.mac.ui.App
import app.tunely.mac.ui.KeyhanEditor
import app.tunely.mac.ui.Look
import app.tunely.mac.ui.Page
import app.tunely.service.Phase
import app.tunely.service.TunnelHub
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Draws each page without a window, into build/screens. */
class ScreensTest {
    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun drawsEveryPage() {
        val dir = Files.createTempDirectory("tunely").toFile()
        val host = MacHost(dir, File(dir, "xray"), { ByteArray(32) }, SystemProxy(File(dir, "p.json")) { Finished(0, if (it[0] == "-listallnetworkservices") "note\nWi-Fi" else "Enabled: No") })
        host.setWholeMac(false)
        Host.current = host
        Store.init()
        GeoRules.init()
        val list = listOf(
            Profile(kind = Kind.SSH, name = "Office server", host = "203.0.113.7", username = "admin"),
            Profile(kind = Kind.XRAY, name = "Frankfurt", host = "de.example.com", port = 443, xrayLink = "vless://b831381d-6324-4d53-ad4f-8cda48b30811@de.example.com:443?type=ws&security=tls#Frankfurt"),
            Profile(kind = Kind.WIREGUARD, name = "Home", host = "home.example.com", port = 51820),
            Profile(kind = Kind.KEYHAN, keyhan = KeyhanLogin(fileName = "company.usf", params = "AAEC", userId = 7, servers = listOf(KeyhanServer("vpn.example.com", 1)))),
        )
        Store.setKeyhanOn(true)
        list.forEach(Store::upsert)
        Store.startNextTo(list[0].id, vpn = false)
        Store.startNextTo(list[1].id, vpn = true, via = list[0].id)
        TunnelHub.update(list[0].id) { it.copy(phase = Phase.CONNECTED, since = System.currentTimeMillis() - 754_000, sent = 1_200_000, received = 48_000_000, proxyPort = 52011) }
        TunnelHub.update(list[1].id) { it.copy(phase = Phase.CONNECTED, since = System.currentTimeMillis() - 750_000, sent = 1_100_000, received = 47_000_000, latencyMs = 142, proxyPort = 52012) }
        host.vpnUp(list[1], 52012)
        LogBus.ok(list[1], "Tunnel up, 0 of 0 forwards ready")

        val out = File(System.getProperty("tunely.screens")).apply { mkdirs() }
        val tunnels = Tunnels(host)
        for (mode in 1..2) {
            Store.setTheme(mode)
            for (page in Page.entries) {
                val scene = ImageComposeScene(880, 560, Density(1f)) { App(host, tunnels, first = page) }
                scene.render(0)
                val png = scene.render(500_000_000).encodeToData(EncodedImageFormat.PNG)!!.bytes
                scene.close()
                File(out, "${page.name.lowercase()}-${if (mode == 1) "light" else "dark"}.png").writeBytes(png)
                assertTrue(png.size > 5_000)
            }
        }
        // As on a Mac where a newer version was found.
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { x ->
                val body = """{"version":"0.12.0","sha256":"","size":99000000}""".toByteArray()
                x.sendResponseHeaders(200, body.size.toLong())
                x.responseBody.use { it.write(body) }
            }
            start()
        }
        val updates = Updates(dir, "0.11.0", File(dir, "Tunely.app"), "http://127.0.0.1:${server.address.port}") {}
        updates.look(quiet = false)
        server.stop(0)
        for (page in listOf(Page.CONNECTIONS, Page.SETTINGS)) {
            val scene = ImageComposeScene(880, 560, Density(1f)) { App(host, tunnels, first = page, updates = updates) }
            scene.render(0)
            File(out, "update-${page.name.lowercase()}.png").writeBytes(scene.render(500_000_000).encodeToData(EncodedImageFormat.PNG)!!.bytes)
            scene.close()
        }
        val scene = ImageComposeScene(880, 560, Density(1f)) { Look(1) { KeyhanEditor(list[3], Actions(tunnels, {}, {})) {} } }
        File(out, "keyhan-light.png").writeBytes(scene.render(500_000_000).encodeToData(EncodedImageFormat.PNG)!!.bytes)
        scene.close()
        host.dropRoute()
    }
}
