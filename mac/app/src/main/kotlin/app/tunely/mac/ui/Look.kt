package app.tunely.mac.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import app.tunely.ui.Palette
import app.tunely.ui.TnIcons

/*
 * The look of the Mac app: a sidebar and a page of cards with hairline edges, small type, one accent.
 * The colors are shared with the Android app (Palette), which has the same cards (app/…/ui/Kit.kt).
 */

/** Colors for a state, bright enough to read on either background. */
object Status {
    val Good: Color @Composable get() = Palette.good(!isLight)
    val Warn: Color @Composable get() = Palette.warn(!isLight)
    val Bad: Color @Composable get() = MaterialTheme.colorScheme.error
    val Off: Color @Composable get() = Palette.off(!isLight)
}

/** [mode] is 0 for the Mac's own, 1 for light, 2 for dark. */
@Composable
fun Look(mode: Int, content: @Composable () -> Unit) {
    val dark = if (mode == 0) isSystemInDarkTheme() else mode == 2
    val body = TextStyle(fontSize = 13.sp, lineHeight = 18.sp)
    MaterialTheme(if (dark) Palette.Dark else Palette.Light, typography = Typography(bodyLarge = body, bodyMedium = body, headlineSmall = body.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold))) {
        Surface(color = MaterialTheme.colorScheme.background, content = content)
    }
}

val isLight: Boolean @Composable get() = MaterialTheme.colorScheme.background.luminance() > 0.5f
val muted: Color @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant
val accent: Color @Composable get() = MaterialTheme.colorScheme.primary

/** Edges of cards, and lines between rows. */
val hairline: Color @Composable get() = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isLight) 0.09f else 0.07f)

/** Fields, tracks and quiet buttons on a card. */
val inset: Color @Composable get() = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isLight) 0.05f else 0.06f)

val Mono: FontFamily = FontFamily.Monospace

// ---- Pages ----

/** A page: its title and buttons stay, the rest scrolls unless it is a list of its own ([scroll] false). */
@Composable
fun PageFrame(
    title: String,
    subtitle: String = "",
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    scroll: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 28.dp, end = 28.dp, top = 30.dp, bottom = 16.dp).heightIn(min = 36.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (onBack != null) IconAction(TnIcons.Back, "Back", onClick = onBack)
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 20.sp, lineHeight = 25.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (subtitle.isNotEmpty()) Note(subtitle)
            }
            actions()
        }
        Column(
            Modifier.fillMaxSize().then(if (scroll) Modifier.verticalScroll(rememberScrollState()) else Modifier).padding(horizontal = 28.dp)
                .then(if (scroll) Modifier.padding(bottom = 28.dp) else Modifier),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}

/** In a page that doesn't scroll by itself: cards that do. */
@Composable
fun Scrolling(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)

/** A card. With [onClick], all of it is a button. */
@Composable
fun Panel(
    modifier: Modifier = Modifier,
    active: Boolean = false,
    onClick: (() -> Unit)? = null,
    padding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    val touch = remember { MutableInteractionSource() }
    val over by touch.collectIsHoveredAsState()
    Column(
        modifier.fillMaxWidth().clip(shape)
            .background(MaterialTheme.colorScheme.surface)
            .background(if (active) accent.copy(alpha = 0.07f) else if (over && onClick != null) inset.copy(alpha = 0.03f) else Color.Transparent)
            .border(1.dp, if (active) accent.copy(alpha = 0.35f) else hairline, shape)
            .then(if (onClick != null) Modifier.clickable(touch, null, onClick = onClick) else Modifier)
            .padding(padding),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        content = content,
    )
}

/** Rows in one card, with lines between them. */
@Composable
fun Rows(vararg rows: @Composable () -> Unit) {
    Panel(padding = PaddingValues(0.dp)) {
        Column {
            rows.forEachIndexed { i, row ->
                if (i > 0) Line()
                Box(Modifier.padding(horizontal = 16.dp, vertical = 11.dp)) { row() }
            }
        }
    }
}

@Composable
fun Line() = Box(Modifier.fillMaxWidth().height(1.dp).background(hairline))

