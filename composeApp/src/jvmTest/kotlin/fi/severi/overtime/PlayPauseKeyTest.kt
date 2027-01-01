package fi.severi.overtime

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlayPauseKeyTest {
    private val scope = CoroutineScope(Dispatchers.Default)
    private val log = CopyOnWriteArrayList<String>()
    private var canSpeedUp = true

    @AfterTest
    fun cleanUp() = scope.cancel()

    private fun key(holdMs: Long) = PlayPauseKey(scope, holdMs, togglePause = { log += "toggle" }) { fast ->
        log += if (fast) "fast" else "normal"
        canSpeedUp
    }

    private fun waitForLog(size: Int) {
        val deadline = System.currentTimeMillis() + 5_000
        while (log.size < size && System.currentTimeMillis() < deadline) Thread.sleep(5)
    }

    @Test
    fun tapPausesOnRelease() {
        val key = key(holdMs = 60_000)
        key.press(SPACE)
        key.press(SPACE) // auto-repeat
        assertEquals(emptyList(), log.toList())
        assertTrue(key.release(SPACE))
        assertEquals(listOf("toggle"), log.toList())
        assertFalse(key.release(SPACE))
    }

    @Test
    fun holdSpeedsUpUntilReleased() {
        val key = key(holdMs = 1)
        key.press(SPACE)
        waitForLog(1)
        key.press(SPACE) // auto-repeat
        assertFalse(key.release(OTHER))
        assertTrue(key.release(SPACE))
        assertEquals(listOf("fast", "normal"), log.toList())
    }

    @Test
    fun holdCountsAsTapWhenItCannotSpeedUp() {
        canSpeedUp = false
        val key = key(holdMs = 1)
        key.press(SPACE)
        waitForLog(1)
        key.release(SPACE)
        assertEquals(listOf("fast", "toggle"), log.toList())
    }

    @Test
    fun losingTheKeyboardEndsTheHoldWithoutPausing() {
        val key = key(holdMs = 1)
        key.press(SPACE)
        waitForLog(1)
        key.cancel()
        assertFalse(key.release(SPACE))
        assertEquals(listOf("fast", "normal"), log.toList())
    }

    private companion object {
        const val SPACE = 32L
        const val OTHER = 75L
    }
}
