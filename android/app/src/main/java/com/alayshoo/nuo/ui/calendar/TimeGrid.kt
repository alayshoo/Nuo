package com.alayshoo.nuo.ui.calendar

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.calculateTargetValue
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
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.style.TextDecoration
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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
import androidx.compose.foundation.pager.PageSize
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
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
 * Day, three days or a week of hours, side by side. Swiping moves a day or
 * a week at a time; three days slide freely and settle on any day, a flick
 * carrying them several days on; the hours on the left stay where they are, and only the
 * days and their events move. Pinching, on the screen or a trackpad,
 * stretches or squeezes the hours.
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
    /** An event was saved: the view slides to its first day, unless any of it is on screen already. */
    follow: Follow? = null,
) {
    val density = LocalDensity.current
    // The height of an hour, kept across views and pinches while the calendar is open.
    var hour by rememberSaveable(days, stateSaver = DpSaver) { mutableStateOf(when (days) { 1 -> 64.dp; 3 -> 58.dp; else -> 52.dp }) }
    // A week starts on Monday; a day or three start where they were asked to.
    val base = if (days == 7) anchor.weekStart() else anchor
    // A week is a page; otherwise each day is its own page, three to a screen in the three-day view.
    val perPage = if (days == 7) 7 else 1
    val pager = rememberPagerState(initialPage = Middle) { Pages }
    fun start(page: Int) = base.plusDays((page - Middle).toLong() * perPage)
    fun pageOf(d: LocalDate) = Middle + Math.floorDiv(ChronoUnit.DAYS.between(base, d), perPage.toLong()).toInt()
    // Every page and the hours share the scroll, so the hours stay level while swiping; opens just before seven.
    val scroll = rememberScrollState(with(density) { (hour * 6.8f).roundToPx() })
    val place = remember { ZoomPlace(scroll) }
    val glide = remember { ZoomGlide() }
    SideEffect { place.catchUp() }
    val scope = rememberCoroutineScope()
    // The three-day view counts its page from the left edge, so the first day shown is the one it settles on.
    val first by remember { androidx.compose.runtime.derivedStateOf { if (days == 3) pager.firstVisiblePage() else pager.currentPage } }
    // The day last asked for since it opened: a saved event's, or today after the button.
    var wanted by rememberSaveable { mutableStateOf<LocalDate?>(null) }
    LaunchedEffect(first, wanted) {
        val s = start(first)
        fun inside(d: LocalDate) = d >= s && d < s.plusDays(days.toLong())
        // On the page it opened on, the day it was asked for stays the focus, so going back to another view returns there.
        // A day asked for since comes before it.
        val asked = wanted
        onFocus(if (asked != null && inside(asked)) asked else if (first == Middle && inside(anchor)) anchor else if (inside(today)) today else s)
    }
    val seen = remember { jumps }
    LaunchedEffect(jumps) {
        if (jumps == seen) return@LaunchedEffect
        wanted = today
        launch { pager.animateScrollToPage(pageOf(today), animationSpec = spring(stiffness = Spring.StiffnessLow)) }
        // And down (or up) to an hour before now, once a zoom on its way is done and its last height laid out.
        if (glide.settle()) withFrameNanos { }
        val y = with(density) { (hour * (now.hour + now.minute / 60f - 1.5f).coerceAtLeast(0f)).roundToPx() }
        scroll.animateScrollTo(y, spring(stiffness = Spring.StiffnessLow))
    }
    // What was there when this view opened has been followed already.
    val followed = remember { follow }
    LaunchedEffect(follow) {
        if (follow == null || follow === followed) return@LaunchedEffect
        val from = start(first)
        val until = from.plusDays(days.toLong())
        val away = follow.last < from || follow.first >= until
        // One that began before the days on screen leaves the focus where it is, as it does the view.
        if (away || follow.first >= from) wanted = follow.first
        if (away) pager.animateScrollToPage(pageOf(follow.first), animationSpec = spring(stiffness = Spring.StiffnessLow))
    }
    // Three days share one stack of all-day bars across the days in and around view, so a bar keeps its row from day to day.
    val shared = remember(first, events, base, days) {
        if (days != 3) null else allDayBars((-3 until 6).map { start(first).plusDays(it.toLong()) }, events).associate { it.first.id to it.third }
    }
    // The all-day strip is as tall on every page near this one, so the hours line up while swiping.
    val stripRows = remember(first, events, base, shared) {
        if (shared != null) (shared.values.maxOrNull() ?: -1) + 1
        else (first - 1..first + 1).maxOf { p -> allDayBars((0 until days).map { start(p).plusDays(it.toLong()) }, events).maxOfOrNull { it.third + 1 } ?: 0 }
    }
    val strip by animateDpAsState(if (stripRows == 0) 0.dp else AllDayRow * stripRows + 6.dp, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "strip")
    val colors = MaterialTheme.colorScheme
    val surface = colors.surface
    /** Makes the hours [to] tall, the one at [focusY] staying where it is. */
    fun zoomTo(to: Dp, focusY: Float) {
        if (to == hour) return
        place.keep(focusY, to / hour)
        hour = to
    }
    Box(
        Modifier
            .fillMaxSize()
            .padding(top = TopBarHeight)
            .pinchHours(
                onPinch = { zoom, focusY ->
                    glide.stop()
                    zoomTo((hour * zoom).coerceIn(MinHour, MaxHour), focusY)
                },
                onWheel = { zoom, focusY -> glide.by(scope, zoom, focusY, { hour }, ::zoomTo) },
                headHeight = { with(density) { (HeadHeight + strip).toPx() } },
            ),
    ) {
        HorizontalPager(
            pager,
            Modifier.fillMaxSize().padding(start = Gutter).testTag("grid"),
            pageSize = if (days == 3) ThirdOfWidth else PageSize.Fill,
            beyondViewportPageCount = if (days == 3) 3 else 1,
            flingBehavior = if (days == 3) rememberDaySnap(pager) else PagerDefaults.flingBehavior(pager),
        ) { page ->
            val from = start(page)
            val span = remember(from, perPage) { (0 until perPage).map { from.plusDays(it.toLong()) } }
            GridPage(span, days, hour, strip, events, today, now, scroll, onOpen, onCreate, shared, leftmost = start(first))
        }
        // The hours, still while the days move past them.
        Column(Modifier.width(Gutter).fillMaxHeight().background(surface)) {
            Box(Modifier.height(HeadHeight + strip))
            Box(Modifier.weight(1f).fillMaxWidth()) {
                Box(Modifier.fillMaxWidth().scrollWithZoom(place).verticalScroll(scroll).height(hour * 24)) {
                    // Each placed on its own line: stacked, their heights in whole pixels would drift from the lines down the day.
                    for (i in 1 until 24) Text(
                        "$i:00", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.TopEnd).offset(y = hour * i - 8.dp).padding(end = 10.dp),
                    )
                }
                Box(Modifier.fillMaxWidth().height(10.dp).background(Brush.verticalGradient(listOf(surface, surface.copy(alpha = 0f)))))
            }
        }
    }
}

