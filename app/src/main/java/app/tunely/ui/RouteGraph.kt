package app.tunely.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tunely.data.ExitIp
import app.tunely.service.Phase
import app.tunely.service.TunnelStatus
import app.tunely.ssh.formatBytes

/** Where the lanes start; left of that are the phone and the lines to them. */
private val LINES = 82.dp
private val PHONE = 44.dp

/**
 * The phone, and a line from it to every way that its traffic takes. A line is whole while traffic can
 * take that way, with dots that run along it, and dashed while it can't.
 */
@Composable
fun RouteGraph(
    lanes: List<Lane>,
    statuses: Map<String, TunnelStatus>,
    exits: Map<String, ExitIp>,
    /** The VPN is up. While it isn't, the lanes tell what would be. */
    on: Boolean,
    onLane: (Lane) -> Unit,
) {
    val middles = remember { mutableStateMapOf<String, Float>() }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val accent = MaterialTheme.colorScheme.primary
    val looks = lanes.map { it to lookOf(it, statuses, on, accent) }
    val run: State<Float>? = if (looks.any { it.second.flows }) {
        rememberInfiniteTransition(label = "flow").animateFloat(0f, 1f, infiniteRepeatable(tween(2_600, easing = LinearEasing)), label = "flow")
    } else null

    Box(Modifier.fillMaxWidth()) {
        Canvas(Modifier.matchParentSize()) {
            val from = Offset(PHONE.toPx(), size.height / 2)
            // The ones that stand out are drawn last, over the others where they leave together.
            looks.sortedBy { it.second.flows }.forEach { (lane, look) ->
                val y = middles[lane.key] ?: return@forEach
                link(from, Offset(LINES.toPx(), y), look, run)
            }
        }
        Box(
            Modifier.align(Alignment.CenterStart).size(PHONE).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .border(1.5.dp, if (on) accent.copy(alpha = 0.6f) else hairline, CircleShape),
            contentAlignment = Alignment.Center,
        ) { Icon(TnIcons.Phone, "This phone", Modifier.size(22.dp), tint = if (on) accent else muted) }
        Column(Modifier.padding(start = LINES), verticalArrangement = Arrangement.spacedBy(Ds.gapM)) {
            looks.forEach { (lane, look) ->
                LaneCard(
                    lane, look, statuses[lane.profile?.id], exits[lane.profile?.id],
                    Modifier.onPlaced { middles[lane.key] = it.positionInParent().y + it.size.height / 2f },
                ) { onLane(lane) }
            }
        }
    }
}

private class Look(val color: Color, val flows: Boolean, val closed: Boolean, val icon: ImageVector?)

private fun lookOf(lane: Lane, statuses: Map<String, TunnelStatus>, on: Boolean, accent: Color): Look {
    val up = statuses[lane.profile?.id]?.phase == Phase.CONNECTED
    return when (lane.kind) {
        LaneKind.DIRECT -> Look(StatusColors.Good, flows = lane.who != NOTHING, closed = false, TnIcons.Globe)
        LaneKind.BLOCKED -> Look(StatusColors.Bad, flows = false, closed = true, TnIcons.Close)
        LaneKind.PROXY -> Look(accent, flows = up, closed = false, null)
        else -> Look(accent, flows = on && up && lane.who != NOTHING, closed = false, null)
    }
}

private const val NOTHING = "Nothing now"
private const val DOTS = 3

private fun DrawScope.link(from: Offset, to: Offset, look: Look, run: State<Float>?) {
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
    drawPath(path, look.color.copy(alpha = 0.16f), style = Stroke(7.dp.toPx(), cap = StrokeCap.Round))
    drawPath(path, look.color.copy(alpha = 0.75f), style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
    val way = PathMeasure().apply { setPath(path, false) }
    repeat(DOTS) { i ->
        val at = ((run?.value ?: 0f) + i / DOTS.toFloat()) % 1f
        drawCircle(look.color, 2.6.dp.toPx(), way.getPosition(at * way.length))
    }
}

@Composable
private fun LaneCard(lane: Lane, look: Look, st: TunnelStatus?, exit: ExitIp?, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(Ds.radiusM)
    val speed = if (look.flows) Traffic.of(lane.profile?.id).lastOrNull() else null
    Column(
        modifier.fillMaxWidth().clip(shape).background(look.color.copy(alpha = if (look.flows || look.closed) 0.08f else 0.03f))
            .border(1.dp, look.color.copy(alpha = if (look.flows || look.closed) 0.35f else 0.15f), shape)
            .clickable(role = Role.Button, onClick = onClick).heightIn(min = 56.dp).padding(horizontal = 11.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterVertically),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            if (lane.profile != null) Badge(lane.profile, exit, 28.dp)
            else Box(Modifier.size(28.dp).background(look.color.copy(alpha = 0.15f), RoundedCornerShape(8.dp)), contentAlignment = Alignment.Center) {
                Icon(look.icon ?: TnIcons.Globe, null, Modifier.size(16.dp), tint = look.color)
            }
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        when (lane.kind) {
                            LaneKind.DIRECT -> "Direct"
                            LaneKind.BLOCKED -> "Blocked"
                            else -> lane.profile?.displayName.orEmpty()
                        },
                        Modifier.weight(1f, fill = false), fontWeight = FontWeight.Medium, fontSize = Ds.textName, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    when (lane.kind) {
                        LaneKind.VPN -> Tag("VPN", Tone.Solid)
                        LaneKind.PROXY -> Tag("Proxy", Tone.Accent)
                        else -> {}
                    }
                }
                val trouble = st?.phase.let { it == Phase.ERROR || it == Phase.RECONNECTING }
                Muted(
                    if (trouble) (if (st?.phase == Phase.ERROR) "Not working" else "Reconnecting…")
                    else listOfNotNull(lane.who, lane.via.takeIf { it.isNotEmpty() }?.let { "via ${it.joinToString(" › ")}" }).joinToString(" · "),
                    color = if (trouble) StatusColors.Bad else MaterialTheme.colorScheme.onSurfaceVariant, lines = 1,
                )
            }
            if (speed != null) Text(formatBytes(speed.up + speed.down) + "/s", fontFamily = Mono, fontSize = Ds.textMono, color = look.color, maxLines = 1)
        }
        if (lane.apps.isNotEmpty()) AppIconStack(lane.apps, max = 6, size = 22.dp)
        if (lane.sites.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(TnIcons.Route, "Sites", Modifier.size(13.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Muted(lane.sites.joinToString(", "), lines = 1)
        }
    }
}
