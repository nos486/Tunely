package app.tunely.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * A bar for each day, the last one at the right edge. A click on a day picks it, and the others
 * fade; [describe] says what a bar is, for those who can't see it.
 */
@Composable
fun DayBars(values: List<Long>, picked: Int?, color: Color, height: Dp, describe: (Int) -> String, onPick: (Int) -> Unit) {
    val top = (values.maxOrNull() ?: 0).coerceAtLeast(1)
    Row(Modifier.fillMaxWidth().height(height), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        values.forEachIndexed { i, v ->
            Box(
                Modifier.weight(1f).fillMaxHeight()
                    .semantics { contentDescription = describe(i) }
                    .clickable(remember { MutableInteractionSource() }, null) { onPick(i) },
                contentAlignment = Alignment.BottomCenter,
            ) {
                // A day with little still shows, and one with nothing is a faint line.
                val h = if (v == 0L) 1.dp else (height * (v.toFloat() / top)).coerceAtLeast(3.dp)
                Box(
                    Modifier.widthIn(max = 28.dp).fillMaxWidth().height(h).background(
                        color.copy(alpha = if (v == 0L) 0.25f else if (picked == null || picked == i) 1f else 0.35f),
                        RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp),
                    ),
                )
            }
        }
    }
}