/**
 * Three days slide like a list: let go, they glide on as far as the flick
 * carries them and settle with a day's edge on the hours, whichever day
 * that is. Let go slowly, they settle on the nearest day.
 */
@Composable
private fun rememberDaySnap(pager: androidx.compose.foundation.pager.PagerState): androidx.compose.foundation.gestures.TargetedFlingBehavior {
    val decay = androidx.compose.animation.rememberSplineBasedDecay<Float>()
    return remember(pager, decay) {
        object : androidx.compose.foundation.gestures.TargetedFlingBehavior {
            override suspend fun androidx.compose.foundation.gestures.ScrollScope.performFling(initialVelocity: Float, onRemainingDistanceUpdated: (Float) -> Unit): Float {
                val page = pager.layoutInfo.pageSize + pager.layoutInfo.pageSpacing
                if (page <= 0) return initialVelocity
                val at = pager.currentPage + pager.currentPageOffsetFraction
                val glide = decay.calculateTargetValue(0f, initialVelocity) / page
                val target = kotlin.math.round(at + glide).coerceIn(0f, (pager.pageCount - 1).toFloat())
                val distance = (target - at) * page
                var last = 0f
                androidx.compose.animation.core.animate(0f, distance, initialVelocity, spring(dampingRatio = 1f, stiffness = Spring.StiffnessMediumLow)) { v, _ ->
                    last += scrollBy(v - last)
                    onRemainingDistanceUpdated(distance - last)
                }
                onRemainingDistanceUpdated(0f)
                return 0f
            }
        }
    }
}

/** Three pages to a screen. */
private val ThirdOfWidth = object : PageSize {
    override fun androidx.compose.ui.unit.Density.calculateMainAxisPageSize(availableSpace: Int, pageSpacing: Int) = availableSpace / 3
}

