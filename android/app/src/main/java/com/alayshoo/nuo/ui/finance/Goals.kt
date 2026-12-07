package com.alayshoo.nuo.ui.finance

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.server.LocalSession
import com.alayshoo.nuo.finance.Ledger
import com.alayshoo.nuo.finance.money
import com.alayshoo.nuo.finance.percent
import com.alayshoo.nuo.ui.theme.Poppins
import com.alayshoo.nuo.ui.theme.Series
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

// The vial.

/**
 * A round vial filling with liquid: [progress] of its area sits under a
 * surface that sways slowly. The sway is a few slow waves at unrelated speeds,
 * so it never quite repeats. Flat colour: the liquid in [color], and the
 * empty part a faint tint of the same hue.
 *
 * [whole] makes the whole area the vial, for a card that is all vial: the
 * liquid rises straight up its full width, and is light enough for text on it.
 */
@Composable
fun Vial(progress: Double, color: Color, modifier: Modifier = Modifier, whole: Boolean = false) {
    // The liquid rises to its level when the vial appears, and moves when the level does.
    val level = remember { Animatable(0f) }
    LaunchedEffect(progress, whole) {
        level.animateTo(if (whole) progress.coerceIn(0.0, 1.0).toFloat() else fillHeight(progress), tween(1600, easing = FastOutSlowInEasing))
    }
    // Seconds since the vial appeared, read only while drawing, so a frame redraws without recomposing.
    val time = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        val start = withFrameNanos { it }
        while (true) withFrameNanos { time.floatValue = (it - start) / 1e9f }
    }
    Canvas(modifier) {
        val h = level.value
        val t = time.floatValue
        // The vessel: a circle, or the whole area.
        val d = if (whole) size.height else min(size.width, size.height)
        val left = if (whole) 0f else size.width / 2 - d / 2
        val right = if (whole) size.width else left + d
        val top = size.height / 2 - d / 2
        val bottom = top + d
        val base = bottom - h * d
        // Calm when nearly empty or full, so a full vial reads as full.
        val amp = d * (if (whole) 0.035f else 0.055f) * sin(PI.toFloat() * h)
        val step = (d / 48f).coerceAtLeast(1f)
        fun wave(phase: Float) = Path().apply {
            fun y(x: Float): Float {
                val u = (x - left) / d
                return base + amp * (0.65f * sin(2f * PI.toFloat() * u / 1.1f + 0.9f * t + phase) + 0.35f * sin(2f * PI.toFloat() * u / 0.47f - 0.53f * t + 1.7f + phase))
            }
            var x = left
            moveTo(x, y(x))
            while (x < right) { x = (x + step).coerceAtMost(right); lineTo(x, y(x)) }
            lineTo(right, bottom)
            lineTo(left, bottom)
            close()
        }
        if (whole) {
            // Two layers a little out of step give the surface depth; both stay light so the text reads.
            if (h > 0f) {
                drawPath(wave(2.4f), color.copy(alpha = 0.16f))
                drawPath(wave(0f), color.copy(alpha = 0.26f))
            }
        } else {
            val c = Offset(size.width / 2, size.height / 2)
            val circle = Path().apply { addOval(androidx.compose.ui.geometry.Rect(c, d / 2)) }
            clipPath(circle) {
                drawCircle(color.copy(alpha = 0.18f), d / 2, c)
                if (h > 0f) drawPath(wave(0f), color)
            }
        }
    }
}

/**
 * How high, as a share of the vial's height, the liquid stands when it fills
 * [share] of a circle's area. Low and high in a circle hold less than the middle.
 */
private fun fillHeight(share: Double): Float {
    val p = share.coerceIn(0.0, 1.0)
    fun area(h: Double): Double {
        val y = 1 - 2 * h
        return (acos(y) - y * sqrt(1 - y * y)) / PI
    }
    var lo = 0.0
    var hi = 1.0
    repeat(30) { val mid = (lo + hi) / 2; if (area(mid) < p) lo = mid else hi = mid }
    return ((lo + hi) / 2).toFloat()
}

// The Goals page.

/** Every goal, each on its own card: what is put aside across them, then how far along each one is. */
@Composable
internal fun GoalsPage(ledger: Ledger) {
    val colors = MaterialTheme.colorScheme
    val saved = ledger.goals.sumOf { it.saved.toDouble() }
    val target = ledger.goals.sumOf { it.target.toDouble() }
    Page {
        item(key = "hero") {
            Column(Modifier.padding(horizontal = 4.dp)) {
                Text("Saved towards goals", style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer)
                Text(money(saved), style = Hero, color = colors.onSurface)
                Spacer(Modifier.height(4.dp))
                val n = ledger.goals.size
                Text(
                    "${percent(if (target > 0) saved / target else 0.0)} of ${money(target)} across $n goal${if (n == 1) "" else "s"}",
                    style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer,
                )
            }
        }
        items(ledger.goals, key = { "goal-${it.id}" }) { g ->
            Card(Modifier.animateItem()) {
                Line(
                    g.name,
                    subtitle = "${money(g.saved.toDouble())} of ${money(g.target.toDouble())}",
                    trailing = percent(g.progress),
                    leading = { Vial(g.progress, g.series.color, Modifier.size(48.dp)) },
                )
            }
        }
    }
}

