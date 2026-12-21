@file:OptIn(ExperimentalMaterial3Api::class)

package app.tunely.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/*
 * Tunely's design system.
 *
 * Rules, in short:
 *  - No borders. A surface is told apart by a translucent fill of the accent color, never a stroke.
 *  - Tight: 6–12 dp gaps, 10–12 dp corners, 32–36 dp controls.
 *  - Light type: Normal for text, Medium for names and labels. Nothing bold.
 *  - Status is color plus a dot or a tag, not symbols.
 * Screens build from the pieces in this file instead of Material's Card, Outlined* and Segmented*.
 */

/** Sizes. Every gap, corner and control height in the app comes from here. */
object Ds {
    val gapXs = 2.dp
    val gapS = 4.dp
    val gapM = 6.dp
    val gapL = 8.dp
    val gapXl = 12.dp
    val screen = 12.dp

    val radiusS = 6.dp
    val radiusM = 10.dp
    val radiusL = 12.dp

    val control = 36.dp
    val controlSmall = 30.dp
    val topBar = 52.dp

    val textTitle = 15.sp
    val textName = 13.5.sp
    val textBody = 13.sp
    val textMeta = 11.5.sp
    val textTag = 10.5.sp
    val textMono = 11.sp
}

/** Translucent fills used in place of borders. Each one reads on both themes. */
object Fill {
    /** A card or section: a faint wash of the accent. */
    val panel: Color @Composable get() = MaterialTheme.colorScheme.primary.copy(alpha = 0.07f)
    /** Something that is on, selected or running. */
    val active: Color @Composable get() = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
    /** Inputs, tracks and chips inside a panel. */
    val inset: Color @Composable get() = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)
    val good: Color get() = StatusColors.Good.copy(alpha = 0.13f)
    val warn: Color get() = StatusColors.Warn.copy(alpha = 0.14f)
    val bad: Color get() = StatusColors.Bad.copy(alpha = 0.12f)
}

/** A borderless card. Clickable when [onClick] is set. */
@Composable
fun Panel(
    modifier: Modifier = Modifier,
    color: Color = Fill.panel,
    onClick: (() -> Unit)? = null,
    padding: PaddingValues = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
    spacing: Dp = Ds.gapL,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(Ds.radiusL)
    val base = modifier.fillMaxWidth()
    val inner: @Composable () -> Unit = {
        Column(Modifier.padding(padding), verticalArrangement = Arrangement.spacedBy(spacing), content = content)
    }
    if (onClick != null) Surface(onClick = onClick, modifier = base, shape = shape, color = color, content = inner)
    else Surface(modifier = base, shape = shape, color = color, content = inner)
}

/** Small caption over a group: sentence case, muted. */
@Composable
fun Caption(text: String, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(text, modifier = modifier, fontSize = Ds.textMeta, fontWeight = FontWeight.Medium, color = color)
}

enum class Tone { Neutral, Accent, Solid, Good, Warn, Bad }

/** A short label on a colored fill. */
@Composable
fun Tag(text: String, tone: Tone = Tone.Neutral, mono: Boolean = false, modifier: Modifier = Modifier) {
    val (bg, fg) = toneColors(tone)
    Text(
        text,
        modifier = modifier
            .background(bg, RoundedCornerShape(Ds.radiusS))
            .padding(horizontal = 6.dp, vertical = 2.dp),
        fontSize = Ds.textTag,
        fontWeight = FontWeight.Medium,
        fontFamily = if (mono) Mono else null,
        color = fg,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun toneColors(tone: Tone): Pair<Color, Color> {
    val cs = MaterialTheme.colorScheme
    return when (tone) {
        Tone.Neutral -> Fill.inset to cs.onSurfaceVariant
        Tone.Accent -> Fill.active to cs.primary
        Tone.Solid -> cs.primary to cs.onPrimary
        Tone.Good -> Fill.good to StatusColors.Good
        Tone.Warn -> Fill.warn to StatusColors.Warn
        Tone.Bad -> Fill.bad to StatusColors.Bad
    }
}

enum class ButtonKind { Primary, Tonal, Ghost, Danger }

/** The one button. Flat, no border; [kind] picks the fill. */
@Composable
fun DsButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    kind: ButtonKind = ButtonKind.Tonal,
    small: Boolean = false,
    content: @Composable RowScope.() -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val (bg, fg) = when (kind) {
        ButtonKind.Primary -> cs.primary to cs.onPrimary
        ButtonKind.Tonal -> Fill.active to cs.primary
        ButtonKind.Ghost -> Color.Transparent to cs.primary
        ButtonKind.Danger -> Fill.bad to StatusColors.Bad
    }
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = if (small) Ds.controlSmall else Ds.control).alpha(if (enabled) 1f else 0.4f),
        shape = RoundedCornerShape(Ds.radiusM),
        color = bg,
        contentColor = fg,
    ) {
        ProvideTextStyle(MaterialTheme.typography.labelLarge.copy(fontSize = if (small) 12.sp else 13.sp)) {
            Row(
                Modifier.padding(horizontal = if (small) 10.dp else 14.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
                content = content,
            )
        }
    }
}

@Composable
fun PrimaryButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) =
    DsButton(onClick, modifier, enabled, ButtonKind.Primary, content = content)

