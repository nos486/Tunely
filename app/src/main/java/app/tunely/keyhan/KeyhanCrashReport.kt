package app.tunely.keyhan

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import app.tunely.data.LogBus
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keyhan's library runs in Tunely's own process, so a native crash in it takes the whole app down
 * and leaves nothing on the Logs screen (that buffer is in memory). Android does keep a record of
 * why the last run ended, and for a native crash it keeps the tombstone (the native stack trace).
 *
 * On the next start this reads that record and, if the app went down with a crash, puts the reason,
 * the tombstone and the tail of the library's own log into [LogBus] so the user can share it from
 * the Logs screen. It runs once per crash (a marker file holds the last one reported), reads only
 * what Android already wrote, and starts no background work, so it costs nothing while connected.
 */
object KeyhanCrashReport {

    private const val TRACE_LIMIT = 16_000
    private const val NATIVE_LOG_TAIL = 4_000

    /** Call once at app start. Safe on every Android version; does nothing before Android 11. */
    fun collect(ctx: Context) {
        runCatching { report(ctx) }
    }

    private fun report(ctx: Context) {
        if (Build.VERSION.SDK_INT < 30) return
        val am = ctx.getSystemService(ActivityManager::class.java) ?: return
        val exits = runCatching { am.getHistoricalProcessExitReasons(null, 0, 1) }.getOrNull() ?: return
        val last = exits.firstOrNull() ?: return

        val marker = File(ctx.filesDir, "keyhan.lastcrash")
        val seen = runCatching { marker.readText().trim().toLong() }.getOrNull() ?: 0L
        if (last.timestamp <= seen) return
        runCatching { marker.writeText(last.timestamp.toString()) }

        if (!isCrash(last.reason)) return

        val when_ = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(last.timestamp))
        val head = buildString {
            append("Previous run ended unexpectedly at ").append(when_).append(" — ")
            append(reasonName(last.reason))
            last.description?.takeIf { it.isNotBlank() }?.let { append(" (").append(it).append(")") }
        }
        LogBus.e(null, head)

        val trace = runCatching {
            last.traceInputStream?.bufferedReader()?.use { it.readText() }
        }.getOrNull()?.takeIf { it.isNotBlank() }
        if (trace != null) {
            LogBus.e(null, "Crash trace:\n" + trace.take(TRACE_LIMIT))
        }

        val nativeLog = File(ctx.cacheDir, "keyhan.log")
        val tail = runCatching {
            if (nativeLog.exists()) nativeLog.readText().takeLast(NATIVE_LOG_TAIL) else null
        }.getOrNull()?.takeIf { it.isNotBlank() }
        if (tail != null) {
            LogBus.e(null, "Keyhan library log (end):\n" + tail)
        }
    }

    private fun isCrash(reason: Int): Boolean = when (reason) {
        ApplicationExitInfo.REASON_CRASH_NATIVE,
        ApplicationExitInfo.REASON_CRASH,
        ApplicationExitInfo.REASON_SIGNALED,
        ApplicationExitInfo.REASON_LOW_MEMORY,
        ApplicationExitInfo.REASON_ANR -> true
        else -> false
    }

    private fun reasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
        ApplicationExitInfo.REASON_CRASH -> "app crash"
        ApplicationExitInfo.REASON_SIGNALED -> "killed by a signal"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "out of memory"
        ApplicationExitInfo.REASON_ANR -> "not responding"
        else -> "reason $reason"
    }
}
