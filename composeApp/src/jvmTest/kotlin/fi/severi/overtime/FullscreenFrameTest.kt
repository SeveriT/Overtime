package fi.severi.overtime

import java.awt.Frame
import javax.swing.JFrame
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull

/**
 * Shows real windows, so it needs a desktop; set OVERTIME_SMOKE=1 to enable. To try the other ways Java can draw and
 * scale, set JAVA_TOOL_OPTIONS to -Dsun.java2d.d3d=false (the frame used to stay on) or -Dsun.java2d.uiScale=1.25.
 */
class FullscreenFrameTest {
    @Test
    fun coversTheMonitorAndComesBackFromANormalWindow() = check(Frame.NORMAL)

    @Test
    fun coversTheMonitorAndComesBackFromAMaximisedWindow() = check(Frame.MAXIMIZED_BOTH)

    private fun check(state: Int) {
        if (System.getenv("OVERTIME_SMOKE") != "1") return
        val window = JFrame("Overtime fullscreen test")
        try {
            onUi { window.setBounds(200, 150, 900, 600); window.extendedState = state; window.isVisible = true }
            val before = assertNotNull(FullscreenFrame.contentEdges(window))
            val monitor = assertNotNull(FullscreenFrame.monitorEdges(window))
            assertNotEquals(monitor, before)

            var saved: FullscreenFrame.Saved? = null
            onUi { saved = FullscreenFrame.enter(window) }
            assertEquals(state == Frame.MAXIMIZED_BOTH, assertNotNull(saved).maximized)
            assertEquals(monitor, FullscreenFrame.contentEdges(window))
            assertEquals(window.size, window.contentPane.size)

            onUi { FullscreenFrame.leave(window, saved!!) }
            assertEquals(before, FullscreenFrame.contentEdges(window))
            assertEquals(state, window.extendedState)
        } finally {
            onUi { window.dispose() }
        }
    }

    private fun onUi(block: () -> Unit) {
        SwingUtilities.invokeAndWait(block)
        // Windows and Java settle on the new size.
        Thread.sleep(400)
    }
}
