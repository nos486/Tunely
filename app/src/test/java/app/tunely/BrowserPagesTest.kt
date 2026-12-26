package app.tunely

import android.app.Application
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.test.core.app.ApplicationProvider
import app.tunely.vpn.BrowserPages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowUsageStatsManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BrowserPagesTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val stats = shadowOf(ctx.getSystemService(UsageStatsManager::class.java))
    private val start = System.currentTimeMillis() - 60_000

    private fun browser(pkg: String) {
        val main = ComponentName(pkg, "$pkg.Main")
        shadowOf(ctx.packageManager).addActivityIfNotPresent(main)
        shadowOf(ctx.packageManager).addIntentFilterForActivity(main, IntentFilter(Intent.ACTION_VIEW).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            addDataScheme("http")
        })
    }

    private fun shown(pkg: String, second: Int) = stats.addEvent(
        ShadowUsageStatsManager.EventBuilder.buildEvent().setPackage(pkg).setClass("$pkg.Main")
            .setTimeStamp(start + second * 1000).setEventType(UsageEvents.Event.ACTIVITY_RESUMED).build(),
    )

    @Test
    fun findsTheAppThatOpenedThePage() {
        browser("web")
        shown("bank", 1)
        shown("web", 2)
        val pages = BrowserPages(ctx)
        assertEquals(setOf("web"), pages.browsers)
        assertEquals("bank", pages.openerOf("web") { it == "bank" })
        // Not for an app that isn't direct.
        assertNull(pages.openerOf("web") { false })
        shown("news", 3)
        shown("web", 4)
        Thread.sleep(150)
        assertNull(pages.openerOf("web") { it == "bank" })
    }
}
