package app.tunely.ui

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

/** This list with the item at [from] at [to]. */
fun <T> List<T>.moved(from: Int, to: Int): List<T> = toMutableList().apply { add(to, removeAt(from)) }

/**
 * Rows of the same height that can be put in another order. [row] gets the handle to drag it by.
 * [onOrder] is told once the row is let go.
 */
@Composable
fun <T> Reorderable(items: List<T>, id: (T) -> String, name: (T) -> String, onOrder: (List<T>) -> Unit, handleSize: Dp = 38.dp, row: @Composable (index: Int, item: T, handle: @Composable () -> Unit) -> Unit) {
    var list by remember(items) { mutableStateOf(items) }
    var held by remember(items) { mutableStateOf<String?>(null) }
    var shift by remember(items) { mutableFloatStateOf(0f) }
    var height by remember { mutableIntStateOf(0) }
    val done by rememberUpdatedState(onOrder)
    Column {
        list.forEachIndexed { index, item ->
            val key = id(item)
            key(key) {
                val on = held == key
                Box(
                    Modifier.zIndex(if (on) 1f else 0f).graphicsLayer {
                        translationY = if (on) shift else 0f
                        alpha = if (on) 0.85f else 1f
                    }.onSizeChanged { height = it.height },
                ) {
                    row(index, item) {
                        Box(
                            Modifier.size(handleSize)
                                .semantics {
                                    contentDescription = "Move ${name(item)}"
                                    customActions = listOfNotNull(
                                        if (index > 0) CustomAccessibilityAction("Move up") { done(list.moved(index, index - 1)); true } else null,
                                        if (index < list.lastIndex) CustomAccessibilityAction("Move down") { done(list.moved(index, index + 1)); true } else null,
                                    )
                                }
                                .pointerInput(items) {
                                    detectDragGestures(
                                        onDragStart = {
                                            held = key
                                            shift = 0f
                                        },
                                        onDragEnd = {
                                            held = null
                                            if (list != items) done(list)
                                        },
                                        onDragCancel = {
                                            held = null
                                            list = items
                                        },
                                    ) { change, by ->
                                        change.consume()
                                        shift += by.y
                                        val at = list.indexOfFirst { id(it) == key }
                                        if (height > 0 && shift > height / 2 && at < list.lastIndex) {
                                            list = list.moved(at, at + 1)
                                            shift -= height
                                        } else if (height > 0 && shift < -height / 2 && at > 0) {
                                            list = list.moved(at, at - 1)
                                            shift += height
                                        }
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) { Icon(TnIcons.Grip, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }
            }
        }
    }
}
