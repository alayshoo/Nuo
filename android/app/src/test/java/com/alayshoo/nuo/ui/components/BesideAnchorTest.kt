package com.alayshoo.nuo.ui.components

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Test

/** Where a menu's card lands: 100 by 80, on a 400 by 800 screen kept 48 clear at the top and bottom. */
class BesideAnchorTest {
    private fun card(anchor: IntRect, alignEnd: Boolean = false, rtl: Boolean = false, screen: IntSize = IntSize(400, 800)): IntOffset =
        BesideAnchor(alignEnd, gap = 4, roomX = 12, roomY = 20, margin = 48)
            .calculatePosition(anchor, screen, if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr, IntSize(100 + 24, 80 + 40))
            // The window's corner is out by the shadow's room; the card is what lines up.
            .let { IntOffset(it.x + 12, it.y + 20) }

    @Test
    fun belowItsAnchorAtEitherEnd() {
        val anchor = IntRect(20, 100, 380, 150)
        assertEquals(IntOffset(20, 154), card(anchor))
        assertEquals(IntOffset(280, 154), card(anchor, alignEnd = true))
    }

    @Test
    fun mirroredRightToLeft() {
        val anchor = IntRect(20, 100, 380, 150)
        assertEquals(IntOffset(280, 154), card(anchor, rtl = true))
        assertEquals(IntOffset(20, 154), card(anchor, alignEnd = true, rtl = true))
    }

    @Test
    fun aboveWhenThereIsNoRoomBelow() = assertEquals(IntOffset(20, 616), card(IntRect(20, 700, 380, 750)))

    @Test
    fun overTheEndOfAnAnchorTallerThanTheScreen() = assertEquals(IntOffset(20, 672), card(IntRect(20, -200, 380, 900)))

    @Test
    fun neverOffTheSides() {
        assertEquals(300, card(IntRect(350, 100, 390, 150)).x)
        assertEquals(0, card(IntRect(10, 100, 50, 150), alignEnd = true).x)
    }
}
