package com.alayshoo.nuo.ui.calendar

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.theme.NuoPalette
import com.alayshoo.nuo.ui.theme.Poppins
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.temporal.TemporalAdjusters
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/** What the form asked to pick: a day or a time, and where the answer goes. */
internal sealed interface PickRequest {
    /** [from], when picking an end, is the start: shown in the grid, with the days between joined up. */
    class Date(val initial: LocalDate, val from: LocalDate? = null, val onPick: (LocalDate) -> Unit) : PickRequest
    class Time(val initial: LocalTime, val onPick: (LocalTime) -> Unit) : PickRequest
}

private val Display = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.ExtraBold, fontSize = 34.sp, lineHeight = 40.sp)
internal val Digits = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.ExtraBold, fontSize = 52.sp, lineHeight = 56.sp)

/** A bouncy spring for things that move into place, as Expressive likes them. */
internal fun <T> bouncy() = spring<T>(dampingRatio = 0.55f, stiffness = Spring.StiffnessMediumLow)

/**
 * Nuo's own date and time pickers, over the whole page: a card that springs
 * up from the middle, big display type, the choice in Nuo's pink and a shape
 * that morphs into place when picked.
 */
@Composable
internal fun PickerHost(request: PickRequest?, today: LocalDate, onDone: () -> Unit) {
    var last by remember { mutableStateOf(request) }
    if (request != null) last = request
    // Added only while open, so it is the newest handler and Back closes the picker before the sheets under it.
    if (request != null) BackHandler(onBack = onDone)
    Box(Modifier.fillMaxSize()) {
        Scrim(request != null, onDone)
        AnimatedVisibility(
            request != null,
            modifier = Modifier.align(Alignment.Center),
            enter = scaleIn(bouncy(), initialScale = 0.82f) + fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()),
            exit = scaleOut(MaterialTheme.motionScheme.fastSpatialSpec(), targetScale = 0.9f) + fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
        ) {
            Column(
                Modifier
                    .padding(horizontal = 20.dp)
                    .widthIn(max = 380.dp)
                    .shadow(16.dp, RoundedCornerShape(36.dp), ambientColor = Color.Black.copy(alpha = 0.2f), spotColor = Color.Black.copy(alpha = 0.25f))
                    .clip(RoundedCornerShape(36.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .clickable(remember { MutableInteractionSource() }, indication = null) {}
                    .padding(horizontal = 20.dp, vertical = 22.dp),
            ) {
                when (val r = last) {
                    is PickRequest.Date -> DatePicker(r.initial, r.from, today, onCancel = onDone) { r.onPick(it); onDone() }
                    is PickRequest.Time -> TimePicker(r.initial, onCancel = onDone) { r.onPick(it); onDone() }
                    null -> {}
                }
            }
        }
    }
}

@Composable
private fun Buttons(onCancel: () -> Unit, onDone: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        SheetPill("Cancel", primary = false, modifier = Modifier.weight(1f), onClick = onCancel)
        SheetPill("Done", primary = true, modifier = Modifier.weight(1f), onClick = onDone)
    }
}

