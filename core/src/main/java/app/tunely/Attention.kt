package app.tunely

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Whether anyone is looking. Tunely runs all day, nearly always unseen, so what only serves the eye
 * (byte counts, clocks, delays) stops then, and what keeps connections up gets by with less.
 * The host sets both.
 */
object Attention {
    private val _watched = MutableStateFlow(false)

    /** Tunely's own window or screen is visible. */
    val watched: StateFlow<Boolean> = _watched

    /** The device is in use, by whatever program. Stays true where nobody sets it. */
    @Volatile var screenOn = true

    fun watch(on: Boolean) {
        _watched.value = on
    }
}
