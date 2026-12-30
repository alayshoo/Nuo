package com.alayshoo.nuo.ui.calendar

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.notes.NoteLinks
import com.alayshoo.nuo.server.LedgerSync
import com.alayshoo.nuo.ui.components.NuoTopBar
import com.alayshoo.nuo.ui.finance.SyncBadge
import com.alayshoo.nuo.ui.finance.SyncProblem
import com.alayshoo.nuo.ui.theme.NuoPalette
import com.alayshoo.nuo.ui.theme.Poppins
import com.alayshoo.nuo.widget.CalendarRequest
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

internal val CalTitle = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 20.sp, lineHeight = 26.sp)

/** An event's card colour: its tint, solid. */
@Composable
internal fun EventTint.fill(): Color = color

/** Text on an event's card. */
@Composable
internal fun EventTint.onFill(): Color = ink

/** The quieter second line on a card: the same colour, softened. */
@Composable
internal fun EventTint.onFillQuiet(): Color = onFill().copy(alpha = 0.82f)

/**
 * A card for an event or task; a task that's done fades back. Events are
 * filled rounded boxes. Tasks are capsules, only outlined, so they read apart
 * from events at any size.
 */
@Composable
internal fun Modifier.eventCard(e: CalEvent, corner: androidx.compose.ui.unit.Dp): Modifier {
    val fade by animateFloatAsState(if (e.done) 0.45f else 1f, MaterialTheme.motionScheme.defaultEffectsSpec(), label = "done")
    return graphicsLayer { alpha = fade }.calCard(e, corner)
}

/** The card under an event or task, as [eventCard] describes. */
@Composable
internal fun Modifier.calCard(e: CalEvent, corner: androidx.compose.ui.unit.Dp): Modifier {
    val tint = e.tint.color
    return if (!e.task) eventBox(tint, corner)
    else CircleShape.let { clip(it).background(MaterialTheme.colorScheme.surface).border(1.5.dp, tint, it) }
}

/** Text on the card: dark on a filled one, the page's own ink on an outlined task. */
@Composable
internal fun CalEvent.ink(): Color = if (task) MaterialTheme.colorScheme.onSurface else tint.onFill()

/**
 * A task's tick: a ring while it's to do; done, the ring fills and a check
 * pops in on a bouncy spring, in [check]. With [onClick] it ticks (or unticks) right there.
 */
@Composable
internal fun TaskMark(done: Boolean, color: Color, size: androidx.compose.ui.unit.Dp, modifier: Modifier = Modifier, check: Color = Color.White, onClick: (() -> Unit)? = null) {
    val fill by animateFloatAsState(if (done) 1f else 0f, spring(dampingRatio = 0.5f, stiffness = 600f), label = "tick")
    Box(
        modifier
            .size(size)
            .then(
                if (onClick != null) Modifier
                    .clickable(remember { MutableInteractionSource() }, indication = null, role = Role.Checkbox, onClick = onClick)
                    .semantics { contentDescription = if (done) "Done" else "Mark as done" }
                else Modifier,
            )
            .border(1.6.dp, color, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (fill > 0.01f) Box(
            Modifier.fillMaxSize().graphicsLayer { scaleX = fill; scaleY = fill }.clip(CircleShape).background(color),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(R.drawable.ic_check), null, tint = check, modifier = Modifier.fillMaxSize().padding(size / 6))
        }
    }
}

/** A card for an event: filled with its colour, rounded. */
internal fun Modifier.eventBox(fill: Color, corner: androidx.compose.ui.unit.Dp) =
    clip(RoundedCornerShape(corner)).background(fill)

/**
 * The Calendar tab. The title follows the month in view, and a tap on it
 * changes the view, as the menu and holding the tab in the dock also do. How
 * the calendar stands against the server's is opposite it; the round button
 * adds an event.
 */
