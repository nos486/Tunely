package app.tunely.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import app.tunely.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Updates the debug build from the public "debug" GitHub release.
 * CI uploads tunely-debug.apk and a small version.json next to it on every push to main.
 */
object Updater {
    private const val BASE = "https://github.com/nos486/Tunely/releases/download/debug"
    const val APK_URL = "$BASE/tunely-debug.apk"
    private const val VERSION_URL = "$BASE/version.json"

    /** Only debug builds share the key the debug release is signed with. */
    val supported: Boolean get() = BuildConfig.BUILD_TYPE == "debug"

    @Serializable
    data class Remote(val versionCode: Int, val versionName: String = "", val sha: String = "")

    private val json = Json { ignoreUnknownKeys = true }

    fun isNewer(remote: Remote, current: Int = BuildConfig.VERSION_CODE): Boolean = remote.versionCode > current

    suspend fun fetchLatest(): Remote = withContext(Dispatchers.IO) {
        // A query string sidesteps caches between the phone and GitHub.
        val conn = open("$VERSION_URL?t=${System.currentTimeMillis()}")
        val text = try {
            conn.inputStream.use { it.readBytes().decodeToString() }
        } finally {
            conn.disconnect()
        }
        json.decodeFromString(Remote.serializer(), text)
    }

    /** Downloads the APK into the cache and returns it. [onProgress] gets 0..1, or -1 when the size is unknown. */
    suspend fun download(ctx: Context, onProgress: (Float) -> Unit): File = withContext(Dispatchers.IO) {
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val part = File(dir, "tunely-update.apk.part")
        val conn = open(APK_URL)
        try {
            val total = conn.contentLengthLong
            conn.inputStream.use { input ->
                part.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var lastReport = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (done - lastReport > 128 * 1024) {
                            lastReport = done
                            onProgress(if (total > 0) done.toFloat() / total else -1f)
                        }
                    }
                    if (total > 0 && done != total) throw IOException("Download was cut off")
                }
            }
        } finally {
            conn.disconnect()
        }
        val apk = File(dir, "tunely-update.apk")
        if (!part.renameTo(apk)) throw IOException("Couldn't save the update")
        onProgress(1f)
        apk
    }

    /** Android 8+ asks the user once to let Tunely install apps. */
    fun canInstall(ctx: Context): Boolean = ctx.packageManager.canRequestPackageInstalls()

    fun openInstallPermission(ctx: Context) {
        val i = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
    }

    /** Hands the APK to the system installer. Servers and settings are kept because the signing key matches. */
    fun install(ctx: Context, apk: File) {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.updates", apk)
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT < 29) {
            @Suppress("DEPRECATION")
            i.putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
        }
        ctx.startActivity(i)
    }

    private fun open(url: String): HttpURLConnection {
        // GitHub answers with a redirect to its download host; HttpURLConnection follows https -> https.
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "Tunely/${BuildConfig.VERSION_NAME}")
        val code = conn.responseCode
        if (code != HttpURLConnection.HTTP_OK) {
            conn.disconnect()
            throw IOException(if (code == 404) "No update published yet" else "GitHub answered $code")
        }
        return conn
    }
}
