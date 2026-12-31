package com.alayshoo.nuo.desktop

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.CalendarStore
import com.alayshoo.nuo.server.LedgerSync
import com.alayshoo.nuo.ui.calendar.AddEventSheet
import com.alayshoo.nuo.ui.calendar.AgendaView
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.calendar.CalendarView
import com.alayshoo.nuo.ui.calendar.EventSheet
import com.alayshoo.nuo.ui.calendar.Follow
import com.alayshoo.nuo.ui.calendar.LocalCalendars
import com.alayshoo.nuo.ui.calendar.MonthView
import com.alayshoo.nuo.ui.calendar.TimeGridView
import com.alayshoo.nuo.ui.calendar.ViewMenu
import com.alayshoo.nuo.ui.calendar.local
import com.alayshoo.nuo.ui.calendar.monthName
import com.alayshoo.nuo.ui.finance.SyncBadge
import com.alayshoo.nuo.ui.finance.SyncProblem
import com.alayshoo.nuo.ui.links.LinkKeys
import com.alayshoo.nuo.ui.notes.NoteLinks
import com.alayshoo.nuo.ui.theme.Poppins
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId

private val Heading = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.ExtraBold, fontSize = 22.sp, lineHeight = 28.sp)

/** The height of the row over a page's content. */
internal val ToolRow = 64.dp
/** Of the buttons in it, and the search box. */
internal val ToolHeight = 38.dp
/** As far from the page's top as from its sides, with less under it. */
internal fun Modifier.toolRow(start: Dp = 16.dp, end: Dp = 16.dp) = fillMaxWidth().height(ToolRow).padding(start = start, top = 16.dp, end = end, bottom = ToolRow - ToolHeight - 16.dp)