@Composable
fun CalendarTab(
    view: CalendarView,
    onView: (CalendarView) -> Unit,
    events: List<CalEvent>,
    /** The calendars events are in, to name them and choose one. */
    calendars: List<Cal>,
    /** Saves an event or task: a new one, or a changed one with what the form would have saved unchanged. */
    onSave: (CalEvent, CalEvent?) -> Unit,
    onDelete: (CalEvent) -> Unit,
    /** A task ticked or unticked. */
    onToggle: (CalEvent) -> Unit,
    onOpenMenu: () -> Unit,
    /** The day the views have moved to, so events around it can be fetched. */
    onFocus: (LocalDate) -> Unit = {},
    today: LocalDate,
    now: LocalTime,
    /** The phone's time zone: new events start in it. */
    home: java.time.ZoneId,
    modifier: Modifier = Modifier,
    /** How the events stand against the server's, shown as on the Finance tab. */
    sync: LedgerSync = LedgerSync.Synced,
    onSync: () -> Unit = {},
    /** Why the last sync failed, and when what is on screen came from the server (epoch ms). */
    syncProblem: String? = null,
    asOf: Long? = null,
    /** Why the last change wasn't saved, until it's been read. */
    unsaved: String? = null,
    onUnsavedRead: () -> Unit = {},
    /** What a tap on the Home Screen widget, or another app, asked for. */
    request: CalendarRequest? = null,
    onRequestShown: () -> Unit = {},
    /** The notes linked to events, both ways; none on a calendar without notes. */
    noteLinks: com.alayshoo.nuo.ui.notes.NoteLinks? = null,
    /** An event or task to open, asked for from a note. */
    openEvent: CalEvent? = null,
    onOpenEventShown: () -> Unit = {},
) = androidx.compose.runtime.CompositionLocalProvider(LocalCalendars provides calendars) {
    // Where a view opens; the views report back what they show, so switching keeps the place.
    var anchor by rememberSaveable { mutableLongStateOf(today.toEpochDay()) }
    var focus by rememberSaveable { mutableLongStateOf(today.toEpochDay()) }
    // Bumped by Today: the view in front glides back to today.
    var jumps by rememberSaveable { mutableIntStateOf(0) }
    var draft by rememberSaveable { mutableStateOf<LocalDateTime?>(null) }
    // The event or task the form is changing, when it isn't a new one.
    var editing by rememberSaveable { mutableStateOf<CalEvent?>(null) }
    // What another app filled a new one in with. Only read as the form opens, which then keeps it.
    var fill by remember { mutableStateOf<EventFill?>(null) }
    var opened by rememberSaveable { mutableStateOf<Long?>(null) }
    // A view picked from the menu opens on the day the last one was showing.
    var shownView by rememberSaveable { mutableStateOf(view) }
    if (shownView != view) { anchor = focus; shownView = view }
    val focused = LocalDate.ofEpochDay(focus)
    androidx.compose.runtime.LaunchedEffect(focus) { onFocus(focused) }
    val shown = events.firstOrNull { it.id == opened }
    // Goes up with each request, so a view already anchored on its day opens there afresh.
    var openings by rememberSaveable { mutableIntStateOf(0) }
    androidx.compose.runtime.LaunchedEffect(request, draft == null) {
        if (request == null) return@LaunchedEffect
        // Another app's event waits for a form already open, so neither is lost: it comes up once that one closes.
        if (request.event != null && draft != null) return@LaunchedEffect
        val day = request.day ?: today
        opened = null
        anchor = day.toEpochDay(); focus = anchor
        openings++
        // A form already open stays, with what was typed in it.
        if (request.add && draft == null) { editing = null; fill = request.event; draft = request.event?.start ?: today.atTime(now.hour, 0).plusHours(1) }
        onRequestShown()
    }
    // Back to the tab, or to the app after Android closed it, the views are where they were left; on another day than
    // that, they're on today instead, unless a form is open: they stay by its event, so it's there to be saved.
    var leftToday by rememberSaveable { mutableLongStateOf(today.toEpochDay()) }
    remember {
        if (leftToday != today.toEpochDay() && draft == null) { opened = null; anchor = today.toEpochDay(); focus = anchor; openings++ }
        true
    }
    // Only as the views move: left on yesterday's today past midnight, they're on the new one next time.
    androidx.compose.runtime.LaunchedEffect(focus) { leftToday = today.toEpochDay() }
    // An event asked for from a note: the views go to its day and it opens there.
    androidx.compose.runtime.LaunchedEffect(openEvent) {
        val e = openEvent ?: return@LaunchedEffect
        anchor = e.firstDay.toEpochDay(); focus = anchor
        openings++
        opened = e.id
        onOpenEventShown()
    }
    // The days of the event last saved, for the grids to slide to.
    var follow by remember { mutableStateOf<Follow?>(null) }
    // Why the sync failed, opened from the warning.
    var explaining by rememberSaveable { mutableStateOf(false) }
    // The menu of views, open under the title.
    var choosing by remember { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(syncProblem) { if (syncProblem == null) explaining = false }

    fun switchTo(v: CalendarView, at: LocalDate) {
        focus = at.toEpochDay()
        onView(v)
    }

    Box(modifier.fillMaxSize().testTag("calendar")) {
        val bar = @Composable {
            NuoTopBar(
                title = monthName(focused) + if (focused.year != today.year) " ${focused.year}" else "",
                onOpenMenu = onOpenMenu,
                onTitle = { choosing = true },
                titleAction = "Change view",
                titleOpen = choosing,
                titleMenu = { ViewMenu(choosing, view, onView = { choosing = false; onView(it) }, onDismiss = { choosing = false }) },
                actions = {
                    SyncBadge(sync, { if (sync == LedgerSync.Failed && syncProblem != null) explaining = true else onSync() })
                    Spacer(Modifier.width(4.dp))
                    TodayButton(today) { jumps++ }
                },
            )
        }
        val motion = MaterialTheme.motionScheme
        val onFocus: (LocalDate) -> Unit = { focus = it.toEpochDay() }
        val onOpen: (CalEvent) -> Unit = { opened = it.id }
        // The list scrolls under the bar's fade; the other views keep their own header over it.
        if (view != CalendarView.Agenda) bar()
        // Switching views cross-fades, the new one rising a touch into place.
        AnimatedContent(
            Triple(view, anchor, openings),
            transitionSpec = {
                (fadeIn(motion.defaultEffectsSpec()) + scaleIn(motion.defaultSpatialSpec(), initialScale = 0.97f)) togetherWith fadeOut(motion.fastEffectsSpec())
            },
            label = "view",
            // The view's name, as an enum in a Triple hashes differently each time the app starts: what a view saved wouldn't be found.
            contentKey = { (v, a, n) -> "${v.name} $a $n" },
        ) { (v, a, _) ->
            val at = LocalDate.ofEpochDay(a)
            when (v) {
                CalendarView.Agenda -> AgendaView(events, today, now, at, jumps, onFocus, onOpen, onToggle, onReanchor = { anchor = it.toEpochDay() })
                CalendarView.Month -> MonthView(events, today, at, jumps, onFocus, onPick = { switchTo(CalendarView.Day, it) })
                else -> TimeGridView(
                    v.days, events, today, now, at, jumps, onFocus, onOpen,
                    onCreate = { draft = it },
                    follow = follow,
                )
            }
        }
        if (view == CalendarView.Agenda) bar()

        AddButton(
            onClick = {
                draft = if (focused == today) today.atTime(now.hour, 0).plusHours(1) else focused.atTime(9, 0)
            },
            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 20.dp, bottom = 20.dp),
        )

        EventSheet(
            shown, today, home, onToggle = onToggle, onEdit = { e -> opened = null; editing = e; draft = e.start }, onDismiss = { opened = null },
            noteLinks = noteLinks?.let { links ->
                NoteLinks(links.linked, onOpen = { opened = null; links.onOpen(it) }, onUnlink = links.onUnlink, onLinkPage = links.onLinkPage)
            },
        )
        AddEventSheet(
            draft, today, home,
            onSave = { e, was ->
                onSave(e, was)
                val at = e.local(home)
                val day = at.firstDay
                when {
                    // The grids slide over to its day if it isn't on screen, keeping their hours and zoom.
                    view.days > 0 -> follow = Follow(day, at.lastDay)
                    // The agenda keeps its place in the list through a change.
                    view == CalendarView.Agenda && editing != null -> {}
                    // Already the month on screen.
                    view == CalendarView.Month && java.time.YearMonth.from(day) == java.time.YearMonth.from(focused) -> focus = day.toEpochDay()
                    // Opened afresh where it landed, even on the day it was last opened on.
                    else -> { focus = day.toEpochDay(); anchor = focus; openings++ }
                }
                draft = null; editing = null; fill = null
            },
            onDismiss = { draft = null; editing = null; fill = null },
            editing = editing,
            fill = fill,
            onDelete = { onDelete(it); draft = null; editing = null; fill = null },
        )
        // A change that came to nothing is said right away: what it did on screen has just been undone.
        SyncProblem(unsaved != null, unsaved, asOf, onRetry = onSync, onDismiss = onUnsavedRead, title = "That change wasn't saved", retry = "Sync again")
        SyncProblem(explaining && syncProblem != null && unsaved == null, syncProblem, asOf, onRetry = onSync, onDismiss = { explaining = false })
    }
}

