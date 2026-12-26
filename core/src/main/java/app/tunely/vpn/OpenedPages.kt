package app.tunely.vpn

/**
 * Finds out which app opened the page that a browser shows, from the order in which Android's screens
 * come to the front. Android tells nobody who asked for a page, but a browser that comes right after an
 * app, without the home screen in between, was opened by it.
 *
 * A page inside an app's own window (a custom tab) keeps its app, also when the user leaves and comes
 * back to it. The browser itself doesn't: opened from the home screen, it is nobody's.
 */
class OpenedPages(private val isBrowser: (String) -> Boolean, private val isHome: (String) -> Boolean) {
    /** The app in front. */
    var front: String? = null
        private set
    private var opener: String? = null
    /** Screen of a browser → the app that opened what it shows. */
    private val tabs = HashMap<String, String>()

    /** The screen [cls] of [pkg] came to the front. */
    fun shown(pkg: String, cls: String) {
        if (pkg in BETWEEN) return
        if (isBrowser(pkg)) {
            val tab = if (isTab(cls)) "$pkg/$cls" else null
            // Within the browser, for example "Open in Chrome" on a custom tab, it is still the same page.
            if (front != pkg) {
                val before = front?.takeUnless(isHome)
                opener = before ?: tab?.let { tabs[it] }
            }
            if (tab != null) opener?.let { tabs[tab] = it } ?: tabs.remove(tab)
        } else opener = null
        front = pkg
    }

    /** The app whose page [browser] shows now, or null. */
    fun openerOf(browser: String): String? = opener?.takeIf { front == browser }

    companion object {
        /** Screens that only come between an app and the browser: "Open with", permissions, sign-in. */
        private val BETWEEN = setOf(
            "android", "com.android.intentresolver", "com.google.android.gms",
            "com.android.permissioncontroller", "com.google.android.permissioncontroller",
            "com.android.credentialmanager", "com.google.android.credentialmanager",
            // Xiaomi asks whether an app may open another.
            "com.miui.securitycenter",
            // Samsung Pass fills in logins.
            "com.samsung.android.samsungpass", "com.samsung.android.samsungpassautofill",
        )

        /** Custom tabs of Chrome and those made from it, Samsung Internet and Firefox. */
        private fun isTab(cls: String) = cls.contains("customtab", ignoreCase = true)
    }
}
