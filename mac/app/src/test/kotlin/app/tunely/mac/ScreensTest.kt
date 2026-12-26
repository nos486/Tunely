package app.tunely.mac

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.tunely.Host
import app.tunely.data.AppRoutes
import app.tunely.data.ExitIp
import app.tunely.data.Filter
import app.tunely.data.KeyhanLogin
import app.tunely.data.KeyhanServer
import app.tunely.data.Kind
import app.tunely.data.LogBus
import app.tunely.data.OwnRule
import app.tunely.data.Profile
import app.tunely.data.Protocol
import app.tunely.data.RouteProfile
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.data.Usage
import app.tunely.data.UsageHistory
import app.tunely.data.Used
import app.tunely.geo.AdBlock
import app.tunely.geo.GeoRules
import app.tunely.mac.ui.Action
import app.tunely.mac.ui.Actions
import app.tunely.mac.ui.App
import app.tunely.mac.ui.AppSheetContent
import app.tunely.mac.ui.Field
import app.tunely.mac.ui.FilterDraft
import app.tunely.mac.ui.FilterForm
import app.tunely.mac.ui.FirewallPart
import app.tunely.mac.ui.KeyhanEditor
import app.tunely.mac.ui.Look
import app.tunely.mac.ui.NewProfile
import app.tunely.mac.ui.Option
import app.tunely.mac.ui.OtherVpnBanner
import app.tunely.mac.ui.Over
import app.tunely.mac.ui.Page
import app.tunely.mac.ui.PickApps
import app.tunely.mac.ui.PickAppsSheet
import app.tunely.mac.ui.RequestSheetContent
import app.tunely.mac.ui.SheetCard
import app.tunely.mac.ui.Span
import app.tunely.mac.ui.Status
import app.tunely.ui.Traffic
import app.tunely.service.Phase
import app.tunely.service.TunnelHub
import app.tunely.vpn.Requests
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.serialization.json.Json
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import javax.swing.SwingUtilities