/** An event's days, for the grids to bring into view: a new one each time, so the same days can be asked for again. */
internal class Follow(val first: LocalDate, val last: LocalDate)

/** Today's date in a small page outline: tap to come back to it. */
@Composable
private fun TodayButton(today: LocalDate, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .size(48.dp)
            .clickable(remember { MutableInteractionSource() }, indication = null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "Go to today" },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(26.dp).border(2.dp, colors.onSecondaryContainer, RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "${today.dayOfMonth}",
                style = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 12.sp, lineHeight = 12.sp),
                color = colors.onSecondaryContainer,
                modifier = Modifier.padding(top = 1.dp),
            )
        }
    }
}

/** Round, in the dock's colours: the selected tab's pill behind the selected icon colour. */
@Composable
private fun AddButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(56.dp)
            .shadow(6.dp, CircleShape, ambientColor = Color.Black.copy(alpha = 0.12f), spotColor = Color.Black.copy(alpha = 0.18f))
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.secondaryContainer)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "New event" },
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(R.drawable.ic_plus), null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(26.dp))
    }
}

/** The page behind a sheet: dimmed, and a tap on it closes the sheet. [fade] lightens it as the sheet is dragged away. */
@Composable
internal fun Scrim(visible: Boolean, onDismiss: () -> Unit, fade: () -> Float = { 1f }) {
    val motion = MaterialTheme.motionScheme
    AnimatedVisibility(visible, enter = fadeIn(motion.defaultEffectsSpec()), exit = fadeOut(motion.defaultEffectsSpec())) {
        // The status bar dims with the page.
        val shown by transition.animateFloat({ motion.defaultEffectsSpec() }, label = "scrimBand") { if (it == androidx.compose.animation.EnterExitState.Visible) 1f else 0f }
        com.alayshoo.nuo.ui.components.TintTopBand(Color.Black.copy(alpha = 0.32f * shown * fade()))
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = fade() }
                .background(Color.Black.copy(alpha = 0.32f))
                .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
        )
    }
}

