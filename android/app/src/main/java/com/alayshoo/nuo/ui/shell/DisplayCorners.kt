package com.alayshoo.nuo.ui.shell

import android.os.Build
import android.view.RoundedCorner
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Used where the system does not say: close to a recent Pixel's screen corners. */
private val PixelCornerRadius = 44.dp

/**
 * The radius of the screen's own rounded corners. Android reports it from 12
 * (API 31) on; before that, or where the display reports none, assume a Pixel's.
 */
@Composable
fun displayCornerRadius(): Dp {
    val context = LocalContext.current
    val density = LocalDensity.current
    return remember(context, density) {
        val px = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { context.display?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius }
                .getOrNull() ?: 0
        } else {
            0
        }
        if (px > 0) with(density) { px.toDp() } else PixelCornerRadius
    }
}
