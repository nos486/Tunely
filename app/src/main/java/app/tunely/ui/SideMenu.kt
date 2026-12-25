package app.tunely.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tunely.BuildConfig
import app.tunely.R
import app.tunely.data.Store
import app.tunely.data.Subscription
import app.tunely.data.Subscriptions
import app.tunely.keyhan.KeyhanSupport
import app.tunely.service.SubscriptionUpdater
import app.tunely.ssh.formatBytes

/**
 * The side menu: subscriptions first (each one opens its server list), a button that updates
 * them all, then Keyhan (when it is on in Settings) and the app's other pages.
 */
@Composable
fun SideMenu(
    onSubscription: (String) -> Unit,
    onAddSubscription: () -> Unit,
    onSettings: () -> Unit,
    onLogs: () -> Unit,
    onDns: () -> Unit,
    onApps: () -> Unit,
    onRules: () -> Unit,
    onUsage: () -> Unit,
    onKeyhan: () -> Unit,
) {
    val vault by Store.vault.collectAsState()
    val updating by SubscriptionUpdater.updating.collectAsState()
    val now = rememberNow()
    val subs = vault.subscriptions

    ModalDrawerSheet(
        drawerContainerColor = MaterialTheme.colorScheme.background,
        drawerShape = RoundedCornerShape(topEnd = 20.dp, bottomEnd = 20.dp),
        modifier = Modifier.width(304.dp),
    ) {
        Column(
            Modifier
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Ds.screen, vertical = Ds.gapL),
            verticalArrangement = Arrangement.spacedBy(Ds.gapM),
        ) {
            // Header
            Row(Modifier.padding(start = 4.dp, top = 6.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(36.dp).background(Fill.active, RoundedCornerShape(Ds.radiusM)), contentAlignment = Alignment.Center) {
                    Icon(painterResource(R.drawable.ic_stat_tunnel), null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                }
                Spacer(Modifier.width(10.dp))
                Column {
                    Text("Tunely", fontWeight = FontWeight.Medium, fontSize = Ds.textTitle)
                    Text("Version ${BuildConfig.VERSION_NAME}", fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            // Subscriptions
            Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Caption("Subscriptions")
                if (subs.isNotEmpty()) {
                    Spacer(Modifier.width(6.dp))
                    Caption("${subs.size}", color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f))
                }
                Spacer(Modifier.weight(1f))
                IconAction(TnIcons.Plus, "Add subscription", onAddSubscription, size = Ds.controlSmall)
            }
            if (subs.isEmpty()) {
                Panel(color = Fill.inset, spacing = Ds.gapL) {
                    Text(
                        "Add a subscription link from your provider. You pick which of its servers show on the home screen.",
                        fontSize = Ds.textMeta,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TonalButton(onClick = onAddSubscription, modifier = Modifier.fillMaxWidth()) { Text("Add subscription") }
                }
            } else {
                subs.forEach { sub ->
                    SubscriptionItem(
                        sub = sub,
                        picked = vault.profiles.count { it.subId == sub.id },
                        updating = sub.id in updating,
                        now = now,
                        onClick = { onSubscription(sub.id) },
                    )
                }
                val busy = updating.isNotEmpty()
                val last = subs.maxOf { it.updatedAt }
                DsButton(
                    onClick = { SubscriptionUpdater.updateAll() },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                ) {
                    if (busy) Spinner() else Icon(TnIcons.Refresh, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (busy) "Updating ${updating.size} of ${subs.size}…" else "Update all subscriptions")
                }
                if (!busy) {
                    Text(
                        if (last == 0L) "Not updated yet" else "Last update ${formatAgo(last, now)}",
                        fontSize = Ds.textMeta,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth().padding(start = 4.dp),
                    )
                }
            }

            if (KeyhanSupport.built && vault.keyhanOn) {
                Spacer(Modifier.height(10.dp))
                Caption("Keyhan", Modifier.padding(start = 4.dp))
                MenuItem(TnIcons.Lock, "Keyhan VPN", onKeyhan)
            }

            Spacer(Modifier.height(10.dp))
            Caption("App", Modifier.padding(start = 4.dp))
            MenuItem(TnIcons.Apps, "Connection per app", onApps)
            MenuItem(TnIcons.Stack, "Rules", onRules)
            MenuItem(TnIcons.Pulse, "Data usage", onUsage)
            MenuItem(TnIcons.Globe, "DNS server", onDns)
            MenuItem(TnIcons.Settings, "Settings", onSettings)
            MenuItem(TnIcons.Logs, "Logs", onLogs)
        }
    }
}

@Composable
private fun SubscriptionItem(sub: Subscription, picked: Int, updating: Boolean, now: Long, onClick: () -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Panel(
        onClick = onClick,
        color = if (picked > 0) Fill.active else Fill.panel,
        spacing = 6.dp,
        padding = PaddingValues(start = 10.dp, end = 10.dp, top = 9.dp, bottom = 9.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(30.dp).background(Fill.inset, RoundedCornerShape(Ds.radiusS + 2.dp)), contentAlignment = Alignment.Center) {
                Icon(TnIcons.Stack, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(17.dp))
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(sub.displayName, fontWeight = FontWeight.Medium, fontSize = Ds.textName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val line = when {
                    updating -> "Updating…"
                    sub.error.isNotBlank() && sub.nodes.isEmpty() -> sub.error
                    sub.nodes.isEmpty() -> "Not updated yet"
                    else -> "${sub.nodes.size} servers · $picked on home"
                }
                Text(
                    line,
                    fontSize = Ds.textMeta,
                    color = if (!updating && sub.error.isNotBlank()) StatusColors.Bad else muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (updating) Spinner()
            else if (sub.error.isNotBlank()) StatusDot(StatusColors.Bad)
        }
        if (sub.total > 0) UsageBar(sub, now, compact = true)
    }
}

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

@Composable
private fun MenuItem(icon: ImageVector, title: String, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 42.dp)
            .background(androidx.compose.ui.graphics.Color.Transparent, RoundedCornerShape(Ds.radiusM))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(19.dp))
        Spacer(Modifier.width(14.dp))
        Text(title, fontSize = Ds.textBody, fontWeight = FontWeight.Medium)
    }
}

@Composable
fun Spinner() {
    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.6.dp, color = MaterialTheme.colorScheme.primary)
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

/** "just now", "5 min ago", "3 h ago", "2 days ago". */
fun formatAgo(at: Long, now: Long): String {
    val s = ((now - at) / 1000).coerceAtLeast(0)
    return when {
        s < 60 -> "just now"
        s < 3600 -> "${s / 60} min ago"
        s < 86_400 -> "${s / 3600} h ago"
        else -> (s / 86_400).let { d -> if (d == 1L) "1 day ago" else "$d days ago" }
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

/** A filled dot used as a selection mark. */
@Composable
fun CheckMark(on: Boolean) {
    Box(
        Modifier
            .size(22.dp)
            .background(if (on) MaterialTheme.colorScheme.primary else Fill.inset, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (on) Icon(TnIcons.Check, null, tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(14.dp))
    }
}
