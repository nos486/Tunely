package app.tunely.keyhan

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.File

/**
 * Keyhan's library runs inside Tunely's process, so a crash in it ends the other connections too.
 * Android then starts Tunely again, which would start Keyhan again. This notes when the library is
 * in use; if the app went down with it, the next automatic start leaves Keyhan off, once, and the
 * rest comes back.
 */
class CrashGuard(private val file: File, private val crashedNatively: () -> Boolean?) {

    constructor(ctx: Context) : this(File(ctx.filesDir, "keyhan.running"), { lastExitWasNativeCrash(ctx) })

    /** True, one time, if the app went down because of the library since the last [finished]. */
    fun tripped(): Boolean {
        val stage = runCatching { file.readText() }.getOrNull() ?: return false
        file.delete()
        // Without a reason from Android (before 11), only signing in counts: the app may also have
        // been stopped for memory or an update while Keyhan was connected.
        return crashedNatively() ?: (stage == SIGNING_IN)
    }

    fun signingIn() = note(SIGNING_IN)
    fun connected() = note(CONNECTED)

    fun finished() {
        file.delete()
    }

    private fun note(stage: String) {
        runCatching { file.writeText(stage) }
    }

    private companion object {
        const val SIGNING_IN = "signing in"
        const val CONNECTED = "connected"

        /** Null when Android can't tell. */
        fun lastExitWasNativeCrash(ctx: Context): Boolean? {
            if (Build.VERSION.SDK_INT < 30) return null
            val exits = runCatching {
                ctx.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 1)
            }.getOrNull() ?: return null
            return exits.firstOrNull()?.let { it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE }
        }
    }
}