@Composable
fun Note(text: String, color: Color = muted, lines: Int = Int.MAX_VALUE) =
    Text(text, fontSize = 12.sp, lineHeight = 16.5.sp, color = color, maxLines = lines, overflow = TextOverflow.Ellipsis)

@Composable
fun Heading(text: String) = Text(text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)

/** Over a group of cards. */
@Composable
fun Caption(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier.padding(top = 8.dp), fontSize = 12.sp, fontWeight = FontWeight.Medium, color = muted)

@Composable
fun Dot(color: Color, size: Dp = 8.dp) = Box(Modifier.size(size).background(color, CircleShape))

/** A short label on a tint of [color]. */
@Composable
fun Tag(text: String, color: Color = muted) = Text(
    text,
    Modifier.background(color.copy(alpha = 0.13f), RoundedCornerShape(6.dp)).padding(horizontal = 7.dp, vertical = 2.dp),
    fontSize = 11.sp, lineHeight = 15.sp, fontWeight = FontWeight.Medium, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis,
)

/** One of a few filters in a row. */
@Composable
fun Pill(text: String, on: Boolean, onClick: () -> Unit) = Text(
    text,
    Modifier.clip(CircleShape).background(if (on) accent.copy(alpha = 0.16f) else inset).clickable(role = Role.RadioButton, onClick = onClick).padding(horizontal = 12.dp, vertical = 6.dp),
    fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, color = if (on) accent else muted, maxLines = 1,
)

/** Something the user should know, on a tint of [color]. */
@Composable
fun Banner(text: String, color: Color, action: (@Composable () -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().background(color.copy(alpha = 0.11f), RoundedCornerShape(10.dp)).padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(text, Modifier.weight(1f), fontSize = 12.sp, lineHeight = 17.sp, color = color)
        action?.invoke()
    }
}

// ---- Buttons ----

/** [strong] is for the one thing most people come to a place for. */
@Composable
fun Action(text: String, strong: Boolean = false, enabled: Boolean = true, color: Color = MaterialTheme.colorScheme.onSurface, icon: ImageVector? = null, onClick: () -> Unit) {
    val touch = remember { MutableInteractionSource() }
    val over by touch.collectIsHoveredAsState()
    val ink = if (strong) MaterialTheme.colorScheme.onPrimary else color
    val fill = when {
        strong -> if (over) accent.copy(alpha = 0.88f) else accent
        else -> color.copy(alpha = if (over) 0.13f else 0.075f)
    }
    Row(
        Modifier.height(30.dp).alpha(if (enabled) 1f else 0.4f).clip(RoundedCornerShape(8.dp)).background(fill)
            .clickable(touch, null, enabled = enabled, role = Role.Button, onClick = onClick).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (icon != null) Icon(icon, null, Modifier.size(15.dp), tint = ink)
        Text(text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium, maxLines = 1, color = ink)
    }
}

@Composable
fun IconAction(icon: ImageVector, what: String, color: Color = muted, enabled: Boolean = true, onClick: () -> Unit) {
    val touch = remember { MutableInteractionSource() }
    val over by touch.collectIsHoveredAsState()
    Box(
        Modifier.size(30.dp).alpha(if (enabled) 1f else 0.4f).clip(RoundedCornerShape(8.dp)).background(if (over) inset else Color.Transparent)
            .semantics { contentDescription = what }.clickable(touch, null, enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, Modifier.size(17.dp), tint = color) }
}

class MenuChoice(val text: String, val note: String = "", val icon: ImageVector? = null, val color: Color = Color.Unspecified, val chosen: Boolean = false, val enabled: Boolean = true, val onClick: () -> Unit)

