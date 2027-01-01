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
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.alayshoo.nuo.ui.theme.NuoPalette
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import kotlinx.coroutines.cancelAndJoin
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
 * Whether nobody has been around for a while: a resting Nuo dozes off, and
 * asleep it doesn't move at all. The computer's app says so; a phone turns
 * its screen off instead.
 */
val LocalNuoAsleep = compositionLocalOf { false }

/**
 * Nuo, alive.
 *
 * Nuo is drawn as a sphere, not a flat disc. Each eye is a pen stroke of
 * constant width with round caps, as in the brainstorm; its path lies on the
 * sphere's surface and is projected, so when Nuo turns the eyes travel
 * around the ball, bend with it and slip behind the rim.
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
 *
 * On a computer a frame of Nuo draws the whole window again, so it asks for
 * no more of them than can be seen: resting, only a few a second. It holds
 * still while nobody is looking: at rest while another window is in use, and
 * at work too while this one can't be seen. Left alone it falls asleep (see
 * [LocalNuoAsleep]), and then it asks for none.
 */
@Composable
fun NuoBall(
    mood: NuoMood,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    seed: Long = remember { Random.nextLong() },
    /** Kept by whoever draws the same Nuo in one place and then another, so it goes on as it was. */
    pose: NuoPose = remember { NuoPose() },
    onClick: (() -> Unit)? = null,
) {
    val random = remember(seed) { Random(seed) }

    val seen by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val awake = seen.isAtLeast(if (mood == NuoMood.Idle) Lifecycle.State.RESUMED else Lifecycle.State.STARTED)

    val asleep = LocalNuoAsleep.current && mood == NuoMood.Idle

    val breathStep = breathStepMs(with(LocalDensity.current) { size.toPx() })

    LaunchedEffect(pose, mood, awake, asleep) {
        when {
            asleep -> {
                // Not straight from work: whoever asked may be reading the answer. In another window, they aren't.
                if (awake && pose.worked) {
                    val up = launch { launch { pose.breathe(breathStep) }; pose.idle(random) }
                    delay(AfterWorkMs)
                    up.cancelAndJoin()
                }
                pose.doze()
            }
            // Wherever it was, mid-blink or in the air, it comes to rest.
            !awake -> pose.settle()
            mood == NuoMood.Idle -> pose.idle(random)
            else -> pose.work(random)
        }
    }
    // Breathing runs in both moods, on its own clock. It moves the top of the ball by a pixel or two over seconds,
    // so it takes a step as often as one can be seen, not with every frame of the screen.
    if (awake && !asleep) LaunchedEffect(pose, breathStep) { pose.breathe(breathStep) }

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
            body.eyePath(eye, head, pose.blink.value, pose.lids.value)?.let {
                drawPath(it, NuoPalette.Teal, style = Stroke(body.eyeStroke * (1f - 0.5f * pose.lids.value), cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
    }
}

// --------------------------------------------------------------------------
// Geometry
// --------------------------------------------------------------------------

/**
 * One eye: a stroke on the sphere, placed by longitude (yaw) and latitude
 * (pitch, up positive) of its centre on Nuo's face, in degrees.
 *
 * Calibrated from design/brainstorm-01.pdf: eyes about 28 degrees apart,
 * centred 14 degrees above the equator, each line spanning 20 degrees,
 * drawn with a pen a quarter of the radius wide. The resting pose that turns
 * them is in [Rest].
 */
private data class Eye(val yaw: Float, val pitch: Float = 14f)

private val Eyes = listOf(Eye(yaw = -13.8f), Eye(yaw = 13.8f))
private const val EyeHalfLength = 10f

/** Pen width, as a fraction of the radius (9.9 pt on a 39.2 pt radius). */
private const val EyeStroke = 0.253f

/**
 * The hand-drawn bend of the brainstorm's strokes: towards the top, each
 * eye hooks a little to the right. Degrees of offset at the very top.
 */
private const val EyeBend = 2.5f

/** Asleep, an eye is a lid instead: a thinner line across, hanging down in the middle. Half its length, and how far it hangs, in degrees. */
private const val LidHalfLength = 9f
private const val LidSag = 4.5f

/** How long Nuo stays up after an answer, with nobody around. */
private const val AfterWorkMs = 30_000L

/** How long one breath takes, and how much taller it makes the ball at most. */
private const val BreathMs = 3_700f
private const val BreathDepth = 0.016f

/** The time between two steps of the breath of a ball [height] pixels tall: at its fastest, it moves a fifth of a pixel in it. */
private fun breathStepMs(height: Float): Long =
    (0.2f * BreathMs / (2f * PI.toFloat() * BreathDepth * height.coerceAtLeast(1f))).toLong().coerceIn(16, 200)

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

    /** Eye strokes keep one width everywhere, like a pen line; they only scale with the body. */
    val eyeStroke = r * EyeStroke * sqrt(sx * sy)

    /**
     * The eye's centreline: a bent line on the sphere, projected. Drawn as a
     * round-capped stroke of constant width, so it reads as the brainstorm's
     * pen stroke; only its path follows the sphere. Points round the back are
     * dropped, so the eye slides off the rim. Null when nothing is visible.
     * With [lids] at 1 it's the lid of a sleeping eye, which a shut one (a dot) widens into.
     */
    fun eyePath(eye: Eye, head: Head, blink: Float, lids: Float): Path? {
        val v = FloatArray(3)
        val path = Path()
        var started = false
        // A blink shortens the line towards its centre; shut, only the round cap remains: a dot.
        val open = blink.coerceIn(0f, 1f)
        val steps = 16
        for (i in 0..steps) {
            // t from the top (0) to the bottom (1) of the stroke.
            val t = i / steps.toFloat()
            val w = (-1f + 2f * t) * EyeHalfLength * open
            // The hand-drawn hook: the top of the stroke bends to the right.
            val up = 1f - t
            val bend = EyeBend * up * up * open
            val across = 2f * t - 1f
            val lidYaw = across * LidHalfLength * lids
            val lidPitch = (across * across - 0.5f) * LidSag * lids
            head.project((eye.yaw + bend + lidYaw).rad, (eye.pitch - w + lidPitch).rad, v)
            if (v[2] < 0.02f) continue
            val x = mapX(v[0])
            val y = mapY(v[1])
            if (!started) path.moveTo(x, y) else path.lineTo(x, y)
            started = true
        }
        return if (started) path else null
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
class NuoPose {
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

    /** 1 = the lids of a sleeper, for eyes already shut. */
    val lids = Animatable(0f)

    /** It has worked since it last slept. */
    var worked = false
        private set

    /** On its way to sleep, or there: it has to wake up before anything else. */
    private var drowsy = false

    /** All the way asleep, and still. */
    private var asleep = false

    var breath by mutableFloatStateOf(0f)
        private set

    /** Where it is in a breath, from 0 to 1. */
    private var breathing = 0f

    /** Breathes for as long as it's let, with a step every [ms]. */
    suspend fun breathe(ms: Long) {
        while (true) {
            delay(ms)
            breathing = (breathing + ms / BreathMs) % 1f
            breath = sin(breathing * 2f * PI.toFloat()) * BreathDepth
        }
    }

    // -- Idle ----------------------------------------------------------------

    suspend fun idle(random: Random) = coroutineScope {
        if (drowsy) wake()
        launch { settle() }
        launch { glanceAround(random) }
        launch { blinkNaturally(random) }
        launch { every(random, 16_000, 38_000) { hop(random.range(0.08f, 0.16f), random, spin = false) } }
        launch { every(random, 40_000, 100_000) { spin(random) } }
    }

    suspend fun settle() = coroutineScope {
        asleep = false
        // Only once they're open: work that starts before has to wake it first.
        launch { lids.animateTo(0f, tween(120)); drowsy = false }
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

    // -- Asleep --------------------------------------------------------------

    /** Grows drowsy, nods, catches itself, and gives in. Once this returns nothing moves. */
    suspend fun doze() = coroutineScope {
        if (asleep) return@coroutineScope
        // Its eyes are shut for good if it was stopped on its way down: it goes on from there.
        if (lids.value < 1f) nod()
        launch { lids.animateTo(1f, tween(500, easing = EaseInOut)) }
        // One deep breath, and out with it: the ball sinks into the floor, its head to one side.
        squash.animateTo(1.06f, tween(1_000, easing = EaseInOut))
        launch { roll.animateTo(9f, Sinking) }
        launch { pitch.animateTo(-16f, Sinking) }
        launch { press.animateTo(0.07f, Sinking) }
        squash.animateTo(0.92f, Sinking)
        worked = false
    }.also { asleep = true }

    /** The eyes grow heavy and the head sinks, it catches itself, and they shut. */
    private suspend fun nod() = coroutineScope {
        settle()
        drowsy = true
        launch { blink.animateTo(0.4f, tween(900, easing = EaseInOut)) }
        look(Rest.YAW + 4f, -12f, Sinking)
        delay(350)
        // Still awake!
        launch { blink.animateTo(1f, tween(110, easing = EaseOut)) }
        look(Rest.YAW, 5f, Snappy)
        delay(700)
        // Not for long.
        launch { blink.animateTo(0f, tween(1_300, easing = EaseInOut)) }
        look(Rest.YAW + 6f, -10f, Sinking)
    }

    /** Opens its eyes with a start, and stretches. */
    private suspend fun wake() = coroutineScope {
        asleep = false
        launch {
            lids.animateTo(0f, tween(110, easing = EaseIn))
            blink.animateTo(1f, tween(160, easing = EaseOut))
        }
        launch { press.animateTo(0f, tween(180, easing = EaseOut)) }
        launch { look(Rest.YAW, 14f, Snappy) }
        squash.animateTo(1.14f, tween(260, easing = EaseOut))
        delay(120)
        drowsy = false
    }

    // -- Working -------------------------------------------------------------

    suspend fun work(random: Random) = coroutineScope {
        worked = true
        if (drowsy) wake()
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
// A turn ends once what's left of it, a tenth of a degree, can't be seen.
private val Glance = spring(dampingRatio = 0.75f, stiffness = 220f, visibilityThreshold = 0.1f)
private val Snappy = spring(dampingRatio = 0.7f, stiffness = 500f, visibilityThreshold = 0.1f)
private val Jelly = spring<Float>(dampingRatio = 0.3f, stiffness = 420f)
private val EaseOut = CubicBezierEasing(0f, 0f, 0.2f, 1f)
private val EaseInOut = CubicBezierEasing(0.4f, 0f, 0.4f, 1f)
private val Sinking = tween<Float>(1_400, easing = EaseInOut)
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
