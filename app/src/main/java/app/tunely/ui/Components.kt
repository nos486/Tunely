@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package app.tunely.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.content.ComponentName
import android.content.pm.PackageManager
import android.Manifest
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.tunely.service.Phase
import app.tunely.service.TunnelStatus
import kotlinx.coroutines.delay

@Composable
fun rememberNow(): Long {
    val life = LocalLifecycleOwner.current.lifecycle
    val now by produceState(System.currentTimeMillis(), life) {
        // Behind another app the page is still there, but nobody sees its clock.
        life.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = System.currentTimeMillis()
                delay(1000)
            }
        }
    }
    return now
}

fun formatDuration(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    val d = s / 86400
    val h = (s % 86400) / 3600
    val m = (s % 3600) / 60
    return when {
        d > 0 -> "${d}d ${h}h"
        h > 0 -> "${h}h ${m}m"
        m > 0 -> "${m}m ${s % 60}s"
        else -> "${s}s"
    }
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

data class StatusView(val text: String, val color: Color)

fun statusView(st: TunnelStatus?, active: Boolean, now: Long): StatusView {
    if (!active && (st == null || st.phase == Phase.OFF)) return StatusView("Off", StatusColors.Off)
    return when (st?.phase) {
        Phase.CONNECTED -> StatusView("Connected · up ${formatDuration(now - st.since)}", StatusColors.Good)
        Phase.CONNECTING -> {
            val hops = if (st.hops.size > 1) " (${st.hopsOk}/${st.hops.size} hops)" else ""
            StatusView("Connecting…$hops", StatusColors.Warn)
        }
        Phase.RECONNECTING -> {
            val secs = ((st.nextRetryAt - now) / 1000).coerceAtLeast(0)
            // Without a time, it waits for something: its network.
            StatusView(st.message.ifEmpty { "Reconnecting in $secs s" }, StatusColors.Warn)
        }
        Phase.ERROR -> StatusView(st.message.ifBlank { "Error" }, StatusColors.Bad)
        else -> StatusView(if (active) "Starting…" else "Off", if (active) StatusColors.Warn else StatusColors.Off)
    }
}

@Composable
fun StatusDot(color: Color, size: Dp = 7.dp) {
    Box(Modifier.size(size).background(color, CircleShape))
}

@Composable
fun Spinner() {
    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.6.dp, color = MaterialTheme.colorScheme.primary)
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

@Composable
fun BackTopBar(title: String, onBack: () -> Unit, actions: @Composable RowScope.() -> Unit = {}) {
    DsTopBar(title = title, onBack = onBack, actions = actions)
}

/** A titled group of settings or facts on a tinted panel. */
@Composable
fun SectionCard(
    title: String?,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Panel(modifier = modifier, spacing = 10.dp) {
        if (title != null || action != null) {
            Row(Modifier.heightIn(min = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                if (title != null) SectionTitle(title, Modifier.weight(1f))
                action?.invoke()
            }
        }
        content()
    }
}

/**
 * A panel that starts folded. Holds settings most people never need, so the screen stays short
 * while every feature is still one tap away. [summary] says what is set inside while it is folded.
 */
@Composable
fun AdvancedSection(
    title: String = "Advanced settings",
    summary: String = "",
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Panel(
        onClick = { onExpandedChange(!expanded) },
        color = if (expanded) Fill.panel else Fill.inset,
        spacing = 10.dp,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.Medium, fontSize = Ds.textBody)
                if (summary.isNotBlank() && !expanded) {
                    Text(summary, fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Icon(
                if (expanded) TnIcons.ChevronUp else TnIcons.ChevronDown,
                contentDescription = if (expanded) "Hide $title" else "Show $title",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
        if (expanded) content()
    }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Caption(text, modifier)
}

@Composable
fun MonoChip(text: String) {
    Tag(text, mono = true)
}

@Composable
fun RouteChips(names: List<String>, okCount: Int = -1) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        RouteChip("This phone", ok = null)
        names.forEachIndexed { i, n ->
            Box(Modifier.align(Alignment.CenterVertically).size(width = 8.dp, height = 1.dp).background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)))
            RouteChip(n, ok = if (okCount < 0) null else i < okCount, last = i == names.lastIndex)
        }
    }
}

@Composable
private fun RouteChip(text: String, ok: Boolean?, last: Boolean = false) {
    Tag(
        text,
        tone = when {
            ok == true -> Tone.Good
            last -> Tone.Accent
            else -> Tone.Neutral
        },
    )
}

@Composable
fun WarningBanner(text: String, button: String, onClick: () -> Unit) {
    Note(text, Tone.Warn) {
        DsButton(onClick = onClick, kind = ButtonKind.Ghost, small = true) { Text(button, color = StatusColors.Warn) }
    }
}

/** Android settings the always-on tunnel depends on. */
object SystemChecks {
    fun notificationsAllowed(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun ignoringBattery(ctx: Context): Boolean =
        ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)

    @android.annotation.SuppressLint("BatteryLife")
    fun requestIgnoreBattery(ctx: Context) {
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
        if (!tryStart(ctx, direct)) tryStart(ctx, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }

    /** Vendor "autostart" screens. Falls back to the app's own settings page. */
    fun openAutostart(ctx: Context) {
        val candidates = listOf(
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
            ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
            ComponentName("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
            ComponentName("com.asus.mobilemanager", "com.asus.mobilemanager.autostart.AutoStartActivity"),
        )
        for (c in candidates) {
            if (tryStart(ctx, Intent().setComponent(c))) return
        }
        tryStart(ctx, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")))
    }

    fun openHelpSite(ctx: Context) {
        val vendor = Build.MANUFACTURER.lowercase().replace(" ", "-")
        tryStart(ctx, Intent(Intent.ACTION_VIEW, Uri.parse("https://dontkillmyapp.com/$vendor")))
    }

    fun tryStart(ctx: Context, intent: Intent): Boolean = try {
        ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: Exception) {
        false
    }
}