/* ---------------------------------------------------------------- Date */

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun DatePicker(initial: LocalDate, from: LocalDate?, today: LocalDate, onCancel: () -> Unit, onPick: (LocalDate) -> Unit) {
    val colors = MaterialTheme.colorScheme
    var picked by remember { mutableStateOf(initial) }
    var month by remember { mutableStateOf(YearMonth.from(initial)) }
    fun choose(d: LocalDate) { picked = d; month = YearMonth.from(d) }

    Column(Modifier.testTag("date-picker")) {
        Text(if (from != null) "Pick the end  ·  starts ${weekdayShort(from)}, ${from.dayOfMonth} ${monthShort(from)}" else "Pick a day", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp))
        AnimatedContent(picked, transitionSpec = { (fadeIn() + scaleIn(bouncy(), initialScale = 0.92f)) togetherWith fadeOut() }, label = "day") { d ->
            Text(
                "${weekdayShort(d)}, ${d.dayOfMonth} ${monthShort(d)}" + if (d.year != today.year) " ${d.year}" else "",
                style = Display, color = colors.primary, modifier = Modifier.padding(start = 4.dp, top = 2.dp),
            )
        }
        // Shortcuts to the days most events land on.
        Row(Modifier.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // On a Sunday the next Monday is tomorrow, so this one is the week after.
            val monday = today.with(TemporalAdjusters.next(DayOfWeek.MONDAY)).let { if (it == today.plusDays(1)) it.plusWeeks(1) else it }
            listOf("Today" to today, "Tomorrow" to today.plusDays(1), "Next Monday" to monday).forEach { (label, d) ->
                Chip(label, on = picked == d) { choose(d) }
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            AnimatedContent(month, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "month", modifier = Modifier.weight(1f).padding(start = 4.dp)) { m ->
                Text(monthName(m.atDay(1)) + " ${m.year}", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = colors.onSurface)
            }
            RoundButton(R.drawable.ic_back, "Previous month") { month = month.minusMonths(1) }
            Spacer(Modifier.width(8.dp))
            RoundButton(R.drawable.ic_back, "Next month", flip = true) { month = month.plusMonths(1) }
        }
        Row(Modifier.padding(top = 10.dp)) {
            DayOfWeek.entries.forEach { d ->
                Text(
                    weekdayShort(LocalDate.of(2024, 1, 1).plusDays(d.ordinal.toLong())).take(2),
                    style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant,
                    textAlign = TextAlign.Center, modifier = Modifier.weight(1f),
                )
            }
        }
        // The month slides the way it was turned.
        val leave = MaterialTheme.motionScheme.fastSpatialSpec<androidx.compose.ui.unit.IntOffset>()
        AnimatedContent(
            month,
            transitionSpec = {
                val dir = if (targetState > initialState) 1 else -1
                (slideInHorizontally(bouncy()) { dir * it / 3 } + fadeIn()) togetherWith (slideOutHorizontally(leave) { -dir * it / 3 } + fadeOut())
            },
            label = "grid",
        ) { m ->
            val first = m.atDay(1).weekStart()
            // Always six weeks, so the card doesn't jump in height between months.
            Column(Modifier.padding(top = 4.dp)) {
                for (w in 0 until 6) {
                    Row {
                        for (i in 0 until 7) {
                            val d = first.plusDays(w * 7L + i)
                            Box(Modifier.weight(1f).height(46.dp), contentAlignment = Alignment.Center) {
                                if (d.month == m.month) {
                                    if (from != null) RangeBand(d, from, picked, i)
                                    Day(d, picked == d, d == today, isFrom = d == from && picked != d) { picked = d }
                                }
                            }
                        }
                    }
                }
            }
        }
        Buttons(onCancel) { onPick(picked) }
    }
}

/**
 * The soft pink band joining the start to the end picked, under the days
 * between; rounded where the run starts and stops, and at the week's edges.
 */
@Composable
private fun RangeBand(d: LocalDate, from: LocalDate, to: LocalDate, column: Int) {
    val lo = minOf(from, to)
    val hi = maxOf(from, to)
    if (lo == hi || d < lo || d > hi) return
    val startCap = d == lo || column == 0 || d.dayOfMonth == 1
    val endCap = d == hi || column == 6 || d.dayOfMonth == d.lengthOfMonth()
    Box(
        Modifier
            .fillMaxWidth()
            .height(40.dp)
            .padding(start = if (startCap) 3.dp else 0.dp, end = if (endCap) 3.dp else 0.dp)
            .clip(RoundedCornerShape(topStartPercent = if (startCap) 50 else 0, bottomStartPercent = if (startCap) 50 else 0, topEndPercent = if (endCap) 50 else 0, bottomEndPercent = if (endCap) 50 else 0))
            .background(NuoPalette.Pink.copy(alpha = 0.32f)),
    )
}

