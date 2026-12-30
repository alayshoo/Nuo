package com.alayshoo.nuo.ui.calendar

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.ui.components.TopBarHeight
import com.alayshoo.nuo.ui.theme.NuoPalette
import com.alayshoo.nuo.ui.theme.Poppins
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit

private const val Pages = 2401
private const val Middle = Pages / 2
private val ChipGap = 2.dp
private val ChipCorner = 5.dp
/** The day's number, with the space around it: its events start under it. */
private val NumberHeight = 31.dp

/** An event's line in a day: how tall, and its words. A [wide] cell has room for a readable one, with the time. */
private class ChipSize(val wide: Boolean) {
    val height = if (wide) 21.dp else 17.dp
    val text = TextStyle(
        fontFamily = com.alayshoo.nuo.ui.theme.Figtree, fontWeight = FontWeight.Medium,
        fontSize = if (wide) 12.sp else 10.sp, lineHeight = if (wide) 15.sp else 12.sp,
    )
    /** Where [line] starts in the day. */
    fun top(line: Int) = NumberHeight + (height + ChipGap) * line
}
private val Narrow = ChipSize(false)
private val Wide = ChipSize(true)
private val CellNumber = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, lineHeight = 16.sp)

/**
 * A month as a grid of weeks, Monday first. Each day shows as many of its
 * events as fit, then how many more; a tap on a day opens it. One over
 * several days is a single bar across them.
 */
@Composable
internal fun MonthView(
    events: List<CalEvent>,
    today: LocalDate,
    anchor: LocalDate,
    /** Bumped by the Today button: the months glide back to this one. */
    jumps: Int,
    onFocus: (LocalDate) -> Unit,
    onPick: (LocalDate) -> Unit,
    /** Opens an event tapped in a wide enough cell; without it, the tap is the day's. */
    onOpen: ((CalEvent) -> Unit)? = null,
    /** Room at the foot for the add button, so it never covers a day. */
    foot: Dp = 84.dp,
) {
    val base = YearMonth.from(anchor)
    val pager = rememberPagerState(initialPage = Middle) { Pages }
    fun month(page: Int) = base.plusMonths((page - Middle).toLong())
    val seen = remember { jumps }
    // Once Today is tapped, its month is on today again, not on the day it was opened on.
    var home by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(jumps) {
        if (jumps == seen) return@LaunchedEffect
        home = true
        pager.animateScrollToPage(Middle + ChronoUnit.MONTHS.between(base, YearMonth.from(today)).toInt(), animationSpec = spring(stiffness = Spring.StiffnessLow))
        // Already on its page, nothing below would say so.
        onFocus(today)
    }
    LaunchedEffect(pager.currentPage) {
        val m = month(pager.currentPage)
        onFocus(if (home && YearMonth.from(today) == m) today else if (pager.currentPage == Middle) anchor else if (YearMonth.from(today) == m) today else m.atDay(1))
    }
    Column(Modifier.fillMaxSize().padding(top = TopBarHeight)) {
        Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal = 4.dp, vertical = 6.dp)) {
            DayOfWeek.entries.forEach { d ->
                Text(
                    weekdayShort(LocalDate.of(2024, 1, 1).plusDays(d.ordinal.toLong())),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
        }
        // One function for as long as the month is up: a new one would compose every day again.
        val picked by androidx.compose.runtime.rememberUpdatedState(onPick)
        val pick = remember { { d: LocalDate -> picked(d) } }
        HorizontalPager(pager, Modifier.fillMaxSize().testTag("month"), beyondViewportPageCount = 0) { page ->
            MonthPage(month(page), events, today, foot, pick, onOpen)
        }
    }
}

/** An event in a week's row of days: the first and last column it covers there (0 to 6), and its line under the numbers. */
internal data class InWeek(val event: CalEvent, val from: Int, val to: Int, val line: Int)

/**
 * The events of the week from [monday] on their lines. Those over several
 * days come first and keep one line throughout, so each is a single bar; a
 * day's own events then fill the lines left free, in the order [on] gives.
 */
