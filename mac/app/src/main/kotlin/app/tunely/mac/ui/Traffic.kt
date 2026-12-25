package app.tunely.mac.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import app.tunely.service.TunnelStatus

/** Bytes a second. */
data class Speed(val up: Long, val down: Long)

/** How fast each connection was in the last minute, as long as the window was open. */
object Traffic {
    const val SECONDS = 60
    private class Seen(val at: Long, val since: Long, val sent: Long, val received: Long)

    private val before = HashMap<String, Seen>()
    private val speeds = mutableStateMapOf<String, List<Speed>>()

    /** The newest last. */
    fun of(id: String?): List<Speed> = speeds[id].orEmpty()

    private var from = 0L

    /** After a time without samples. The bytes are not counted then either, so those from before [now] would make a peak. */
    fun restart(now: Long = System.currentTimeMillis()) {
        from = now
        before.clear()
        speeds.clear()
    }

    fun sample(statuses: Map<String, TunnelStatus>, now: Long = System.currentTimeMillis()) {
        statuses.forEach { (id, s) ->
            if (s.countedAt < from) return@forEach
            val old = before.put(id, Seen(now, s.since, s.sent, s.received))
            if (s.proxyPort == 0) {
                speeds.remove(id)
                return@forEach
            }
            // Counted from zero again after every new connection.
            val ms = (now - (old?.at ?: now)).takeIf { it > 0 } ?: return@forEach
            val new = old!!.since != s.since
            val up = (s.sent - if (new) 0 else old.sent).coerceAtLeast(0) * 1000 / ms
            val down = (s.received - if (new) 0 else old.received).coerceAtLeast(0) * 1000 / ms
            speeds[id] = (of(id) + Speed(up, down)).takeLast(SECONDS)
        }
    }
}

/** A line for [values], the newest at the right edge, over a tint that fades away. */
@Composable
fun Sparkline(values: List<Long>, color: Color, modifier: Modifier) = Canvas(modifier) {
    val line = 1.5.dp.toPx()
    val top = (values.maxOrNull() ?: 0).coerceAtLeast(1)
    val step = size.width / (Traffic.SECONDS - 1)
    val all = List(Traffic.SECONDS - values.size) { 0L } + values
    fun y(v: Long) = size.height - line - (size.height - 2 * line) * v / top
    val path = Path()
    all.forEachIndexed { i, v ->
        if (i == 0) path.moveTo(0f, y(v)) else {
            // Soft corners: halfway between two points, the line runs flat.
            val x = i * step
            path.cubicTo(x - step / 2, y(all[i - 1]), x - step / 2, y(v), x, y(v))
        }
    }
    val area = Path().apply {
        addPath(path)
        lineTo(size.width, size.height)
        lineTo(0f, size.height)
        close()
    }
    drawPath(area, Brush.verticalGradient(listOf(color.copy(alpha = 0.22f), color.copy(alpha = 0f))))
    drawPath(path, color, style = Stroke(line, cap = StrokeCap.Round, join = StrokeJoin.Round))
}
