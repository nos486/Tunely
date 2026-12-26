package app.tunely.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val Mono = FontFamily.Monospace

/** Colors for a state, for the theme that is on. */
object StatusColors {
    internal var dark by mutableStateOf(false)
    val Good: Color get() = Palette.good(dark)
    val Warn: Color get() = Palette.warn(dark)
    val Bad: Color get() = Palette.bad(dark)
    val Off: Color get() = Palette.off(dark)
}

@Composable
fun TunelyTheme(mode: Int, content: @Composable () -> Unit) {
    val dark = when (mode) {
        1 -> false
        2 -> true
        else -> isSystemInDarkTheme()
    }
    if (StatusColors.dark != dark) StatusColors.dark = dark
    MaterialTheme(
        colorScheme = if (dark) Palette.Dark else Palette.Light,
        typography = TunelyType,
        shapes = TunelyShapes,
        content = content,
    )
}

/**
 * One type scale for the whole app: small sizes, and SemiBold only for titles, as on the Mac.
 * Screens use these styles (or the [Ds] sizes) instead of picking their own.
 */
private fun style(size: Float, weight: FontWeight = FontWeight.Normal, line: Float = size * 1.38f, tracking: Float = 0f) =
    TextStyle(fontSize = size.sp, fontWeight = weight, lineHeight = line.sp, letterSpacing = tracking.sp)

private val TunelyType = Typography(
    displaySmall = style(26f, FontWeight.SemiBold),
    headlineLarge = style(24f, FontWeight.SemiBold),
    headlineMedium = style(21f, FontWeight.SemiBold),
    headlineSmall = style(17f, FontWeight.SemiBold),
    titleLarge = style(17f, FontWeight.SemiBold),
    titleMedium = style(14.5f, FontWeight.Medium),
    titleSmall = style(13f, FontWeight.Medium),
    bodyLarge = style(14f),
    bodyMedium = style(13f),
    bodySmall = style(11.5f),
    labelLarge = style(13f, FontWeight.Medium, tracking = 0.1f),
    labelMedium = style(11.5f, FontWeight.Medium, tracking = 0.2f),
    labelSmall = style(10.5f, FontWeight.Medium, tracking = 0.3f),
)

private val TunelyShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(6.dp),
    medium = RoundedCornerShape(10.dp),
    large = RoundedCornerShape(12.dp),
    extraLarge = RoundedCornerShape(16.dp),
)