internal fun inWeek(monday: LocalDate, events: List<CalEvent>): List<InWeek> {
    val sunday = monday.plusDays(6)
    val taken = List(7) { mutableSetOf<Int>() }
    fun place(e: CalEvent, from: Int, to: Int): InWeek {
        val line = generateSequence(0) { it + 1 }.first { l -> (from..to).none { l in taken[it] } }
        for (d in from..to) taken[d] += line
        return InWeek(e, from, to, line)
    }
    val (long, short) = events.filter { it.firstDay <= sunday && it.lastDay >= monday }.partition { it.multiDay }
    val bars = long.sortedWith(compareBy({ maxOf(it.firstDay, monday) }, { -ChronoUnit.DAYS.between(it.firstDay, it.lastDay) }, { it.start })).map { e ->
        place(e, ChronoUnit.DAYS.between(monday, maxOf(e.firstDay, monday)).toInt(), ChronoUnit.DAYS.between(monday, minOf(e.lastDay, sunday)).toInt())
    }
    val days = short.byDay(monday, sunday)
    return bars + (0 until 7).flatMap { d -> days[monday.plusDays(d.toLong())].orEmpty().map { place(it, d, d) } }
}

/**
 * The ones that show with room for [lines] of them. A day with more keeps
 * its last line for how many more, and a bar gives way whole: it is never
 * broken by one full day along it.
 */
internal fun List<InWeek>.fitting(lines: Int): List<InWeek> {
    val room = (0 until 7).map { d -> if (any { d in it.from..it.to && it.line >= lines }) lines - 1 else lines }
    return filter { e -> (e.from..e.to).all { e.line < room[it] } }
}

@Composable
private fun MonthPage(month: YearMonth, events: List<CalEvent>, today: LocalDate, foot: Dp, onPick: (LocalDate) -> Unit, onOpen: ((CalEvent) -> Unit)?) {
    val first = month.atDay(1).weekStart()
    val weeks = ((ChronoUnit.DAYS.between(first, month.atEndOfMonth()) / 7) + 1).toInt()
    val placed = remember(events, month) {
        val near = events.filter { it.lastDay >= first && it.firstDay < first.plusDays(weeks * 7L) }
        (0 until weeks).map { inWeek(first.plusDays(it * 7L), near) }
    }
    val line = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
    Column(Modifier.fillMaxSize().padding(start = 4.dp, end = 4.dp, bottom = foot)) {
        for (w in 0 until weeks) {
            BoxWithConstraints(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .drawBehind { drawLine(line, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx()) },
            ) {
                val monday = first.plusDays(w * 7L)
                val day = maxWidth / 7
                val chip = if (day >= 110.dp) Wide else Narrow
                val fit = ((maxHeight - NumberHeight + ChipGap) / (chip.height + ChipGap)).toInt().coerceAtLeast(0)
                val all = placed[w]
                val shown = remember(all, fit) { all.fitting(fit) }
                fun here(d: Int) = YearMonth.from(monday.plusDays(d.toLong())) == month
                Row(Modifier.fillMaxSize()) {
                    for (i in 0 until 7) {
                        val d = monday.plusDays(i.toLong())
                        val on = all.filter { i in it.from..it.to }
                        MonthCell(d, here(i), on, on.count { it !in shown }, (fit - 1).coerceAtLeast(0), chip, today, Modifier.weight(1f).fillMaxHeight()) { onPick(d) }
                    }
                }
                // Over the days. In a narrow one a tap goes through to the day; a wide one's events open.
                shown.forEach { e -> MonthEvent(e, monday, day, chip, ::here, onOpen.takeIf { chip.wide }) }
            }
        }
    }
}