/** The page whose left edge is nearest the screen's left edge. */
private fun androidx.compose.foundation.pager.PagerState.firstVisiblePage(): Int =
    layoutInfo.visiblePagesInfo.minByOrNull { kotlin.math.abs(it.offset) }?.index ?: currentPage

private val MinHour = 28.dp
private val MaxHour = 160.dp
/** The weekday and date over each column. */
private val HeadHeight = 60.dp
private val DpSaver = androidx.compose.runtime.saveable.Saver<Dp, Float>({ it.value }, { it.dp })

/** Where a zoom puts the [scroll], so what's under the fingers stays there. */
private class ZoomPlace(private val scroll: ScrollState) {
    /** Where it's to go, until the hours are laid out at their new height: several zooms can come before that, each going on from the last. */
    private var next = Float.NaN
    /** Where it last went, to a part of a pixel: the scroll keeps whole ones, and what they leave out would add up over a glide. */
    private var last = Float.NaN
    /** Where the scroll was when [next] was worked out. */
    private var at = 0

    fun keep(focusY: Float, ratio: Float) {
        val from = when {
            !next.isNaN() -> { catchUp(); next }
            // Not scrolled since.
            !last.isNaN() && last.roundToInt() == scroll.value -> last
            else -> scroll.value.toFloat()
        }
        next = ((from + focusY) * ratio - focusY).coerceAtLeast(0f)
        at = scroll.value
    }

    /**
     * Takes in what's been scrolled since, so a scroll isn't lost to a zoom
     * still gliding. Called before the hours are laid out: a shorter day can
     * hold the scroll back then, which isn't scrolling.
     */
    fun catchUp() {
        if (next.isNaN()) return
        next = (next + scroll.value - at).coerceAtLeast(0f)
        at = scroll.value
    }

    fun apply() {
        if (next.isNaN()) return
        last = next
        next = Float.NaN
        // Unobserved, so scrolling doesn't measure the hours again.
        Snapshot.withoutReadObservation { scroll.dispatchRawDelta((last.roundToInt() - scroll.value).toFloat()) }
    }
}

/**
 * Moves the scroll to its [place] as the hours are measured at their new
 * height: no sooner, as it can't go past the end of the old one, and no
 * later, as a frame would show them out of place. A scroll still gliding
 * carries on from there. Made anew each time the hours are composed, so it's
 * measured even if their height comes back to what it was.
 */
private fun Modifier.scrollWithZoom(place: ZoomPlace) = layout { measurable, constraints ->
    val hours = measurable.measure(constraints)
    place.apply()
    layout(hours.width, hours.height) { hours.place(0, 0) }
}

/**
 * The wheel and a trackpad zoom in steps: the hours glide after them, fast
 * at first and then slower, and a step that comes on the way only moves
 * where they're going.
 */
private class ZoomGlide {
    private var job: Job? = null
    private var goal = 0.dp
    private var focus = 0f

    fun by(scope: CoroutineScope, zoom: Float, focusY: Float, hour: () -> Dp, zoomTo: (Dp, Float) -> Unit) {
        val going = job?.isActive == true
        goal = ((if (going) goal else hour()) * zoom).coerceIn(MinHour, MaxHour)
        focus = focusY
        if (going || goal == hour()) return
        job = scope.launch {
            var before = 0L
            while (hour() != goal) withFrameNanos { now ->
                val ms = if (before == 0L) 16f else (now - before) / 1e6f
                before = now
                val left = goal / hour()
                // By a share of what's left, so it looks the same at any frame rate.
                zoomTo(if (abs(left - 1f) < 0.002f) goal else hour() * left.pow(1f - exp(-ms / GlideMs)), focus)
            }
        }
    }

    fun stop() { job?.cancel(); job = null }

    /** Waits for the hours to be as tall as they're going to be; false if they were already. */
    suspend fun settle(): Boolean {
        val going = job?.takeIf { it.isActive } ?: return false
        going.join()
        return true
    }
}

/** How long a glide takes to cover about two thirds of what's left. */
private const val GlideMs = 60f

/** How much a whole step of the wheel zooms, as a power of e: about a fifth. */
private const val WheelZoom = 0.2f

/**
 * Two fingers moving apart or together, up and down, zoom the hours. One
 * finger is left alone for the pager, the scroll and taps. A pinch on a
 * computer's trackpad comes as the wheel turning with Ctrl held, in small
 * parts of a step, so that zooms them too, about the pointer.
 */
