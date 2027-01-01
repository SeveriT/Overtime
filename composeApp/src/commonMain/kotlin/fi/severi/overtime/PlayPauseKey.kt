package fi.severi.overtime

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The play / pause key does two things: a tap pauses or resumes (when the key comes up), and holding it
 * speeds playback up until it's let go. [setFast] switches the speed and says whether it could; if not
 * (paused, or live with nothing to catch up on), a long press counts as a tap.
 */
class PlayPauseKey(
    private val scope: CoroutineScope,
    private val holdMs: Long = HOLD_MS,
    private val togglePause: () -> Unit,
    private val setFast: (Boolean) -> Boolean,
) {
    private val lock = Any()
    private var heldKey: Long? = null
    private var fast = false
    private var timer: Job? = null

    /** The key went down; the repeats Windows sends while it's held are ignored. */
    fun press(keyCode: Long) = synchronized(lock) {
        if (heldKey != null) return@synchronized
        heldKey = keyCode
        timer = scope.launch {
            delay(holdMs)
            synchronized(lock) { if (isActive) fast = setFast(true) }
        }
    }

    /** A key came up. False if it isn't the one being held. */
    fun release(keyCode: Long): Boolean = synchronized(lock) {
        if (heldKey != keyCode) return@synchronized false
        if (!end()) togglePause()
        true
    }

    /** The window lost the keyboard, so the key coming up won't be heard: back to normal speed, no pause. */
    fun cancel() {
        synchronized(lock) { end() }
    }

    /** Returns whether playback was sped up. */
    private fun end(): Boolean {
        timer?.cancel()
        timer = null
        heldKey = null
        val wasFast = fast
        fast = false
        if (wasFast) setFast(false)
        return wasFast
    }

    private companion object {
        /** Held longer than this it's no longer a tap. */
        const val HOLD_MS = 350L
    }
}
