package app.tunely

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.tunely.data.Store
import app.tunely.data.Used
import app.tunely.service.CounterState
import app.tunely.service.PhoneCounter
import app.tunely.service.SpeedMeter
import app.tunely.service.TunnelService
import app.tunely.service.speedText
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w400dp-h860dp-xhdpi")
class SpeedMeterTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val system = HashMap<String, Used>()

    @Before fun start() {
        Host.current = object : Host by AndroidHost(ctx) {
            // There is no key store here.
            override fun encrypt(plain: ByteArray) = plain
            override fun decrypt(data: ByteArray) = data
        }
        Store.init()
        shadowOf(ctx as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After fun clear() = SpeedMeter.turn(true)

    private fun counter(before: CounterState? = null, boot: Int = 1, day: Long = 10) = PhoneCounter(before, boot, day) { system[it] }

    @Test fun countsMobileAndWifiApart() {
        system["wlan0"] = Used(100, 1000)
        system["rmnet0"] = Used(5, 50)
        val c = counter()
        c.add("wlan0", false)
        c.add("rmnet0", true)
        assertEquals(Used(), c.count(10))
        system["wlan0"] = Used(110, 1200)
        system["rmnet0"] = Used(6, 52)
        assertEquals(Used(11, 202), c.count(10))
        assertEquals(Used(10, 200), c.state.use.wifi)
        assertEquals(Used(1, 2), c.state.use.mobile)
        // A new day starts from nothing.
        system["wlan0"] = Used(111, 1201)
        c.count(11)
        assertEquals(Used(1, 1), c.state.use.all)
    }

    @Test fun anInterfaceThatGoesAndComesBackIsNotCountedTwice() {
        system["wlan0"] = Used(100, 1000)
        val c = counter()
        c.add("wlan0", false)
        system.remove("wlan0")
        assertEquals(Used(), c.count(10))
        system["wlan0"] = Used()
        assertEquals(Used(), c.count(10))
        system["wlan0"] = Used(101, 1001)
        c.add("wlan0", false)
        assertEquals(Used(1, 1), c.count(10))
        // Its counts start again from zero.
        system["wlan0"] = Used(3, 3)
        assertEquals(Used(), c.count(10))
        system["wlan0"] = Used(4, 5)
        assertEquals(Used(1, 2), c.count(10))
    }

    @Test fun goesOnAfterARestartOfTheAppButNotOfThePhone() {
        system["wlan0"] = Used(100, 1000)
        val first = counter()
        first.add("wlan0", false)
        system["wlan0"] = Used(200, 2000)
        first.count(10)
        system["wlan0"] = Used(300, 3000)
        assertEquals(Used(200, 2000), counter(first.state).also { it.count(10) }.state.use.all)
        assertEquals(Used(100, 1000), counter(first.state, boot = 2).also { it.add("wlan0", false); it.count(10) }.state.use.all)
        assertEquals(Used(), counter(first.state, day = 11).also { it.add("wlan0", false); it.count(11) }.state.use.all)
    }

    @Test fun writesSpeedsShort() {
        assertEquals("0 KB/s", speedText(0))
        assertEquals("1 KB/s", speedText(900))
        assertEquals("999 KB/s", speedText(999 * 1024))
        assertEquals("1.0 MB/s", speedText(1023 * 1024))
        assertEquals("9.9 MB/s", speedText((9.94 * 1024 * 1024).toLong()))
        assertEquals("10 MB/s", speedText((9.96 * 1024 * 1024).toLong()))
        assertEquals("125 MB/s", speedText(125L * 1024 * 1024))
        val out = File(System.getProperty("tunely.screens")!!).apply { mkdirs() }
        listOf(0L, 87_000L, 640_000L, 1_500_000L, 130_000_000L).forEach { b ->
            File(out, "speed-$b.png").outputStream().use { SpeedMeter.icon(ctx, b).compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private fun shown() = shadowOf(ctx.getSystemService(NotificationManager::class.java)).allNotifications

    @Test fun theSpeedStaysWithoutAConnection() {
        val service = Robolectric.buildService(TunnelService::class.java, Intent(TunnelService.ACTION_METER)).create().startCommand(0, 1)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(shadowOf(service.get()).isStoppedBySelf)
        val title = shown().single().extras.getString("android.title")!!
        assertTrue(title, title.startsWith("↓ ") && "KB/s" in title)
        service.destroy()
    }

    @Test fun nothingStaysBehindOnceTheServiceIsDone() {
        SpeedMeter.turn(false)
        val service = Robolectric.buildService(TunnelService::class.java, Intent(TunnelService.ACTION_STOP_ALL)).create().startCommand(0, 1)
        assertTrue(shadowOf(service.get()).isStoppedBySelf)
        // Updates that were on their way, while Android has not destroyed the service yet.
        Thread.sleep(600)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, shown().size)
        assertFalse(TunnelService.running)
        service.destroy()
    }
}
