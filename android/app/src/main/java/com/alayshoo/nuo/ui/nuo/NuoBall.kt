package com.alayshoo.nuo.ui.nuo

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.ui.theme.NuoPalette
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What Nuo is up to. */
enum class NuoMood {
    /** Resting after an answer: glances around, blinks, breathes. */
    Idle,

    /** Thinking or using tools: hops up and down on an imaginary floor. */
    Working,
}

/**
 * Nuo, alive. Every behaviour is scheduled procedurally from a random source
 * (glance targets, blink timing, hop heights, pauses), so nothing plays on a
 * fixed loop the eye could learn.
 *
 * The ball rests on the composable's bottom edge (the floor). Only a little
 * headroom is reserved; hops are drawn above the bounds, into the space
 * around the content above, so an idle Nuo doesn't leave a gap.
 */
@Composable
fun NuoBall(
    mood: NuoMood,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    seed: Long = remember { Random.nextLong() },
    onClick: (() -> Unit)? = null,
) {
    val pose = remember { NuoPose() }
    val random = remember(seed) { Random(seed) }

    LaunchedEffect(mood) {
        when (mood) {
            NuoMood.Idle -> pose.idle(random)
            NuoMood.Working -> pose.work(random)
        }
    }
    // Breathing runs in both moods, on its own clock.
    LaunchedEffect(Unit) {
        val start = withFrameNanos { it }
        while (true) {
            withFrameNanos { now ->
                val seconds = (now - start) / 1_000_000_000f
                pose.breath = sin(seconds * 2f * PI.toFloat() / 3.7f) * 0.014f
            }
        }
    }

    val clickModifier = if (onClick != null) {
        Modifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = onClick,
        )
    } else {
        Modifier
    }

    Canvas(
        modifier
            .size(width = size, height = size * 1.3f)
            .then(clickModifier)
            .semantics { contentDescription = "Nuo" },
    ) {
        val r = this.size.width / 2f
        val floor = this.size.height
        val cx = r
        val sx = pose.squashX.value * (1f - pose.breath * 0.5f)
        val sy = pose.squashY.value * (1f + pose.breath)

        translate(top = -pose.lift.value * r * 2f) {
            // Squash and stretch pivot on the floor contact point.
            scale(scaleX = sx, scaleY = sy, pivot = Offset(cx, floor)) {
                val cy = floor - r
                drawCircle(NuoPalette.Pink, radius = r, center = Offset(cx, cy))

                // Eyes: two upright capsules, proportions from the brainstorm.
                val half = r * 0.17f * pose.blink.value.coerceAtLeast(0.04f)
                val eyeY = cy - r * 0.22f + pose.lookY.value * r * 0.16f
                for (side in listOf(-1f, 1f)) {
                    val ex = cx + side * r * 0.235f + pose.lookX.value * r * 0.22f
                    drawLine(
                        color = NuoPalette.Teal,
                        start = Offset(ex, eyeY - half),
                        end = Offset(ex, eyeY + half),
                        strokeWidth = r * 0.25f,
                        cap = StrokeCap.Round,
                    )
                }
            }
        }
    }
}

/** All the values that make up one frame of Nuo. */
private class NuoPose {
    /** Height off the floor, in ball diameters. */
    val lift = Animatable(0f)
    val squashX = Animatable(1f)
    val squashY = Animatable(1f)

    /** Where the eyes point: -1..1 on each axis. */
    val lookX = Animatable(-0.45f)
    val lookY = Animatable(0f)

    /** 1 = open, 0 = shut. */
    val blink = Animatable(1f)

    var breath by mutableFloatStateOf(0f)

    // -- Idle ----------------------------------------------------------------

    suspend fun idle(random: Random) = coroutineScope {
        launch { settle() }
        launch { glanceAround(random) }
        launch { blinkNaturally(random) }
        launch { hopOccasionally(random) }
    }

    private suspend fun settle() = coroutineScope {
        launch { lift.animateTo(0f, Gravity.fall(140)) }
        launch { squashX.animateTo(1f, Wobbly) }
        launch { squashY.animateTo(1f, Wobbly) }
        launch { blink.animateTo(1f, tween(120)) }
    }

    private suspend fun glanceAround(random: Random) {
        while (true) {
            delay(random.between(1_800, 5_200))
            when {
                // Sometimes just come back to the middle.
                random.chance(0.3f) -> look(0f, 0f)
                // Sometimes a double take: look away, snap back, look again.
                random.chance(0.12f) -> {
                    val side = if (random.nextBoolean()) 1f else -1f
                    look(side * 0.8f, -0.1f)
                    delay(random.between(180, 320))
                    look(0f, 0f, Snappy)
                    delay(random.between(220, 400))
                    look(side * 0.95f, random.range(-0.3f, 0.2f), Snappy)
                }
                else -> look(random.range(-1f, 1f), random.range(-0.6f, 0.5f))
            }
        }
    }