private fun Modifier.pinchHours(onPinch: (zoom: Float, focusY: Float) -> Unit, onWheel: (zoom: Float, focusY: Float) -> Unit, headHeight: () -> Float) = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            if (event.type != PointerEventType.Scroll || !event.keyboardModifiers.isCtrlPressed) continue
            val change = event.changes.first()
            if (change.scrollDelta.y != 0f) onWheel(exp(-change.scrollDelta.y * WheelZoom), (change.position.y - headHeight()).coerceAtLeast(0f))
            // Taken either way, so the hours don't scroll as they zoom.
            event.changes.forEach { it.consume() }
        }
    }
}.pointerInput(Unit) {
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
            if (last > 0f) onPinch(span / last, ys.average().toFloat() - headHeight())
            last = span
            event.changes.forEach { it.consume() }
        }
    }
}

@Composable
private fun GridPage(
    span: List<LocalDate>,
    /** How many days the view shows at once. */
    days: Int,
    hour: Dp,
    strip: Dp,
    events: List<CalEvent>,
    today: LocalDate,
    now: LocalTime,
    scroll: ScrollState,
    onOpen: (CalEvent) -> Unit,
    onCreate: (LocalDateTime) -> Unit,
    /** All-day rows shared across pages, for a page of one day in the three-day view. */
    shared: Map<Long, Int>?,
    /** The first day in view. */
    leftmost: LocalDate,
) {
    val colors = MaterialTheme.colorScheme
    val line = colors.onSurface.copy(alpha = 0.08f)
    val surface = colors.surface
    Column(Modifier.fillMaxSize()) {
        // The heads sit on the page colour over the bar's fade, so the bar and they read as one.
        Column(Modifier.fillMaxWidth().background(surface)) {
            Row(Modifier.fillMaxWidth().height(HeadHeight).padding(top = 2.dp, bottom = 6.dp)) {
                span.forEach { d -> DayHead(d, today, single = days == 1, Modifier.weight(1f)) }
            }
            if (shared != null) DayStrip(span.single(), events, strip, shared, leftmost, onOpen)
            else AllDayStrip(span, events, strip, onOpen)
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
                    DayColumn(d, hour, events, today, now, compact = days == 7, roomy = days == 1, onOpen, onCreate, Modifier.weight(1f).fillMaxHeight())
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
        .sortedWith(compareBy<CalEvent>({ it.firstDay }, { !it.holiday }, { -ChronoUnit.DAYS.between(it.firstDay, it.lastDay) }))
    val rowEnds = mutableListOf<Int>()
    return long.map { e ->
        val a = ChronoUnit.DAYS.between(first, maxOf(e.firstDay, first)).toInt()
        val b = ChronoUnit.DAYS.between(first, minOf(e.lastDay, last)).toInt()
        val row = rowEnds.indexOfFirst { it < a }.let { if (it < 0) { rowEnds += b; rowEnds.size - 1 } else { rowEnds[it] = b; it } }
        Triple(e, a to b, row)
    }
}

/** An all-day bar's card; its end is squared off where it carries on past what is in view. */
@Composable
private fun Modifier.barCard(e: CalEvent, starts: Boolean, ends: Boolean): Modifier {
    if (starts && ends) return calCard(e, 6.dp)
    val left = if (starts) 6.dp else 0.dp
    val right = if (ends) 6.dp else 0.dp
    return clip(androidx.compose.foundation.shape.RoundedCornerShape(topStart = left, bottomStart = left, topEnd = right, bottomEnd = right)).background(e.tint.fill())
}

/** All-day and multi-day events, each a bar across the days it covers, stacked where they'd overlap. */
@Composable
private fun AllDayStrip(span: List<LocalDate>, events: List<CalEvent>, height: Dp, onOpen: (CalEvent) -> Unit) {
    val bars = remember(span, events) { allDayBars(span, events) }
    BoxWithConstraints(Modifier.fillMaxWidth().height(height).clipToBounds()) {
        val w = maxWidth / span.size
        bars.forEach { (e, ab, row) ->
            val (a, b) = ab
            val starts = e.firstDay >= span.first()
            val ends = e.lastDay <= span.last()
            Row(
                Modifier
                    .offset(x = w * a, y = AllDayRow * row)
                    .width(w * (b - a + 1))
                    .padding(start = if (starts) 1.dp else 0.dp, end = if (ends) 2.dp else 0.dp)
                    .height(AllDayRow - 3.dp)
                    .barCard(e, starts, ends)
                    .clickable { onOpen(e) }
                    .padding(start = 8.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(e.title, style = MaterialTheme.typography.labelMedium.copy(textDecoration = if (e.done) TextDecoration.LineThrough else null), color = e.ink(), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/**
 * One day's share of the all-day bars, in the three-day view: each bar in
 * its shared row, joined to the next day's where it carries on, its title
 * where it starts or on the first day in view.
 */
@Composable
private fun DayStrip(day: LocalDate, events: List<CalEvent>, height: Dp, rows: Map<Long, Int>, leftmost: LocalDate, onOpen: (CalEvent) -> Unit) {
    val bars = remember(day, events) { events.filter { (it.allDay || it.multiDay) && it.firstDay <= day && it.lastDay >= day } }
    Box(Modifier.fillMaxWidth().height(height).clipToBounds()) {
        bars.forEach { e ->
            val starts = e.firstDay == day
            val ends = e.lastDay == day
            Row(
                Modifier
                    .offset(y = AllDayRow * (rows[e.id] ?: 0))
                    .padding(start = if (starts) 1.dp else 0.dp, end = if (ends) 2.dp else 0.dp)
                    .fillMaxWidth()
                    .height(AllDayRow - 3.dp)
                    .barCard(e, starts, ends)
                    .clickable { onOpen(e) }
                    .padding(start = 8.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (starts || day == leftmost) {
                        Text(e.title, style = MaterialTheme.typography.labelMedium.copy(textDecoration = if (e.done) TextDecoration.LineThrough else null), color = e.ink(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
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
    val density = LocalDensity.current
    // A task's capsule is one line tall, a little more with a large font.
    val capsule = with(density) { 16.sp.toDp() } + 6.dp
    val mine = remember(day, events) { events.filter { !it.allDay && !it.multiDay && it.firstDay == day } }
    // Tasks take as much of the day as their capsule covers, so a card just after one shares the column rather than hide under it.
    val placed = remember(mine, hour, capsule) {
        val capsuleMinutes = (capsule / hour * 60).toLong() + 1
        columns(
            mine.map { if (it.task) it.copy(end = it.start.plusMinutes(maxOf(capsuleMinutes, ChronoUnit.MINUTES.between(it.start, it.end)))) else it },
        )
    }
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
        // A wide column, as a week has on a computer, reads like a single day.
        val compact = compact && width < 90.dp
        val roomy = roomy || width >= 130.dp
        placed.forEach { (e, col, cols) ->
            val top = hour * (e.start.hour + e.start.minute / 60f)
            val minutes = ChronoUnit.MINUTES.between(e.start, e.end).coerceAtLeast(20)
            // As capsules, tasks are a moment, not a span: one line tall whatever the hours' height.
            val height = if (e.task) maxOf(22.dp, capsule) else hour * (minutes / 60f) - 2.dp
            val w = width / cols
            // Narrow boxes keep the title on one line rather than breaking words letter by letter;
            // wider ones wrap, hyphenating long words, and leave room for the time below.
            val narrow = w < 44.dp
            // The grid already says when; only the roomy single day repeats it, with the end, in a card wide enough for it.
            val showTime = roomy && height >= 36.dp && !e.task && w >= 90.dp
            val lines = if (narrow) 1 else ((height - 3.dp - (if (showTime) 16.dp else 0.dp)) / 16.dp).toInt().coerceIn(1, 3)
            val showPlace = showTime && e.place != null && height - 3.dp - 32.dp >= 16.dp * (lines + 1)
            Column(
                Modifier
                    .offset(x = w * col + 1.dp, y = top + 1.dp)
                    .width(w - 3.dp)
                    .height(height)
                    .eventCard(e, if (compact) 6.dp else 8.dp)
                    .clickable { onOpen(e) }
                    // A short one has no room above its only line.
                    .padding(start = (if (compact) 4.dp else 7.dp) + (if (e.task) 3.dp else 0.dp), end = 3.dp, top = if (height < 19.dp) 0.dp else 3.dp),
            ) {
                val style = (if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium)
                    .copy(fontWeight = FontWeight.SemiBold, lineHeight = 16.sp, hyphens = Hyphens.Auto, lineBreak = LineBreak.Paragraph, textDecoration = if (e.done) TextDecoration.LineThrough else null)
                Row(verticalAlignment = Alignment.Top) {
                    Text(
                        e.title, style = style, color = e.ink(), maxLines = lines,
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
