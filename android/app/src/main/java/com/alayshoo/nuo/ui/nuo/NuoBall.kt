package com.alayshoo.nuo.ui.nuo

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.CubicBezierEasing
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
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.ui.theme.NuoPalette
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What Nuo is up to. */
enum class NuoMood {
    /** Resting after an answer: glances around, blinks, breathes. */
    Idle,

    /** Thinking or using tools: hops on an imaginary floor. */
    Working,
}

/**
 * Nuo, alive.
 *
 * Nuo is drawn as a sphere, not a flat disc. The eyes are capsules painted on
 * the sphere's surface and projected onto the screen, so when Nuo turns they
 * travel around the surface, curve and foreshorten towards the edge, and
 * slip behind the rim, like the brainstorm drawing, where the eyes bend
 * with the ball.
 *
 * The body is soft: landing presses it into the floor, which flattens a
 * contact patch and bulges the sides (volume is roughly conserved), and the
 * eyes are squashed along with it.
 *
 * Every behaviour is scheduled procedurally from a random source (glance
 * targets, blink timing, hop heights, the odd spin), so nothing plays on a
 * fixed loop the eye could learn.
 *
 * The ball rests on the composable's bottom edge (the floor). Only a little
 * headroom is reserved; hops are drawn above the bounds.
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
                pose.breath = sin(seconds * 2f * PI.toFloat() / 3.7f) * 0.016f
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
        val body = Body(
            r = this.size.width / 2f,
            cx = this.size.width / 2f,
            floor = this.size.height,
            lift = pose.lift.value,
            squash = pose.squash.value * (1f + pose.breath),
            press = pose.press.value,
        )
        drawPath(body.outline(), NuoPalette.Pink)

        val head = Head(
            yaw = pose.yaw.value.rad,
            pitch = pose.pitch.value.rad,
            roll = pose.roll.value.rad,
        )
        for (eye in Eyes) {
            body.eyePath(eye, head, pose.blink.value)?.let { drawPath(it, NuoPalette.Teal) }
        }
    }
}

// --------------------------------------------------------------------------
// Geometry
// --------------------------------------------------------------------------

/**
 * One eye: a capsule on the sphere, placed by longitude (yaw) and latitude
 * (pitch, up positive) on Nuo's face, in degrees.
 *
 * Calibrated from design/brainstorm-01.pdf: eyes about 28 degrees apart,
 * centred 14 degrees above the equator, each about 14 degrees wide and 34
 * tall. The resting pose that turns them is in [Rest].
 */
private data class Eye(val yaw: Float, val pitch: Float = 14f)

private val Eyes = listOf(Eye(yaw = -13.8f), Eye(yaw = 13.8f))
private const val EyeHalfWidth = 7.2f
private const val EyeHalfStraight = 10f

/**
 * The hand-drawn bend of the brainstorm's strokes: towards the top, each
 * eye hooks a little to the right. Degrees of offset at the very top.
 */
private const val EyeBend = 3f

private val Float.rad get() = this * PI.toFloat() / 180f

/** Head orientation, applied to the face before projection. */
private class Head(yaw: Float, pitch: Float, roll: Float) {
    private val cy = cos(yaw)
    private val sy = sin(yaw)
    private val cp = cos(pitch)
    private val sp = sin(pitch)
    private val cr = cos(roll)
    private val sr = sin(roll)

    /**
     * A face point (longitude [a], latitude [e], radians) to view space on the
     * unit sphere: x right, y down, z towards the viewer.
     */
    fun project(a: Float, e: Float, out: FloatArray) {
        var x = sin(a) * cos(e)
        var y = -sin(e)
        var z = cos(a) * cos(e)
        // Turn left/right, about the vertical axis.
        val x1 = x * cy + z * sy
        val z1 = -x * sy + z * cy
        x = x1
        z = z1
        // Look up/down, about the horizontal axis.
        val y2 = y * cp - z * sp
        val z2 = y * sp + z * cp
        y = y2
        z = z2
        // Tilt, about the view axis.
        out[0] = x * cr - y * sr
        out[1] = x * sr + y * cr
        out[2] = z
    }
}

