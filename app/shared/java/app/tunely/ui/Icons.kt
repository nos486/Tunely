package app.tunely.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Tunely's own icons: thin 1.6 px strokes on a 24 px grid, round ends, no fills.
 * They replace Material's filled icons so the app has one consistent, lighter line.
 */
object TnIcons {
    val Back by lazy { icon("back") { line(19f, 12f, 5f, 12f); poly(11f, 6f, 5f, 12f, 11f, 18f) } }
    val Close by lazy { icon("close") { line(6.5f, 6.5f, 17.5f, 17.5f); line(17.5f, 6.5f, 6.5f, 17.5f) } }
    val Plus by lazy { icon("plus") { line(12f, 5f, 12f, 19f); line(5f, 12f, 19f, 12f) } }
    val ChevronDown by lazy { icon("down") { poly(6f, 9.5f, 12f, 15f, 18f, 9.5f) } }
    val ChevronUp by lazy { icon("up") { poly(6f, 14.5f, 12f, 9f, 18f, 14.5f) } }

    /** Logs: lines of text of different lengths. */
    val Logs by lazy {
        icon("logs") {
            line(5f, 6f, 19f, 6f); line(5f, 10f, 14f, 10f); line(5f, 14f, 19f, 14f); line(5f, 18f, 11f, 18f)
        }
    }

    /** Settings: two sliders. */
    val Settings by lazy {
        icon("settings") {
            line(4f, 8f, 7f, 8f); line(11f, 8f, 20f, 8f); circle(9f, 8f, 2f)
            line(4f, 16f, 13f, 16f); line(17f, 16f, 20f, 16f); circle(15f, 16f, 2f)
        }
    }

    /** Status: a pulse line. */
    val Pulse by lazy { icon("pulse") { poly(3f, 12f, 7.5f, 12f, 10f, 6f, 14f, 18f, 16.5f, 12f, 21f, 12f) } }

    /** DNS: a globe. */
    val Globe by lazy {
        icon("globe") {
            circle(12f, 12f, 8.5f)
            line(3.5f, 12f, 20.5f, 12f)
            moveTo(12f, 3.5f); arcTo(13f, 13f, 0f, false, true, 12f, 20.5f)
            moveTo(12f, 3.5f); arcTo(13f, 13f, 0f, false, false, 12f, 20.5f)
        }
    }

    val Trash by lazy {
        icon("trash") {
            line(5f, 7f, 19f, 7f)
            poly(10f, 7f, 10f, 4.5f, 14f, 4.5f, 14f, 7f)
            poly(7f, 7f, 8f, 19.5f, 16f, 19.5f, 17f, 7f)
        }
    }

    val Edit by lazy {
        icon("edit") {
            poly(5f, 19f, 5f, 15.5f, 15f, 5.5f, 18.5f, 9f, 8.5f, 19f, closed = true)
            line(12.5f, 8f, 16f, 11.5f)
        }
    }

    val Lock by lazy {
        icon("lock") {
            poly(6f, 11f, 18f, 11f, 18f, 19.5f, 6f, 19.5f, closed = true)
            moveTo(9f, 11f); lineTo(9f, 8f); arcTo(3f, 3f, 0f, false, true, 15f, 8f); lineTo(15f, 11f)
        }
    }

    /** Reports: bars of different heights over a line. */
    val Chart by lazy {
        icon("chart") {
            line(4f, 19.5f, 20f, 19.5f); line(7f, 15.5f, 7f, 11f); line(12f, 15.5f, 12f, 4.5f); line(17f, 15.5f, 17f, 8f)
        }
    }

    /** Export: an arrow out of a tray. */
    val Export by lazy {
        icon("export") {
            line(12f, 4.5f, 12f, 14.5f); poly(8f, 8.5f, 12f, 4.5f, 16f, 8.5f)
            poly(5f, 13f, 5f, 19f, 19f, 19f, 19f, 13f)
        }
    }

    /** The firewall. */
    val Shield by lazy {
        icon("shield") {
            moveTo(12f, 3.5f); lineTo(19f, 6f); lineTo(19f, 11.5f); curveTo(19f, 16f, 16f, 19f, 12f, 20.5f)
            curveTo(8f, 19f, 5f, 16f, 5f, 11.5f); lineTo(5f, 6f); close()
        }
    }

    /** Power, for stopping. */
    val Power by lazy {
        icon("power") {
            line(12f, 4f, 12f, 11f)
            moveTo(7.5f, 7f); arcTo(7f, 7f, 0f, true, false, 16.5f, 7f)
        }
    }

    /** Menu: three lines, for the side menu. */
    val Menu by lazy { icon("menu") { line(4.5f, 7f, 19.5f, 7f); line(4.5f, 12f, 19.5f, 12f); line(4.5f, 17f, 19.5f, 17f) } }

    /** Update: a circular arrow. */
    val Refresh by lazy {
        icon("refresh") {
            moveTo(19f, 12f); arcTo(7f, 7f, 0f, true, true, 16.95f, 7.05f)
            poly(17.5f, 3.5f, 17.5f, 7.5f, 13.5f, 7.5f)
        }
    }

