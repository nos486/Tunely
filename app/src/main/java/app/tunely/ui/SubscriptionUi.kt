package app.tunely.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.tunely.data.Subscription
import app.tunely.data.Subscriptions
import app.tunely.ssh.formatBytes

/** Used traffic of [Subscription.total], and when it runs out. */
@Composable
fun UsageBar(sub: Subscription, now: Long, compact: Boolean = false) {
    val used = sub.upload + sub.download
    val frac = (used.toDouble() / sub.total).coerceIn(0.0, 1.0).toFloat()
    val color = when {
        frac >= 0.9f -> StatusColors.Bad
        frac >= 0.75f -> StatusColors.Warn
        else -> MaterialTheme.colorScheme.primary
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        LinearProgressIndicator(
            progress = { frac },
            modifier = Modifier.fillMaxWidth().height(if (compact) 3.dp else 4.dp),
            color = color,
            trackColor = Fill.inset,
            gapSize = 0.dp,
            drawStopIndicator = {},
        )
        Row {
            Text(
                "${formatBytes(used)} of ${formatBytes(sub.total)}",
                fontSize = Ds.textTag,
                fontFamily = Mono,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            if (sub.expire > 0) {
                val left = sub.expire * 1000 - now
                Text(
                    if (left <= 0) "Expired" else "${formatLeft(left)} left",
                    fontSize = Ds.textTag,
                    color = if (left <= 3 * 86_400_000L) StatusColors.Bad else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private fun formatLeft(ms: Long): String {
    val h = ms / 3_600_000
    return when {
        h < 1 -> "<1 h"
        h < 48 -> "$h h"
        else -> "${h / 24} days"
    }
}


/**
 * Adds a subscription, or edits [initial]. Fills the link from the clipboard when it holds one.
 * [onSave] gets the name (may be blank: the server's title is used) and the link.
 */
@Composable
fun SubscriptionDialog(initial: Subscription?, onDismiss: () -> Unit, onSave: (name: String, url: String) -> Unit) {
    val clipboard = LocalClipboardManager.current
    var url by remember {
        mutableStateOf(initial?.url ?: clipboard.getText()?.text?.trim()?.takeIf { Subscriptions.isUrl(it) }.orEmpty())
    }
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    val valid = Subscriptions.isUrl(url)
    val urlError: (@Composable () -> Unit)? =
        if (url.isNotEmpty() && !valid) ({ Text("Should start with https:// or http://") }) else null
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = SafeDialog,
        title = { Text(if (initial == null) "Add subscription" else "Edit subscription") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Field(
                    value = url,
                    onValueChange = { url = it.trim() },
                    label = { Text("Subscription link") },
                    placeholder = { Text("https://…") },
                    singleLine = true,
                    textStyle = androidx.compose.ui.text.TextStyle(fontFamily = Mono, fontSize = Ds.textMono),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    supportingText = urlError,
                    modifier = Modifier.fillMaxWidth(),
                )
                Field(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            GhostButton(onClick = { onSave(name, url) }, enabled = valid) { Text(if (initial == null) "Add" else "Save") }
        },
        dismissButton = { GhostButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
