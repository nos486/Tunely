package app.tunely

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.PowerManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import app.tunely.data.AdList
import app.tunely.data.AppRoutes
import app.tunely.data.ChainEntry
import app.tunely.data.Filter
import app.tunely.data.ExitIp
import app.tunely.data.Kind
import app.tunely.data.NetPin
import app.tunely.data.OnNewApp
import app.tunely.data.OwnRule
import app.tunely.data.Profile
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.data.Usage
import app.tunely.data.UsageHistory
import app.tunely.data.Used
import app.tunely.data.Vault
import app.tunely.geo.AdBlock
import app.tunely.geo.GeoRules
import app.tunely.geo.NameSet
import app.tunely.service.DayUse
import app.tunely.service.NewApps
import app.tunely.service.Phase
import app.tunely.service.SpeedMeter
import app.tunely.service.TunnelHub
import app.tunely.service.TunnelStatus
import app.tunely.service.TunnelService
import app.tunely.ui.MainActivity
import app.tunely.ui.netProblem
import app.tunely.ui.Traffic
import app.tunely.vpn.AppMeter
import app.tunely.vpn.Requests
import app.tunely.vpn.VpnBridge
import app.tunely.vpn.VpnState
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowVpnService
import org.robolectric.shadows.ShadowDialog

