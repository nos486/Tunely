package app.tunely.mac.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/*
 * The look of the Android app (app/…/ui/Theme.kt and Kit.kt), for a window: no borders, faint fills
 * of the accent, small light type, and a dot of color for the state.
 */

/** Colors for a state, bright enough to read on either background. */
object Status {
    val Good: Color @Composable get() = pick(0xFF15803D, 0xFF4ADE80)
    val Warn: Color @Composable get() = pick(0xFFB45309, 0xFFFBBF24)
    val Bad: Color @Composable get() = MaterialTheme.colorScheme.error
    val Off = Color(0xFF9CA3AF)

    @Composable
    private fun pick(light: Long, dark: Long) = Color(if (MaterialTheme.colorScheme.background.luminance() > 0.5f) light else dark)
}

private val Light = lightColorScheme(
    primary = Color(0xFF0E7490), onPrimary = Color.White,
    background = Color(0xFFF5F6F8), onBackground = Color(0xFF111827),
    surface = Color.White, onSurface = Color(0xFF111827), onSurfaceVariant = Color(0xFF4B5563),
    surfaceContainerHigh = Color.White, error = Color(0xFFDC2626),
)

private val Dark = darkColorScheme(
    primary = Color(0xFF67E8F9), onPrimary = Color(0xFF083344),
    background = Color(0xFF0B0F14), onBackground = Color(0xFFE5E7EB),
    surface = Color(0xFF141A21), onSurface = Color(0xFFE5E7EB), onSurfaceVariant = Color(0xFF9CA3AF),
    surfaceContainerHigh = Color(0xFF1A222B), error = Color(0xFFF87171),
)

/** [mode] is 0 for the Mac's own, 1 for light, 2 for dark. */
@Composable
fun Look(mode: Int, content: @Composable () -> Unit) {
    val dark = if (mode == 0) isSystemInDarkTheme() else mode == 2
    val body = TextStyle(fontSize = 13.sp, lineHeight = 18.sp)
    MaterialTheme(if (dark) Dark else Light, typography = Typography(bodyLarge = body, bodyMedium = body, headlineSmall = body.copy(fontSize = 16.sp, fontWeight = FontWeight.Medium))) {
        Surface(color = MaterialTheme.colorScheme.background, content = content)
    }
}

val muted: Color @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant
private val accent: Color @Composable get() = MaterialTheme.colorScheme.primary

@Composable
fun Panel(modifier: Modifier = Modifier, active: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.fillMaxWidth().background(accent.copy(alpha = if (active) 0.14f else 0.06f), RoundedCornerShape(12.dp)).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

@Composable
fun Note(text: String, color: Color = muted) = Text(text, fontSize = 11.5.sp, lineHeight = 16.sp, color = color)

@Composable
fun Heading(text: String) = Text(text, fontSize = 15.sp, fontWeight = FontWeight.Medium)

@Composable
fun Dot(color: Color) = Box(Modifier.size(8.dp).background(color, CircleShape))

/** [strong] is for the one thing most people come to a place for. */
@Composable
fun Action(text: String, strong: Boolean = false, enabled: Boolean = true, color: Color = accent, onClick: () -> Unit) {
    Box(
        Modifier.height(28.dp).alpha(if (enabled) 1f else 0.45f).clip(RoundedCornerShape(8.dp))
            .background(if (strong) accent else color.copy(alpha = 0.10f))
            .clickable(enabled = enabled, onClick = onClick).padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, color = if (strong) MaterialTheme.colorScheme.onPrimary else color)
    }
}

@Composable
fun Field(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    hint: String = "",
    secret: Boolean = false,
    lines: Int = 1,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Note(label)
        val style = TextStyle(fontSize = 13.sp, color = LocalContentColor.current, fontFamily = if (lines > 1) FontFamily.Monospace else FontFamily.Default)
        BasicTextField(
            value, onChange,
            singleLine = lines == 1,
            textStyle = style,
            cursorBrush = SolidColor(accent),
            visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
            decorationBox = { inner ->
                Box(
                    Modifier.fillMaxWidth().heightIn(min = 34.dp, max = if (lines == 1) 34.dp else (lines * 18).dp)
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    if (value.isEmpty()) Text(hint, style = style, color = muted.copy(alpha = 0.7f))
                    inner()
                }
            },
        )
    }
}

/** A few choices side by side. */
@Composable
fun <T> Choice(options: List<Pair<T, String>>, chosen: T, onChoose: (T) -> Unit) {
    Row(Modifier.background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f), RoundedCornerShape(8.dp)).padding(2.dp)) {
        options.forEach { (value, text) ->
            val on = value == chosen
            Box(
                Modifier.height(26.dp).clip(RoundedCornerShape(6.dp)).background(if (on) accent.copy(alpha = 0.18f) else Color.Transparent)
                    .clickable { onChoose(value) }.padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) { Text(text, fontSize = 12.sp, fontWeight = if (on) FontWeight.Medium else FontWeight.Normal, color = if (on) accent else muted) }
        }
    }
}

@Composable
fun Toggle(title: String, text: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium)
            Note(text)
        }
        Switch(on, onChange, Modifier.scale(0.75f))
    }
}

/** Tunely's mark: two arches, one inside the other. */
object TunnelIcon {
    @Composable
    fun painter(color: Color = Color(0xFF0E7490)): Painter = rememberVectorPainter(
        ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f).apply {
            listOf("M3 21V12a9 9 0 0 1 18 0v9", "M8 21v-8a4 4 0 0 1 8 0v8").forEach {
                addPath(addPathNodes(it), stroke = SolidColor(color), strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round)
            }
        }.build(),
    )
}