/**
 * The soft body: where the sphere's silhouette, and anything on it, lands on
 * screen once it is lifted, squashed and pressed into the floor.
 */
private class Body(
    val r: Float,
    val cx: Float,
    val floor: Float,
    val lift: Float,
    /** Vertical scale: <1 squashed, >1 stretched. */
    squash: Float,
    /** How far the body is pushed into the floor, in radii. */
    press: Float,
) {
    // Roughly volume-conserving: squash vertically, bulge horizontally.
    private val sx = (1f / sqrt(squash)) * (1f + press * 0.55f)
    private val sy = squash
    private val centreY = floor - r * sy + press * r - lift * 2f * r
    // The contact patch only forms under pressure; at rest the ball stays round.
    private val k = r * 0.22f * (press / 0.12f).coerceIn(0f, 1f)

    /** A unit-disc point (x right, y down) to screen; the floor flattens it. */
    fun mapX(x: Float) = cx + x * r * sx
    fun mapY(y: Float) = smoothMin(centreY + y * r * sy, floor, k)

    fun outline(): Path = Path().apply {
        val n = 72
        for (i in 0..n) {
            val t = i * 2f * PI.toFloat() / n
            val px = mapX(cos(t))
            val py = mapY(sin(t))
            if (i == 0) moveTo(px, py) else lineTo(px, py)
        }
        close()
    }

    /** The eye's outline on the sphere, projected; null if it is round the back. */
    fun eyePath(eye: Eye, head: Head, blink: Float): Path? {
        val v = FloatArray(3)
        val path = Path()
        var first = true
        var anyVisible = false
        val open = blink.coerceIn(0.06f, 1f)
        capsuleOutline { u, w ->
            // u across, w down the eye, in degrees on the face.
            // How far up the eye this point is: 0 at the bottom, 1 at the top.
            val up = ((EyeHalfStraight + EyeHalfWidth - w) / (2f * (EyeHalfStraight + EyeHalfWidth)))
                .coerceIn(0f, 1f)
            val bend = EyeBend * up * up * up
            head.project((eye.yaw + u + bend).rad, (eye.pitch - w * open).rad, v)
            var x = v[0]
            var y = v[1]
            if (v[2] < 0f) {
                // Behind the sphere: pin to the rim, so the eye slides off the edge.
                val len = sqrt(x * x + y * y).coerceAtLeast(1e-4f)
                x /= len
                y /= len
            } else {
                anyVisible = true
            }
            if (first) path.moveTo(mapX(x), mapY(y)) else path.lineTo(mapX(x), mapY(y))
            first = false
        }
        path.close()
        return if (anyVisible) path else null
    }

    private inline fun capsuleOutline(point: (u: Float, w: Float) -> Unit) {
        val steps = 14
        val w = EyeHalfWidth
        val l = EyeHalfStraight
        for (i in 0..steps) point(w, -l + 2f * l * i / steps) // right side, downwards
        for (i in 1 until steps) { // bottom cap
            val t = PI.toFloat() * i / steps
            point(w * cos(t), l + w * sin(t))
        }
        for (i in 0..steps) point(-w, l - 2f * l * i / steps) // left side, upwards
        for (i in 1 until steps) { // top cap
            val t = PI.toFloat() * i / steps
            point(-w * cos(t), -l - w * sin(t))
        }
    }
}

/** min() with rounded corners, so the contact patch blends into the sides. */
private fun smoothMin(a: Float, b: Float, k: Float): Float {
    if (k < 1e-3f) return minOf(a, b)
    val h = (0.5f + 0.5f * (b - a) / k).coerceIn(0f, 1f)
    return b + (a - b) * h - k * h * (1f - h)
}