/** Taps through the app without a phone, and leaves pictures of its pages in build/screens. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w400dp-h860dp-xhdpi")
class ScreensTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val out = File(System.getProperty("tunely.screens")!!).apply { mkdirs() }
    private lateinit var activity: MainActivity

    private val ssh = Profile(kind = Kind.SSH, name = "Office server", host = "203.0.113.7", username = "admin")
    private val v2ray = Profile(kind = Kind.XRAY, name = "Frankfurt", host = "de.example.com", port = 443, xrayLink = "vless://b831381d-6324-4d53-ad4f-8cda48b30811@de.example.com:443?type=ws&security=tls#Frankfurt")
    private val wireGuard = Profile(kind = Kind.WIREGUARD, name = "Amsterdam", host = "nl.example.com", port = 51820)
    private val ikev2 = Profile(kind = Kind.IKEV2, name = "Paris", host = "fr.example.com", port = 500)
    private val all = listOf(ssh, v2ray, wireGuard, ikev2)

    @Suppress("UNCHECKED_CAST")
    @Before fun start() {
        // The page moves all the time (the clock, the dots in the graph), so it is never idle.
        compose.mainClock.autoAdvance = false
        Host.current = object : Host by AndroidHost(ctx) {
            // There is no key store here.
            override fun encrypt(plain: ByteArray) = plain
            override fun decrypt(data: ByteArray) = data
        }
        // The tests share one process, and these keep what the last one left.
        (field(Store, "_vault") as MutableStateFlow<Vault>).value = Vault()
        Usage.clear()
        Store.init()
        GeoRules.init()
        shadowOf(ctx as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(ctx.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(ctx.packageName, true)
    }

    @After fun clear() {
        vpnState().value = VpnState()
        Usage.stopped()
        all.forEach { p -> TunnelHub.update(p.id) { it.copy(phase = Phase.OFF, proxyPort = 0) } }
        Attention.watch(false)
    }

    @Suppress("UNCHECKED_CAST")
    private fun vpnState() = field(VpnBridge, "_state") as MutableStateFlow<VpnState>

    private fun field(of: Any, name: String): Any? = of.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(of)

    private fun install(pkg: String, name: String, color: Long, launcher: Boolean = true) {
        val pm = shadowOf(ctx.packageManager)
        val main = ComponentName(pkg, "$pkg.Main")
        pm.installPackage(PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply {
                packageName = pkg
                nonLocalizedLabel = name
                this.name = name
            }
        })
        pm.setApplicationIcon(pkg, GradientDrawable().apply { setColor(color.toInt()) })
        if (!launcher) return
        pm.addActivityIfNotPresent(main).applicationInfo.nonLocalizedLabel = name
        pm.addIntentFilterForActivity(main, IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) })
    }

    /** Four connections and a phone full of apps; not connected yet. */
    private fun fill() {
        val apps = listOf(
            Triple("com.chat", "Chat", 0xFF2AABEE) to 900, Triple("com.video", "Video", 0xFFE53935) to 420, Triple("com.browser", "Browser", 0xFFF9A825) to 160,
            Triple("com.bank", "Bank", 0xFF2E7D32) to 0, Triple("com.work", "Work mail", 0xFF6A1B9A) to 35, Triple("com.game", "Game", 0xFFEF6C00) to 12, Triple("com.maps", "Maps", 0xFF00897B) to 0,
        )
        apps.forEach { (a, _) -> install(a.first, a.second, a.third) }
        val used = apps.filter { it.second > 0 }.map { (a, mb) -> a.first to mb } + (AppMeter.SYSTEM to 60)
        val day = LocalDate.now().toEpochDay()
        File(ctx.filesDir, "usage.json").writeText(Json.encodeToString(UsageHistory.serializer(), UsageHistory(
            (0L..29L).associate { d -> day - d to used.associate { (app, mb) -> app to Used(mb * 70_000L * (1 + d % 4), mb * 1_000_000L * (1 + d * 5 % 7)) } },
            used.withIndex().associate { (i, a) -> a.first to System.currentTimeMillis() - i * 700_000L },
        )))
        Usage.init()
        all.forEach(Store::upsert)
        Store.setPlan(listOf(ChainEntry(ssh.id), ChainEntry(v2ray.id, vpn = true)))
        Store.setApp("com.bank", AppRoutes.DIRECT)
        Store.setApp("com.work", wireGuard.id)
        Store.setApp("com.game", AppRoutes.BLOCK)
        Store.setRule("s-youtube", ssh.id)
        Store.putOwnRule(OwnRule(name = "Office network", sites = listOf("10.20.0.0/16", "company.com"), target = ssh.id))
        Store.putExitIp(v2ray, ExitIp("198.51.100.24", "DE", System.currentTimeMillis()))
        Store.putExitIp(wireGuard, ExitIp("192.0.2.80", "NL", System.currentTimeMillis()))
        val sub = Store.addSubscription("Cloud provider", "https://example.com/sub")
        assertEquals("Cloud provider", sub.displayName)
    }

    private fun connect() {
        val now = System.currentTimeMillis()
        Store.setChain(Store.vault.value.plan)
        listOf(ssh to 48_000_000L, v2ray to 47_000_000L, wireGuard to 3_000_000L).forEachIndexed { i, (p, bytes) ->
            TunnelHub.update(p.id) { it.copy(phase = Phase.CONNECTED, since = now - 754_000, sent = bytes / 40, received = bytes, latencyMs = 142, proxyPort = 52011 + i, countedAt = now + 3_600_000) }
        }
        vpnState().value = VpnState(ownerId = v2ray.id, up = true)
    }

    private fun open() {
        ActivityScenario.launch(MainActivity::class.java).onActivity { activity = it }
        settle(1_000)
    }

    /** A minute of traffic, up to now. */
    private fun traffic() {
        val now = System.currentTimeMillis()
        Traffic.restart(now)
        for (i in 0..59) Traffic.sample(
            TunnelHub.status.value.mapValues { (_, s) -> s.copy(sent = s.sent + i * i * 900L, received = s.received + i * 80_000L + (i % 9) * (i % 7) * 60_000L) },
            now = now - (59 - i) * 1000,
        )
        val phone = (0..59).map { i -> Used(i * 2_600L, i * 90_000L + (i % 9) * (i % 7) * 60_000L) }
        @Suppress("UNCHECKED_CAST")
        (field(SpeedMeter, "_recent") as MutableStateFlow<List<Used>>).value = phone
        @Suppress("UNCHECKED_CAST")
        (field(SpeedMeter, "_reading") as MutableStateFlow<SpeedMeter.Reading>).value =
            SpeedMeter.Reading(phone.last(), DayUse(now, mobile = Used(41_000_000, 812_000_000), wifi = Used(12_000_000, 390_000_000)))
        if (vpnState().value.up) {
            Usage.started(null)
            Usage.report(sums, now = now - 1_000)
            sums = listOf("com.chat" to 2_300_000L, "com.video" to 640_000L, "com.browser" to 120_000L)
                .associate { (app, more) -> app to (sums[app] ?: Used()) + Used(more / 30, more) }
            Usage.report(sums, now = now)
        }
    }

    private var sums = emptyMap<String, Used>()

    /** Lets [ms] pass on the page, and what it loads in the background arrive. */
    private fun settle(ms: Long = 700) = repeat(3) {
        compose.mainClock.advanceTimeBy(ms / 3)
        Thread.sleep(40)
        compose.waitForIdle()
    }

    private fun shoot(name: String) {
        settle()
        compose.runOnIdle { traffic() }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(100)
        compose.runOnIdle {
            val page = activity.window.decorView
            val picture = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(picture)
            page.draw(canvas)
            ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window?.decorView?.let {
                canvas.drawARGB(110, 0, 0, 0)
                it.draw(canvas)
            }
            File(out, "$name.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    /** The first one on the page, or the last, which is in the sheet over it. */
    private fun tap(text: String, sheet: Boolean = false) {
        val nodes = compose.onAllNodes((hasText(text) or hasContentDescription(text)) and hasClickAction())
        (if (sheet) nodes.onLast() else nodes.onFirst()).performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    /** Opens a tab with the bar at the bottom. Its name can be on the page too. */
    private fun tab(name: String) {
        compose.onNode(hasText(name) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)).performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    /** Opens a part of the Firewall tab. */
    private fun firewall(part: String) {
        tab("Firewall")
        tap(part)
    }

    /** Waits for [text], which is found out in the background and so may take a while on a busy computer. */
    private fun await(text: String) {
        repeat(50) {
            if (compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()) return
            Thread.sleep(60)
            settle()
        }
        error("\"$text\" did not appear")
    }

    /** Scrolls down until [text] is on the page. Compose's own way to do this waits for a clock that stands still here. */
    private fun scrollTo(text: String) {
        repeat(20) {
            if (compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()) return
            compose.onAllNodes(hasScrollToNodeAction()).onFirst().performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 600f) }
            settle()
        }
        error("\"$text\" is not on the page")
    }

    @Test fun drawsEveryTab() {
        fill()
        connect()
        open()
        for ((mode, look) in listOf(1 to "light", 2 to "dark")) {
            Store.setTheme(mode)
            tab("Home")
            shoot("home-$look")
            for (name in listOf("VPN", "Firewall", "Reports", "Settings")) {
                tab(name)
                shoot("${name.lowercase()}-$look")
            }
            for (part in listOf("Apps", "Rules", "Live", "Overview")) {
                firewall(part)
                shoot("firewall-${part.lowercase()}-$look")
            }
        }
        firewall("Apps")
        scrollTo("Installed apps")
        // Only those that use this connection.
        tap("Amsterdam")
        compose.onAllNodesWithText("Work mail").onFirst().assertExists()
        compose.onAllNodesWithText("Video").assertCountEquals(0)
        shoot("firewall-apps-list")
        tab("Reports")
        tap("7 days")
        shoot("reports-week")
        // The part that was open is still there.
        tab("Firewall")
        tap("Overview")
        tab("VPN")
        scrollTo("Subscriptions")
        shoot("connections-end")
        tap("Add")
        shoot("connections-add")
    }

    @Test fun drawsPagesOverTheTabs() {
        fill()
        connect()
        open()
        scrollTo("Today")
        shoot("home-end")
        tab("VPN")
        scrollTo("Paris")
        tap("Paris")
        shoot("detail-other")
        tap("Edit")
        shoot("edit-ikev2")
    }

    @Test fun anAppForDevicesNearbySaysWhyItIsDirect() {
        fill()
        val home = "com.google.android.apps.chromecast.app"
        install(home, "Google Home", 0xFF4285F4)
        connect()
        Usage.started(null)
        Usage.report(mapOf(home to Used(1_000, 1_000)), now = System.currentTimeMillis() - 1_000)
        Usage.report(mapOf(home to Used(9_000_000, 90_000_000)), now = System.currentTimeMillis())
        open()
        tab("Reports")
        tap("Today")
        tap("Google Home")
        settle()
        compose.onAllNodesWithText("Automatic").onFirst().assertExists()
        compose.onAllNodesWithText("Like all other apps").assertCountEquals(0)
    }

    @Test fun anAppCanBeBlockedFromItsUsage() {
        fill()
        connect()
        open()
        tab("Reports")
        tap("Today")
        tap("Video")
        shoot("app-sheet")
        tap("Blocked", sheet = true)
        assertEquals(AppRoutes.BLOCK, Store.vault.value.appRoutes.apps["com.video"])
        shoot("app-sheet-blocked")
        tap("Direct", sheet = true)
        assertEquals(AppRoutes.DIRECT, Store.vault.value.appRoutes.apps["com.video"])
        shoot("app-sheet-direct")
        tap("Paris", sheet = true)
        assertEquals(ikev2.id, Store.vault.value.appRoutes.apps["com.video"])
        shoot("app-sheet-own")
        tap("Like all other apps", sheet = true)
        assertNull(Store.vault.value.appRoutes.apps["com.video"])
    }

    @Test fun anAppAndAConnectionAreKeptToOneNetwork() {
        fill()
        connect()
        open()
        tab("Reports")
        tap("Today")
        tap("Video")
        tap("Mobile data only", sheet = true)
        assertEquals(NetPin.MOBILE, Store.vault.value.appRoutes.pinned["com.video"])
        shoot("app-sheet-mobile")
        // The way to the VPN's connection starts with the office server.
        Store.upsert(ssh.copy(net = NetPin.WIFI))
        settle()
        assertTrue(netProblem("com.video", Store.vault.value)!!.contains("Office server"))
        shoot("app-sheet-conflict")
        tap("Direct", sheet = true)
        assertNull(netProblem("com.video", Store.vault.value))
        tap("Wi-Fi only", sheet = true)
        shoot("app-sheet-wifi-direct")
        tap("Default", sheet = true)
        assertEquals(emptyMap<String, NetPin>(), Store.vault.value.appRoutes.nets)
    }

    @Test fun aConnectionIsKeptToOneNetworkInItsSettings() {
        fill()
        connect()
        open()
        // Without a name to sign in with, it can't be saved.
        Store.upsert(ikev2.copy(username = "me"))
        settle()
        tab("VPN")
        scrollTo("Paris")
        tap("Paris")
        tap("Edit")
        tap("Wi-Fi only")
        shoot("edit-network")
        tap("Save")
        assertEquals(NetPin.WIFI, Store.profile(ikev2.id)!!.net)
        TunnelHub.update(ssh.id) { it.copy(phase = Phase.RECONNECTING, message = "Waiting for Wi-Fi") }
        shoot("detail-wifi")
    }

    @Test fun iranianAppsAreSentDirectInOneTap() {
        fill()
        listOf(Triple("ir.divar", "Divar", 0xFFA62626), Triple("cab.snapp.passenger", "Snapp", 0xFF21AA58), Triple("com.digikala", "Digikala", 0xFFEF4056)).forEach { (pkg, name, color) -> install(pkg, name, color) }
        Store.setApp("com.digikala", wireGuard.id)
        connect()
        open()
        firewall("Apps")
        await("2 Iranian apps use the VPN")
        compose.onAllNodesWithText("2 Iranian apps use the VPN").onFirst().assertIsDisplayed()
        shoot("apps-iranian")
        tap("Choose")
        shoot("direct-iranian")
        tap("Tick all")
        compose.onAllNodes(hasText("3 chosen", substring = true)).onFirst().assertExists()
        // Back is as good as "Done".
        tap("Back")
        assertEquals(AppRoutes.DIRECT, Store.vault.value.appRoutes.apps["ir.divar"])
        Store.setApp("ir.divar", null)
        Store.setApp("cab.snapp.passenger", null)
        settle()
        // The user has decided about them, so they are not suggested again.
        compose.onAllNodesWithText("Send all direct").assertCountEquals(0)
    }

    @Test fun iranianAppsAreSuggestedUntilTheUserDecides() {
        fill()
        listOf(Triple("ir.divar", "Divar", 0xFFA62626), Triple("cab.snapp.passenger", "Snapp", 0xFF21AA58), Triple("com.digikala", "Digikala", 0xFFEF4056)).forEach { (pkg, name, color) -> install(pkg, name, color) }
        Store.setApp("com.digikala", wireGuard.id)
        connect()
        open()
        firewall("Apps")
        await("2 Iranian apps use the VPN")
        // Only looked at.
        tap("Choose")
        tap("Back")
        assertNull(Store.vault.value.appRoutes.apps["ir.divar"])
        // The page looks for the phone's apps again.
        await("Send all direct")
        tap("Send all direct")
        val apps = Store.vault.value.appRoutes.apps
        assertEquals(listOf(AppRoutes.DIRECT, AppRoutes.DIRECT, wireGuard.id), listOf(apps["ir.divar"], apps["cab.snapp.passenger"], apps["com.digikala"]))
        compose.onAllNodesWithText("Send all direct").assertCountEquals(0)
        // Put back into the VPN by hand, it is not suggested again.
        Store.setApp("ir.divar", null)
        settle()
        compose.onAllNodesWithText("Send all direct").assertCountEquals(0)
    }

    @Test fun profilesAreMadeAndSwitched() {
        fill()
        connect()
        open()
        tap("Default")
        shoot("profiles-one")
        tap("New profile", sheet = true)
        shoot("profile-new")
        tap("Only some apps have internet")
        tap("Choose apps")
        tap("Chat")
        shoot("profile-apps")
        // Nothing changes before that.
        assertEquals("Default", Store.vault.value.currentRoutes.name)
        tap("Create")
        val made = Store.vault.value
        assertEquals("Profile 2", made.currentRoutes.name)
        assertEquals(listOf(SiteRules.VPN, AppRoutes.BLOCK, AppRoutes.BLOCK), listOf("com.chat", "com.video", "com.bank").map(made::wayOfApp))
        assertEquals(emptyMap<String, String>(), made.rules)
        shoot("home-profile")
        firewall("Apps")
        scrollTo("All other apps")
        shoot("apps-profile")
        tap("Rules")
        shoot("rules-profile")
        tap("Profile 2")
        shoot("profiles")
        tap("Default", sheet = true)
        assertEquals(listOf(SiteRules.VPN, AppRoutes.DIRECT, wireGuard.id), listOf("com.video", "com.bank", "com.work").map(Store.vault.value::wayOfApp))
        assertEquals(1, Store.vault.value.ownRules.size)
        tap("Default")
        tap("Edit Profile 2", sheet = true)
        shoot("profile-edit")
        tap("Delete this profile")
        tap("Delete", sheet = true)
        assertEquals(listOf("Default"), Store.vault.value.routeProfiles.map { it.name })
    }

    @Test fun theAppsOfTheVpnAreChosenLikeThoseOfAnyOtherWay() {
        fill()
        connect()
        open()
        // The connection on the way of the VPN; the first one with this name is in the big card.
        compose.onAllNodes(hasText("All other apps", substring = true) and hasClickAction()).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        settle()
        compose.onAllNodesWithText("Apps that use the VPN").onFirst().assertExists()
        await("Video")
        shoot("vpn-apps")
        tap("Video")
        compose.onAllNodesWithText("Goes direct from now on").assertCountEquals(1)
        shoot("vpn-apps-unticked")
        // The connection has its own row. To go there is to leave the page, which saves.
        tap("Frankfurt")
        compose.onAllNodesWithText("Uptime").onFirst().assertExists()
        assertEquals(AppRoutes.DIRECT, Store.vault.value.appRoutes.apps["com.video"])
        tap("Back")
        await("Game")
        tap("Game")
        assertEquals(AppRoutes.BLOCK, Store.vault.value.appRoutes.apps["com.game"])
        // As the phone's own back button does.
        activity.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
        settle()
        assertEquals(mapOf("com.bank" to AppRoutes.DIRECT, "com.work" to wireGuard.id, "com.video" to AppRoutes.DIRECT), Store.vault.value.appRoutes.apps)
        compose.onAllNodesWithText("Where traffic goes").onFirst().assertExists()
        shoot("home-vpn-apps")
    }

    @Test fun aWayThatOnlySitesTakeOpensThoseSites() {
        fill()
        connect()
        open()
        compose.onAllNodes(hasText("Only these sites", substring = true) and hasClickAction()).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        settle()
        compose.onAllNodesWithText("Sites for Office server").onFirst().assertExists()
        shoot("sites")
        tap("Apps")
        compose.onAllNodesWithText("Apps for Office server").onFirst().assertExists()
        tap("Back")
        tap("Office network")
        tap("Direct")
        tap("Save")
        compose.onAllNodesWithText("Office network").assertCountEquals(0)
        tap("Back")
        // Direct has an app and sites: its apps open, with a row for the sites.
        tap("Direct")
        await("Sites that go this way too")
        shoot("direct-apps")
        tap("Sites that go this way too")
        compose.onAllNodesWithText("Office network").onFirst().assertExists()
    }

    /** Samsung's weather app, for one, has no icon among the apps. */
    @Test fun aBlockedAppWithoutALauncherIconCanBeFoundAndKeptBlocked() {
        // Android was told before that Tunely may have the VPN.
        ShadowVpnService.setPrepareResult(null)
        fill()
        install("com.weather", "Weather", 0xFF1E88E5, launcher = false)
        Store.setApp("com.weather", AppRoutes.BLOCK)
        open()
        scrollTo("Blocked")
        tap("Blocked")
        compose.onAllNodesWithText("2 chosen").onFirst().assertExists()
        shoot("blocked-apps")
        // Tunely is off, so the page offers to turn it on.
        tap("Turn on")
        assertEquals(true, Store.vault.value.power)
        assertEquals(setOf("com.weather", "com.game"), Store.vault.value.wall(NetPin.ANY)?.apps)
        val started = generateSequence { shadowOf(ctx as Application).nextStartedService }.map { it.action }.filter { it != TunnelService.ACTION_METER }.toList()
        assertEquals(listOf(TunnelService.ACTION_WALL), started)
        tap("Weather")
        tap("Done")
        assertEquals(listOf("com.game"), Store.vault.value.appRoutes.appsOf(AppRoutes.BLOCK))
    }

    @Test fun tunelyIsOnWithoutAVpnAndItsFirewallHoldsAllTheRules() {
        ShadowVpnService.setPrepareResult(null)
        fill()
        open()
        compose.onAllNodes(hasText("Tunely is off", substring = true)).onFirst().assertExists()
        tap("Turn the firewall on")
        assertEquals(true, Store.vault.value.on)
        assertEquals(emptyList<ChainEntry>(), Store.chain)
        compose.onAllNodesWithText("The firewall works without the VPN too.").onFirst().assertExists()
        vpnState().value = VpnState(walled = true)
        shoot("home-firewall")
        tap("Firewall rules")
        tap("Keep Android's VPN up")
        assertEquals(true, Store.vault.value.keepVpn)
        tap("Apps")
        tap("Mobile data only")
        tap("Maps")
        tap("Done")
        tap("Wi-Fi only")
        tap("Video")
        tap("Done")
        assertEquals(mapOf("com.maps" to NetPin.MOBILE, "com.video" to NetPin.WIFI), Store.vault.value.appRoutes.pinned)
        tap("VPN only")
        // It went direct, which ends with this.
        tap("Bank")
        tap("Done")
        assertEquals(setOf("com.bank"), Store.vault.value.appRoutes.vpnOnly)
        assertEquals(SiteRules.VPN, Store.vault.value.wayOfApp("com.bank"))
        assertEquals("1 app blocked, 1 app only on Wi-Fi, 1 app only on mobile data, 1 app only through the VPN", Store.vault.value.appRoutes.firewallSummary)
        tap("Block")
        assertEquals(OnNewApp.BLOCK, Store.vault.value.onNewApp)
        shoot("firewall-limits")
        Store.setOthers(AppRoutes.BLOCK)
        tap("Overview")
        compose.onAllNodesWithText("All others are blocked").onFirst().assertExists()
        shoot("firewall-walled")
        Store.setOthers(SiteRules.VPN)
        tab("Home")
        val runs = Store.vault.value.alone.map { it.id }
        assertTrue(runs.isNotEmpty())
        compose.onAllNodes(hasText("The VPN is off. Connecting for the 1 app", substring = true)).onFirst().assertExists()
        runs.forEach { id -> TunnelHub.update(id) { it.copy(phase = Phase.CONNECTED) } }
        settle()
        compose.onAllNodes(hasText("The VPN is off, but 1 app still goes through it.")).onFirst().assertExists()
        shoot("home-vpn-only")
        runs.forEach { id -> TunnelHub.update(id) { TunnelStatus() } }
        tap("Turn the firewall off")
        assertEquals(false, Store.vault.value.on)
        assertEquals(emptyList<ChainEntry>(), Store.vault.value.alone)
        assertEquals(emptyList<ChainEntry>(), Store.bootChain())
        assertEquals(false, Store.vault.value.stays)
        shoot("home-tunely-off")
    }

    @Test fun blocksAdsWithoutAVpn() {
        ShadowVpnService.setPrepareResult(null)
        val today = java.time.LocalDate.now().toEpochDay()
        val names = NameSet.parse((1..150).joinToString("\n") { "ads$it.example" }).bytes()
        File(ctx.filesDir, "ads").apply { mkdirs() }.let { d ->
            File(d, "NORMAL.bin").writeBytes(names)
            File(d, "iran.bin").writeBytes(names)
            File(d, "counts.json").writeText("""{"days":{"$today":{"asked":4210,"blocked":815},"${today - 1}":{"asked":9120,"blocked":2044}},"names":{"ads1.example":412,"ads2.example":96}}""")
        }
        AdBlock.init()
        fill()
        Store.setPower(true)
        open()
        tab("Firewall")
        tap("Ad blocker")
        tap("Block ads and trackers")
        assertEquals(true, Store.vault.value.namesHere)
        assertEquals(true, AdBlock.blocks("x.ads1.example"))
        compose.onAllNodesWithText("815 blocked").onFirst().assertExists()
        shoot("ads")
        tap("Strong")
        assertEquals(AdList.PRO, Store.vault.value.ads.list)
        tap("Normal")
        tap("Allow")
        assertEquals(setOf("ads1.example"), Store.vault.value.ads.allowed)
        tap("DNS server")
        tap("Use my DNS servers too")
        shoot("dns")
        tap("Save")
        assertEquals(true, Store.vault.value.dns.alone)
        tap("Back")
        tab("Reports")
        await("815")
        shoot("reports-blocked")
    }

    @Test fun theFirewallEndsTheVpnOnlyWhenTheUserSaysSo() {
        fill()
        connect()
        open()
        tap("Turn the firewall off")
        shoot("home-end-both")
        assertEquals(true, Store.vault.value.on)
        tap("Cancel", sheet = true)
        assertEquals(2, Store.chain.size)
        tap("Turn the firewall off")
        tap("Turn off both", sheet = true)
        assertEquals(false, Store.vault.value.on)
        assertEquals(emptyList<ChainEntry>(), Store.chain)
    }

    @Test fun aNewAppIsAskedAboutAndCanBeBlockedFromTheNotification() {
        val shown = shadowOf(ctx.getSystemService(NotificationManager::class.java))
        ctx.getSharedPreferences("new-apps", Context.MODE_PRIVATE).edit().putLong("since", 1_000).commit()
        fun come(pkg: String, at: Long) = shadowOf(ctx.packageManager).installPackage(PackageInfo().apply {
            packageName = pkg
            firstInstallTime = at
            requestedPermissions = arrayOf(Manifest.permission.INTERNET)
            requestedPermissionsFlags = intArrayOf(PackageInfo.REQUESTED_PERMISSION_GRANTED)
            applicationInfo = ApplicationInfo().apply { packageName = pkg; nonLocalizedLabel = pkg.substringAfter('.') }
        })
        fun look() {
            // Android's list of changes is always empty here.
            NewApps.javaClass.getDeclaredField("changes").apply { isAccessible = true }.setInt(NewApps, -1)
            NewApps.check(ctx)
        }
        Store.setPower(true)
        come("com.old", 500)
        come("com.fresh", 2_000)
        look()
        assertNull(shown.getNotification("com.old", NewApps.NOTIFICATION))
        assertEquals(listOf("Block", "Allow"), shown.getNotification("com.fresh", NewApps.NOTIFICATION).actions.map { it.title.toString() })
        assertNull(Store.vault.value.appRoutes.apps["com.fresh"])
        // Blocked at once, if the user wants that.
        Store.setOnNewApp(OnNewApp.BLOCK)
        come("com.next", 3_000)
        look()
        assertEquals(AppRoutes.BLOCK, Store.vault.value.appRoutes.apps["com.next"])
        assertEquals("next is blocked", shadowOf(shown.getNotification("com.next", NewApps.NOTIFICATION)).contentTitle)
        // Nobody is told twice, or about what came while Tunely was off.
        ctx.getSystemService(NotificationManager::class.java).cancelAll()
        Store.setPower(false)
        come("com.off", 4_000)
        look()
        Store.setPower(true)
        look()
        assertEquals(0, shown.size())
    }

    @Test fun showsWhereAnAppConnectsToAndBlocksSomeOfIt() {
        ShadowVpnService.setPrepareResult(null)
        fill()
        Requests.clear()
        Store.setPower(true)
        open()
        firewall("Live")
        shoot("requests-none")
        tap("Check one app")
        tap("Chat")
        assertEquals(setOf("com.chat"), Store.vault.value.watched)
        assertEquals(true, Store.vault.value.stays)
        fun ask(host: String, port: Int, tcp: Boolean, up: Int, down: Int, ip: String? = null) = Requests.begin("com.chat", tcp, host, port)!!.also { r ->
            ip?.let(r::at)
            if (up > 0) r.sent(ByteArray(up), up)
            r.got(ByteArray(down), down)
            r.way = if (tcp) SiteRules.VPN else AppRoutes.DIRECT
        }
        repeat(3) { ask("api.chat.example.com", 443, true, 2_100, 48_000, "203.0.113.20").end() }
        ask("media.chat.example.com", 443, true, 900, 2_300_000, "203.0.113.21")
        ask("198.51.100.7", 5222, true, 640, 1_200)
        ask("stun.example.org", 3478, false, 120, 180, "192.0.2.44").end()
        repeat(2) { ask("track.ads.example.net", 443, true, 0, 0).refuse(Requests.Why.AD) }
        val http = "GET /config?v=7 HTTP/1.1\r\nHost: old.example.com\r\n\r\n".toByteArray()
        Requests.begin("com.chat", true, "203.0.113.80", 80)!!.run { sent(http, http.size); end() }
        settle(1_500)
        await("GET /config?v=7")
        shoot("requests-list")
        tap("Places")
        await("api.chat.example.com")
        shoot("requests-places")
        tap("198.51.100.7")
        tap("Block", sheet = true)
        assertEquals(listOf(Filter("198.51.100.7")), Store.vault.value.appRoutes.filters["com.chat"])
        shoot("requests-sheet")
        tap("For all apps", sheet = true)
        tap("Port 5222", sheet = true)
        tap("Direct", sheet = true)
        assertEquals(listOf(Filter(port = 5222, target = AppRoutes.DIRECT)), Store.vault.value.appRoutes.filters[AppRoutes.EVERY])
        assertEquals(9L to 2L, Requests.count(1, "com.chat").let { it.all to it.blocked })
    }

    @Test fun showsAllRequestsLiveAndTheFilters() {
        ShadowVpnService.setPrepareResult(null)
        fill()
        Requests.clear()
        Store.setPower(true)
        Store.setWatchAll(true)
        Store.putFilter("com.chat", Filter("198.51.100.0/24", target = ssh.id))
        Store.putFilter("com.chat", Filter("ads.example.com"))
        Store.putFilter(AppRoutes.EVERY, Filter(port = 25))
        fun ask(app: String, host: String, port: Int, way: String?, down: Int) = Requests.begin(app, true, host, port)!!.also { r ->
            r.way = way
            if (down > 0) { r.sent(ByteArray(700), 700); r.got(ByteArray(down), down) }
        }
        ask("com.video", "video.example.net", 443, SiteRules.VPN, 5_400_000)
        ask("com.chat", "198.51.100.7", 5222, AppRoutes.DIRECT, 1_200)
        ask("com.chat", "ads.example.com", 443, null, 0).refuse(Requests.Why.DENIED)
        open()
        firewall("Live")
        await("video.example.net")
        shoot("live-all")
        tap("Filters")
        await("198.51.100.0/24")
        shoot("live-filters")
        tap("Add a filter")
        shoot("live-new-filter")
        firewall("Rules")
        await("198.51.100.0/24")
        shoot("rules-filters")
    }
    }

    @Test fun choosesAnotherConnectionWhileOff() {
        fill()
        open()
        shoot("home-off")
        tap("Frankfurt")
        shoot("home-choose")
        tap("Paris", sheet = true)
        assertEquals(listOf(ssh.id, ikev2.id), Store.vault.value.plan.map { it.id })
        assertEquals(true, Store.vault.value.plan.last().vpn)
        tab("VPN")
        tap("Take Paris out")
        assertEquals(listOf(ssh.id), Store.vault.value.plan.map { it.id })
        assertEquals(true, Store.vault.value.plan.last().vpn)
    }

    /** An app that can be a VPN, as Android lists it. */
    private fun installVpn(pkg: String, name: String) {
        install(pkg, name, 0xFF455A64)
        val service = ComponentName(pkg, "$pkg.Vpn")
        shadowOf(ctx.packageManager).apply {
            addServiceIfNotPresent(service).apply {
                permission = Manifest.permission.BIND_VPN_SERVICE
                applicationInfo = ctx.packageManager.getApplicationInfo(pkg, 0)
            }
            addIntentFilterForService(service, IntentFilter(VpnService.SERVICE_INTERFACE))
        }
    }

    @Test fun anotherVpnIsTurnedOffAndTunelyConnects() {
        ShadowVpnService.setPrepareResult(null)
        fill()
        installVpn("com.other", "Other VPN")
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val vpn = ShadowNetwork.newInstance(77)
        val caps = ShadowNetworkCapabilities.newInstance().also { shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_VPN) }
        shadowOf(cm).addNetwork(vpn, null)
        shadowOf(cm).setNetworkCapabilities(vpn, caps)
        open()
        await("Turn it off and connect")
        compose.onAllNodes(hasText("probably Other VPN", substring = true)).onFirst().assertExists()
        shoot("home-other-vpn")
        // Android ends it as soon as Tunely may have the VPN.
        shadowOf(cm).removeNetwork(vpn)
        tap("Turn it off and connect")
        assertEquals(Store.vault.value.lastChain, Store.vault.value.chain)
        val started = generateSequence { shadowOf(ctx as Application).nextStartedService }.map { it.action }.toList()
        assertTrue("$started", TunnelService.ACTION_RESTART in started)
    }

    @Test fun startsEmpty() {
        open()
        shoot("home-empty")
        tab("VPN")
        shoot("connections-empty")
    }
}
