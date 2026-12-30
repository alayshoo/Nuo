package com.alayshoo.nuo.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** What the app's own frame does to the window, in place of the system's title bar. */
class WindowControls(
    val maximized: Boolean = false,
    val minimize: () -> Unit = {},
    val maximize: () -> Unit = {},
    val close: () -> Unit = {},
    /** The mouse went down on the bar: the window follows it. */
    val drag: () -> Unit = {},
)

val LocalWindow = compositionLocalOf { WindowControls() }

internal val WindowBarHeight = 36.dp

/** Drags the window; a double click fills the screen with it, or puts it back. */
@Composable
internal fun Modifier.windowHandle(): Modifier {
    val window = LocalWindow.current
    return pointerInput(window) {
        var last = 0L
        awaitEachGesture {
            val down = awaitFirstDown()
            if (down.uptimeMillis - last < 400) { last = 0; window.maximize() } else { last = down.uptimeMillis; window.drag() }
        }
    }
}

/** The strip along the top of the window, in the app's colour: a handle, and the window's three buttons. */
@Composable
internal fun WindowBar(modifier: Modifier = Modifier) {
    val window = LocalWindow.current
    Row(modifier.fillMaxWidth().height(WindowBarHeight)) {
        Spacer(Modifier.weight(1f).fillMaxHeight().windowHandle())
        BarButton("Minimize", window.minimize) { ink -> drawLine(ink, Offset(0f, center.y), Offset(size.width, center.y), 1.3.dp.toPx(), StrokeCap.Round) }
        BarButton(if (window.maximized) "Restore" else "Maximize", window.maximize) { ink ->
            val line = Stroke(1.3.dp.toPx())
            val r = CornerRadius(2.dp.toPx())
            if (window.maximized) {
                val d = 2.5.dp.toPx()
                drawRoundRect(ink, Offset(0f, d), Size(size.width - d, size.height - d), r, line)
                drawLine(ink, Offset(d * 1.4f, 0f), Offset(size.width - r.x, 0f), line.width, StrokeCap.Round)
                drawLine(ink, Offset(size.width, r.x), Offset(size.width, size.height - d * 1.4f), line.width, StrokeCap.Round)
            } else drawRoundRect(ink, cornerRadius = r, style = line)
        }
        BarButton("Close", window.close, danger = true) { ink ->
            drawLine(ink, Offset.Zero, Offset(size.width, size.height), 1.3.dp.toPx(), StrokeCap.Round)
            drawLine(ink, Offset(size.width, 0f), Offset(0f, size.height), 1.3.dp.toPx(), StrokeCap.Round)
        }
    }
}

@Composable
private fun BarButton(what: String, onClick: () -> Unit, danger: Boolean = false, draw: DrawScope.(Color) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val ink = if (hovered && danger) Color.White else colors.onSecondaryContainer
    Box(
        Modifier.width(44.dp).fillMaxHeight()
            .background(if (!hovered) Color.Transparent else if (danger) Color(0xFFC42B1C) else colors.onSurface.copy(alpha = 0.07f))
            .hoverable(interaction)
            .clickable(interaction, indication = null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = what },
        contentAlignment = Alignment.Center,
    ) { Canvas(Modifier.size(9.5.dp)) { draw(ink) } }
}