/** A day in the grid. Picked, it becomes a pink scalloped cookie that spins and bounces into place. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Day(d: LocalDate, on: Boolean, isToday: Boolean, isFrom: Boolean = false, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val grow by animateFloatAsState(if (on) 1f else 0f, bouncy(), label = "grow")
    val spin by animateFloatAsState(if (on) 0f else -90f, bouncy(), label = "spin")
    val cookie = MaterialShapes.Cookie9Sided.toShape()
    Box(
        Modifier
            .size(44.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = dayLong(d); selected = on },
        contentAlignment = Alignment.Center,
    ) {
        if (grow > 0.01f) Box(
            Modifier
                .size(44.dp)
                .graphicsLayer { scaleX = grow; scaleY = grow; rotationZ = spin }
                .clip(cookie)
                .background(NuoPalette.Pink),
        )
        // The start, when picking an end: a quieter pink circle where the band begins.
        if (isFrom) Box(Modifier.size(40.dp).clip(CircleShape).background(NuoPalette.Pink.copy(alpha = 0.6f)))
        if (isToday && !on && !isFrom) Box(Modifier.size(38.dp).border(2.dp, colors.primary, CircleShape))
        Text(
            "${d.dayOfMonth}",
            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = if (on || isToday) FontWeight.Bold else FontWeight.Medium),
            color = if (on || isFrom) NuoPalette.Ink else colors.onSurface,
        )
    }
}

@Composable
internal fun Chip(label: String, on: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val bg by animateColorAsState(if (on) NuoPalette.Pink else colors.surfaceContainer, MaterialTheme.motionScheme.fastEffectsSpec(), label = "chip")
    // Squarer when picked: Expressive's shape change on selection.
    val corner by animateDpAsState(if (on) 12.dp else 20.dp, bouncy(), label = "chipShape")
    Text(
        label,
        style = MaterialTheme.typography.labelLarge,
        color = if (on) NuoPalette.Ink else colors.onSecondaryContainer,
        modifier = Modifier
            .clip(RoundedCornerShape(corner))
            .background(bg)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { selected = on }
            .padding(horizontal = 16.dp, vertical = 10.dp),
    )
}

@Composable
internal fun RoundButton(icon: Int, description: String, flip: Boolean = false, onClick: () -> Unit) {
    NuoIconButton(
        icon, description, onClick,
        Modifier.size(44.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainer).rotate(if (flip) 180f else 0f),
    )
}

/* ---------------------------------------------------------------- Time */

/**
 * The time: hours and minutes as two big tiles, the one being set in pink,
 * over a dial. Hours run 1 to 12 round the outside and 13 to 00 inside, as on
 * Android's own; after the hour it moves on to the minutes by itself.
 */
@Composable
private fun TimePicker(initial: LocalTime, onCancel: () -> Unit, onPick: (LocalTime) -> Unit) {
    val colors = MaterialTheme.colorScheme
    var hour by remember { mutableIntStateOf(initial.hour) }
    var minute by remember { mutableIntStateOf(initial.minute) }
    var minutes by remember { mutableStateOf(false) }

    Column(Modifier.testTag("time-picker"), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("Pick a time", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant, modifier = Modifier.fillMaxWidth().padding(start = 4.dp))
        Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Tile("%02d".format(hour), on = !minutes, "Hours") { minutes = false }
            Text(":", style = Digits, color = colors.onSurface, modifier = Modifier.padding(horizontal = 8.dp))
            Tile("%02d".format(minute), on = minutes, "Minutes") { minutes = true }
        }
        Spacer(Modifier.height(20.dp))
        Dial(
            minutes = minutes,
            hour = hour,
            minute = minute,
            onHour = { hour = it },
            onMinute = { minute = it },
            onRelease = { if (!minutes) minutes = true },
        )
        Buttons(onCancel) { onPick(LocalTime.of(hour, minute)) }
    }
}

/** A big number on a tile; the one being set is pink, and rounder. */
@Composable
private fun Tile(text: String, on: Boolean, description: String, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val bg by animateColorAsState(if (on) NuoPalette.Pink else colors.surfaceContainer, MaterialTheme.motionScheme.defaultEffectsSpec(), label = "tile")
    val corner by animateDpAsState(if (on) 32.dp else 18.dp, bouncy(), label = "tileShape")
    val scale by animateFloatAsState(if (on) 1f else 0.94f, bouncy(), label = "tileScale")
    Box(
        Modifier
            .scale(scale)
            .size(width = 112.dp, height = 88.dp)
            .clip(RoundedCornerShape(corner))
            .background(bg)
            .clickable(role = Role.Tab, onClick = onClick)
            .semantics { contentDescription = description; selected = on },
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(text, transitionSpec = { (fadeIn() + scaleIn(bouncy(), initialScale = 0.7f)) togetherWith fadeOut() }, label = "digits") { t ->
            Text(t, style = Digits, color = if (on) NuoPalette.Ink else colors.onSurface)
        }
    }
}

