package app.tunely.data

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class Level { INFO, OK, WARN, ERROR }

data class LogLine(
    val time: Long,
    val level: Level,
    val profileId: String?,
    val profileName: String?,
    val text: String,
)

/** In-memory ring buffer of recent events. Never pass secrets in here. */
object LogBus {
    private const val MAX = 2000
    private val _lines = MutableStateFlow<List<LogLine>>(emptyList())
    val lines: StateFlow<List<LogLine>> = _lines

    fun log(level: Level, profile: Profile?, text: String) {
        val line = LogLine(System.currentTimeMillis(), level, profile?.id, profile?.displayName, text)
        synchronized(this) { _lines.value = (_lines.value + line).takeLast(MAX) }
        val tag = "Tunely"
        val msg = (profile?.displayName?.let { "$it · " } ?: "") + text
        when (level) {
            Level.ERROR -> Log.e(tag, msg)
            Level.WARN -> Log.w(tag, msg)
            else -> Log.i(tag, msg)
        }
    }

    fun i(p: Profile?, text: String) = log(Level.INFO, p, text)
    fun ok(p: Profile?, text: String) = log(Level.OK, p, text)
    fun w(p: Profile?, text: String) = log(Level.WARN, p, text)
    fun e(p: Profile?, text: String) = log(Level.ERROR, p, text)

    fun clear() = synchronized(this) { _lines.value = emptyList() }
}
