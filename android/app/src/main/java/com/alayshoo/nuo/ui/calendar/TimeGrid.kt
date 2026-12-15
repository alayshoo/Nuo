package com.alayshoo.nuo.ui.calendar

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.ui.components.TopBarHeight
import com.alayshoo.nuo.ui.theme.NuoPalette
import com.alayshoo.nuo.ui.theme.Poppins
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.temporal.ChronoUnit

private const val Pages = 4001
private const val Middle = Pages / 2
private val Gutter = 48.dp
private val AllDayRow = 24.dp

private val HeaderNumber = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 17.sp, lineHeight = 20.sp)

/**
 * Day, three days or a week of hours, side by side. Swiping moves a whole
 * span at a time and keeps the hour in view. Events that overlap share their
 * column; all-day and multi-day ones run across the top. A tap on an empty
 * hour starts a new event there.
 */
@Composable
internal fun TimeGridView(
    days: Int,
    events: List<CalEvent>,
    today: LocalDate,
    now: LocalTime,
    anchor: LocalDate,
    onFocus: (LocalDate) -> Unit,
    onOpen: (CalEvent) -> Unit,
    onCreate: (LocalDateTime) -> Unit,
) {
    val hour = when (days) { 1 -> 64.dp; 3 -> 58.dp; else -> 52.dp }
    // A week starts on Monday; a day or three start where they were asked to.
    val base = if (days == 7) anchor.weekStart() else anchor
    val pager = rememberPagerState(initialPage = Middle) { Pages }
    fun start(page: Int) = base.plusDays((page - Middle).toLong() * days)
    // Every page shares the scroll, so the hours stay put while swiping; opens just before seven.
    val px = with(LocalDensity.current) { (hour * 6.8f).roundToPx() }
    val scroll = rememberScrollState(px)
    LaunchedEffect(pager.currentPage) {
        val s = start(pager.currentPage)
        fun inside(d: LocalDate) = d >= s && d < s.plusDays(days.toLong())
        // On the page it opened on, the day it was asked for stays the focus, so going back to another view returns there.
        onFocus(if (pager.currentPage == Middle && inside(anchor)) anchor else if (inside(today)) today else s)
    }
    HorizontalPager(pager, Modifier.fillMaxSize().padding(top = TopBarHeight).testTag("grid"), beyondViewportPageCount = 0) { page ->
        val from = start(page)
        val span = remember(from, days) { (0 until days).map { from.plusDays(it.toLong()) } }
        GridPage(span, hour, events, today, now, scroll, onOpen, onCreate)
    }
}

@Composable
private fun GridPage(
    span: List<LocalDate>,
    hour: Dp,
    events: List<CalEvent>,
    today: LocalDate,
    now: LocalTime,
    scroll: ScrollState,
    onOpen: (CalEvent) -> Unit,
    onCreate: (LocalDateTime) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val line = colors.onSurface.copy(alpha = 0.08f)
    val surface = colors.surface
    Column(Modifier.fillMaxSize()) {
        // The heads sit on the page colour over the bar's fade, so the bar and they read as one.
        Column(Modifier.fillMaxWidth().background(surface)) {
            Row(Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 6.dp)) {
                Box(Modifier.width(Gutter))
                span.forEach { d -> DayHead(d, today, single = span.size == 1, Modifier.weight(1f)) }
            }
            AllDayStrip(span, events, onOpen)
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(scroll)
                    .height(hour * 24)
                    .drawBehind {
                        val g = Gutter.toPx()
                        val h = hour.toPx()
                        for (i in 1 until 24) drawLine(line, Offset(g - 6.dp.toPx(), i * h), Offset(size.width, i * h), 1.dp.toPx())
                        val w = (size.width - g) / span.size
                        for (i in 0 until span.size) drawLine(line, Offset(g + i * w, 0f), Offset(g + i * w, size.height), 1.dp.toPx())
                    },
            ) {
                Column(Modifier.width(Gutter).fillMaxHeight()) {
                    for (i in 0 until 24) {
                        Box(Modifier.height(hour).fillMaxWidth()) {
                            if (i > 0) Text(
                                "$i:00", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
                                modifier = Modifier.align(Alignment.TopEnd).offset(y = (-8).dp).padding(end = 10.dp),
                            )
                        }
                    }
                }
                span.forEach { d ->
                    DayColumn(d, hour, events, today, now, compact = span.size == 7, roomy = span.size == 1, onOpen, onCreate, Modifier.weight(1f).fillMaxHeight())
                }
            }
            // A short fade under the heads, so the hours slide under them softly.
            Box(Modifier.fillMaxWidth().height(10.dp).background(Brush.verticalGradient(listOf(surface, surface.copy(alpha = 0f)))))
        }
    }
}