/** Sheets rise on a soft spring and settle without bouncing past their place. */
private val SheetIn = spring<IntOffset>(dampingRatio = 0.86f, stiffness = 420f)
private val SheetOut = spring<IntOffset>(dampingRatio = 1f, stiffness = 650f)

/**
 * A sheet rising from the bottom of the page, over a scrim. It follows a
 * finger down, from its handle or anywhere its content isn't scrolling, and
 * goes if let go far enough down or with a flick; otherwise it springs back.
 * With [fraction] it's that share of the page tall, whatever's inside, and
 * its content scrolls. With [behind] another sheet sits on top of it: it
 * steps back, a little smaller.
 */
@Composable
internal fun BottomSheet(
    visible: Boolean,
    onDismiss: () -> Unit,
    tag: String,
    fraction: Float? = null,
    behind: Boolean = false,
    /** The sheet's colour, when it isn't the page's. */
    color: Color? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scope = rememberCoroutineScope()
    // How far the finger has pulled it down, in pixels.
    var drag by remember { mutableFloatStateOf(0f) }
    var height by remember { mutableIntStateOf(1) }
    LaunchedEffect(visible) { if (visible) drag = 0f }
    // The nested-scroll hook below outlives this call, so it reads the latest dismiss.
    val dismiss by rememberUpdatedState(onDismiss)
    // The spring back after a short pull; a new pull stops it rather than fight it.
    val springBack = remember { mutableStateOf<Job?>(null) }
    fun grab() { springBack.value?.cancel(); springBack.value = null }
    fun settle(velocity: Float) {
        grab()
        // Flicked back up, it stays whatever the pull.
        if (velocity > 1800f || (drag > height * 0.28f && velocity > -600f)) dismiss()
        else springBack.value = scope.launch { animate(drag, 0f, initialVelocity = velocity, animationSpec = spring(dampingRatio = 0.8f, stiffness = 500f)) { v, _ -> drag = v } }
    }
    val pull = remember {
        object : NestedScrollConnection {
            // Pushing back up takes the sheet up first, then scrolls.
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (available.y < 0f && drag > 0f) {
                    if (source == NestedScrollSource.UserInput) grab()
                    val take = maxOf(available.y, -drag)
                    drag += take
                    return Offset(0f, take)
                }
                return Offset.Zero
            }
            // Pulling down past the top of the content pulls the sheet.
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (available.y > 0f && source == NestedScrollSource.UserInput) {
                    grab()
                    drag += available.y
                    return Offset(0f, available.y)
                }
                return Offset.Zero
            }
            override suspend fun onPreFling(available: Velocity): Velocity {
                if (drag > 0f) { settle(available.y); return available }
                return Velocity.Zero
            }
        }
    }
    val back by animateFloatAsState(if (behind) 1f else 0f, spring(dampingRatio = 0.9f, stiffness = 380f), label = "behind")
    BackHandler(enabled = visible && !behind, onBack = onDismiss)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val tall = fraction?.let { maxHeight * it }
        Scrim(visible, onDismiss) { 1f - (drag / height).coerceIn(0f, 1f) }
        AnimatedVisibility(
            visible,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(SheetIn) { it },
            exit = slideOutVertically(SheetOut) { it },
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .then(if (tall != null) Modifier.height(tall) else Modifier.heightIn(max = maxHeight * 0.92f))
                    .onSizeChanged { height = it.height.coerceAtLeast(1) }
                    .graphicsLayer {
                        translationY = drag
                        // Stepping back: a touch smaller, nudged up, its top still showing above the sheet in front.
                        val k = 1f - 0.06f * back
                        scaleX = k; scaleY = k
                        transformOrigin = TransformOrigin(0.5f, 0f)
                        translationY -= 18.dp.toPx() * back
                    }
                    .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
                    .background(color ?: MaterialTheme.colorScheme.surface)
                    // Dimmed while another sheet is in front.
                    .drawWithContent { drawContent(); if (back > 0.01f) drawRect(Color.Black.copy(alpha = 0.16f * back)) }
                    .clickable(remember { MutableInteractionSource() }, indication = null) {}
                    .nestedScroll(pull)
                    .draggable(
                        rememberDraggableState { d -> drag = (drag + d).coerceAtLeast(0f) },
                        Orientation.Vertical,
                        onDragStarted = { grab() },
                        onDragStopped = { v -> settle(v) },
                    )
                    .testTag(tag),
            ) {
                Box(Modifier.fillMaxWidth().height(22.dp).semantics { contentDescription = "Drag down to close" }, contentAlignment = Alignment.Center) {
                    Box(
                        Modifier
                            .size(36.dp, 4.dp)
                            .clip(CircleShape)
                            .background(if (color != null) Color.Black.copy(alpha = 0.22f) else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)),
                    )
                }
                content()
            }
        }
    }
}

