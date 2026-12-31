package com.alayshoo.nuo.ui.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.util.lerp

/**
 * How far into a picture the person has zoomed, and where. The picture starts
 * whole in the middle of [view]; [scale] is how many times that size it is,
 * and [offset] how far its middle has moved from the view's.
 */
internal class Zoom(view: Size, private val image: Size) {
    private var view by mutableStateOf(view)

    /** The picture whole, as large as the view allows. */
    val fitted: Size get() = minOf(view.width / image.width, view.height / image.height).let { Size(image.width * it, image.height * it) }

    /** What fills the view both ways: a long screenshot is only readable from there. */
    private val cover get() = maxOf(view.width / fitted.width, view.height / fitted.height)

    /** Close enough to see its own pixels, and always a good way in. */
    val max: Float get() = maxOf(5f, cover * 2, image.width / fitted.width * 3)

    /** Where a double tap goes. */
    val close: Float get() = maxOf(2.5f, cover)

    var scale by mutableFloatStateOf(1f)
        private set
    var offset by mutableStateOf(Offset.Zero)
        private set

    val zoomed: Boolean get() = scale > 1.01f

    /** The window changed size: still as far in, and within the new edges. */
    fun resize(to: Size) {
        if (to == view) return
        view = to
        set(scale.coerceIn(1f, max), offset)
    }

    /** Moves by [pan] and zooms by [by], keeping what is under [at] (a point in the view) there. */
    fun transform(at: Offset, pan: Offset, by: Float) {
        val to = (scale * by).coerceIn(1f, max)
        val target = around(at, to)
        set(to, target + pan)
    }

    /** The offset that keeps what is under [at] in place at scale [to], within the picture's edges. */
    fun around(at: Offset, to: Float): Offset {
        val fromMiddle = at - Offset(view.width / 2, view.height / 2)
        return within(fromMiddle + (offset - fromMiddle) * (to / scale), to)
    }

    /** Part of the way, [at] from 0 to 1, from one place to another. */
    fun between(fromScale: Float, from: Offset, toScale: Float, to: Offset, at: Float) = set(lerp(fromScale, toScale, at), lerp(from, to, at))

    private fun set(to: Float, target: Offset) {
        scale = to
        offset = within(target, to)
    }

    /** No further than the picture's edges; a side that fits stays in the middle. */
    private fun within(o: Offset, at: Float): Offset {
        val x = ((fitted.width * at - view.width) / 2).coerceAtLeast(0f)
        val y = ((fitted.height * at - view.height) / 2).coerceAtLeast(0f)
        return Offset(o.x.coerceIn(-x, x), o.y.coerceIn(-y, y))
    }
}
