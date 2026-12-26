package app.tunely.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.unit.dp
import app.tunely.service.Phase
import app.tunely.service.TunnelStatus
import kotlinx.coroutines.delay

/** Where the lanes start; left of that are the device and the lines to them. */
private val LINES = 82.dp
private val DEVICE = 44.dp

/**
 * The phone or the Mac, and a line from it to every way that its traffic takes. Dots run along a line
 * while something is sent or received there. It is whole but faint while nothing is, and dashed while nothing can be.
 */
@Composable
fun RouteGraph(
    lanes: List<Lane>,
    statuses: Map<String, TunnelStatus>,
    /** The VPN is up. While it isn't, the lanes tell what would be. */
    on: Boolean,
    device: ImageVector,
    deviceName: String,
    /** Bytes a second that take this way now. */
    rate: (Lane) -> Long,
    /** Draws the dots. False while nobody sees the graph, which would be drawn all the time. */
    moves: Boolean = true,
    /** One way, in the look of the app. The line ends at the middle of its [Modifier]. */
    card: @Composable (Lane, LaneLook, Modifier) -> Unit,
) {
    val middles = remember { mutableStateMapOf<String, Float>() }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val accent = MaterialTheme.colorScheme.primary
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val hairline = MaterialTheme.colorScheme.onSurface.copy(alpha = if (dark) 0.07f else 0.09f)
    val looks = lanes.map { it to lookOf(it, statuses, on, accent, dark, rate(it)) }
    val run = remember { mutableFloatStateOf(0f) }
    // With pauses, not with every frame of the screen: at up to 120 a second, that would cost battery
    // for dots that move this slowly.
    if (moves && looks.any { it.second.busy }) LaunchedEffect(Unit) {
        while (true) {
            delay(STEP_MS)
            run.floatValue = (run.floatValue + STEP_MS / ROUND_MS) % 1f
        }
    }

    Box(Modifier.fillMaxWidth()) {
        Canvas(Modifier.matchParentSize()) {
            val from = Offset(DEVICE.toPx(), size.height / 2)
            // The ones that stand out are drawn last, over the others where they leave together.
            looks.sortedBy { (_, l) -> if (l.busy) 2 else if (l.flows) 1 else 0 }.forEach { (lane, look) ->
                val y = middles[lane.key] ?: return@forEach
                link(from, Offset(LINES.toPx(), y), look, run)
            }
        }
        Box(
            Modifier.align(Alignment.CenterStart).size(DEVICE).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .border(1.5.dp, if (on) accent.copy(alpha = 0.6f) else hairline, CircleShape),
            contentAlignment = Alignment.Center,
        ) { Icon(device, deviceName, Modifier.size(22.dp), tint = if (on) accent else muted) }
        Column(Modifier.padding(start = LINES), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            looks.forEach { (lane, look) ->
                card(lane, look, Modifier.onPlaced { middles[lane.key] = it.positionInParent().y + it.size.height / 2f })
            }
        }
    }
}

/** How a way looks: [flows] while traffic can take it, [closed] when it leads nowhere. [rate] is what takes it now, in bytes a second. */
class LaneLook(val color: Color, val flows: Boolean, val closed: Boolean, val icon: ImageVector?, val rate: Long = 0) {
    /** Not for the few bytes that only keep a connection open. */
    val busy: Boolean get() = flows && rate >= BUSY

    /** How strong its card stands out: the background, and the line around it. */
    val strength: Pair<Float, Float> get() = if (busy || closed) 0.08f to 0.35f else if (flows) 0.05f to 0.2f else 0.03f to 0.15f
}

private const val BUSY = 1_024L
private const val STEP_MS = 40L
private const val ROUND_MS = 2_600f

private fun lookOf(lane: Lane, statuses: Map<String, TunnelStatus>, on: Boolean, accent: Color, dark: Boolean, rate: Long): LaneLook {
    val up = statuses[lane.profile?.id]?.phase == Phase.CONNECTED
    return when (lane.kind) {
        LaneKind.DIRECT -> LaneLook(Palette.good(dark), flows = lane.who != NOTHING, closed = false, TnIcons.Globe, rate)
        LaneKind.BLOCKED -> LaneLook(Palette.bad(dark), flows = false, closed = true, TnIcons.Close)
        LaneKind.PROXY -> LaneLook(accent, flows = up, closed = false, null, rate)
        else -> LaneLook(accent, flows = on && up && lane.who != NOTHING, closed = false, null, rate)
    }
}

private const val NOTHING = "Nothing now"
private const val DOTS = 3

private fun DrawScope.link(from: Offset, to: Offset, look: LaneLook, run: State<Float>) {
    val bend = (to.x - from.x) * 0.6f
    val end = if (look.closed) to.copy(x = to.x - 10.dp.toPx()) else to
    val path = Path().apply {
        moveTo(from.x, from.y)
        cubicTo(from.x + bend, from.y, end.x - bend, end.y, end.x, end.y)
    }
    if (!look.flows) {
        val dash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))
        drawPath(path, look.color.copy(alpha = 0.45f), style = Stroke(1.5.dp.toPx(), pathEffect = dash))
        if (look.closed) {
            val r = 4.dp.toPx()
            val c = end.copy(x = end.x + r)
            drawLine(look.color, c - Offset(r, r), c + Offset(r, r), 2.dp.toPx(), StrokeCap.Round)
            drawLine(look.color, c + Offset(-r, r), c + Offset(r, -r), 2.dp.toPx(), StrokeCap.Round)
        }
        return
    }
    if (!look.busy) return drawPath(path, look.color.copy(alpha = 0.3f), style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
    drawPath(path, look.color.copy(alpha = 0.16f), style = Stroke(7.dp.toPx(), cap = StrokeCap.Round))
    drawPath(path, look.color.copy(alpha = 0.75f), style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
    val way = PathMeasure().apply { setPath(path, false) }
    repeat(DOTS) { i ->
        val at = (run.value + i / DOTS.toFloat()) % 1f
        drawCircle(look.color, 2.6.dp.toPx(), way.getPosition(at * way.length))
    }
}