private val DialSize = 264.dp
private val Outer = 104.dp
private val Inner = 66.dp
private val Knob = 46.dp

@Composable
private fun Dial(minutes: Boolean, hour: Int, minute: Int, onHour: (Int) -> Unit, onMinute: (Int) -> Unit, onRelease: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pink = NuoPalette.Pink
    // Where the knob sits: its slot round the dial (0 at the top) and which ring.
    val slot = if (minutes) minute / 5f else (hour % 12).toFloat()
    val inner = !minutes && (hour == 0 || hour > 12)
    // The hand swings the short way round, with a bounce.
    val angle = remember { Animatable(slot * 30f) }
    LaunchedEffect(slot) {
        val target = slot * 30f
        var delta = (target - angle.value) % 360f
        if (delta > 180f) delta -= 360f
        if (delta < -180f) delta += 360f
        angle.animateTo(angle.value + delta, bouncy())
    }
    val reach by animateDpAsState(if (inner) Inner else Outer, bouncy(), label = "reach")

    fun pick(at: Offset, size: Float, done: Boolean) {
        val c = size / 2f
        val dx = at.x - c
        val dy = at.y - c
        val deg = ((atan2(dx, -dy) * 180f / PI.toFloat()) + 360f) % 360f
        if (minutes) {
            // A tap lands on the nearest five; dragging the hand stops on any minute.
            onMinute(if (done) ((deg / 30f).roundToInt() % 12) * 5 else (deg / 6f).roundToInt() % 60)
        } else {
            val p = (deg / 30f).roundToInt() % 12
            val px = size / DialSize.value
            val nearInside = hypot(dx, dy) < (Inner.value + Outer.value) / 2f * px
            onHour(if (nearInside) (if (p == 0) 0 else p + 12) else (if (p == 0) 12 else p))
        }
        if (done) onRelease()
    }

    Box(
        Modifier
            .size(DialSize)
            .clip(CircleShape)
            .background(colors.surfaceContainer)
            .pointerInput(minutes) {
                detectTapGestures { pick(it, size.width.toFloat(), done = true) }
            }
            .pointerInput(minutes) {
                var last = Offset.Zero
                detectDragGestures(
                    onDragStart = { last = it; pick(it, size.width.toFloat(), done = false) },
                    onDragEnd = { onRelease() },
                ) { change, _ -> last = change.position; pick(last, size.width.toFloat(), done = false) }
            }
            .testTag("dial"),
        contentAlignment = Alignment.Center,
    ) {
        // The hand and the knob, drawn under the numbers.
        Canvas(Modifier.fillMaxSize()) {
            val c = Offset(size.width / 2f, size.height / 2f)
            val r = reach.toPx()
            val a = angle.value * PI.toFloat() / 180f
            val tip = Offset(c.x + r * sin(a), c.y - r * cos(a))
            drawLine(pink, c, tip, strokeWidth = 3.dp.toPx())
            drawCircle(pink, radius = 5.dp.toPx(), center = c)
            drawCircle(pink, radius = Knob.toPx() / 2f, center = tip)
        }
        // The numbers: the one under the knob reads in ink on the pink.
        for (p in 0 until 12) {
            if (minutes) {
                val m = p * 5
                Number("%02d".format(m), p, Outer, minute == m, MaterialTheme.typography.bodyLarge)
            } else {
                val outer = if (p == 0) 12 else p
                val innerHour = if (p == 0) 0 else p + 12
                Number("$outer", p, Outer, hour == outer, MaterialTheme.typography.bodyLarge)
                Number(if (innerHour == 0) "00" else "$innerHour", p, Inner, hour == innerHour, MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun Number(text: String, slot: Int, radius: androidx.compose.ui.unit.Dp, on: Boolean, style: TextStyle) {
    val a = slot * 30.0 * PI / 180.0
    val x = radius.value * sin(a)
    val y = -radius.value * cos(a)
    Box(Modifier.offset { IntOffset((x * density).roundToInt(), (y * density).roundToInt()) }.size(Knob), contentAlignment = Alignment.Center) {
        Text(
            text,
            style = style.copy(fontWeight = if (on) FontWeight.Bold else FontWeight.Medium),
            color = if (on) NuoPalette.Ink else MaterialTheme.colorScheme.onSurface,
        )
    }
}
