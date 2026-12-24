package app.tunely.mac

import java.io.File

/** The apps on this Mac, for rules about them. An app is known by its path, such as /Applications/Safari.app. */
object MacApps {
    fun name(app: String): String = app.trimEnd('/').substringAfterLast('/').removeSuffix(".app")

    /**
     * The programs that belong to [app], in the words of Xray's rules: a folder with a / at the end, or
     * a program's name. Those inside it, like a browser's helpers, are in its folder.
     */
    fun programs(app: String): List<String> {
        val real = runCatching { File(app).canonicalPath }.getOrDefault(app)
        return listOf(app, real).distinct().map { if (File(it).isFile) it else it.trimEnd('/') + "/" } +
            // Its pages are loaded by a part of macOS, for other apps that show web pages too.
            if (name(app) == "Safari") listOf("Safari", "com.apple.WebKit.Networking") else emptyList()
    }

    /** What is installed, by name. Reads folders, so not for the thread that draws. */
    fun installed(home: File = File(System.getProperty("user.home"))): List<String> =
        listOf(File("/Applications"), File(home, "Applications"), File("/System/Applications"))
            .flatMap { apps(it, deep = true) }.distinctBy { name(it) }.filter { name(it) != "Tunely" }.sortedBy { name(it).lowercase() }

    private fun apps(folder: File, deep: Boolean): List<String> = folder.listFiles().orEmpty().filter { !it.name.startsWith(".") }.flatMap { f ->
        if (f.name.endsWith(".app")) listOf(f.path) else if (deep && f.isDirectory) apps(f, deep = false) else emptyList()
    }
}
