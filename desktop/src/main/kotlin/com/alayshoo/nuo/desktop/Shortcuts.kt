package com.alayshoo.nuo.desktop

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key

/**
 * The keyboard's way to what's on screen. The page in front says what each
 * key does while it's up; the window passes the keys on.
 */
class Shortcuts {
    /** With Ctrl held: these work even while typing. */
    val withControl = mutableMapOf<Pair<Key, Boolean>, () -> Unit>()
    /** A key alone, when nothing is being typed. */
    val alone = mutableMapOf<Key, () -> Unit>()
    /**
     * Keeps the note being written, before the app locks, closes or loses the
     * front, then does what it's given. If the note can't be kept it doesn't:
     * the page says why, with the words still on it.
     */
    var keep: (then: (() -> Unit)?) -> Unit = Nothing

    fun nothingOpen() { keep = Nothing }

    private companion object {
        val Nothing: ((() -> Unit)?) -> Unit = { it?.invoke() }
    }

    fun control(e: KeyEvent): Boolean {
        if (!e.isCtrlPressed || e.isAltPressed || e.isMetaPressed) return false
        val act = withControl[e.key to e.isShiftPressed] ?: return false
        act()
        return true
    }

    fun plain(e: KeyEvent): Boolean {
        if (e.isCtrlPressed || e.isAltPressed || e.isMetaPressed || e.isShiftPressed) return false
        val act = alone[e.key] ?: return false
        act()
        return true
    }
}
