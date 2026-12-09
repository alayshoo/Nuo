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

internal val SheetTitle = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 22.sp, lineHeight = 28.sp)

// The Goals page.

/** Opens a goal's own page; provided where there is one to open. */
internal val LocalOpenGoal = androidx.compose.runtime.staticCompositionLocalOf<((Long) -> Unit)?> { null }

/** [v] in [from], in the main currency at today's rate; nothing without a rate. */
internal fun Ledger.inMain(v: Double, from: String): Double = fx.convert(v, from, currency) ?: 0.0

/** Every goal, each on its own card: what is put aside across them, then how far along each one is. */
@Composable
internal fun GoalsPage(ledger: Ledger, onGoal: (Long) -> Unit, onForm: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    // Across goals in different currencies, in the main one.
    val saved = ledger.goals.sumOf { ledger.inMain(it.saved.toDouble(), it.currency) }
    val target = ledger.goals.sumOf { ledger.inMain(it.target.toDouble(), it.currency) }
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
        val short = ledger.commitments.filter { it.overBy != null }
        if (short.isNotEmpty()) item(key = "over") { OverNotice(ledger, short.map { it.productId }) }
        if (ledger.goals.isEmpty()) item(key = "none") {
            Intro("No goals yet. Make one for whatever you're saving towards, then say which accounts hold the money for it.")
        }
        items(ledger.goals, key = { "goal-${it.id}" }) { g ->
            Card(Modifier.animateItem()) {
                Line(
                    g.name,
                    subtitle = when {
                        g.sources.any { it.overCommitted } -> "Asks more than an account holds"
                        g.sources.isEmpty() -> "Nothing feeds it yet"
                        else -> "${money(g.saved.toDouble(), currency = g.currency)} of ${money(g.target.toDouble(), currency = g.currency)}"
                    },
                    trailing = percent(g.progress),
                    leading = { Vial(g.progress, g.series.color, Modifier.size(48.dp)) },
                    onClick = { onGoal(g.id) },
                    onClickLabel = "Open",
                )
            }
        }
    }
}

/** A warning that some accounts hold less than goals ask of them, naming them. */
@Composable
internal fun OverNotice(ledger: Ledger, productIds: List<Long>) {
    val colors = MaterialTheme.colorScheme
    val names = productIds.mapNotNull { id -> ledger.products.firstOrNull { it.id == id }?.name }
    if (names.isEmpty()) return
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(colors.errorContainer).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            (if (names.size == 1) "${names[0]} holds" else "${names.dropLast(1).joinToString(", ")} and ${names.last()} hold") +
                " less than your goals count on. Lower what a goal takes, or add a snapshot if it holds more now.",
            style = MaterialTheme.typography.bodyMedium, color = colors.onErrorContainer,
        )
    }
}

/**
 * One goal: how far along it is, then the accounts that feed it, each with
 * how much it puts in. Shared by the Goals page and a goal widget's page.
 */
internal fun androidx.compose.foundation.lazy.LazyListScope.goalDetail(goal: com.alayshoo.nuo.finance.Goal, ledger: Ledger, onForm: (String) -> Unit) {
    val c = goal.currency
    item(key = "goal-hero") {
        val colors = MaterialTheme.colorScheme
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(percent(goal.progress), style = Hero, color = colors.onSurface)
                Spacer(Modifier.height(4.dp))
                // What's left leads, a step above the line it comes from.
                val left = goal.target - goal.saved
                Text(
                    if (left.signum() > 0) "${money(left.toDouble(), currency = c)} to go" else "All there",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold), color = colors.onSurface,
                )
                Spacer(Modifier.height(2.dp))
                Text("${money(goal.saved.toDouble(), currency = c)} saved of ${money(goal.target.toDouble(), currency = c)}", style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer)
            }
            Vial(goal.progress, goal.series.color, Modifier.size(96.dp))
        }
    }
    val short = goal.sources.filter { it.overCommitted }.map { it.productId }
    if (short.isNotEmpty()) item(key = "goal-over") { OverNotice(ledger, short) }
    if (goal.missingRates) item(key = "goal-rates") {
        Intro("An account here is in a currency with no exchange rate yet, so it isn't counted. It will be once the server has rates.")
    }
    item(key = "goal-sources-header") { SetupHeader("Where it comes from", "Add account") { onForm(Form.Source(goal.id, 0).code) } }
    item(key = "goal-sources") {
        if (goal.sources.isEmpty()) {
            Intro("Nothing feeds this goal yet. Pick an account, like a savings account, and how much of it is for this.")
        } else {
            Card {
                goal.sources.forEach { s ->
                    val p = ledger.products.firstOrNull { it.id == s.productId }
                    val held = ledger.commitment(s.productId)
                    Line(
                        p?.name ?: "Account",
                        subtitle = listOfNotNull(
                            // Units float with the price: say how many, so the amount moving makes sense.
                            s.units?.let(::unitsText),
                            when {
                                s.overCommitted && held?.overBy != null -> "Short by ${money(held.overBy.toDouble(), currency = s.currency)} across goals"
                                held?.value != null -> "${percent(s.amount.toDouble() / held.value.toDouble().coerceAtLeast(0.01))} of the ${money(held.value.toDouble(), currency = s.currency)} it holds"
                                else -> ledger.institutions.firstOrNull { it.id == p?.institutionId }?.name
                            },
                        ).joinToString(" · ").ifEmpty { null },
                        trailing = money(s.amount.toDouble(), currency = s.currency),
                        trailingSub = if (s.currency != c) s.inGoalCurrency?.let { "≈ " + money(it.toDouble(), currency = c) } ?: "no rate yet" else null,
                        leading = {
                            val cls = ledger.assetClasses.firstOrNull { it.id == p?.assetClassId }
                            if (s.overCommitted) WarningBadge(32.dp) else HueBadge(cls?.series?.color ?: MaterialTheme.colorScheme.onSurfaceVariant, 32.dp)
                        },
                        onClick = { onForm(Form.Source(goal.id, s.productId).code) },
                        onClickLabel = "Change",
                        warn = s.overCommitted,
                    )
                }
            }
        }
    }
}

@Composable
internal fun Field(value: String, onValue: (String) -> Unit, hint: String, keyboard: KeyboardOptions, prefix: String? = null, suffix: String? = null) {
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
                if (suffix != null) {
                    Spacer(Modifier.width(6.dp))
                    Text(suffix, style = style.copy(color = colors.onSurfaceVariant))
                }
            }
        },
    )
}

/** The currency [productId] counts in; the main one if it's gone. */
internal fun Ledger.currencyOf(productId: Long): String = products.firstOrNull { it.id == productId }?.currency ?: currency

/** A transaction's amount in the main currency, at the rate on its day. */
internal fun Ledger.inMain(t: com.alayshoo.nuo.finance.Transaction): Double =
    currencyOf(t.productId).let { c -> if (c == currency) t.amount.toDouble() else fx.convert(t.amount.toDouble(), c, currency, t.date) ?: 0.0 }
