package app.tunely.mac

import app.tunely.data.AppRoutes
import app.tunely.data.OnNewApp
import app.tunely.data.Store
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.File

/**
 * Apps that are installed while Tunely runs, for what the user wants to happen with those (Firewall, Apps). To look
 * costs nearly nothing: only when a folder has changed is it read.
 */
class NewApps(
    private val folders: List<File> = listOf(File("/Applications"), File(System.getProperty("user.home"), "Applications")),
    private val installed: () -> List<String> = { MacApps.installed() },
    private val tell: (title: String, text: String) -> Unit,
) {
    private var changed: List<Long>? = null
    private var known: Set<String> = emptySet()
    private val _asked = MutableStateFlow<List<String>>(emptyList())

    /** Those that the user hasn't said anything about yet. */
    val asked: StateFlow<List<String>> = _asked

    fun look() {
        val now = folders.map { it.lastModified() }
        if (now == changed) return
        val first = changed == null
        changed = now
        val all = installed()
        val new = all.filter { it !in known }
        known = known + all
        val vault = Store.vault.value
        if (first || !vault.on || vault.onNewApp == OnNewApp.NOTHING) return
        for (app in new) {
            if (app in vault.appRoutes.apps) continue
            val block = vault.onNewApp == OnNewApp.BLOCK
            if (block) Store.setApp(app, AppRoutes.BLOCK)
            _asked.update { it + app }
            tell("${MacApps.name(app)} was installed", if (block) "The firewall blocks it. Open Tunely to allow it" else "It may use the internet. Open Tunely to block it")
        }
    }

    /** The user's answer for [app]. */
    fun answer(app: String, allow: Boolean) {
        val now = Store.vault.value.appRoutes.apps[app]
        if (allow && now == AppRoutes.BLOCK) Store.setApp(app, null)
        if (!allow) Store.setApp(app, AppRoutes.BLOCK)
        _asked.update { it - app }
    }
}
