@file:OptIn(ExperimentalMaterial3Api::class)

package app.tunely.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.data.Forward
import app.tunely.data.ForwardType

@Composable
fun ForwardSheet(initial: Forward, server: String, onDismiss: () -> Unit, onSave: (Forward) -> Unit) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var type by remember { mutableStateOf(initial.type) }
    var bindHost by remember { mutableStateOf(initial.bindHost) }
    var bindPort by remember { mutableStateOf(initial.bindPort.toString()) }
    var targetHost by remember { mutableStateOf(initial.targetHost) }
    var targetPort by remember { mutableStateOf(initial.targetPort.toString()) }
    var error by remember { mutableStateOf<String?>(null) }

    fun pick(t: ForwardType) {
        if (t == type) return
        type = t
        bindHost = when (t) {
            ForwardType.REMOTE -> "0.0.0.0"
            else -> "127.0.0.1"
        }
        val socks = t == ForwardType.DYNAMIC || t == ForwardType.REMOTE_SOCKS
        if (socks && bindPort == "8080") bindPort = "1080"
        if (!socks && bindPort == "1080") bindPort = "8080"
    }

    val draft = Forward(
        id = initial.id,
        type = type,
        bindHost = bindHost.trim(),
        bindPort = bindPort.toIntOrNull() ?: 0,
        targetHost = targetHost.trim(),
        targetPort = targetPort.toIntOrNull() ?: 0,
        enabled = initial.enabled,
    )

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("Forward", fontWeight = FontWeight.Bold, fontSize = 20.sp)

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TypeOption("Server → phone", "A server port reaches this phone · -R", type == ForwardType.REMOTE, Modifier.weight(1f)) { pick(ForwardType.REMOTE) }
                TypeOption("Phone → server", "A phone port reaches the server side · -L", type == ForwardType.LOCAL, Modifier.weight(1f)) { pick(ForwardType.LOCAL) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TypeOption("SOCKS5 on server", "Server clients exit through this phone · -R", type == ForwardType.REMOTE_SOCKS, Modifier.weight(1f)) { pick(ForwardType.REMOTE_SOCKS) }
                TypeOption("SOCKS5 on phone", "Phone apps exit through the server · -D", type == ForwardType.DYNAMIC, Modifier.weight(1f)) { pick(ForwardType.DYNAMIC) }
            }

            val listenLabel = if (draft.listensOnServer) "Listen on server" else "Listen on phone"
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    bindHost, { bindHost = it }, label = { Text(listenLabel) }, singleLine = true,
                    textStyle = TextStyle(fontFamily = Mono), modifier = Modifier.weight(2f),
                )
                OutlinedTextField(
                    bindPort, { bindPort = it.filter(Char::isDigit).take(5) }, label = { Text("Port") }, singleLine = true,
                    textStyle = TextStyle(fontFamily = Mono), modifier = Modifier.weight(1f),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            }
            if (draft.hasTarget) {
                val targetLabel = if (type == ForwardType.REMOTE) "Send to (from phone)" else "Send to (from server)"
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        targetHost, { targetHost = it }, label = { Text(targetLabel) }, singleLine = true,
                        textStyle = TextStyle(fontFamily = Mono), modifier = Modifier.weight(2f),
                    )
                    OutlinedTextField(
                        targetPort, { targetPort = it.filter(Char::isDigit).take(5) }, label = { Text("Port") }, singleLine = true,
                        textStyle = TextStyle(fontFamily = Mono), modifier = Modifier.weight(1f),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )
                }
            }

            Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                Column(Modifier.padding(14.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("PREVIEW", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(draft.explain(server), fontSize = 14.sp, lineHeight = 20.sp)
                }
            }

            warning(draft)?.let { w ->
                Surface(shape = RoundedCornerShape(14.dp), color = Color(0xFFFEF3C7)) {
                    Text(w, Modifier.padding(14.dp), color = Color(0xFF78350F), fontSize = 12.5.sp, lineHeight = 18.sp)
                }
            }

            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f).height(52.dp)) { Text("Cancel") }
                Button(
                    onClick = {
                        error = when {
                            draft.bindHost.isBlank() -> "Enter the address to listen on"
                            draft.bindPort !in 1..65535 -> "Listen port must be 1–65535"
                            draft.hasTarget && draft.targetHost.isBlank() -> "Enter where to send traffic"
                            draft.hasTarget && draft.targetPort !in 1..65535 -> "Target port must be 1–65535"
                            else -> null
                        }
                        if (error == null) onSave(draft)
                    },
                    modifier = Modifier.weight(1f).height(52.dp),
                ) { Text("Save") }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

private fun warning(f: Forward): String? {
    val open = f.bindHost == "0.0.0.0" || f.bindHost == "::" || f.bindHost == "*"
    return when {
        f.type == ForwardType.REMOTE_SOCKS && open ->
            "0.0.0.0 opens the proxy to the internet with no password. Use 127.0.0.1 unless a firewall protects the port. Binding to anything but localhost needs GatewayPorts on the server."
        f.type == ForwardType.DYNAMIC && open ->
            "0.0.0.0 lets other devices on your network use this proxy with no password."
        f.type == ForwardType.REMOTE && open ->
            "The port will be reachable from outside the server only if sshd has GatewayPorts set to yes or clientspecified."
        f.listensOnServer && f.bindPort in 1..1023 ->
            "Ports below 1024 on the server need a root login."
        !f.listensOnServer && f.bindPort in 1..1023 ->
            "Android doesn't let apps listen on ports below 1024."
        else -> null
    }
}

@Composable
private fun TypeOption(title: String, desc: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = modifier.heightIn(min = 92.dp),
        shape = RoundedCornerShape(14.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
        border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
            )
            Text(desc, fontSize = 12.sp, lineHeight = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