// --------------------------------------------------------------------------
// Behaviour
// --------------------------------------------------------------------------

/**
 * Nuo's resting pose, measured from design/brainstorm-01.pdf: the face turned
 * about 7 degrees to its left. Everything returns here.
 */
private object Rest {
    const val YAW = -7f
    const val PITCH = 0f
    const val ROLL = 0f
}

/** All the values that make up one frame of Nuo. Angles in degrees. */
private class NuoPose {
    /** Height of the floor contact point, in ball diameters. */
    val lift = Animatable(0f)

    /** Vertical scale; the width follows to keep the volume. */
    val squash = Animatable(1f)

    /** Depth pushed into the floor, in radii; flattens the bottom. */
    val press = Animatable(0f)

    /** Head orientation, starting from the brainstorm's resting pose. */
    val yaw = Animatable(Rest.YAW)
    val pitch = Animatable(Rest.PITCH)
    val roll = Animatable(Rest.ROLL)

    /** 1 = open, 0 = shut. */
    val blink = Animatable(1f)

    var breath by mutableFloatStateOf(0f)

    // -- Idle ----------------------------------------------------------------

    suspend fun idle(random: Random) = coroutineScope {
        launch { settle() }
        launch { glanceAround(random) }
        launch { blinkNaturally(random) }
        launch { every(random, 16_000, 38_000) { hop(random.range(0.08f, 0.16f), random, spin = false) } }
        launch { every(random, 40_000, 100_000) { spin(random) } }
    }

    private suspend fun settle() = coroutineScope {
        launch { lift.animateTo(0f, Gravity.fall(160)) }
        launch { press.animateTo(0f, Jelly) }
        launch { squash.animateTo(1f, Jelly) }
        launch { blink.animateTo(1f, tween(120)) }
        launch { look(Rest.YAW, Rest.PITCH) }
    }