    /** Subscription: a stack of cards. */
    val Stack by lazy {
        icon("stack") {
            poly(4f, 9f, 20f, 9f, 20f, 19f, 4f, 19f, closed = true)
            line(6f, 6.5f, 18f, 6.5f)
            line(8f, 4f, 16f, 4f)
        }
    }

    /** Apps: four tiles. */
    val Apps by lazy {
        icon("apps") {
            poly(4.5f, 4.5f, 10f, 4.5f, 10f, 10f, 4.5f, 10f, closed = true)
            poly(14f, 4.5f, 19.5f, 4.5f, 19.5f, 10f, 14f, 10f, closed = true)
            poly(4.5f, 14f, 10f, 14f, 10f, 19.5f, 4.5f, 19.5f, closed = true)
            poly(14f, 14f, 19.5f, 14f, 19.5f, 19.5f, 14f, 19.5f, closed = true)
        }
    }

    val Check by lazy { icon("check") { poly(5f, 12.5f, 10f, 17.5f, 19f, 7f) } }

    val Home by lazy { icon("home") { poly(4f, 11f, 12f, 4.5f, 20f, 11f); poly(6f, 9.5f, 6f, 19.5f, 18f, 19.5f, 18f, 9.5f) } }

    /** Connections: two servers, one over the other. */
    val Servers by lazy {
        icon("servers") {
            poly(4.5f, 5f, 19.5f, 5f, 19.5f, 11f, 4.5f, 11f, closed = true)
            poly(4.5f, 13.5f, 19.5f, 13.5f, 19.5f, 19.5f, 4.5f, 19.5f, closed = true)
            line(8f, 8f, 8.6f, 8f); line(8f, 16.5f, 8.6f, 16.5f)
        }
    }

    /** Rules: a way that splits in two. */
    val Route by lazy {
        icon("route") {
            line(4f, 12f, 9f, 12f)
            poly(18.5f, 6f, 13f, 6f, 9f, 12f, 13f, 18f, 18.5f, 18f)
            poly(16f, 3.5f, 18.5f, 6f, 16f, 8.5f); poly(16f, 15.5f, 18.5f, 18f, 16f, 20.5f)
        }
    }

    val Copy by lazy { icon("copy") { poly(8.5f, 8.5f, 19.5f, 8.5f, 19.5f, 19.5f, 8.5f, 19.5f, closed = true); poly(5.5f, 15f, 4.5f, 15f, 4.5f, 4.5f, 15f, 4.5f, 15f, 5.5f) } }

    /** More: three dots in a row. */
    val More by lazy { icon("more") { circle(5.5f, 12f, 0.6f); circle(12f, 12f, 0.6f); circle(18.5f, 12f, 0.6f) } }

    val Phone by lazy { icon("phone") { poly(7f, 3.5f, 17f, 3.5f, 17f, 20.5f, 7f, 20.5f, closed = true); line(10.8f, 17.7f, 13.2f, 17.7f) } }

    /** To move a row: two lines to hold it by. */
    val Grip by lazy { icon("grip") { line(5.5f, 9.5f, 18.5f, 9.5f); line(5.5f, 14.5f, 18.5f, 14.5f) } }

    val Laptop by lazy { icon("laptop") { poly(5.5f, 5.5f, 18.5f, 5.5f, 18.5f, 15f, 5.5f, 15f, closed = true); line(3f, 18.5f, 21f, 18.5f) } }
    val ArrowDown by lazy { icon("arrow-down") { line(12f, 5f, 12f, 19f); poly(6.5f, 13.5f, 12f, 19f, 17.5f, 13.5f) } }
    val ArrowUp by lazy { icon("arrow-up") { line(12f, 5f, 12f, 19f); poly(6.5f, 10.5f, 12f, 5f, 17.5f, 10.5f) } }
    val Paste by lazy { icon("paste") { poly(8.5f, 5.5f, 5.5f, 5.5f, 5.5f, 20f, 18.5f, 20f, 18.5f, 5.5f, 15.5f, 5.5f); poly(8.5f, 4f, 15.5f, 4f, 15.5f, 7f, 8.5f, 7f, closed = true) } }

    val Search by lazy { icon("search") { circle(11f, 11f, 6f); line(15.5f, 15.5f, 19.5f, 19.5f) } }

    private fun icon(name: String, block: PathBuilder.() -> Unit): ImageVector =
        ImageVector.Builder("tn.$name", 24.dp, 24.dp, 24f, 24f).path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.6f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
            pathBuilder = block,
        ).build()

    private fun PathBuilder.line(x1: Float, y1: Float, x2: Float, y2: Float) {
        moveTo(x1, y1); lineTo(x2, y2)
    }

    private fun PathBuilder.poly(vararg xy: Float, closed: Boolean = false) {
        moveTo(xy[0], xy[1])
        var i = 2
        while (i < xy.size) { lineTo(xy[i], xy[i + 1]); i += 2 }
        if (closed) close()
    }

    private fun PathBuilder.circle(cx: Float, cy: Float, r: Float) {
        moveTo(cx - r, cy)
        arcToRelative(r, r, 0f, true, true, 2 * r, 0f)
        arcToRelative(r, r, 0f, true, true, -2 * r, 0f)
    }
}
