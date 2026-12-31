package com.alayshoo.nuo.desktop

import androidx.compose.ui.graphics.Color
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.BaseTSD.LONG_PTR
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.platform.win32.WinDef.LPARAM
import com.sun.jna.platform.win32.WinDef.LRESULT
import com.sun.jna.platform.win32.WinDef.WPARAM
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import java.awt.Desktop
import java.awt.desktop.SystemSleepEvent
import java.awt.desktop.SystemSleepListener
import java.awt.desktop.UserSessionEvent
import java.awt.desktop.UserSessionListener

/** What the window asks of Windows itself; none of it does anything elsewhere. */
object WindowsWindow {
    /** Leaves the window out of screenshots, recordings and shared screens. True if Windows does. */
    fun hideFromCapture(window: Long, hide: Boolean): Boolean = onWindows && runCatching {
        val w = HWND(Pointer(window))
        if (!hide) User.lib.SetWindowDisplayAffinity(w, 0)
        // Before Windows 10 2004 it can't be left out, only drawn as a black box.
        else User.lib.SetWindowDisplayAffinity(w, ExcludeFromCapture) || User.lib.SetWindowDisplayAffinity(w, BlackInCapture)
    }.getOrDefault(false)

    /** The window's thin edge in the app's own colour, with round corners (Windows 11; on 10 it has neither). */
    fun edge(window: Long, color: Color, dark: Boolean) {
        if (!onWindows) return
        runCatching {
            val h = HWND(Pointer(window))
            fun set(what: Int, value: Int) = Dwm.lib.DwmSetWindowAttribute(h, what, IntByReference(value), 4)
            fun part(c: Float) = (c * 255 + 0.5f).toInt()
            set(DarkMode, if (dark) 1 else 0)
            set(Corners, RoundCorners)
            set(BorderColor, part(color.red) or (part(color.green) shl 8) or (part(color.blue) shl 16))
        }
    }

    /**
     * The window without the system's title bar, which still acts like any
     * other on Windows: it has a shadow, snaps to the sides, and moves and
     * resizes as they do. It's given the styles of an ordinary window, and
     * the room those would take for a title bar is given back to the page.
     */
    class Frame(private val window: java.awt.Window) {
        private val handle = if (onWindows) HWND(Native.getComponentPointer(window)) else null
        private var old: LONG_PTR? = null
        /** Paints the window before the page is drawn on it; none until [behind] is called. */
        @Volatile private var brush: Pointer? = null

        // Held here for as long as the window is: Windows calls it.
        private val proc = object : WindowProc {
            override fun callback(h: HWND, message: Int, w: WPARAM, l: LPARAM): LRESULT = when {
                message == NcCalcSize && w.toInt() != 0 -> {
                    // Filling the screen, Windows puts its edges just outside: only what's on the screen is the page's.
                    if (WindowProcs.lib.IsZoomed(h)) {
                        val r = Pointer(l.toLong())
                        val x = metric(SizeFrameX) + metric(PaddedBorder)
                        val y = metric(SizeFrameY) + metric(PaddedBorder)
                        r.setInt(0, r.getInt(0) + x); r.setInt(4, r.getInt(4) + y)
                        r.setInt(8, r.getInt(8) - x); r.setInt(12, r.getInt(12) - y)
                    }
                    LRESULT(0)
                }
                // Java leaves this undone, and the part just uncovered by resizing would show white.
                message == EraseBackground && brush != null -> {
                    val r = Memory(16)
                    WindowProcs.lib.GetClientRect(h, r)
                    WindowProcs.lib.FillRect(Pointer(w.toLong()), r, brush!!)
                    LRESULT(1)
                }
                // Asked by [drag]. Only this thread can let go of the mouse for the window.
                message == StartDrag -> {
                    WindowProcs.lib.ReleaseCapture()
                    // Comes back once the window is let go. Windows kept the button's release to itself, so the app is told.
                    WindowProcs.lib.SendMessageW(h, NcLeftDown, WPARAM(Caption), LPARAM(0))
                    WindowProcs.lib.PostMessageW(h, LeftUp, WPARAM(0), LPARAM(0))
                    LRESULT(0)
                }
                else -> WindowProcs.lib.CallWindowProcW(old!!, h, message, w, l)
            }
        }

        init {
            val h = handle
            if (h != null) runCatching {
                val lib = WindowProcs.lib
                old = lib.GetWindowLongPtrW(h, WndProc)
                lib.SetWindowLongPtrW(h, WndProc, proc)
                val style = lib.GetWindowLongPtrW(h, Style).toLong()
                lib.SetWindowLongPtrW(h, Style, LONG_PTR(style or OrdinaryWindow))
                lib.SetWindowPos(h, null, 0, 0, 0, 0, FrameChanged)
            }.onFailure { System.err.println("Couldn't set up the window's frame: $it") }
        }

        /** The colour of what isn't drawn yet. The few brushes this makes, one for each colour, are kept. */
        fun behind(color: java.awt.Color) {
            if (handle == null) return
            brush = brushes.getOrPut(color.rgb) { Brushes.lib.CreateSolidBrush(color.red or (color.green shl 8) or (color.blue shl 16)) }
        }

        private val brushes = mutableMapOf<Int, Pointer>()

        private fun metric(what: Int) = WindowProcs.lib.GetSystemMetrics(what)

