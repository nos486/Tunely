package app.tunely

import app.tunely.vpn.OpenedPages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OpenedPagesTest {
    private val chrome = "com.android.chrome"
    private val main = "org.chromium.chrome.browser.ChromeTabbedActivity"
    private val tab = "org.chromium.chrome.browser.customtabs.CustomTabActivity"
    private val pages = OpenedPages({ it == chrome }, { it == "home" })

    @Test
    fun aPageBelongsToTheAppBeforeIt() {
        pages.shown("bank", "Main")
        assertNull(pages.openerOf(chrome))
        pages.shown(chrome, tab)
        assertEquals("bank", pages.openerOf(chrome))
        // "Open in Chrome"
        pages.shown(chrome, main)
        assertEquals("bank", pages.openerOf(chrome))
        pages.shown("bank", "Main")
        assertNull(pages.openerOf(chrome))
    }

    @Test
    fun theAppChooserDoesNotHideTheApp() {
        pages.shown("bank", "Main")
        pages.shown("android", "ResolverActivity")
        pages.shown(chrome, main)
        assertEquals("bank", pages.openerOf(chrome))
    }

    @Test
    fun theBrowserOpenedFromHomeIsNobodys() {
        pages.shown(chrome, main)
        assertNull(pages.openerOf(chrome))
        pages.shown("bank", "Main")
        pages.shown(chrome, main)
        pages.shown("home", "Launcher")
        assertNull(pages.openerOf(chrome))
        pages.shown(chrome, main)
        assertNull(pages.openerOf(chrome))
    }

    @Test
    fun aCustomTabKeepsItsAppWhenTheUserComesBack() {
        pages.shown("bank", "Main")
        pages.shown(chrome, tab)
        pages.shown("home", "Launcher")
        pages.shown("sms", "Main")
        pages.shown("home", "Launcher")
        pages.shown(chrome, tab)
        assertEquals("bank", pages.openerOf(chrome))
        // Another app's tab is that app's.
        pages.shown("news", "Main")
        pages.shown(chrome, tab)
        assertEquals("news", pages.openerOf(chrome))
    }
}
