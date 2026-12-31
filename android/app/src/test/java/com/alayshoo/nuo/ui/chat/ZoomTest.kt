package com.alayshoo.nuo.ui.chat

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoomTest {
    private val view = Size(1000f, 2000f)
    private val middle = Offset(500f, 1000f)

    /** Where the point of the picture [p] (from its middle, at scale 1) is in the view. */
    private fun Zoom.shown(p: Offset) = middle + offset + p * scale

    @Test
    fun startsWholeAndNeverGoesSmaller() {
        val z = Zoom(view, Size(4000f, 2000f))
        assertEquals(Size(1000f, 500f), z.fitted)
        z.transform(middle, Offset(300f, 300f), 0.2f)
        assertEquals(1f, z.scale)
        assertEquals(Offset.Zero, z.offset)
        assertFalse(z.zoomed)
    }

    @Test
    fun whatIsUnderTheFingersStaysThere() {
        val z = Zoom(view, Size(1000f, 2000f))
        val fingers = Offset(700f, 600f)
        z.transform(fingers, Offset.Zero, 2f)
        z.transform(fingers, Offset.Zero, 1.5f)
        assertEquals(3f, z.scale, 0.001f)
        assertTrue(z.zoomed)
        val under = z.shown(fingers - middle)
        assertEquals(fingers.x, under.x, 0.01f)
        assertEquals(fingers.y, under.y, 0.01f)
    }

    @Test
    fun movesNoFurtherThanItsEdges() {
        // Twice as wide as the view, but still no taller than it: it moves sideways only.
        val z = Zoom(view, Size(1000f, 500f))
        z.transform(middle, Offset.Zero, 2f)
        z.transform(middle, Offset(9_000f, 9_000f), 1f)
        assertEquals(Offset(500f, 0f), z.offset)
        z.transform(middle, Offset(-9_000f, -9_000f), 1f)
        assertEquals(-500f, z.offset.x)
        assertEquals(0f, z.offset.y, 0f)
    }

    @Test
    fun aResizedWindowKeepsTheZoom() {
        val z = Zoom(view, Size(1000f, 2000f))
        z.transform(Offset(700f, 600f), Offset.Zero, 2f)
        val before = z.offset
        z.resize(Size(1000f, 1998f))
        assertEquals(2f, z.scale)
        assertEquals(before, z.offset)
        // Much smaller: brought back within its edges.
        z.transform(middle, Offset(9_000f, 9_000f), 1f)
        z.resize(Size(500f, 1000f))
        assertEquals(Offset(250f, 500f), z.offset)
    }

    @Test
    fun aDoubleTapOnALongScreenshotFillsTheWidth() {
        val z = Zoom(view, Size(1000f, 20_000f))
        assertEquals(10f, z.close, 0.001f)
        assertTrue(z.max >= z.close)
    }
}