        /** The mouse is down on the bar: Windows moves the window with it, snapping it to the sides as it does any other. */
        fun drag() {
            if (handle != null) { WindowProcs.lib.PostMessageW(handle, StartDrag, WPARAM(0), LPARAM(0)); return }
            // Elsewhere, it's moved here for as long as the mouse is down.
            val from = java.awt.MouseInfo.getPointerInfo().location
            val at = window.location
            val follow = object : java.awt.event.AWTEventListener {
                override fun eventDispatched(e: java.awt.AWTEvent) {
                    if (e.id == java.awt.event.MouseEvent.MOUSE_RELEASED) { java.awt.Toolkit.getDefaultToolkit().removeAWTEventListener(this); return }
                    if (e.id != java.awt.event.MouseEvent.MOUSE_DRAGGED) return
                    val now = java.awt.MouseInfo.getPointerInfo().location
                    window.setLocation(at.x + now.x - from.x, at.y + now.y - from.y)
                }
            }
            java.awt.Toolkit.getDefaultToolkit().addAWTEventListener(follow, java.awt.AWTEvent.MOUSE_EVENT_MASK or java.awt.AWTEvent.MOUSE_MOTION_EVENT_MASK)
        }

        /** Off Windows, a window without a frame would fill the screen under its taskbar too. */
        fun fitScreen() {
            if (handle != null) return
            val g = window.graphicsConfiguration
            val b = g.bounds
            val i = java.awt.Toolkit.getDefaultToolkit().getScreenInsets(g)
            (window as? java.awt.Frame)?.maximizedBounds = java.awt.Rectangle(b.x + i.left, b.y + i.top, b.width - i.left - i.right, b.height - i.top - i.bottom)
        }

        private companion object {
            const val EraseBackground = 0x0014
            const val NcCalcSize = 0x0083
            const val NcLeftDown = 0x00A1
            const val LeftUp = 0x0202
            /** A message of the app's own. */
            const val StartDrag = 0x8000 + 0x4E
            const val Caption = 2L
            const val WndProc = -4
            const val Style = -16
            /** Caption, sizing edges, and the minimize and maximize boxes. */
            const val OrdinaryWindow = 0x00C00000L or 0x00040000L or 0x00020000L or 0x00010000L
            /** Neither moved, sized nor brought forward: only its frame is worked out again. */
            const val FrameChanged = 0x0020 or 0x0001 or 0x0002 or 0x0004 or 0x0010
            const val SizeFrameX = 32
            const val SizeFrameY = 33
            const val PaddedBorder = 92
        }
    }

    /** Calls [lock] when Windows is locked, another user takes over, or the computer goes to sleep. */
    fun onAway(lock: () -> Unit) {
        val desktop = runCatching { Desktop.getDesktop() }.getOrNull() ?: return
        if (desktop.isSupported(Desktop.Action.APP_EVENT_USER_SESSION)) desktop.addAppEventListener(object : UserSessionListener {
            override fun userSessionDeactivated(e: UserSessionEvent) = lock()
            override fun userSessionActivated(e: UserSessionEvent) {}
        })
        if (desktop.isSupported(Desktop.Action.APP_EVENT_SYSTEM_SLEEP)) desktop.addAppEventListener(object : SystemSleepListener {
            override fun systemAboutToSleep(e: SystemSleepEvent) = lock()
            override fun systemAwoke(e: SystemSleepEvent) {}
        })
    }

    private const val ExcludeFromCapture = 0x11
    private const val BlackInCapture = 0x1
    private const val DarkMode = 20
    private const val Corners = 33
    private const val RoundCorners = 2
    private const val BorderColor = 34

    @Suppress("FunctionName")
    private interface User : StdCallLibrary {
        fun SetWindowDisplayAffinity(window: HWND, affinity: Int): Boolean
        companion object { val lib: User by lazy { Native.load("user32", User::class.java) } }
    }

    @Suppress("FunctionName")
    private interface Dwm : StdCallLibrary {
        fun DwmSetWindowAttribute(window: HWND, attribute: Int, value: IntByReference, size: Int): Int
        companion object { val lib: Dwm by lazy { Native.load("dwmapi", Dwm::class.java) } }
    }
}

private interface WindowProc : StdCallLibrary.StdCallCallback {
    fun callback(h: HWND, message: Int, w: WPARAM, l: LPARAM): LRESULT
}

@Suppress("FunctionName")
private interface WindowProcs : StdCallLibrary {
    fun GetWindowLongPtrW(h: HWND, index: Int): LONG_PTR
    fun SetWindowLongPtrW(h: HWND, index: Int, value: LONG_PTR): LONG_PTR
    fun SetWindowLongPtrW(h: HWND, index: Int, value: WindowProc): LONG_PTR
    fun CallWindowProcW(old: LONG_PTR, h: HWND, message: Int, w: WPARAM, l: LPARAM): LRESULT
    fun SendMessageW(h: HWND, message: Int, w: WPARAM, l: LPARAM): LRESULT
    fun PostMessageW(h: HWND, message: Int, w: WPARAM, l: LPARAM): Boolean
    fun SetWindowPos(h: HWND, after: HWND?, x: Int, y: Int, width: Int, height: Int, flags: Int): Boolean
    fun GetClientRect(h: HWND, rect: Pointer): Boolean
    fun FillRect(dc: Pointer, rect: Pointer, brush: Pointer): Int
    fun ReleaseCapture(): Boolean
    fun IsZoomed(h: HWND): Boolean
    fun GetSystemMetrics(what: Int): Int

    companion object { val lib: WindowProcs by lazy { Native.load("user32", WindowProcs::class.java) } }
}

@Suppress("FunctionName")
private interface Brushes : StdCallLibrary {
    fun CreateSolidBrush(color: Int): Pointer

    companion object { val lib: Brushes by lazy { Native.load("gdi32", Brushes::class.java) } }
}
