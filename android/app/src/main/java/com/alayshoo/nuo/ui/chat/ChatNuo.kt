package com.alayshoo.nuo.ui.chat

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.round
import com.alayshoo.nuo.ui.nuo.NuoBall
import com.alayshoo.nuo.ui.nuo.NuoMood
import com.alayshoo.nuo.ui.nuo.NuoPose
import kotlin.random.Random

/** How long a message just sent takes to get to the top, and Nuo to get under it. */
internal const val GlideMs = 380

/**
 * The one Nuo of a conversation. It lives under the latest turn, each of
 * which draws it in a place of its own: this is what it keeps as it goes
 * from one to the next, so it is seen going there instead of vanishing
 * from the one and turning up in the other.
 */
internal class ChatNuo {
    val pose = NuoPose()

    /** The turn it was last drawn under, and where on the screen; null when it can't be seen there. */
    var home: String? = null
    var at: Offset? = null

    fun left(turn: String) { if (home == turn) at = null }

    /** No turn has it: a message didn't go. */
    fun gone() { at = null }
}

/** Forgets where Nuo was as the turn known by [key] leaves the screen: it has nowhere to come from then. */
@Composable
internal fun LeavesWith(nuo: ChatNuo, key: String) = DisposableEffect(nuo, key) { onDispose { nuo.left(key) } }

/** [nuo] under the turn known by [key]. If it was on screen under another one, it comes over from there. */
@Composable
internal fun ChatNuoBall(nuo: ChatNuo, key: String, mood: NuoMood, size: Dp, seed: Long? = null) {
    val from = remember(nuo, key) { nuo.at.takeIf { nuo.home != key } }
    val way = remember(nuo, key) { Animatable(if (from == null) 1f else 0f) }
    // As long as the list takes to bring a message just sent to the top: its own place moves meanwhile.
    LaunchedEffect(way) { way.animateTo(1f, tween(GlideMs, easing = FastOutSlowInEasing)) }
    NuoBall(
        mood, size = size, seed = seed ?: remember(key) { Random.nextLong() }, pose = nuo.pose,
        modifier = Modifier.layout { measurable, constraints ->
            val ball = measurable.measure(constraints)
            layout(ball.width, ball.height) {
                val place = coordinates?.positionInRoot()
                val off = if (place == null || from == null) Offset.Zero else (from - place) * (1f - way.value)
                if (place != null) {
                    nuo.home = key
                    // A long answer's end may be screens away from what is being read of it.
                    val screen = coordinates?.findRootCoordinates()?.size?.height ?: 0
                    nuo.at = (place + off).takeIf { it.y < screen && it.y + ball.height > 0 }
                }
                ball.place(off.round())
            }
        },
    )
}
