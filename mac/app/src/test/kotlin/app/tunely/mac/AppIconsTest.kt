package app.tunely.mac

import androidx.compose.ui.graphics.toPixelMap
import app.tunely.data.LogBus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.awt.Toolkit

/** Only on a Mac: every app has an icon of its own, not the folder that Java gives. */
class AppIconsTest {
    @Test fun appsHaveTheirOwnIcons() {
        assumeTrue(System.getProperty("os.name").startsWith("Mac"))
        // As in the app, which has its window by then.
        Toolkit.getDefaultToolkit()
        val apps = listOf("/System/Applications/Calculator.app", "/System/Applications/Mail.app", "/System/Applications/Notes.app", "/System/Applications/Utilities")
        val pictures = apps.map { app ->
            val icon = AppIcons.icon(app)
            assertTrue("No icon for $app: ${LogBus.lines.value.map { it.text }}", icon != null)
            val pixels = icon!!.toPixelMap()
            assertTrue("$app is empty", pixels.buffer.any { it ushr 24 != 0 })
            pixels.buffer.toList()
        }
        // The last one is a folder.
        assertEquals("Some look the same", apps.size, pictures.toSet().size)
        assertNull(AppIcons.icon("/Applications/Not there.app"))
    }
}
