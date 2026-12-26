package app.tunely.mac

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import app.tunely.data.LogBus
import java.awt.Image
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/**
 * The apps' own icons, as Finder shows them. Java's public ways to a file's icon give every app the same
 * folder, so this asks macOS itself, with a class that Java keeps for its own use (it is opened in
 * app/build.gradle.kts).
 */
object AppIcons {
    /** Sharp at 44 points on a Retina screen. */
    private const val PX = 96

    private val icons = ConcurrentHashMap<String, Optional<ImageBitmap>>()
    @Volatile private var told = false

    /** Reads an icon. The tests, which also run where there is no macOS, have their own. */
    @Volatile var read: (String) -> ImageBitmap? = ::fromMac

    /** What [icon] found before. */
    fun cached(app: String): ImageBitmap? = icons[app]?.orElse(null)

    /** Null when [app] is not there any more, or is no app. Slow the first time: not in the thread that draws. */
    fun icon(app: String): ImageBitmap? = icons.getOrPut(app) { Optional.ofNullable(read(app)) }.orElse(null)

    private fun fromMac(app: String): ImageBitmap? {
        if (app == AppMeter.SYSTEM || !app.startsWith("/") || !File(app).exists()) return null
        return try {
            val creator = Class.forName("sun.lwawt.macosx.CImage").getMethod("getCreator").invoke(null)
            val size = Int::class.javaPrimitiveType
            val image = creator.javaClass.getMethod("createImageOfFile", String::class.java, size, size).invoke(creator, app, PX, PX) as? Image ?: return null
            BufferedImage(PX, PX, BufferedImage.TYPE_INT_ARGB).also { b ->
                b.createGraphics().apply {
                    setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
                    drawImage(image, 0, 0, PX, PX, null)
                    dispose()
                }
            }.toComposeImageBitmap()
        } catch (e: Throwable) {
            if (!told) LogBus.w(null, "The icons of apps can't be shown: ${e.cause ?: e}")
            told = true
            null
        }
    }
}