// Making a goal.

internal val SheetTitle = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 22.sp, lineHeight = 28.sp)

/**
 * A sheet for a new goal: what it is, what it costs, and its colour. It
 * starts empty; how money gets put towards it comes later.
 */
@Composable
internal fun NewGoalSheet(visible: Boolean, ledger: Ledger, onDismiss: () -> Unit) {
    val motion = MaterialTheme.motionScheme
    BackHandler(enabled = visible, onBack = onDismiss)
    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(visible, enter = fadeIn(motion.defaultEffectsSpec()), exit = fadeOut(motion.fastEffectsSpec())) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.32f))
                    .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
            )
        }
        AnimatedVisibility(
            visible,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(motion.defaultSpatialSpec()) { it },
            exit = slideOutVertically(motion.fastSpatialSpec()) { it },
        ) {
            NewGoalForm(ledger, onDone = onDismiss)
        }
    }
}

@Composable
private fun NewGoalForm(ledger: Ledger, onDone: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    var name by rememberSaveable { mutableStateOf("") }
    var price by rememberSaveable { mutableStateOf("") }
    val unused = Series.entries.firstOrNull { s -> ledger.goals.none { it.series == s } } ?: Series.Teal
    var series by rememberSaveable { mutableStateOf(unused) }
    val amount = price.replace(",", ".").toBigDecimalOrNull()?.takeIf { it.signum() > 0 }
    val ready = name.isNotBlank() && amount != null
    val session = LocalSession.current
    androidx.compose.runtime.LaunchedEffect(Unit) { session.clearError() }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
            .background(colors.surface)
            .clickable(remember { MutableInteractionSource() }, indication = null) {}
            .navigationBarsPadding()
            .imePadding()
            .padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
    ) {
        Box(Modifier.align(Alignment.CenterHorizontally).padding(top = 10.dp, bottom = 14.dp).size(36.dp, 4.dp).clip(CircleShape).background(colors.onSurfaceVariant.copy(alpha = 0.4f)))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("New goal", style = SheetTitle, color = colors.primary, modifier = Modifier.weight(1f))
            // The vial shows the colour picked, empty for now.
            Vial(0.0, series.color, Modifier.size(36.dp))
        }
        Spacer(Modifier.height(16.dp))
        Field(name, { name = it }, "What it's for, like a new bike", KeyboardOptions(capitalization = KeyboardCapitalization.Sentences))
        Spacer(Modifier.height(10.dp))
        Field(price, { v -> price = v.filter { it.isDigit() || it == '.' || it == ',' } }, "Price", KeyboardOptions(keyboardType = KeyboardType.Decimal), prefix = "€")
        Spacer(Modifier.height(18.dp))
        Text("Colour", style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer, modifier = Modifier.padding(start = 4.dp))
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Series.entries.forEach { s ->
                val on = s == series
                Box(
                    Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .then(if (on) Modifier.border(2.dp, s.color, CircleShape).padding(5.dp) else Modifier)
                        .clip(CircleShape)
                        .background(s.color)
                        .clickable(onClickLabel = s.label) { series = s },
                )
            }
        }
        Spacer(Modifier.height(24.dp))
        session.error?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.error)
            Spacer(Modifier.height(10.dp))
        }
        Text(
            if (session.busy) "Creating…" else "Create",
            style = MaterialTheme.typography.labelLarge,
            color = if (ready) colors.onPrimary else colors.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .clip(CircleShape)
                .background(if (ready) colors.primary else colors.surfaceContainer)
                .clickable(enabled = ready && !session.busy) {
                    // Saved on the server; the sheet closes once it has the goal back.
                    session.createGoal(name.trim(), amount!!, series) {
                        name = ""; price = ""
                        onDone()
                    }
                }
                .padding(vertical = 15.dp),
        )
    }
}

@Composable
internal fun Field(value: String, onValue: (String) -> Unit, hint: String, keyboard: KeyboardOptions, prefix: String? = null) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface)
    BasicTextField(
        value = value,
        onValueChange = onValue,
        singleLine = true,
        textStyle = style,
        keyboardOptions = keyboard,
        cursorBrush = SolidColor(colors.onSurface),
        modifier = Modifier.fillMaxWidth(),
        decorationBox = { field ->
            Row(
                Modifier.fillMaxWidth().height(52.dp).clip(CircleShape).background(colors.surfaceContainer).padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (prefix != null && value.isNotEmpty()) {
                    Text(prefix, style = style)
                    Spacer(Modifier.width(2.dp))
                }
                Box(Modifier.weight(1f)) {
                    if (value.isEmpty()) Text(hint, style = style.copy(color = colors.onSurfaceVariant))
                    field()
                }
            }
        },
    )
}
