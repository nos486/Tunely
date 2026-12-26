package app.tunely.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.data.ExitIp
import app.tunely.data.Kind
import app.tunely.data.Profile

/** Two letters for the kind, each with its own tint, or the flag of where it comes out once that is known. */
@Composable
fun Badge(p: Profile, exit: ExitIp?, size: Dp = 34.dp) {
    val (letters, tint) = when (p.kind) {
        Kind.SSH -> ">_" to 0xFF10B981
        Kind.XRAY -> "V2" to 0xFF22A6D6
        Kind.KEYHAN -> "KH" to 0xFFF59E0B
        Kind.OPENVPN -> "OV" to 0xFFF97316
        Kind.ANYCONNECT -> "AC" to 0xFF6366F1
        Kind.L2TP -> "L2" to 0xFF8B5CF6
        Kind.SSTP -> "SS" to 0xFFEC4899
        Kind.WIREGUARD -> "WG" to 0xFFE11D48
        Kind.IKEV2 -> "IK" to 0xFF14B8A6
    }
    val color = Color(tint)
    Box(Modifier.size(size).background(color.copy(alpha = 0.15f), RoundedCornerShape(size * 0.28f)), contentAlignment = Alignment.Center) {
        if (exit != null && exit.flag.isNotEmpty()) Text(exit.flag, fontSize = (size.value * 0.5f).sp)
        else Text(letters, fontSize = (size.value * 0.35f).sp, fontWeight = FontWeight.SemiBold, color = color)
    }
}