/**
 * An event or task, opened: what, when, where and which calendar, on the
 * card's own colour, so it reads as the card grown into a sheet. Both are
 * changed or deleted through the pencil; a task is also ticked here, since
 * the small views can't tick it in place.
 */
@Composable
private fun EventSheet(
    event: CalEvent?, today: LocalDate, home: java.time.ZoneId, onToggle: (CalEvent) -> Unit, onEdit: (CalEvent) -> Unit, onDismiss: () -> Unit,
    noteLinks: NoteLinks? = null,
) {
    // Kept through the closing slide, so the sheet doesn't empty as it leaves.
    var last by remember { mutableStateOf(event) }
    if (event != null) last = event
    val ink = (last?.tint ?: EventTint.Pink).onFill()
    val quiet = ink.copy(alpha = 0.7f)
    // The soft buttons on the card: a veil of white over its colour.
    val veil = Color.White.copy(alpha = 0.5f)
    BottomSheet(event != null, onDismiss, "event", color = last?.tint?.fill()) {
        val e = last ?: return@BottomSheet
        // Scrolls when long notes or a phone on its side leave too little room.
        Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, top = 18.dp, bottom = 20.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                if (e.task) {
                    TaskMark(e.done, ink, 24.dp, Modifier.padding(top = 3.dp), onClick = { onToggle(e) })
                    Spacer(Modifier.width(14.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        e.title, style = CalTitle.copy(fontSize = 22.sp, lineHeight = 28.sp, textDecoration = if (e.done) androidx.compose.ui.text.style.TextDecoration.LineThrough else null),
                        color = if (e.done) quiet else ink,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(whenLong(e, today), style = MaterialTheme.typography.bodyMedium, color = quiet)
                }
                // Link, in a soft round button beside the title: notes now, files later. A link's events can still be linked to.
                if (noteLinks != null && !e.holiday) Box(
                    Modifier
                        .padding(start = 8.dp)
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(veil)
                        .clickable(role = Role.Button) { noteLinks.onLinkPage(e) }
                        .semantics { contentDescription = "Link" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(painterResource(R.drawable.ic_link), null, tint = ink, modifier = Modifier.size(20.dp))
                }
                // Then edit; a link's events are only read, so they have none.
                if (!LocalCalendars.current.of(e.calendar).readOnly) Box(
                    Modifier
                        .padding(start = 8.dp)
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(veil)
                        .clickable(role = Role.Button) { onEdit(e) }
                        .semantics { contentDescription = "Edit" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(painterResource(R.drawable.ic_edit), null, tint = ink, modifier = Modifier.size(20.dp))
                }
            }
            Spacer(Modifier.height(18.dp))
            if (!e.holiday) e.place?.let { DetailRow(R.drawable.ic_place, it, ink, quiet) }
            e.zone?.let { z ->
                // The times above are the phone's; here they are as the event's own zone reads them.
                val s = e.inOwnZone(e.start, home)
                val there = if (e.allDay || z.rules == home.rules) "" else
                    (if (s.toLocalDate() != e.start.toLocalDate()) "${weekdayShort(s.toLocalDate())} " else "") +
                        "${hm(s.toLocalTime())} – ${hm(e.inOwnZone(e.end, home).toLocalTime())}  ·  "
                DetailRow(R.drawable.ic_globe, "$there${city(z)} time  ·  ${gmt(z, s)}", ink, quiet)
            }
            if (e.repeat != Repeat.Never) DetailRow(R.drawable.ic_repeat, repeatLabel(e.repeat, e.rule), ink, quiet)
            e.reminders.forEach { DetailRow(R.drawable.ic_bell, reminderLabel(it), ink, quiet) }
            DetailRow(R.drawable.ic_cal_month, LocalCalendars.current.of(e.calendar).let { if (e.holiday) "Public holiday in ${e.place ?: countryName(it.holidaysOf.orEmpty())}" else if (it.readOnly) "${it.name}  ·  from a link, read only" else it.name }, ink, quiet)
            e.notes?.let { DetailRow(R.drawable.ic_notes, it, ink, quiet) }
            if (noteLinks != null && !e.holiday) LinkedNotes(e, noteLinks, ink, quiet, veil)
            if (e.task) {
                Spacer(Modifier.height(20.dp))
                CardPill(if (e.done) "Not done yet" else "Mark as done", Modifier.fillMaxWidth(), fill = ink, text = Color.White) { onToggle(e) }
            } else Spacer(Modifier.height(6.dp))
        }
    }
}

/** A button on a card-coloured sheet. */
@Composable
private fun CardPill(label: String, modifier: Modifier, fill: Color, text: Color, onClick: () -> Unit) {
    Box(
        modifier.height(48.dp).clip(CircleShape).background(fill).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = text)
    }
}

/** "Tuesday, 15 December · 10:00 – 11:00", or the run of days for longer ones. */
private fun whenLong(e: CalEvent, today: LocalDate): String {
    fun d(x: LocalDate) = x.dayOfWeek.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH) +
        ", ${x.dayOfMonth} ${monthName(x)}" + if (x.year != today.year) " ${x.year}" else ""
    return when {
        e.task -> "${d(e.firstDay)}  ·  " + if (e.allDay) "Any time" else "Due ${hm(e.start.toLocalTime())}"
        e.allDay && e.multiDay -> "${dayLabel(e.firstDay, today)} – ${dayLabel(e.lastDay, today)}"
        e.allDay -> "${d(e.firstDay)}  ·  All day"
        e.multiDay -> "${dayLabel(e.firstDay, today)}, ${hm(e.start.toLocalTime())} – ${dayLabel(e.lastDay, today)}, ${hm(e.end.toLocalTime())}"
        else -> "${d(e.firstDay)}  ·  ${hm(e.start.toLocalTime())} – ${hm(e.end.toLocalTime())}"
    }
}

