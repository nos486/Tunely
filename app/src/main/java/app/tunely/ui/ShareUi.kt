package app.tunely.ui

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.widget.Toast
import app.tunely.data.Kind
import app.tunely.data.Profile
import app.tunely.data.ShareLinks

/**
 * Export one connection as a tunely:// link (the same format for every kind), to copy or share.
 * A V2Ray connection can also hand out its original link, for other V2Ray apps.
 */
@Composable
fun ShareDialog(p: Profile, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val link = remember(p) { ShareLinks.encode(p) }

    fun copy(text: String, what: String) {
        clipboard.setText(AnnotatedString(text))
        Toast.makeText(ctx, "$what copied", Toast.LENGTH_SHORT).show()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = SafeDialog,
        title = { Text("Export ${p.displayName}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "A Tunely link holds the whole connection. Paste it in Tunely on another phone with Add → Import from clipboard.",
                    fontSize = 13.sp,
                )
                Surface(shape = RoundedCornerShape(Ds.radiusM), color = Fill.inset) {
                    SelectionContainer {
                        Text(
                            link,
                            Modifier.padding(10.dp).heightIn(max = 120.dp),
                            fontFamily = Mono, fontSize = 10.5.sp, maxLines = 6,
                        )
                    }
                }
                Text(
                    if (p.isXray) "It includes the V2Ray link. Share it only with people you trust."
                    else if (p.isOpenVpn) "It includes the OpenVPN file with its keys, and the password. Share it only with people you trust."
                    else if (p.kind == Kind.WIREGUARD) "It includes the WireGuard file with its private key. Share it only with people you trust."
                    else if (p.isPacketVpn) "It includes the password and any pre-shared key. Share it only with people you trust."
                    else "It includes the password or private key. Share it only with people you trust.",
                    fontSize = 12.sp, color = StatusColors.Bad,
                )
                TonalButton(onClick = { copy(link, "Tunely link") }, modifier = Modifier.fillMaxWidth()) { Text("Copy Tunely link") }
                if (p.isXray) {
                    TonalButton(onClick = { copy(p.xrayLink, "V2Ray link") }, modifier = Modifier.fillMaxWidth()) {
                        Text("Copy V2Ray link (other apps)")
                    }
                }
            }
        },
        confirmButton = {
            GhostButton(onClick = {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link)
                SystemChecks.tryStart(ctx, Intent.createChooser(send, "Share ${p.displayName}"))
            }) { Text("Share") }
        },
        dismissButton = { GhostButton(onClick = onDismiss) { Text("Close") } },
    )
}
