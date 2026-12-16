package com.alayshoo.nuo.ui.calendar

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.text.style.TextDecoration
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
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
 * span at a time; the hours on the left stay where they are, and only the
 * days and their events move. Pinching stretches or squeezes the hours.
 * Events that overlap share their column; all-day and multi-day ones run
 * across the top. A tap on an empty hour starts a new event there.
 */
@Composable
internal fun TimeGridView(
    days: Int,
    events: List<CalEvent>,
    today: LocalDate,
    now: LocalTime,
    anchor: LocalDate,
    /** Bumped by the Today button: the view glides back to today. */
    jumps: Int,
    onFocus: (LocalDate) -> Unit,
    onOpen: (CalEvent) -> Unit,
    onCreate: (LocalDateTime) -> Unit,
    onToggle: (CalEvent) -> Unit,
) {
    val density = LocalDensity.current
    // The height of an hour, kept across views and pinches while the calendar is open.
    var hour by rememberSaveable(days, stateSaver = DpSaver) { mutableStateOf(when (days) { 1 -> 64.dp; 3 -> 58.dp; else -> 52.dp }) }
    // A week starts on Monday; a day or three start where they were asked to.
    val base = if (days == 7) anchor.weekStart() else anchor
    val pager = rememberPagerState(initialPage = Middle) { Pages }
    fun start(page: Int) = base.plusDays((page - Middle).toLong() * days)
    fun pageOf(d: LocalDate) = Middle + Math.floorDiv(ChronoUnit.DAYS.between(base, d), days.toLong()).toInt()
    // Every page and the hours share the scroll, so the hours stay level while swiping; opens just before seven.
    val scroll = rememberScrollState(with(density) { (hour * 6.8f).roundToPx() })
    val scope = rememberCoroutineScope()
    LaunchedEffect(pager.currentPage) {
        val s = start(pager.currentPage)
        fun inside(d: LocalDate) = d >= s && d < s.plusDays(days.toLong())
        // On the page it opened on, the day it was asked for stays the focus, so going back to another view returns there.
        onFocus(if (pager.currentPage == Middle && inside(anchor)) anchor else if (inside(today)) today else s)
    }
    val seen = remember { jumps }
    LaunchedEffect(jumps) {
        if (jumps == seen) return@LaunchedEffect
        launch { pager.animateScrollToPage(pageOf(today), animationSpec = spring(stiffness = Spring.StiffnessLow)) }
        // And down (or up) to an hour before now.
        val y = with(density) { (hour * (now.hour + now.minute / 60f - 1.5f).coerceAtLeast(0f)).roundToPx() }
        scroll.animateScrollTo(y, spring(stiffness = Spring.StiffnessLow))
    }
    // The all-day strip is as tall on every page near this one, so the hours line up while swiping.
    val stripRows = remember(pager.currentPage, events, base) {
        (pager.currentPage - 1..pager.currentPage + 1).maxOf { p -> allDayBars((0 until days).map { start(p).plusDays(it.toLong()) }, events).maxOfOrNull { it.third + 1 } ?: 0 }
    }
    val strip by animateDpAsState(if (stripRows == 0) 0.dp else AllDayRow * stripRows + 6.dp, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "strip")
    val colors = MaterialTheme.colorScheme
    val surface = colors.surface
    Box(
        Modifier
            .fillMaxSize()
            .padding(top = TopBarHeight)
            .pinchHours(
                onZoom = { zoom, focusY ->
                    val old = hour
                    hour = (hour * zoom).coerceIn(MinHour, MaxHour)
                    val ratio = hour / old
                    // Keep the hour under the fingers where it is.
                    val target = ((scroll.value + focusY) * ratio - focusY).roundToInt()
                    scope.launch { withFrameNanos { }; scroll.scrollTo(target) }
                },
                headHeight = { with(density) { (HeadHeight + strip).toPx() } },
            ),
    ) {
        HorizontalPager(pager, Modifier.fillMaxSize().padding(start = Gutter).testTag("grid"), beyondViewportPageCount = 1) { page ->
            val from = start(page)
            val span = remember(from, days) { (0 until days).map { from.plusDays(it.toLong()) } }
            GridPage(span, hour, strip, events, today, now, scroll, onOpen, onCreate, onToggle)
        }
        // The hours, still while the days move past them.
        Column(Modifier.width(Gutter).fillMaxHeight().background(surface)) {
            Box(Modifier.height(HeadHeight + strip))
            Box(Modifier.weight(1f).fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().verticalScroll(scroll).height(hour * 24)) {
                    for (i in 0 until 24) {
                        Box(Modifier.height(hour).fillMaxWidth()) {
                            if (i > 0) Text(
                                "$i:00", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
                                modifier = Modifier.align(Alignment.TopEnd).offset(y = (-8).dp).padding(end = 10.dp),
                            )
                        }
                    }
                }
                Box(Modifier.fillMaxWidth().height(10.dp).background(Brush.verticalGradient(listOf(surface, surface.copy(alpha = 0f)))))
            }
        }
    }
}