@Composable
fun TonalButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) =
    DsButton(onClick, modifier, enabled, ButtonKind.Tonal, content = content)

@Composable
fun GhostButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) =
    DsButton(onClick, modifier, enabled, ButtonKind.Ghost, small = true, content = content)

@Composable
fun DangerButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) =
    DsButton(onClick, modifier, enabled, ButtonKind.Danger, content = content)

/** A square icon button. [filled] gives it the accent wash. */
@Composable
fun IconAction(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    filled: Boolean = false,
    size: Dp = Ds.control,
) {
    Box(
        modifier
            .size(size)
            .background(if (filled) Fill.active else Color.Transparent, RoundedCornerShape(Ds.radiusM))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(bounded = false, radius = size / 2),
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription, tint = if (filled) MaterialTheme.colorScheme.primary else tint, modifier = Modifier.size(18.dp))
    }
}

/** A text input on a tinted fill, with no outline and no underline. */
@Composable
fun Field(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: (@Composable () -> Unit)? = null,
    placeholder: (@Composable () -> Unit)? = null,
    supportingText: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    singleLine: Boolean = false,
    textStyle: TextStyle = TextStyle.Default,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
) {
    val fill = Fill.inset
    TextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        label = label,
        placeholder = placeholder,
        supportingText = supportingText,
        trailingIcon = trailingIcon,
        singleLine = singleLine,
        textStyle = MaterialTheme.typography.bodyLarge.merge(textStyle),
        keyboardOptions = keyboardOptions,
        visualTransformation = visualTransformation,
        shape = RoundedCornerShape(Ds.radiusM),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = Fill.active,
            unfocusedContainerColor = fill,
            disabledContainerColor = fill,
            errorContainerColor = Fill.bad,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            disabledIndicatorColor = Color.Transparent,
            errorIndicatorColor = Color.Transparent,
        ),
    )
}

/** Pick one of a few options: a tinted track with the chosen one lifted out. */
@Composable
fun Segmented(options: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier
            .fillMaxWidth()
            .background(Fill.inset, RoundedCornerShape(Ds.radiusM))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        options.forEachIndexed { i, label ->
            val on = i == selected
            val bg by animateColorAsState(if (on) MaterialTheme.colorScheme.surface else Color.Transparent, label = "seg")
            Box(
                Modifier
                    .weight(1f)
                    .height(30.dp)
                    .background(bg, RoundedCornerShape(Ds.radiusM - 2.dp))
                    .clickable(role = Role.RadioButton) { onSelect(i) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    fontSize = 12.5.sp,
                    fontWeight = if (on) FontWeight.Medium else FontWeight.Normal,
                    color = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** A small on/off switch with no outline. */
@Composable
fun Toggle(checked: Boolean, onCheckedChange: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    val track by animateColorAsState(if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f), label = "track")
    val knob by animateDpAsState(if (checked) 16.dp else 2.dp, label = "knob")
    Box(
        modifier
            .size(width = 34.dp, height = 20.dp)
            .background(track, CircleShape)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .offset(x = knob)
                .size(16.dp)
                .background(if (checked) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant, CircleShape),
        )
    }
}

/** A filter pill: tinted when chosen, faint otherwise. */
@Composable
fun Pill(text: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        text,
        modifier = Modifier
            .background(if (selected) Fill.active else Fill.inset, CircleShape)
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        fontSize = 12.sp,
        fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
    )
}

/**
 * The top bar for every screen. Compact: 52 dp, a quiet title, icons on the right.
 * [onBack] adds a back arrow; [onClose] a cross instead.
 */
@Composable
fun DsTopBar(
    title: String,
    onBack: (() -> Unit)? = null,
    onClose: (() -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .height(Ds.topBar)
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when {
            onBack != null -> IconAction(TnIcons.Back, "Back", onBack, tint = MaterialTheme.colorScheme.onSurface)
            onClose != null -> IconAction(TnIcons.Close, "Cancel", onClose, tint = MaterialTheme.colorScheme.onSurface)
            else -> Spacer(Modifier.width(6.dp))
        }
        leading?.invoke()
        Text(
            title,
            modifier = Modifier.weight(1f).padding(start = 6.dp),
            fontSize = Ds.textTitle,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Ds.gapS),
                modifier = Modifier.padding(end = 4.dp),
                content = actions,
            )
        }
    }
}

/** A row with a title, an optional line under it, and something on the right. */
@Composable
fun ListRow(
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
        if (leading != null) {
            leading()
            Spacer(Modifier.width(10.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(title, fontSize = Ds.textBody, fontWeight = FontWeight.Medium)
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant, lineHeight = 15.sp)
            }
        }
        if (trailing != null) {
            Spacer(Modifier.width(8.dp))
            trailing()
        }
    }
}

/** A colored note: a fill and text, no icon, no border. */
@Composable
fun Note(text: String, tone: Tone = Tone.Warn, modifier: Modifier = Modifier, action: (@Composable () -> Unit)? = null) {
    val (bg, fg) = toneColors(tone)
    Row(
        modifier
            .fillMaxWidth()
            .background(bg, RoundedCornerShape(Ds.radiusM))
            .padding(start = 12.dp, end = if (action != null) 4.dp else 12.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, color = fg, fontSize = 12.sp, lineHeight = 16.sp, modifier = Modifier.weight(1f))
        action?.invoke()
    }
}