    private suspend fun blinkNaturally(random: Random) {
        while (true) {
            delay(random.between(2_200, 6_500))
            blinkOnce()
            if (random.chance(0.18f)) {
                delay(random.between(90, 160))
                blinkOnce()
            }
        }
    }

    private suspend fun hopOccasionally(random: Random) {
        while (true) {
            delay(random.between(16_000, 38_000))
            hop(height = random.range(0.08f, 0.16f), random)
        }
    }

    // -- Working -------------------------------------------------------------

    suspend fun work(random: Random) = coroutineScope {
        launch { blinkNaturally(random) }
        while (true) {
            hop(height = random.range(0.35f, 0.55f), random)
            delay(random.between(120, 420))
        }
    }

    /** Anticipate, launch, hang, fall, squash on the floor, bounce back. */
    private suspend fun hop(height: Float, random: Random) = coroutineScope {
        // Crouch.
        launch { squashX.animateTo(1.12f, tween(110, easing = EaseOut)) }
        squashY.animateTo(0.86f, tween(110, easing = EaseOut))

        // Launch: stretch upwards, eyes look up at where we're going.
        val rise = (260 + height * 160).toInt()
        launch { look(random.range(-0.3f, 0.3f), -0.7f, Snappy) }
        launch { squashX.animateTo(0.9f, tween(rise / 2)); squashX.animateTo(1f, tween(rise / 2)) }
        launch { squashY.animateTo(1.12f, tween(rise / 2)); squashY.animateTo(1f, tween(rise / 2)) }
        lift.animateTo(height, Gravity.rise(rise))

        // Fall: stretch slightly, eyes watch the floor coming.
        val fall = (rise * 0.85f).toInt()
        launch { look(lookX.value, 0.6f, Snappy) }
        launch { squashX.animateTo(0.94f, tween(fall)) }
        launch { squashY.animateTo(1.07f, tween(fall)) }
        lift.animateTo(0f, Gravity.fall(fall))

        // Impact: flattened by the floor, eyes squeezed.
        launch { blink.animateTo(0.35f, tween(50)) }
        launch { squashX.snapTo(1.28f) }
        squashY.snapTo(0.7f)

        // Recover with a jelly wobble.
        launch { blink.animateTo(1f, tween(160)) }
        launch { look(lookX.value, 0f, Snappy) }
        launch { squashX.animateTo(1f, Wobbly) }
        squashY.animateTo(1f, Wobbly)
    }

    // -- Pieces --------------------------------------------------------------

    private suspend fun look(x: Float, y: Float, spec: androidx.compose.animation.core.AnimationSpec<Float> = Glance) =
        coroutineScope {
            launch { lookX.animateTo(x, spec) }
            lookY.animateTo(y, spec)
        }

    private suspend fun blinkOnce() {
        blink.animateTo(0f, tween(70, easing = EaseIn))
        blink.animateTo(1f, tween(120, easing = EaseOut))
    }
}

// Motion: springs for anything spatial (the M3 Expressive approach), tweens
// with gravity-shaped curves for the airborne part of a hop.
private val Glance = spring<Float>(dampingRatio = 0.8f, stiffness = 260f)
private val Snappy = spring<Float>(dampingRatio = 0.7f, stiffness = Spring.StiffnessMedium)
private val Wobbly = spring<Float>(dampingRatio = 0.32f, stiffness = 520f)
private val EaseOut = CubicBezierEasing(0f, 0f, 0.2f, 1f)
private val EaseIn = CubicBezierEasing(0.4f, 0f, 1f, 1f)

private object Gravity {
    /** Decelerating upwards, like a thrown ball. */
    fun rise(ms: Int) = tween<Float>(ms, easing = CubicBezierEasing(0.15f, 0.5f, 0.35f, 1f))

    /** Accelerating downwards. */
    fun fall(ms: Int) = tween<Float>(ms, easing = CubicBezierEasing(0.6f, 0f, 0.85f, 0.5f))
}

private fun Random.between(from: Int, until: Int): Long = nextInt(from, until).toLong()
private fun Random.range(from: Float, to: Float): Float = from + nextFloat() * (to - from)
private fun Random.chance(p: Float): Boolean = nextFloat() < p
