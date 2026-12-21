package app.tunely.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val Mono = FontFamily.Monospace

object StatusColors {
    val Good = Color(0xFF15803D)
    val Warn = Color(0xFFB45309)
    val Bad = Color(0xFFB91C1C)
    val Off = Color(0xFF9CA3AF)
}

private val Light = lightColorScheme(
    primary = Color(0xFF0E7490),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFECFEFF),
    onPrimaryContainer = Color(0xFF155E75),
    secondaryContainer = Color(0xFFCFFAFE),
    onSecondaryContainer = Color(0xFF155E75),
    background = Color(0xFFF5F6F8),
    onBackground = Color(0xFF111827),
    surface = Color.White,
    onSurface = Color(0xFF111827),
    surfaceVariant = Color(0xFFEEF2F5),
    onSurfaceVariant = Color(0xFF4B5563),
    surfaceContainerLow = Color.White,
    surfaceContainer = Color.White,
    surfaceContainerHigh = Color.White,
    outline = Color(0xFFD1D5DB),
    outlineVariant = Color(0xFFE5E7EB),
    error = Color(0xFFB91C1C),
)

private val Dark = darkColorScheme(
    primary = Color(0xFF67E8F9),
    onPrimary = Color(0xFF083344),
    primaryContainer = Color(0xFF0B3440),
    onPrimaryContainer = Color(0xFFCFFAFE),
    secondaryContainer = Color(0xFF0B3440),
    onSecondaryContainer = Color(0xFFCFFAFE),
    background = Color(0xFF0B0F14),
    onBackground = Color(0xFFE5E7EB),
    surface = Color(0xFF141A21),
    onSurface = Color(0xFFE5E7EB),
    surfaceVariant = Color(0xFF1F2933),
    onSurfaceVariant = Color(0xFF9CA3AF),
    surfaceContainerLow = Color(0xFF141A21),
    surfaceContainer = Color(0xFF141A21),
    surfaceContainerHigh = Color(0xFF1A222B),
    outline = Color(0xFF374151),
    outlineVariant = Color(0xFF26303B),
    error = Color(0xFFF87171),
)

@Composable
fun TunelyTheme(mode: Int, content: @Composable () -> Unit) {
    val dark = when (mode) {
        1 -> false
        2 -> true
        else -> isSystemInDarkTheme()
    }
    MaterialTheme(
        colorScheme = if (dark) Dark else Light,
        typography = TunelyType,
        shapes = TunelyShapes,
        content = content,
    )
}

/**
 * One type scale for the whole app: small sizes, light weights, nothing bold.
 * Screens use these styles (or the [Ds] sizes) instead of picking their own.
 */
private fun style(size: Float, weight: FontWeight = FontWeight.Normal, line: Float = size * 1.38f, tracking: Float = 0f) =
    TextStyle(fontSize = size.sp, fontWeight = weight, lineHeight = line.sp, letterSpacing = tracking.sp)

private val TunelyType = Typography(
    displaySmall = style(26f, FontWeight.Light),
    headlineLarge = style(24f, FontWeight.Light),
    headlineMedium = style(21f, FontWeight.Normal),
    headlineSmall = style(17f, FontWeight.Medium),
    titleLarge = style(17f, FontWeight.Medium),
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
