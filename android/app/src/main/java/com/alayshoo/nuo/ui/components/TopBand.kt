package com.alayshoo.nuo.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * The band under the status bar, over the top of the page. The page's
 * content sits below it, so whatever covers the page there (a scrim behind a
 * sheet, an open note's colour) colours the band too, through [TintTopBand].
 * Layers are laid over the page's colour in the order they came.
 */
class TopBand {
    private class Layer(val key: Any, val color: Color)
    private val layers = mutableStateListOf<Layer>()

    val colors: List<Color> get() = layers.map { it.color }

    internal fun set(key: Any, color: Color) {
        val i = layers.indexOfFirst { it.key === key }
        if (i < 0) layers.add(Layer(key, color)) else if (layers[i].color != color) layers[i] = Layer(key, color)
    }

    internal fun clear(key: Any) { layers.removeAll { it.key === key } }
}

val LocalTopBand = staticCompositionLocalOf { TopBand() }

/** Colours the band under the status bar with [color] for as long as this is shown. */
@Composable
fun TintTopBand(color: Color) {
    val band = LocalTopBand.current
    val key = remember { Any() }
    SideEffect { band.set(key, color) }
    DisposableEffect(band) { onDispose { band.clear(key) } }
}
