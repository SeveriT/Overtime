package fi.severi.overtime

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.awt.Window

/**
 * Fullscreen: takes the window's frame off and fits it to the whole monitor, then puts it back exactly as it was.
 *
 * Java's own fullscreen (and so Compose's) isn't used. It only takes the frame off when it draws with Direct3D;
 * on a PC where it can't, the frame stays on, which leaves gaps at the sides and the bottom and the title bar
 * at the top. It also ends by itself when the window is minimised. Everything here is in real pixels, so
 * display scaling and rounding don't matter.
 */
internal object FullscreenFrame {
    private const val GWL_STYLE = -16
    private const val WS_CAPTION = 0x00C00000L
    private const val WS_THICKFRAME = 0x00040000L
    private const val FRAME = WS_CAPTION or WS_THICKFRAME
    private const val SWP_NOSIZE = 0x0001
    private const val SWP_NOMOVE = 0x0002
    private const val SWP_NOZORDER = 0x0004
    private const val SWP_NOACTIVATE = 0x0010
    private const val SWP_FRAMECHANGED = 0x0020
    private const val MONITOR_DEFAULTTONEAREST = 2
    private const val WINDOWPLACEMENT_SIZE = 44L
    private const val MONITORINFO_SIZE = 40L
    private const val RECT_SIZE = 16L

    /** Where WINDOWPLACEMENT keeps the window's state and its normal bounds. */
    private const val PLACEMENT_SHOW = 8L
    private const val PLACEMENT_NORMAL = 28L
    private const val SW_SHOWNORMAL = 1
    private const val SW_SHOWMAXIMIZED = 3

    @Suppress("FunctionName")
    private interface User32Api : Library {
        fun GetWindowLongPtrW(hwnd: Pointer, index: Int): Long
        fun SetWindowLongPtrW(hwnd: Pointer, index: Int, value: Long): Long
        fun SetWindowPos(hwnd: Pointer, after: Pointer?, x: Int, y: Int, width: Int, height: Int, flags: Int): Boolean
        fun GetWindowPlacement(hwnd: Pointer, placement: Pointer): Boolean
        fun SetWindowPlacement(hwnd: Pointer, placement: Pointer): Boolean
        fun GetClientRect(hwnd: Pointer, rect: Pointer): Boolean
        fun ClientToScreen(hwnd: Pointer, point: Pointer): Boolean
        fun IsIconic(hwnd: Pointer): Boolean
        fun MonitorFromWindow(hwnd: Pointer, flags: Int): Pointer?
        fun GetMonitorInfoW(monitor: Pointer, info: Pointer): Boolean
    }

    private val user32: User32Api? by lazy {
        if (!System.getProperty("os.name").orEmpty().startsWith("Windows")) null
        else runCatching { Native.load("user32", User32Api::class.java) }.getOrNull()
    }

    /** The window before fullscreen: its frame, and its normal size, position and maximised state. */
    class Saved internal constructor(internal val frame: Long, internal val placement: Memory) {
        val maximized: Boolean get() = placement.getInt(PLACEMENT_SHOW) == SW_SHOWMAXIMIZED
    }

    /** Left, top, right and bottom in screen pixels. */
    data class Edges(val left: Int, val top: Int, val right: Int, val bottom: Int)

    /** Makes [window] fullscreen on the monitor it is on. Null, and nothing done, if that isn't available. */
    fun enter(window: Window): Saved? = call(window) { api, hwnd ->
        val placement = Memory(WINDOWPLACEMENT_SIZE).apply { clear(); setInt(0, WINDOWPLACEMENT_SIZE.toInt()) }
        val monitor = monitorEdges(window)
        if (monitor == null || !api.GetWindowPlacement(hwnd, placement)) return@call null
        val style = api.GetWindowLongPtrW(hwnd, GWL_STYLE)
        api.SetWindowLongPtrW(hwnd, GWL_STYLE, style and FRAME.inv())
        // Not maximised while fullscreen, and straight to the monitor's size rather than via the normal one.
        val full = Memory(WINDOWPLACEMENT_SIZE).apply {
            write(0, placement.getByteArray(0, WINDOWPLACEMENT_SIZE.toInt()), 0, WINDOWPLACEMENT_SIZE.toInt())
            setInt(PLACEMENT_SHOW, SW_SHOWNORMAL)
            write(PLACEMENT_NORMAL, intArrayOf(monitor.left, monitor.top, monitor.right, monitor.bottom), 0, 4)
        }
        api.SetWindowPlacement(hwnd, full)
        fit(api, hwnd, window, monitor)
        Saved(style and FRAME, placement)
    }

    /** Fits a fullscreen [window] to its monitor again if it no longer is, such as after a resolution change. */
    fun refit(window: Window) {
        call(window) { api, hwnd ->
            val monitor = monitorEdges(window) ?: return@call
            if (!api.IsIconic(hwnd) && contentEdges(window) != monitor) fit(api, hwnd, window, monitor)
        }
    }

    /** Leaves fullscreen: the frame, size, position and maximised state from before. */
    fun leave(window: Window, saved: Saved) {
        call(window) { api, hwnd ->
            api.SetWindowLongPtrW(hwnd, GWL_STYLE, api.GetWindowLongPtrW(hwnd, GWL_STYLE) or saved.frame)
            api.SetWindowPos(hwnd, null, 0, 0, 0, 0, SWP_NOMOVE or SWP_NOSIZE or SWP_NOZORDER or SWP_NOACTIVATE or SWP_FRAMECHANGED)
            api.SetWindowPlacement(hwnd, saved.placement)
            layOut(window)
        }
    }

    private fun fit(api: User32Api, hwnd: Pointer, window: Window, monitor: Edges) {
        api.SetWindowPos(
            hwnd, null, monitor.left, monitor.top, monitor.right - monitor.left, monitor.bottom - monitor.top,
            SWP_NOZORDER or SWP_NOACTIVATE or SWP_FRAMECHANGED,
        )
        layOut(window)
    }

    /** Java doesn't notice by itself when only the frame changed and not the window's size. */
    private fun layOut(window: Window) {
        window.invalidate()
        window.validate()
    }

    /** The part of [window] inside its frame, where the app is drawn. */
    fun contentEdges(window: Window): Edges? = call(window) { api, hwnd ->
        val rect = Memory(RECT_SIZE).apply { clear() }
        val origin = Memory(8).apply { clear() }
        if (!api.GetClientRect(hwnd, rect) || !api.ClientToScreen(hwnd, origin)) return@call null
        val x = origin.getInt(0)
        val y = origin.getInt(4)
        Edges(x, y, x + rect.getInt(8), y + rect.getInt(12))
    }

    /** The whole monitor [window] is on, taskbar included. */
    fun monitorEdges(window: Window): Edges? = call(window) { api, hwnd ->
        val monitor = api.MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST) ?: return@call null
        val info = Memory(MONITORINFO_SIZE).apply { clear(); setInt(0, MONITORINFO_SIZE.toInt()) }
        if (!api.GetMonitorInfoW(monitor, info)) return@call null
        Edges(info.getInt(4), info.getInt(8), info.getInt(12), info.getInt(16))
    }

    private fun <T> call(window: Window, block: (User32Api, Pointer) -> T?): T? {
        val api = user32 ?: return null
        return runCatching { Native.getWindowPointer(window)?.let { block(api, it) } }.getOrNull()
    }
}