/** An event on its line: a chip on its day, or one bar over all of its days, squared off where the week cuts it. */
@Composable
private fun MonthEvent(e: InWeek, monday: LocalDate, day: Dp, chip: ChipSize, inMonth: (Int) -> Boolean, onOpen: ((CalEvent) -> Unit)?) {
    val event = e.event
    val starts = event.firstDay >= monday
    val ends = event.lastDay <= monday.plusDays(6)
    val days = e.to - e.from + 1
    val quiet = 0.45f
    val card = if (days == 1 && starts && ends) Modifier.graphicsLayer { alpha = if (inMonth(e.from)) 1f else quiet }.calCard(event, ChipCorner)
    else {
        val fill = event.tint.fill()
        val left = if (starts) ChipCorner else 0.dp
        val right = if (ends) ChipCorner else 0.dp
        Modifier.clip(RoundedCornerShape(topStart = left, bottomStart = left, topEnd = right, bottomEnd = right))
            // The days of the month before or after are quieter. On whole pixels, so no seam shows where they meet.
            .drawBehind {
                val within = (0 until days).filter { inMonth(e.from + it) }
                val from = if (within.isEmpty()) 0f else kotlin.math.round(size.width * within.first() / days)
                val to = if (within.isEmpty()) 0f else kotlin.math.round(size.width * (within.last() + 1) / days)
                fun part(a: Float, b: Float, strength: Float) { if (b > a) drawRect(fill.copy(alpha = fill.alpha * strength), Offset(a, 0f), size.copy(width = b - a)) }
                part(0f, from, quiet)
                part(from, to, 1f)
                part(to, size.width, quiet)
            }
    }
    Row(
        Modifier
            .offset(x = day * e.from, y = chip.top(e.line))
            .width(day * days)
            .height(chip.height)
            .padding(start = if (starts) 2.dp else 0.dp, end = if (ends) 2.dp else 0.dp)
            .graphicsLayer { alpha = if (event.done) 0.5f else 1f }
            .then(card)
            .then(
                if (onOpen != null) Modifier.clickable { onOpen(event) }.semantics { if (days > 1) testTag = "bar-${event.id}" }
                // Said by the day it's on.
                else Modifier.clearAndSetSemantics { if (days > 1) testTag = "bar-${event.id}" },
            )
            .padding(horizontal = if (chip.wide) 7.dp else if (event.task) 5.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            event.title, style = chip.text.copy(textDecoration = if (event.done) TextDecoration.LineThrough else null),
            color = event.ink().let { if (days > 1 && !inMonth(e.from)) it.copy(alpha = 0.6f) else it },
            maxLines = 1, overflow = if (days == 1 && !chip.wide) TextOverflow.Clip else TextOverflow.Ellipsis, softWrap = false,
            modifier = if (chip.wide) Modifier.weight(1f) else Modifier,
        )
        if (chip.wide && !event.allDay && !event.multiDay) Text(hm(event.start.toLocalTime()), style = chip.text, color = event.ink().copy(alpha = 0.7f), modifier = Modifier.padding(start = 4.dp))
    }
}

@Composable
private fun MonthCell(
    day: LocalDate, inMonth: Boolean, events: List<InWeek>,
    /** How many of [events] had no room, and the line that says so. */
    more: Int, moreLine: Int, chip: ChipSize,
    today: LocalDate, modifier: Modifier, onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val isToday = day == today
    val said = if (events.isEmpty()) "Nothing on" else events.sortedBy { it.line }.joinToString { it.event.title }
    Box(
        modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick).semantics { contentDescription = said },
        contentAlignment = Alignment.TopCenter,
    ) {
        Box(
            Modifier.padding(top = 4.dp).size(24.dp).clip(CircleShape).background(if (isToday) NuoPalette.Pink else Color.Transparent),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "${day.dayOfMonth}", style = CellNumber,
                color = when {
                    isToday -> NuoPalette.Ink
                    inMonth -> colors.onSurface
                    else -> colors.onSurfaceVariant.copy(alpha = 0.6f)
                },
            )
        }
        if (more > 0) Text(
            "+$more" + if (chip.wide) " more" else "", style = chip.text, color = colors.onSurfaceVariant,
            modifier = Modifier.align(Alignment.TopStart).padding(start = 6.dp).offset(y = chip.top(moreLine) + 2.dp),
        )
    }
}