@Composable
private fun DayHead(d: LocalDate, today: LocalDate, single: Boolean, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val isToday = d == today
    Column(
        modifier.padding(start = if (single) 8.dp else 0.dp),
        horizontalAlignment = if (single) Alignment.Start else Alignment.CenterHorizontally,
    ) {
        Text(weekdayShort(d), style = MaterialTheme.typography.labelMedium, color = if (isToday) colors.primary else colors.onSurfaceVariant)
        Box(
            Modifier.size(32.dp).clip(CircleShape).background(if (isToday) NuoPalette.Pink else Color.Transparent),
            contentAlignment = Alignment.Center,
        ) {
            Text("${d.dayOfMonth}", style = HeaderNumber, color = if (isToday) NuoPalette.Ink else colors.onSurface)
        }
    }
}

/** All-day and multi-day events, each a bar across the days it covers, stacked where they'd overlap. */
@Composable
private fun AllDayStrip(span: List<LocalDate>, events: List<CalEvent>, onOpen: (CalEvent) -> Unit) {
    val first = span.first()
    val last = span.last()
    val bars = remember(span, events) {
        val long = events.filter { (it.allDay || it.multiDay) && it.firstDay <= last && it.lastDay >= first }
            .sortedWith(compareBy<CalEvent>({ it.firstDay }, { -ChronoUnit.DAYS.between(it.firstDay, it.lastDay) }))
        val rowEnds = mutableListOf<Int>()
        long.map { e ->
            val a = ChronoUnit.DAYS.between(first, maxOf(e.firstDay, first)).toInt()
            val b = ChronoUnit.DAYS.between(first, minOf(e.lastDay, last)).toInt()
            val row = rowEnds.indexOfFirst { it < a }.let { if (it < 0) { rowEnds += b; rowEnds.size - 1 } else { rowEnds[it] = b; it } }
            Triple(e, a to b, row)
        }
    }
    if (bars.isEmpty()) return
    val rows = bars.maxOf { it.third } + 1
    BoxWithConstraints(Modifier.fillMaxWidth().height(AllDayRow * rows + 6.dp).padding(bottom = 6.dp)) {
        val w = (maxWidth - Gutter) / span.size
        bars.forEach { (e, ab, row) ->
            val (a, b) = ab
            Box(
                Modifier
                    .offset(x = Gutter + w * a + 1.dp, y = AllDayRow * row)
                    .width(w * (b - a + 1) - 3.dp)
                    .height(AllDayRow - 3.dp)
                    .eventBox(e.tint.fill(), 6.dp)
                    .clickable { onOpen(e) }
                    .padding(start = 8.dp, end = 4.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(e.title, style = MaterialTheme.typography.labelMedium, color = e.tint.onFill(), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** Where each event sits across its day: its column and how many columns its overlapping group needs. */
private fun columns(events: List<CalEvent>): List<Triple<CalEvent, Int, Int>> {
    val sorted = events.sortedWith(compareBy<CalEvent>({ it.start }, { -ChronoUnit.MINUTES.between(it.start, it.end) }))
    val out = mutableListOf<Triple<CalEvent, Int, Int>>()
    var group = mutableListOf<Pair<CalEvent, Int>>()
    var groupEnd: LocalDateTime? = null
    val colEnds = mutableListOf<LocalDateTime>()
    fun flush() {
        val n = (group.maxOfOrNull { it.second } ?: -1) + 1
        group.forEach { (e, c) -> out += Triple(e, c, n) }
        group = mutableListOf(); colEnds.clear()
    }
    sorted.forEach { e ->
        if (groupEnd != null && e.start >= groupEnd) flush()
        val c = colEnds.indexOfFirst { it <= e.start }.let { if (it < 0) { colEnds += e.end; colEnds.size - 1 } else { colEnds[it] = e.end; it } }
        group += e to c
        groupEnd = if (groupEnd == null || e.end > groupEnd) e.end else groupEnd
    }
    flush()
    return out
}

@Composable
private fun DayColumn(
    day: LocalDate,
    hour: Dp,
    events: List<CalEvent>,
    today: LocalDate,
    now: LocalTime,
    compact: Boolean,
    roomy: Boolean,
    onOpen: (CalEvent) -> Unit,
    onCreate: (LocalDateTime) -> Unit,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val placed = remember(day, events) { columns(events.filter { !it.allDay && !it.multiDay && it.firstDay == day }) }
    BoxWithConstraints(
        modifier.pointerInput(day) {
            detectTapGestures { at ->
                // On the half hour the tap fell in.
                val minutes = (at.y / hour.toPx() * 60).toInt().coerceIn(0, 23 * 60 + 30) / 30 * 30
                onCreate(day.atStartOfDay().plusMinutes(minutes.toLong()))
            }
        },
    ) {
        val width = maxWidth
        placed.forEach { (e, col, cols) ->
            val top = hour * (e.start.hour + e.start.minute / 60f)
            val minutes = ChronoUnit.MINUTES.between(e.start, e.end).coerceAtLeast(20)
            val height = hour * (minutes / 60f) - 2.dp
            val w = width / cols
            // Narrow boxes keep the title on one line rather than breaking words letter by letter;
            // wider ones wrap, hyphenating long words, and leave room for the time below.
            val narrow = w < 44.dp
            // The grid already says when; only the roomy single day repeats it, with the end, in the card.
            val showTime = roomy && height >= 36.dp
            val lines = if (narrow) 1 else ((height - 3.dp - (if (showTime) 16.dp else 0.dp)) / 16.dp).toInt().coerceIn(1, 3)
            val showPlace = roomy && e.place != null && height - 3.dp - 32.dp >= 16.dp * (lines + 1)
            Column(
                Modifier
                    .offset(x = w * col + 1.dp, y = top + 1.dp)
                    .width(w - 3.dp)
                    .height(height)
                    .eventBox(e.tint.fill(), if (compact) 6.dp else 8.dp)
                    .clickable { onOpen(e) }
                    .padding(start = if (compact) 4.dp else 7.dp, end = 3.dp, top = 3.dp),
            ) {
                val style = (if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium)
                    .copy(fontWeight = FontWeight.SemiBold, lineHeight = 16.sp, hyphens = Hyphens.Auto, lineBreak = LineBreak.Paragraph)
                Text(
                    e.title, style = style, color = e.tint.onFill(), maxLines = lines,
                    softWrap = !narrow, overflow = if (narrow) TextOverflow.Clip else TextOverflow.Ellipsis,
                )
                if (showTime) Text(
                    "${hm(e.start.toLocalTime())} – ${hm(e.end.toLocalTime())}",
                    style = MaterialTheme.typography.labelSmall.copy(lineHeight = 16.sp), color = e.tint.onFillQuiet(), maxLines = 1, softWrap = false, overflow = TextOverflow.Clip,
                )
                if (showPlace) Text(e.place!!, style = MaterialTheme.typography.labelSmall.copy(lineHeight = 16.sp), color = e.tint.onFillQuiet(), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (day == today) {
            val pink = EventTint.Pink.color
            val y = hour * (now.hour + now.minute / 60f)
            Box(Modifier.offset(y = y - 1.dp).fillMaxWidth().height(2.dp).background(pink))
            Box(Modifier.offset(x = (-5).dp, y = y - 5.dp).size(10.dp).clip(CircleShape).background(pink))
        }
    }
}