/** Draws each page without a window, into build/screens. */
class ScreensTest {
    @Test fun drawsEveryPage() {
        val dir = Files.createTempDirectory("tunely").toFile()
        val host = MacHost(dir, File(dir, "xray"), { ByteArray(32) }, SystemProxy(File(dir, "p.json")) { Finished(0, if (it[0] == "-listallnetworkservices") "note\nWi-Fi" else "Enabled: No") },
            meter = AppMeter(emptyList(), { ProcessBuilder("sleep", "100").start() }), vpn = FakeHelper(dir).vpn)
        host.setWholeMac(false)
        Host.current = host
        Store.init()
        GeoRules.init()
        val day = LocalDate.now().toEpochDay()
        val apps = listOf("/Applications/Google Chrome.app" to 900, "/Applications/Telegram.app" to 420, AppMeter.SYSTEM to 60, "/Applications/Slack.app" to 35, "/opt/homebrew/bin/git" to 4)
        File(dir, "usage.json").writeText(Json.encodeToString(UsageHistory.serializer(), UsageHistory(
            (0L..29L).associate { d -> day - d to apps.associate { (app, mb) -> app to Used(mb * 70_000L * (1 + d % 4), mb * 1_000_000L * (1 + d * 5 % 7)) } },
            apps.withIndex().associate { (i, a) -> a.first to System.currentTimeMillis() - i * 700_000L },
        )))
        Usage.init()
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
        Store.putExitIp(list[1], ExitIp("198.51.100.24", "DE", System.currentTimeMillis()))
        for (i in 0..59) Traffic.sample(
            TunnelHub.status.value.mapValues { (_, s) -> s.copy(sent = s.sent + i * i * 900L, received = s.received + (i * 80_000L) + (i % 9) * (i % 7) * 60_000L) },
            now = System.currentTimeMillis() - (60 - i) * 1000,
        )

        val start = System.currentTimeMillis()
        Usage.report(emptyMap(), now = start)
        Usage.report(mapOf("/Applications/Google Chrome.app" to Used(41_000, 2_300_000), "/Applications/Telegram.app" to Used(3_000, 120_000)), now = start + 1_000)

        // Tiles for icons: those of the apps are only on a Mac.
        AppIcons.read = { app ->
            BufferedImage(96, 96, BufferedImage.TYPE_INT_ARGB).apply {
                createGraphics().apply {
                    color = Color.getHSBColor((app.hashCode() and 0xFFFF) / 65536f, 0.65f, 0.9f)
                    fillRoundRect(8, 8, 80, 80, 36, 36)
                    dispose()
                }
            }.toComposeImageBitmap()
        }
        val out = File(System.getProperty("tunely.screens")).apply { mkdirs() }
        Usage.history.value.last.keys.forEach { AppIcons.icon(it) }
        // Only shown: it starts nothing.
        val tunnels = Tunnels(host, CoroutineScope(Job().apply { cancel() }))
        // With few ways, before there are any rules.
        host.setWholeMac(true)
        Store.setTheme(2)
        for (width in listOf(820, 1240, 1800)) draw(File(out, "home-few-$width.png"), 1000, width) { App(host, tunnels) }
        host.setWholeMac(false)
        Store.setRule("s-youtube", list[0].id)
        Store.putOwnRule(OwnRule(name = "Office network", sites = listOf("10.20.0.0/16", "company.com"), target = list[0].id))
        Store.putOwnRule(OwnRule(sites = listOf("bank.example"), target = AppRoutes.DIRECT))
        Store.setApp("/Applications/Google Chrome.app", list[0].id)
        Store.setApp("/Applications/Steam.app", AppRoutes.DIRECT)
        Store.setApp("/Applications/Weather.app", AppRoutes.BLOCK)
        Store.vault.value.appRoutes.apps.keys.forEach { AppIcons.icon(it) }
        for (mode in 1..2) {
            Store.setTheme(mode)
            for (page in Page.entries) {
                val png = draw(File(out, "${page.name.lowercase()}-${if (mode == 1) "light" else "dark"}.png")) { App(host, tunnels, first = page) }
                assertTrue(png.size > 5_000)
            }
        }
        // All of the first page, and as in a narrow window.
        host.setWholeMac(true)
        for (mode in 1..2) {
            Store.setTheme(mode)
            draw(File(out, "home-whole-$mode.png"), 1000) { App(host, tunnels) }
        }
        for (width in listOf(820, 1240, 1800)) draw(File(out, "home-many-$width.png"), 1000, width) { App(host, tunnels) }
        draw(File(out, "app-sheet.png"), 900) { Look(2) { Box(Modifier.fillMaxSize(), Alignment.Center) { SheetCard("Telegram", {}) { AppSheetContent("/Applications/Telegram.app", host, Actions(tunnels)) } } } }
        draw(File(out, "pick-apps.png")) { Look(2) { Box(Modifier.fillMaxSize(), Alignment.Center) { SheetCard("Direct, without VPN", {}) { PickApps("They go around the VPN.", setOf("/Applications/Steam.app")) {} } } } }
        for ((name, way) in listOf("pick-vpn" to SiteRules.VPN, "pick-own" to list[0].id)) draw(File(out, "$name.png")) { Look(2) { PickAppsSheet(way, Actions(tunnels)) {} } }
        Store.setTheme(1)
        for (span in Span.entries) draw(File(out, "reports-${span.name.lowercase()}.png")) { App(host, tunnels, first = Page.REPORTS, span = span) }
        // The firewall, with requests as they come.
        Store.setFirewall(true)
        Store.setWatchAll(true)
        Store.setVpnOnly(setOf("/Applications/Telegram.app"))
        Store.putFilter(AppRoutes.EVERY, Filter("tracker.example"))
        Store.putFilter("/Applications/Google Chrome.app", Filter("video.example.com", 443, Protocol.UDP, list[0].id))
        Store.putFilter("/Applications/Slack.app", Filter(port = 25, on = false))
        AdBlock.init()
        val asked = listOf(
            Triple("/Applications/Google Chrome.app", "www.example.com", 443), Triple("/Applications/Google Chrome.app", "video.example.com", 443),
            Triple("/Applications/Telegram.app", "149.154.167.50", 443), Triple(AppMeter.SYSTEM, "time.example.com", 123),
            Triple("/Applications/Weather.app", "api.weather.example", 443), Triple(MacApps.OTHERS, "203.0.113.9", 8080),
            Triple("/Applications/Slack.app", "a.very.long.name.of.some.server.somewhere.in.the.cloud.example.com", 443),
        ).mapIndexed { i, (app, site, to) ->
            Requests.begin(app, to != 123, site, to)!!.apply {
                way = if (app == AppMeter.SYSTEM) AppRoutes.DIRECT else if (i == 1) list[0].id else SiteRules.VPN
                sent(ByteArray(600 * (i + 1)), 600 * (i + 1))
                got(ByteArray(90_000), 9_000 * (i + 1))
                if (i == 4) refuse(Requests.Why.APP)
                if (i == 5) fail()
                if (i == 6) end()
            }
        }
        for (mode in 1..2) {
            Store.setTheme(mode)
            for (part in FirewallPart.entries) draw(File(out, "firewall-${part.name.lowercase()}-$mode.png"), 900) { App(host, tunnels, first = Page.FIREWALL, part = part) }
        }
        draw(File(out, "firewall-live-820.png"), 700, 820) { App(host, tunnels, first = Page.FIREWALL, part = FirewallPart.LIVE) }
        val one = Requests.list().first { it.port == 443 && it.name == "video.example.com" }
        draw(File(out, "request.png"), 900) { Look(2) { Box(Modifier.fillMaxSize(), Alignment.Center) { SheetCard(one.host, {}) { RequestSheetContent(one, listOf("203.0.113.20", "203.0.113.21"), one.app, Actions(tunnels)) } } } }
        draw(File(out, "filter.png"), 900) { Look(2) { Box(Modifier.fillMaxSize(), Alignment.Center) { SheetCard("New filter", {}) { FilterForm(FilterDraft("/Applications/Google Chrome.app", null, "example.com:443"), Actions(tunnels)) } } } }
        asked.forEach { it.end() }
        val own = Store.vault.value.ownRules[0].id
        val overs = mapOf(
            "dns" to Over.Dns, "log" to Over.Log, "ads" to Over.Ads, "requests" to Over.Requests("/Applications/Telegram.app"),
            "details" to Over.Details(list[1].id), "details-ssh" to Over.Details(list[0].id),
            "edit-ssh" to Over.Edit(list[0]), "edit-v2ray" to Over.Edit(list[1]), "list" to Over.OwnList(own),
            "edit-openvpn" to Over.Edit(Profile(kind = Kind.OPENVPN, vpnConfig = "client\nremote vpn.example.com 1194 udp\nauth-user-pass\nca ca.crt\n")),
            "edit-ikev2" to Over.Edit(Profile(kind = Kind.IKEV2)),
            "edit-anyconnect" to Over.Edit(Profile(kind = Kind.ANYCONNECT, name = "Work", host = "vpn.example.com", port = 443, username = "sam", serverPin = "ab".repeat(32))),
        )
        for ((name, over) in overs) draw(File(out, "$name.png")) { App(host, tunnels, over = over) }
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
        for (page in listOf(Page.HOME, Page.SETTINGS)) {
            draw(File(out, "update-${page.name.lowercase()}.png")) { App(host, tunnels, first = page, updates = updates, login = LoginItem(File(dir, "Tunely.app"), dir)) }
        }
        draw(File(out, "keyhan-light.png")) { Look(1) { KeyhanEditor(list[3], Actions(tunnels)) {} } }
        draw(File(out, "profile-new.png")) { Look(2) { Box(Modifier.fillMaxSize(), Alignment.Center) { SheetCard("New profile", {}) { NewProfile(host, Actions(tunnels)) } } } }
        Store.addRoutes(RouteProfile(name = "Only Chrome", appRoutes = AppRoutes(mapOf("/Applications/Google Chrome.app" to SiteRules.VPN), othersBlocked = true)))
        draw(File(out, "profile-rules.png")) { App(host, tunnels, first = Page.FIREWALL, part = FirewallPart.RULES) }
        Store.useRoutes(RouteProfile.FIRST)
        draw(File(out, "question.png")) {
            Look(2) {
                Box(Modifier.fillMaxSize(), Alignment.Center) {
                    SheetCard("Delete Frankfurt?", { Action("Cancel") {}; Action("Delete", color = Status.Bad) {} }) {
                        Text("This cannot be undone.")
                        Field("Code", "1234", {})
                        Option("Everything", "All of this Mac", true) {}
                    }
                }
            }
        }
        // Without the VPN, only the firewall stays.
        list.forEach { Store.removeFrom(it.id) }
        host.vpnDown(list[1].id)
        host.syncWall()
        assertEquals(WallState(up = true), host.wall.value)
        draw(File(out, "firewall-alone.png")) { App(host, tunnels, first = Page.FIREWALL) }
        draw(File(out, "home-off.png")) { App(host, tunnels) }
        draw(File(out, "other-vpn.png"), 160) { Look(2) { Column(Modifier.padding(20.dp), Arrangement.spacedBy(10.dp)) { for (o in listOf(OtherVpn("WireGuard", "x", true), OtherVpn())) OtherVpnBanner(o, {}) {} } } }
        list.forEach { Store.delete(it.id) }
        Store.setFirewall(false)
        host.syncWall()
        assertEquals(WallState(), host.wall.value)
        draw(File(out, "home-empty.png")) { App(host, tunnels) }
        draw(File(out, "firewall-off.png")) { App(host, tunnels, first = Page.FIREWALL) }
        host.close()
    }

    /** In the thread that also draws the real window: Compose is not made for two. */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun draw(to: File, height: Int = 760, width: Int = 1040, content: @Composable () -> Unit): ByteArray {
        lateinit var png: ByteArray
        SwingUtilities.invokeAndWait {
            val scene = ImageComposeScene(width, height, Density(1f)) { content() }
            scene.render(0)
            // What is laid out by the size that something got takes another.
            scene.render(1_000_000_000)
            png = scene.render(2_000_000_000).encodeToData(EncodedImageFormat.PNG)!!.bytes
            scene.close()
        }
        to.writeBytes(png)
        return png
    }
}
