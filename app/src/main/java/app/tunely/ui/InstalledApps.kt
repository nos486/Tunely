package app.tunely.ui

import android.content.Context
import android.content.Intent
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import app.tunely.data.AppRoutes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class AppInfo(val pkg: String, val label: String)

/** The phone's apps with a launcher icon, and their icons. */
object InstalledApps {
    private const val ICON_PX = 108
    private val icons = LruCache<String, ImageBitmap>(200)

    /** Every app that can be opened, by name, without Tunely itself and [AppRoutes.ALWAYS_OUTSIDE]. Slow: not on the main thread. */
    fun list(ctx: Context): List<AppInfo> {
        val pm = ctx.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(launcher, 0)
            .map { it.activityInfo.applicationInfo }
            .distinctBy { it.packageName }
            .filter { it.packageName != ctx.packageName && it.packageName !in AppRoutes.ALWAYS_OUTSIDE }
            .map { AppInfo(it.packageName, it.loadLabel(pm).toString()) }
            .sortedBy { it.label.lowercase() }
    }

    fun cachedIcon(pkg: String): ImageBitmap? = icons[pkg]

    /** Null when the app isn't installed. Slow the first time: not on the main thread. */
    fun icon(ctx: Context, pkg: String): ImageBitmap? = icons[pkg] ?: runCatching {
        ctx.packageManager.getApplicationIcon(pkg).toBitmap(ICON_PX, ICON_PX).asImageBitmap()
    }.getOrNull()?.also { icons.put(pkg, it) }
}

@Composable
fun AppIcon(pkg: String, size: Dp) {
    val ctx = LocalContext.current
    val icon by produceState(InstalledApps.cachedIcon(pkg), pkg) {
        value = withContext(Dispatchers.IO) { InstalledApps.icon(ctx, pkg) }
    }
    AppImage(icon, size)
}

@Composable
private fun AppImage(icon: ImageBitmap?, size: Dp) {
    val shape = RoundedCornerShape(size * 0.26f)
    if (icon == null) Box(Modifier.size(size).background(Fill.inset, shape))
    else Image(icon, contentDescription = null, modifier = Modifier.size(size).clip(shape))
}

/** The icons of [pkgs], at most [max], then how many more there are. Apps no longer installed are left out. */
@Composable
fun AppIconStack(pkgs: List<String>, max: Int, size: Dp) {
    val ctx = LocalContext.current
    val icons by produceState(pkgs.mapNotNull { InstalledApps.cachedIcon(it) }, pkgs) {
        value = withContext(Dispatchers.IO) { pkgs.mapNotNull { InstalledApps.icon(ctx, it) } }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        icons.take(max).forEach { AppImage(it, size) }
        if (icons.size > max) Text(
            "+${icons.size - max}",
            fontSize = Ds.textMeta,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** The apps of a connection on its home screen row. Tapping them opens the list to change. */
@Composable
fun AppIconsLine(pkgs: List<String>, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Ds.radiusS))
            .clickable(role = Role.Button, onClickLabel = "Choose apps", onClick = onClick)
            .heightIn(min = 30.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIconStack(pkgs, max = 8, size = 22.dp)
    }
}