@Composable
private fun DetailRow(icon: Int, text: String, ink: Color, quiet: Color) {
    Row(Modifier.padding(vertical = 6.dp), verticalAlignment = Alignment.Top) {
        Icon(painterResource(icon), null, tint = quiet, modifier = Modifier.padding(top = 3.dp).size(18.dp))
        Spacer(Modifier.width(14.dp))
        Text(text, style = MaterialTheme.typography.bodyLarge, color = ink)
    }
}

/** A sheet's button: the main one in ink, the other on the container colour. */
@Composable
internal fun SheetPill(label: String, primary: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier
            .height(48.dp)
            .clip(CircleShape)
            .background(if (primary && enabled) colors.primary else colors.surfaceContainer)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label, style = MaterialTheme.typography.labelLarge,
            color = when {
                !enabled -> colors.onSurfaceVariant
                primary -> colors.onPrimary
                else -> colors.onSecondaryContainer
            },
        )
    }
}

/** What an event or task is linked to, each a tap away; the chain button by its title links more. */
@Composable
private fun LinkedNotes(e: CalEvent, links: NoteLinks, ink: Color, quiet: Color, veil: Color) {
    val linked = links.linked(e.id)
    if (linked.isEmpty()) return
    Text("Linked", style = MaterialTheme.typography.labelLarge, color = quiet, modifier = Modifier.padding(top = 18.dp, bottom = 8.dp))
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        linked.forEach { n ->
            NoteRow(n, ink, quiet, veil, onClick = { links.onOpen(n.id) }) {
                Box(
                    Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button) { links.onUnlink(n.id, e.id) }
                        .semantics { contentDescription = "Unlink ${n.title.ifBlank { "note" }}" },
                    contentAlignment = Alignment.Center,
                ) { Icon(painterResource(R.drawable.ic_close), null, tint = quiet, modifier = Modifier.size(16.dp)) }
            }
        }
    }
}

/** A note in a row: a square of its colour, its title or first line, and a taste of the rest. */
@Composable
private fun NoteRow(n: com.alayshoo.nuo.ui.notes.Note, ink: Color, quiet: Color, veil: Color, onClick: () -> Unit, end: @Composable () -> Unit) {
    val first = n.title.ifBlank { n.body.lineSequence().firstOrNull { it.isNotBlank() } ?: n.items.firstOrNull()?.text ?: "Empty note" }
    val rest = if (n.title.isBlank()) null else if (n.isList) "${n.items.count { !it.done }} to do" else n.body.lineSequence().firstOrNull { it.isNotBlank() }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(veil).clickable(role = Role.Button, onClick = onClick)
            .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp).testTag("note-link-${n.id}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(32.dp).clip(RoundedCornerShape(9.dp))
                .background(n.tint?.card(Color.White, false) ?: Color.White),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(if (n.isList) R.drawable.ic_checklist else R.drawable.ic_notes), null, tint = Color(0xFF141414).copy(alpha = 0.7f), modifier = Modifier.size(16.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f).padding(vertical = 2.dp)) {
            Text(first, style = MaterialTheme.typography.bodyLarge, color = ink, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            rest?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = quiet, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) }
        }
        end()
    }
}
