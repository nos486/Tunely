package app.tunely.ui

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

/** The colors of Tunely, the same on the phone and on the Mac. */
object Palette {
    val Light = lightColorScheme(
        primary = Color(0xFF0E7490), onPrimary = Color.White, secondary = Color(0xFF0891B2),
        primaryContainer = Color(0xFFECFEFF), onPrimaryContainer = Color(0xFF155E75),
        secondaryContainer = Color(0xFFCFFAFE), onSecondaryContainer = Color(0xFF155E75),
        background = Color(0xFFF5F7F9), onBackground = Color(0xFF0F1720),
        surface = Color.White, onSurface = Color(0xFF0F1720), onSurfaceVariant = Color(0xFF5B6773),
        surfaceVariant = Color(0xFFE9EDF1), surfaceContainerLow = Color.White, surfaceContainer = Color.White, surfaceContainerHigh = Color.White,
        outline = Color(0xFFD1D5DB), outlineVariant = Color(0xFFE5E7EB), error = Color(0xFFDC2626),
    )

    val Dark = darkColorScheme(
        primary = Color(0xFF67E8F9), onPrimary = Color(0xFF06272E), secondary = Color(0xFF22D3EE),
        primaryContainer = Color(0xFF0B3440), onPrimaryContainer = Color(0xFFCFFAFE),
        secondaryContainer = Color(0xFF0B3440), onSecondaryContainer = Color(0xFFCFFAFE),
        background = Color(0xFF0B1016), onBackground = Color(0xFFE6EBF0),
        surface = Color(0xFF131A22), onSurface = Color(0xFFE6EBF0), onSurfaceVariant = Color(0xFF8E9BA8),
        surfaceVariant = Color(0xFF0E141B), surfaceContainerLow = Color(0xFF131A22), surfaceContainer = Color(0xFF18212B), surfaceContainerHigh = Color(0xFF18212B),
        outline = Color(0xFF374151), outlineVariant = Color(0xFF26303B), error = Color(0xFFF87171),
    )

    // Colors for a state, bright enough to read on either background.
    fun good(dark: Boolean) = if (dark) Color(0xFF34D399) else Color(0xFF0F8A4B)
    fun warn(dark: Boolean) = if (dark) Color(0xFFFBBF24) else Color(0xFFB45309)
    fun bad(dark: Boolean) = (if (dark) Dark else Light).error
    fun off(dark: Boolean) = if (dark) Color(0xFF64748B) else Color(0xFF94A3B8)

    /** What is sent, next to [androidx.compose.material3.ColorScheme.secondary] for what is received. */
    val Upload = Color(0xFF8B7CF6)
}