    private suspend fun glanceAround(random: Random) {
        while (true) {
            delay(random.between(1_600, 5_000))
            val pick = random.nextFloat()
            when {
                // Back to the resting pose from the brainstorm.
                pick < 0.3f -> look(Rest.YAW + random.range(-2f, 2f), Rest.PITCH)
                // Looks up, as if re-reading the answer above.
                pick < 0.37f -> {
                    look(Rest.YAW + random.range(-6f, 12f), random.range(24f, 32f))
                    delay(random.between(900, 1_800))
                    look(Rest.YAW, Rest.PITCH)
                }
                // Double take: look away, back, and away again.
                pick < 0.47f -> {
                    val side = if (random.nextBoolean()) 1f else -1f
                    look(side * 32f, -2f)
                    delay(random.between(160, 300))
                    look(Rest.YAW, Rest.PITCH, Snappy)
                    delay(random.between(200, 380))
                    look(side * 38f, random.range(-6f, 8f), Snappy)
                }
                // A curious glance somewhere.
                else -> look(random.range(-38f, 38f), random.range(-14f, 18f))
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

    /** A full turn: the eyes go round the back and come out the other side. */
    private suspend fun spin(random: Random) {
        val dir = if (random.nextBoolean()) 1f else -1f
        val start = yaw.value
        yaw.animateTo(start + dir * 360f, tween(random.between(900, 1_300).toInt(), easing = Emphasized))
        yaw.snapTo(start)
    }

    // -- Working -------------------------------------------------------------

    suspend fun work(random: Random) = coroutineScope {
        launch { blinkNaturally(random) }
        var hops = 0
        while (true) {
            hops++
            val spin = hops > 2 && random.chance(0.22f)
            hop(height = random.range(0.35f, 0.55f), random, spin)
            delay(random.between(100, 380))
        }
    }

    /** Crouch, launch, hang, fall, squish into the floor, get back up. */
    private suspend fun hop(height: Float, random: Random, spin: Boolean) = coroutineScope {
        // Crouch against the floor.
        launch { press.animateTo(0.06f, tween(120, easing = EaseOut)) }
        squash.animateTo(0.82f, tween(120, easing = EaseOut))

        // Launch: stretch upwards; eyes look up at where it's going.
        val rise = (250 + height * 200).toInt()
        launch { press.animateTo(0f, tween(60)) }
        launch { look(yaw.value + random.range(-10f, 10f), 22f, Snappy) }
        launch {
            squash.animateTo(1.16f, tween(rise / 3))
            squash.animateTo(1f, tween(rise * 2 / 3))
        }
        if (spin) {
            val start = yaw.value
            launch {
                yaw.animateTo(start + 360f, tween((rise * 1.9f).toInt(), easing = Emphasized))
                yaw.snapTo(start)
            }
        }
        lift.animateTo(height, Gravity.rise(rise))

        // Fall: stretch along the motion; eyes watch the floor coming.
        val fall = (rise * 0.8f).toInt()
        launch { pitch.animateTo(-16f, Snappy) }
        launch { squash.animateTo(1.1f, tween(fall, easing = EaseIn)) }
        lift.animateTo(0f, Gravity.fall(fall))

        // Impact: pressed into the floor, flattened, eyes squeezed.
        launch { blink.animateTo(0.45f, tween(60)) }
        launch { press.animateTo(0.14f, tween(70, easing = EaseOut)) }
        squash.animateTo(0.72f, tween(70, easing = EaseOut))
        delay(40)

        // Get back up, with a jelly rebound that overshoots into a stretch.
        launch { blink.animateTo(1f, tween(180)) }
        launch { look(Rest.YAW, Rest.PITCH, Snappy) }
        launch { press.animateTo(0f, Jelly) }
        squash.animateTo(1f, Jelly)
    }

    // -- Pieces --------------------------------------------------------------

    /** Turn the head; it tilts a little into the turn, like a curious look. */
    private suspend fun look(toYaw: Float, toPitch: Float, spec: AnimationSpec<Float> = Glance) =
        coroutineScope {
            launch { yaw.animateTo(toYaw, spec) }
            launch { roll.animateTo(Rest.ROLL - (toYaw - Rest.YAW) * 0.18f, spec) }
            pitch.animateTo(toPitch, spec)
        }

    private suspend fun blinkOnce() {
        blink.animateTo(0f, tween(70, easing = EaseIn))
        blink.animateTo(1f, tween(120, easing = EaseOut))
    }

    /** Runs [action] forever, at random intervals. */
    private suspend fun every(random: Random, from: Int, until: Int, action: suspend () -> Unit) {
        while (true) {
            delay(random.between(from, until))
            action()
        }
    }
}

// Motion: springs for spatial settling (the M3 Expressive approach), tweens
// with gravity-shaped curves for the airborne part of a hop.
private val Glance = spring<Float>(dampingRatio = 0.75f, stiffness = 220f)
private val Snappy = spring<Float>(dampingRatio = 0.7f, stiffness = 500f)
private val Jelly = spring<Float>(dampingRatio = 0.3f, stiffness = 420f)
private val EaseOut = CubicBezierEasing(0f, 0f, 0.2f, 1f)
private val EaseIn = CubicBezierEasing(0.4f, 0f, 1f, 1f)
private val Emphasized = CubicBezierEasing(0.2f, 0f, 0f, 1f)

private object Gravity {
    /** Decelerating upwards, like a thrown ball. */
    fun rise(ms: Int) = tween<Float>(ms, easing = CubicBezierEasing(0.15f, 0.5f, 0.35f, 1f))

    /** Accelerating downwards. */
    fun fall(ms: Int) = tween<Float>(ms, easing = CubicBezierEasing(0.6f, 0f, 0.85f, 0.5f))
}

private fun Random.between(from: Int, until: Int): Long = nextInt(from, until).toLong()
private fun Random.range(from: Float, to: Float): Float = from + nextFloat() * (to - from)
private fun Random.chance(p: Float): Boolean = nextFloat() < p