/** What [anchor] shows, and a menu of [choices] under it. Null in the list is a line. */
@Composable
fun MenuOf(choices: () -> List<MenuChoice?>, anchor: @Composable (open: () -> Unit) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        anchor { open = true }
        DropdownMenu(open, { open = false }, Modifier.widthIn(min = 200.dp, max = 380.dp).heightIn(max = 420.dp)) {
            if (open) choices().forEach { c ->
                if (c == null) {
                    Box(Modifier.padding(vertical = 4.dp)) { Line() }
                    return@forEach
                }
                val touch = remember { MutableInteractionSource() }
                val over by touch.collectIsHoveredAsState()
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 6.dp).clip(RoundedCornerShape(7.dp)).background(if (over) inset else Color.Transparent)
                        .clickable(touch, null, enabled = c.enabled) {
                            open = false
                            c.onClick()
                        }.padding(horizontal = 10.dp, vertical = 7.dp).alpha(if (c.enabled) 1f else 0.45f),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val ink = if (c.color == Color.Unspecified) MaterialTheme.colorScheme.onSurface else c.color
                    if (c.icon != null) Icon(c.icon, null, Modifier.size(16.dp), tint = if (c.color == Color.Unspecified) muted else c.color)
                    Column(Modifier.weight(1f)) {
                        Text(c.text, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (c.note.isNotEmpty()) Note(c.note, lines = 1)
                    }
                    if (c.chosen) Icon(TnIcons.Check, null, Modifier.size(15.dp), tint = accent)
                }
            }
        }
    }
}

// ---- Forms ----

@Composable
fun Field(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    hint: String = "",
    secret: Boolean = false,
    lines: Int = 1,
    icon: ImageVector? = null,
    mono: Boolean = lines > 1,
) {
    var shown by remember { mutableStateOf(false) }
    val touch = remember { MutableInteractionSource() }
    val focused by touch.collectIsFocusedAsState()
    Column(modifier, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        if (label.isNotEmpty()) Text(label, fontSize = 12.sp, lineHeight = 16.sp, color = muted)
        val style = TextStyle(fontSize = if (mono) 12.sp else 13.sp, lineHeight = 18.sp, color = LocalContentColor.current, fontFamily = if (mono) Mono else FontFamily.Default)
        BasicTextField(
            value, onChange,
            singleLine = lines == 1,
            textStyle = style,
            interactionSource = touch,
            cursorBrush = SolidColor(accent),
            visualTransformation = if (secret && !shown) PasswordVisualTransformation() else VisualTransformation.None,
            decorationBox = { inner ->
                val shape = RoundedCornerShape(8.dp)
                Row(
                    Modifier.fillMaxWidth().then(if (lines == 1) Modifier.height(34.dp) else Modifier.heightIn(min = (lines * 18 + 18).dp, max = 320.dp))
                        .background(inset, shape).border(1.dp, if (focused) accent.copy(alpha = 0.6f) else Color.Transparent, shape)
                        .padding(horizontal = 10.dp, vertical = if (lines == 1) 0.dp else 8.dp),
                    verticalAlignment = if (lines == 1) Alignment.CenterVertically else Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (icon != null) Icon(icon, null, Modifier.size(15.dp), tint = muted)
                    Box(Modifier.weight(1f)) {
                        if (value.isEmpty()) Text(hint, style = style, color = muted.copy(alpha = 0.65f))
                        inner()
                    }
                    if (secret && value.isNotEmpty()) Text(if (shown) "Hide" else "Show", Modifier.clickable { shown = !shown }, fontSize = 11.5.sp, color = accent)
                }
            },
        )
    }
}

/** A few choices side by side. */
@Composable
fun <T> Choice(options: List<Pair<T, String>>, chosen: T, onChoose: (T) -> Unit) {
    Row(Modifier.background(inset, RoundedCornerShape(8.dp)).padding(2.dp)) {
        options.forEach { (value, text) ->
            val on = value == chosen
            Box(
                Modifier.height(26.dp).clip(RoundedCornerShape(6.dp))
                    .background(if (!on) Color.Transparent else if (isLight) Color.White else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f))
                    .clickable(role = Role.RadioButton) { onChoose(value) }.padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) { Text(text, fontSize = 12.sp, fontWeight = if (on) FontWeight.Medium else FontWeight.Normal, color = if (on) MaterialTheme.colorScheme.onSurface else muted) }
        }
    }
}

@Composable
fun Switch(on: Boolean, onChange: (Boolean) -> Unit) {
    val track by animateColorAsState(if (on) (if (isLight) MaterialTheme.colorScheme.secondary else Color(0xFF0E8CA8)) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f))
    val knob by animateDpAsState(if (on) 16.dp else 2.dp)
    Box(Modifier.size(DpSize(36.dp, 22.dp)).background(track, CircleShape).toggleable(on, role = Role.Switch, onValueChange = onChange), contentAlignment = Alignment.CenterStart) {
        Box(Modifier.offset(x = knob).size(18.dp).background(Color.White, CircleShape))
    }
}