/** The calendar: the phone's own views, under a row to move about and choose between them. */
@Composable
internal fun CalendarPage(
    calendars: CalendarStore,
    events: List<CalEvent>,
    links: LinkKeys,
    view: CalendarView,
    onView: (CalendarView) -> Unit,
    today: LocalDate,
    now: LocalTime,
    home: ZoneId,
    keys: Shortcuts,
    /** The day the views are on. */
    day: LocalDate,
    onDay: (LocalDate) -> Unit,
    goTo: GoTo?,
    /** Goes up each time a new event is asked for from the keyboard. */
    newEvents: Int,
    openEvent: CalEvent?,
    onOpened: () -> Unit,
    onOpenNote: (Long) -> Unit,
    onLink: (CalEvent) -> Unit,
) = CompositionLocalProvider(LocalCalendars provides calendars.calendars) {
    // Where a view opens; it reports back the day it's on, so switching keeps the place.
    var anchor by remember { mutableStateOf(day) }
    var openings by remember { mutableIntStateOf(0) }
    var jumps by remember { mutableIntStateOf(0) }
    var follow by remember { mutableStateOf<Follow?>(null) }
    var opened by remember { mutableStateOf<Long?>(null) }
    var draft by remember { mutableStateOf<LocalDateTime?>(null) }
    // The event or task the form is changing, when it isn't a new one.
    var editing by remember { mutableStateOf<CalEvent?>(null) }
    var explaining by remember { mutableStateOf(false) }
    var choosing by remember { mutableStateOf(false) }
    LaunchedEffect(calendars.syncProblem) { if (calendars.syncProblem == null) explaining = false }

    fun go(to: LocalDate) {
        // The grids slide there; the other views open there afresh.
        if (view.days > 0) follow = Follow(to, to) else { anchor = to; openings++ }
        onDay(to)
    }
    fun show(v: CalendarView, at: LocalDate = day) { if (v != view || at != day) { anchor = at; openings++; onDay(at); onView(v) } }
    fun turn(way: Int) = go(
        when {
            view.days > 0 -> day.plusDays((way * view.days).toLong())
            else -> YearMonth.from(day).plusMonths(way.toLong()).let { if (it == YearMonth.from(today)) today else it.atDay(1) }
        },
    )
    fun add() { editing = null; draft = if (day == today) today.atTime(now.hour, 0).plusHours(1) else day.atTime(9, 0) }

    // One from before this page opened has been gone to already.
    val asked = remember { goTo }
    LaunchedEffect(goTo) { goTo?.let { if (it !== asked) go(it.day) } }
    var added by remember { mutableIntStateOf(newEvents) }
    LaunchedEffect(newEvents) { if (newEvents != added) { added = newEvents; add() } }
    LaunchedEffect(openEvent) {
        val e = openEvent ?: return@LaunchedEffect
        // Opened for it, the page is there already.
        if (e.firstDay != day || e.firstDay != anchor) { anchor = e.firstDay; openings++; onDay(e.firstDay) }
        opened = e.id
        onOpened()
    }
    DisposableEffect(Unit) { onDispose { keys.filling = false } }
    val filling = draft != null
    SideEffect {
        keys.filling = filling
        keys.alone.clear()
        keys.alone[Key.T] = { jumps++ }
        keys.alone[Key.DirectionLeft] = { turn(-1) }
        keys.alone[Key.DirectionRight] = { turn(1) }
        keys.alone[Key.A] = { show(CalendarView.Agenda) }
        keys.alone[Key.D] = { show(CalendarView.Day) }
        keys.alone[Key.W] = { show(CalendarView.Week) }
        keys.alone[Key.M] = { show(CalendarView.Month) }
    }

    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    BoxWithConstraints(Modifier.fillMaxSize().testTag("calendar")) {
        // With room for the longest month while the badge says it's syncing: a chat beside the page can leave less.
        val narrow = maxWidth < 660.dp
        // The views leave a phone's bar over themselves, a little shorter than the row here.
        Box(Modifier.fillMaxSize().padding(top = 16.dp), contentAlignment = Alignment.TopCenter) {
            AnimatedContent(
                Triple(view, anchor, openings),
                transitionSpec = { fadeIn(motion.fastEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec()) },
                contentAlignment = Alignment.TopCenter,
                label = "view",
            ) { (v, at, _) ->
                when (v) {
                    CalendarView.Agenda -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        Box(Modifier.widthIn(max = 720.dp)) {
                            AgendaView(events, today, now, at, jumps, onDay, { opened = it.id }, calendars::toggle, onReanchor = { anchor = it; openings++ })
                        }
                    }
                    CalendarView.Month -> MonthView(events, today, at, jumps, onDay, onPick = { show(CalendarView.Day, it) }, onOpen = { opened = it.id }, foot = 8.dp)
                    else -> TimeGridView(v.days, events, today, now, at, jumps, onDay, { opened = it.id }, onCreate = { editing = null; draft = it }, follow = follow)
                }
            }
        }
        Row(Modifier.background(colors.surface).toolRow(start = if (narrow) 16.dp else 24.dp), verticalAlignment = Alignment.CenterVertically) {
            // The views are in a menu under the title, as on the phone.
            Box {
                Row(
                    Modifier.offset(x = (-8).dp).clip(CircleShape).clickable(onClickLabel = "Change view", role = Role.Button) { choosing = true }
                        .padding(start = 8.dp, end = 6.dp, top = 4.dp, bottom = 4.dp).testTag("views").semantics { stateDescription = view.label },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(if (narrow) monthName(day).take(3) + " ${day.year}" else monthName(day) + " ${day.year}", style = if (narrow) Heading.copy(fontSize = 18.sp) else Heading, color = colors.onSurface, maxLines = 1)
                    val turned by animateFloatAsState(if (choosing) 270f else 90f, motion.fastSpatialSpec(), label = "arrow")
                    Icon(painterResource(R.drawable.ic_chevron), null, tint = colors.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp).size(18.dp).graphicsLayer { rotationZ = turned })
                }
                // Keeps the calendar's own keys from turning it behind the menu.
                BackHandler(choosing) { choosing = false }
                ViewMenu(choosing, view, onView = { choosing = false; show(it) }, onDismiss = { choosing = false })
            }
            Turn(-1, 36.dp) { turn(-1) }
            Turn(1, 36.dp) { turn(1) }
            Pill("Today") { jumps++ }
            Spacer(Modifier.weight(1f))
            SyncBadge(calendars.sync, { if (calendars.sync == LedgerSync.Failed && calendars.syncProblem != null) explaining = true else calendars.reload() })
            Spacer(Modifier.width(12.dp))
            NewButton(if (narrow) null else "New event", "new-event", ::add)
        }

        val shown = events.firstOrNull { it.id == opened }
        EventSheet(
            shown, today, home, onToggle = calendars::toggle, onEdit = { e -> opened = null; editing = e; draft = e.start }, onDismiss = { opened = null },
            noteLinks = NoteLinks(links::notesOf, onOpen = { opened = null; onOpenNote(it) }, onUnlink = links::unlink, onLinkPage = onLink),
        )
        AddEventSheet(
            draft, today, home,
            onSave = { e, was ->
                calendars.save(e, was)
                val at = e.local(home)
                if (view.days > 0) follow = Follow(at.firstDay, at.lastDay)
                else if (view == CalendarView.Month && YearMonth.from(at.firstDay) != YearMonth.from(day)) go(at.firstDay)
                draft = null; editing = null
            },
            onDismiss = { draft = null; editing = null },
            editing = editing,
            fill = null,
            onDelete = { calendars.delete(it); draft = null; editing = null },
        )
        SyncProblem(calendars.unsaved != null, calendars.unsaved, calendars.asOf, onRetry = calendars::reload, onDismiss = calendars::clearUnsaved, title = "That change wasn't saved", retry = "Sync again")
        SyncProblem(explaining && calendars.syncProblem != null && calendars.unsaved == null, calendars.syncProblem, calendars.asOf, onRetry = calendars::reload, onDismiss = { explaining = false })
    }
}

/** A quiet button of the row over a page. */
@Composable
internal fun Pill(label: String, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Text(
        label, style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer, maxLines = 1,
        modifier = Modifier.padding(start = 6.dp).clip(CircleShape).background(colors.surfaceContainer).clickable(role = Role.Button, onClick = onClick).height(ToolHeight).wrapContentHeight().padding(horizontal = 14.dp),
    )
}

/** The page's main button, with a plus; only that where there's no room for the [label]. */
@Composable
internal fun NewButton(label: String?, tag: String, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.clip(CircleShape).background(colors.primary).clickable(role = Role.Button, onClick = onClick).height(ToolHeight).padding(start = if (label == null) 10.dp else 12.dp, end = if (label == null) 10.dp else 16.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_plus), null, tint = colors.onPrimary, modifier = Modifier.size(18.dp))
        if (label != null) Text(label, style = MaterialTheme.typography.labelLarge, color = colors.onPrimary, maxLines = 1, modifier = Modifier.padding(start = 6.dp))
    }
}