private val MinHour = 28.dp
private val MaxHour = 160.dp
/** The weekday and date over each column. */
private val HeadHeight = 60.dp
private val DpSaver = androidx.compose.runtime.saveable.Saver<Dp, Float>({ it.value }, { it.dp })

/**
 * Two fingers moving apart or together, up and down, zoom the hours. One
 * finger is left alone for the pager, the scroll and taps.
 */
private fun Modifier.pinchHours(onZoom: (zoom: Float, focusY: Float) -> Unit, headHeight: () -> Float) = pointerInput(Unit) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false)
        var last = 0f
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val down = event.changes.filter { it.pressed }
            if (down.isEmpty()) break
            if (down.size < 2) { last = 0f; continue }
            val ys = down.map { it.position.y }
            // Never below a finger's width apart, so a near-touch doesn't blow the zoom up.
            val span = (ys.max() - ys.min()).coerceAtLeast(48f)
            if (last > 0f) onZoom(span / last, ys.average().toFloat() - headHeight())
            last = span
            event.changes.forEach { it.consume() }
        }
    }
}

@Composable
private fun GridPage(
    span: List<LocalDate>,
    hour: Dp,
    strip: Dp,
    events: List<CalEvent>,
    today: LocalDate,
    now: LocalTime,
    scroll: ScrollState,
    onOpen: (CalEvent) -> Unit,
    onCreate: (LocalDateTime) -> Unit,
    onToggle: (CalEvent) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val line = colors.onSurface.copy(alpha = 0.08f)
    val surface = colors.surface
    Column(Modifier.fillMaxSize()) {
        // The heads sit on the page colour over the bar's fade, so the bar and they read as one.
        Column(Modifier.fillMaxWidth().background(surface)) {
            Row(Modifier.fillMaxWidth().height(HeadHeight).padding(top = 2.dp, bottom = 6.dp)) {
                span.forEach { d -> DayHead(d, today, single = span.size == 1, Modifier.weight(1f)) }
            }
            AllDayStrip(span, events, strip, onOpen)
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(scroll)
                    .height(hour * 24)
                    .drawBehind {
                        val h = hour.toPx()
                        for (i in 1 until 24) drawLine(line, Offset(0f, i * h), Offset(size.width, i * h), 1.dp.toPx())
                        val w = size.width / span.size
                        for (i in 0 until span.size) drawLine(line, Offset(i * w, 0f), Offset(i * w, size.height), 1.dp.toPx())
                    },
            ) {
                span.forEach { d ->
                    DayColumn(d, hour, events, today, now, compact = span.size == 7, roomy = span.size == 1, onOpen, onCreate, onToggle, Modifier.weight(1f).fillMaxHeight())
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

/** All-day and multi-day events across [span]: each with its first and last column there, and its row. */
private fun allDayBars(span: List<LocalDate>, events: List<CalEvent>): List<Triple<CalEvent, Pair<Int, Int>, Int>> {
    val first = span.first()
    val last = span.last()
    val long = events.filter { (it.allDay || it.multiDay) && it.firstDay <= last && it.lastDay >= first }
        .sortedWith(compareBy<CalEvent>({ it.firstDay }, { -ChronoUnit.DAYS.between(it.firstDay, it.lastDay) }))
    val rowEnds = mutableListOf<Int>()
    return long.map { e ->
        val a = ChronoUnit.DAYS.between(first, maxOf(e.firstDay, first)).toInt()
        val b = ChronoUnit.DAYS.between(first, minOf(e.lastDay, last)).toInt()
        val row = rowEnds.indexOfFirst { it < a }.let { if (it < 0) { rowEnds += b; rowEnds.size - 1 } else { rowEnds[it] = b; it } }
        Triple(e, a to b, row)
    }
}

/** All-day and multi-day events, each a bar across the days it covers, stacked where they'd overlap. */
@Composable
private fun AllDayStrip(span: List<LocalDate>, events: List<CalEvent>, height: Dp, onOpen: (CalEvent) -> Unit) {
    val bars = remember(span, events) { allDayBars(span, events) }
    BoxWithConstraints(Modifier.fillMaxWidth().height(height).clipToBounds()) {
        val w = maxWidth / span.size
        bars.forEach { (e, ab, row) ->
            val (a, b) = ab
            Row(
                Modifier
                    .offset(x = w * a + 1.dp, y = AllDayRow * row)
                    .width(w * (b - a + 1) - 3.dp)
                    .height(AllDayRow - 3.dp)
                    .eventBox(e.tint.fill(), 6.dp)
                    .clickable { onOpen(e) }
                    .padding(start = if (e.task) 4.dp else 8.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (e.task) { TaskMark(e.done, e.tint.onFill(), 14.dp); Spacer(Modifier.width(4.dp)) }
                Text(e.title, style = MaterialTheme.typography.labelMedium.copy(textDecoration = if (e.done) TextDecoration.LineThrough else null), color = e.tint.onFill(), maxLines = 1, overflow = TextOverflow.Ellipsis)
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
    onToggle: (CalEvent) -> Unit,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val placed = remember(day, events) { columns(events.filter { !it.allDay && !it.multiDay && it.firstDay == day }) }
    BoxWithConstraints(
        modifier.pointerInput(day, hour) {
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
            val showTime = roomy && height >= 36.dp && !e.task
            val lines = if (narrow) 1 else ((height - 3.dp - (if (showTime) 16.dp else 0.dp)) / 16.dp).toInt().coerceIn(1, 3)
            val showPlace = roomy && e.place != null && height - 3.dp - 32.dp >= 16.dp * (lines + 1)
            Column(
                Modifier
                    .offset(x = w * col + 1.dp, y = top + 1.dp)
                    .width(w - 3.dp)
                    .height(height)
                    .eventCard(e, if (compact) 6.dp else 8.dp)
                    .clickable { onOpen(e) }
                    .padding(start = if (compact) 4.dp else 7.dp, end = 3.dp, top = 3.dp),
            ) {
                val style = (if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium)
                    .copy(fontWeight = FontWeight.SemiBold, lineHeight = 16.sp, hyphens = Hyphens.Auto, lineBreak = LineBreak.Paragraph, textDecoration = if (e.done) TextDecoration.LineThrough else null)
                Row(verticalAlignment = Alignment.Top) {
                    // A task's tick, which can be ticked right here, when there's room beside the title.
                    if (e.task && !narrow) {
                        TaskMark(e.done, e.tint.onFill(), 14.dp, Modifier.padding(top = 1.dp), onClick = { onToggle(e) })
                        Spacer(Modifier.width(4.dp))
                    }
                    Text(
                        e.title, style = style, color = e.tint.onFill(), maxLines = lines,
                        softWrap = !narrow, overflow = if (narrow) TextOverflow.Clip else TextOverflow.Ellipsis,
                    )
                }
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