@Composable
fun Toggle(title: String, text: String, on: Boolean, onChange: (Boolean) -> Unit) = Setting(title, text) { Switch(on, onChange) }

/** A title and what it means, with something to change it at the end. */
@Composable
fun Setting(title: String, text: String = "", color: Color = muted, end: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(title, fontWeight = FontWeight.Medium)
            if (text.isNotEmpty()) Note(text, color)
        }
        end()
    }
}

/** One of several things to choose from, with a line about each. With an [icon], the mark is at the end. */
@Composable
fun Option(title: String, text: String, on: Boolean, icon: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Row(
        Modifier.fillMaxWidth().clip(shape).background(if (on) accent.copy(alpha = 0.09f) else inset).border(1.dp, if (on) accent.copy(alpha = 0.4f) else Color.Transparent, shape)
            .clickable(role = Role.RadioButton, onClick = onClick).padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val mark = @Composable { Box(Modifier.size(16.dp).border(1.5.dp, if (on) accent else muted.copy(alpha = 0.5f), CircleShape), contentAlignment = Alignment.Center) { if (on) Dot(accent) } }
        if (icon != null) icon() else mark()
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium)
            if (text.isNotEmpty()) Note(text)
        }
        if (icon != null) mark()
    }
}

/** A window over the window. */
@Composable
fun Sheet(title: String, onClose: () -> Unit, buttons: @Composable RowScope.() -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = onClose) { SheetCard(title, buttons, content) }
}

@Composable
fun SheetCard(title: String, buttons: @Composable RowScope.() -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
        Column(
            Modifier.widthIn(min = 320.dp, max = 480.dp).clip(shape).background(MaterialTheme.colorScheme.surfaceContainerHigh).border(1.dp, hairline, shape).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(title, fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold)
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), content = buttons)
        }
    }
}

/** A titled run of [rows] in a list of a page that looks like one card. Nothing when there are none. */
fun <T> LazyListScope.group(title: String, rows: List<T>, id: (T) -> Any, row: @Composable (T) -> Unit) {
    if (rows.isEmpty()) return
    item(key = "title $title") { Box(Modifier.padding(top = 6.dp, bottom = 6.dp)) { if (title.isNotBlank()) Caption(title) } }
    itemsIndexed(rows, key = { _, r -> id(r) }) { i, r ->
        val up = if (i == 0) 12.dp else 0.dp
        val down = if (i == rows.lastIndex) 12.dp else 0.dp
        val shape = RoundedCornerShape(up, up, down, down)
        // The edge of the whole card: each row draws its part, and the lines between are where two meet.
        Column(Modifier.fillMaxWidth().clip(shape).background(hairline).padding(start = 1.dp, end = 1.dp, top = if (i == 0) 1.dp else 0.dp, bottom = 1.dp)) {
            val inner = RoundedCornerShape((up - 1.dp).coerceAtLeast(0.dp), (up - 1.dp).coerceAtLeast(0.dp), (down - 1.dp).coerceAtLeast(0.dp), (down - 1.dp).coerceAtLeast(0.dp))
            Box(Modifier.clip(inner).background(MaterialTheme.colorScheme.surface)) { row(r) }
        }
    }
}

/** In [Rows], leads to another page. */
@Composable
fun Lead(icon: ImageVector, title: String, text: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(remember { MutableInteractionSource() }, null, role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = accent)
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (text.isNotEmpty()) Note(text, lines = 1)
        }
        Icon(TnIcons.ChevronDown, null, Modifier.size(16.dp).rotate(-90f), tint = muted)
    }
}

/** For [Modifier.hoverable] rows that show more while the pointer is on them. */
@Composable
fun rememberHover(): Pair<Modifier, Boolean> {
    val touch = remember { MutableInteractionSource() }
    val over by touch.collectIsHoveredAsState()
    return Modifier.hoverable(touch) to over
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
