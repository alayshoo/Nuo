package com.alayshoo.nuo.desktop

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.calendar.Cal
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.calendar.CalendarView
import com.alayshoo.nuo.ui.calendar.CalendarsScreen
import com.alayshoo.nuo.ui.calendar.PickedIcs
import com.alayshoo.nuo.ui.calendar.flag
import com.alayshoo.nuo.ui.calendar.joinHolidays
import com.alayshoo.nuo.ui.calendar.local
import com.alayshoo.nuo.ui.calendar.monthName
import com.alayshoo.nuo.ui.calendar.weekStart
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.links.LinkFrom
import com.alayshoo.nuo.ui.links.LinkKeys
import com.alayshoo.nuo.ui.links.LinkPageFor
import com.alayshoo.nuo.ui.notes.NoteShelf
import com.alayshoo.nuo.ui.notes.NotesView
import com.alayshoo.nuo.ui.notes.wallSpring
import com.alayshoo.nuo.ui.theme.NuoPalette
import com.alayshoo.nuo.ui.theme.Poppins
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import kotlinx.coroutines.delay

/** What fills the window beside the sidebar. */
internal enum class Place { Calendar, Notes, Docs, Calendars, Settings }

private val RowTitle = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 20.sp)
private val Label = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 12.sp, lineHeight = 16.sp)

/** The app itself: a sidebar that's always there, and the calendar or the notes beside it. */
@Composable
internal fun Shell(session: DeskSession, keys: Shortcuts, clock: Clock, start: Place = Place.Calendar, startView: CalendarView = CalendarView.Week, startChat: Boolean = false) {
    val calendars = session.calendar
    val store = session.notes
    var now by remember(clock) { mutableStateOf(LocalDateTime.now(clock)) }
    LaunchedEffect(clock) {
        while (true) {
            delay(60_000L - now.second * 1_000L)
            now = LocalDateTime.now(clock)
            // Left open all day, it goes on showing what's changed elsewhere.
            calendars.refreshIfStale(); store.refreshIfStale(); session.docs.refreshIfStale(); session.chats.refreshIfStale()
        }
    }
    val today = now.toLocalDate()
    LaunchedEffect(calendars, today) { calendars.open(today, clock.millis()) }
    LaunchedEffect(store) { store.open(); session.docs.open() }
    val long = remember(session) { com.alayshoo.nuo.ui.docs.DocsDesk(session.docs) }
    val longSearch = remember { FocusRequester() }
    val docFiles = remember { DeskFiles() }
    val docScope = rememberCoroutineScope()
    val docActs = remember(session) { DocActs(long, session.shared, keys, docFiles, docScope) { java.time.LocalDate.now(clock) } }
    LaunchedEffect(session) { session.shared.start() }
    // The same list as long as it says the same, so a sync that changes nothing leaves the views alone.
    val events by remember(calendars, clock) {
        derivedStateOf(structuralEqualityPolicy()) {
            val shown = calendars.calendars.filterNot { it.hidden }.map { it.id }.toSet()
            calendars.events.filter { it.calendar in shown }.map { it.local(clock.zone) }.joinHolidays(calendars.calendars)
        }
    }
    val links = remember(calendars, store) { LinkKeys(calendars, store) { events } }
    val notes = remember(store.notes, events) { store.notes.map(links::shown) }

    var place by remember { mutableStateOf(start) }
    var view by remember { mutableStateOf(startView) }
    var shelf by remember { mutableStateOf<NotesView>(NotesView.All) }
    var day by remember { mutableStateOf(today) }
    // A day picked in the sidebar: a new one each time, so the same day can be asked for again.
    var goTo by remember { mutableStateOf<GoTo?>(null) }
    var eventToOpen by remember { mutableStateOf<CalEvent?>(null) }
    var noteToOpen by remember { mutableStateOf<NoteAsk?>(null) }
    var newEvents by remember { mutableIntStateOf(0) }
    var searches by remember { mutableIntStateOf(0) }
    var linking by remember { mutableStateOf<LinkFrom?>(null) }

    // The chat stays beside whatever fills the window, or over it where there's no room for both.
    var chatting by remember { mutableStateOf(startChat) }
    var chatAsked by remember { mutableIntStateOf(0) }
    fun chat(open: Boolean) { chatting = open; if (open) chatAsked++ }

    // Closed, it gives the keyboard back at once, not when it's out of sight.
    val focus = LocalFocusManager.current
    LaunchedEffect(chatting) { if (!chatting && keys.typing) { focus.clearFocus(); keys.typing = false } }

    var chatOver by remember { mutableStateOf(false) }
    /** Out of the way of the page asked for, if it's over it. */
    fun uncover() { if (chatOver) chatting = false }

    fun go(p: Place, then: () -> Unit = {}) { if (keys.free()) keys.keep { uncover(); place = p; then() } else uncover() }
    docActs.uncover = ::uncover
    calendars.chooser = { picked -> picked(chooseIcs()) }
    SideEffect {
        keys.withControl.clear()
        keys.withControl[Key.One to false] = { go(Place.Calendar) }
        keys.withControl[Key.Two to false] = { go(Place.Notes) }
        keys.withControl[Key.Three to false] = { chat(!chatting) }
        keys.withControl[Key.Four to false] = { go(Place.Docs) }
        keys.withControl[Key.Comma to false] = { go(Place.Settings) }
        keys.withControl[Key.L to false] = { keys.leaving(session::lock) }
        keys.withControl[Key.R to false] = { calendars.reload(); store.reload(); session.docs.reload(); if (chatting) { session.chats.resync(); session.chats.refreshList() } }
        keys.withControl[Key.F to false] = { go(Place.Notes) { searches++ } }
        keys.withControl[Key.N to false] = { if (place == Place.Notes) { uncover(); noteToOpen = NoteAsk.New(list = false) } else go(Place.Calendar) { newEvents++ } }
        keys.withControl[Key.N to true] = { go(Place.Notes) { noteToOpen = NoteAsk.New(list = true) } }
        if (place != Place.Calendar) keys.alone.clear()
    }

    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    Box(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxSize().background(colors.surfaceDim)) {
            Column(Modifier.width(248.dp).fillMaxHeight().windowHandle().padding(start = 12.dp, end = 12.dp, top = 14.dp, bottom = 12.dp).testTag("sidebar")) {
                Row(Modifier.padding(start = 8.dp, bottom = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(painterResource(R.drawable.nuo_mark), null, tint = Color.Unspecified, modifier = Modifier.size(30.dp))
                    Spacer(Modifier.width(10.dp))
                    Text("Nuo", style = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.ExtraBold, fontSize = 20.sp), color = colors.onSurface, modifier = Modifier.weight(1f))
                    NuoIconButton(R.drawable.ic_lock, "Lock", { keys.leaving(session::lock) }, Modifier.size(36.dp), iconSize = 18.dp)
                }
                SideRow(R.drawable.ic_tab_nuo, "Chat", chatting) { chat(!chatting) }
                SideRow(R.drawable.ic_tab_calendar, "Calendar", place == Place.Calendar || place == Place.Calendars) { go(Place.Calendar) }
                SideRow(R.drawable.ic_tab_notes, "Notes", place == Place.Notes) { go(Place.Notes) }
                SideRow(R.drawable.ic_file, "Docs", place == Place.Docs) { go(Place.Docs) }
                AnimatedContent(
                    place.takeIf { it == Place.Notes || it == Place.Docs }, Modifier.weight(1f),
                    transitionSpec = { fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec()) using null },
                    label = "sidebar",
                ) { at ->
                    val sideScroll = rememberScrollState()
                    Column(Modifier.fillMaxSize().verticalScroll(sideScroll)) {
                    if (at == Place.Docs) DocsTree(docActs, longSearch, sideScroll)
                    else if (at == Place.Notes) {
                        SideLabel("Shelves")
                        SideRow(R.drawable.ic_notes, "All notes", shelf == NotesView.All, notes.count { it.shelf == NoteShelf.Notes }) { keys.keep { uncover(); shelf = NotesView.All } }
                        SideRow(R.drawable.ic_archive, "Archive", shelf == NotesView.Archive) { keys.keep { uncover(); shelf = NotesView.Archive } }
                        SideRow(R.drawable.ic_trash, "Bin", shelf == NotesView.Trash) { keys.keep { uncover(); shelf = NotesView.Trash } }
                    } else {
                        Spacer(Modifier.height(14.dp))
                        MiniMonth(day, today) { d -> go(Place.Calendar) { goTo = GoTo(d) } }
                        SideLabel("Calendars")
                        calendars.calendars.forEach { c -> key(c.id) { CalendarRow(c) { calendars.toggleHidden(c) } } }
                        calendars.notice?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.error, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) }
                        SideRow(R.drawable.ic_tune, "Manage calendars", place == Place.Calendars, quiet = true) { go(Place.Calendars) }
                    }
                } }
                val waiting = calendars.waiting + store.waiting + session.docs.waiting
                Said(waiting.takeIf { it > 0 }) { n ->
                    Text(
                        if (n == 1) "1 change to send" else "$n changes to send",
                        style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, modifier = Modifier.padding(start = 12.dp, bottom = 8.dp),
                    )
                }
                SideRow(R.drawable.ic_settings, "Settings", place == Place.Settings, quiet = true) { go(Place.Settings) }
            }
            Column(Modifier.weight(1f).fillMaxHeight()) {
            WindowBar()
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(end = 8.dp, bottom = 8.dp)) {
            val beside = maxWidth >= BesideFrom
            SideEffect { chatOver = !beside }
            val chatWidth = if (beside) ChatWidth else maxWidth
            val panel by animateDpAsState(if (chatting && beside) ChatWidth + PanelGap else 0.dp, wallSpring(), label = "chat")
            Box(Modifier.fillMaxSize().padding(end = panel.coerceAtLeast(0.dp)).clip(RoundedCornerShape(20.dp)).background(colors.surface)) {
                Arriving(place) { p -> when (p) {
                    Place.Calendar -> CalendarPage(
                        calendars, events, links, view, { view = it }, today, now.toLocalTime(), clock.zone, keys,
                        day = day, onDay = { day = it; calendars.near(it) }, goTo = goTo, newEvents = newEvents,
                        openEvent = eventToOpen, onOpened = { eventToOpen = null },
                        onOpenNote = { noteToOpen = NoteAsk.Open(it); shelf = NotesView.All; place = Place.Notes },
                        onLink = { linking = LinkFrom.FromEvent(it) },
                    )
                    Place.Notes -> NotesPage(
                        store, notes, links, shelf, now, events, keys, searches,
                        ask = noteToOpen, onAsked = { noteToOpen = null; shelf = NotesView.All },
                        onOpenEvent = { eventToOpen = it; place = Place.Calendar },
                        onLink = { linking = LinkFrom.FromNote(it) },
                        room = this@BoxWithConstraints.maxWidth - if (chatting && beside) ChatWidth + PanelGap else 0.dp,
                    )
                    Place.Docs -> DocsPage(docActs, keys, clock.zone, longSearch, docFiles)
                    Place.Calendars -> Centred { CalendarsScreen(calendars.calendars, calendars, clock.millis(), onBack = { place = Place.Calendar }) }
                    Place.Settings -> Centred { SettingsPage(session, calendars.waiting + store.waiting + session.docs.waiting) }
                } }
            }
            SlidIn(chatting, Modifier.align(Alignment.CenterEnd)) {
                ChatPanel(
                    session.chats, keys, asked = chatAsked, over = !beside, up = chatting, onClose = { chat(false) },
                    Modifier.width(chatWidth).fillMaxHeight().clip(RoundedCornerShape(20.dp)).background(colors.surface),
                )
            }
            }
            }
        }
        Card(linking, { linking = null; calendars.near(if (place == Place.Calendar) day else today) }) { from, close ->
            LinkPageFor(
                from = from, notes = notes, onNotes = { links.saveChanged(notes, it) }, newNoteId = store::newId, parcels = session.parcels,
                events = events, calendars = calendars.calendars, today = today, now = now, home = clock.zone,
                onSaveEvent = { calendars.save(it) },
                onOpenNote = { linking = null; noteToOpen = NoteAsk.Open(it); place = Place.Notes },
                onBack = close, active = linking != null, onMonth = { calendars.near(it.atDay(15)) },
            )
        }
        LaunchedEffect(keys.notice) { if (keys.notice != null) { delay(4_000); keys.notice = null } }
        Said(keys.notice, Modifier.align(Alignment.BottomCenter)) { said ->
            Text(
                said, style = MaterialTheme.typography.labelLarge, color = colors.inverseOnSurface,
                modifier = Modifier.padding(bottom = 28.dp).clip(CircleShape).background(colors.inverseSurface).padding(horizontal = 20.dp, vertical = 12.dp),
            )
        }
    }
}

/** [content], coming in from the right while it's [shown], as the page's edge makes room for it. */
@Composable
private fun SlidIn(shown: Boolean, modifier: Modifier, content: @Composable () -> Unit) {
    val gap = with(LocalDensity.current) { PanelGap.roundToPx() }
    AnimatedVisibility(
        shown, modifier,
        enter = slideInHorizontally(wallSpring(IntOffset.VisibilityThreshold)) { it + gap },
        exit = slideOutHorizontally(wallSpring(IntOffset.VisibilityThreshold)) { it + gap },
    ) { content() }
}

/** The page at [place], fading in as it comes. The one before is gone at once: what was being written there is kept as it goes, before anything here can ask for it. */
@Composable
private fun Arriving(place: Place, content: @Composable (Place) -> Unit) = key(place) {
    val spec = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val here = remember { Animatable(0f) }
    LaunchedEffect(Unit) { here.animateTo(1f, spec) }
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = here.value; translationY = (1f - here.value) * 10.dp.toPx() }) { content(place) }
}

/** [what] there is to say, for as long as it isn't null: it makes room for itself as it comes, and gives it back. */
@Composable
private fun <T : Any> Said(what: T?, modifier: Modifier = Modifier, content: @Composable (T) -> Unit) {
    val motion = MaterialTheme.motionScheme
    // Kept while it goes, so it doesn't empty as it does.
    var last by remember { mutableStateOf(what) }
    if (what != null) last = what
    AnimatedVisibility(
        what != null, modifier,
        enter = fadeIn(motion.defaultEffectsSpec()) + expandVertically(motion.defaultSpatialSpec(), clip = false),
        exit = fadeOut(motion.fastEffectsSpec()) + shrinkVertically(motion.defaultSpatialSpec(), clip = false),
    ) { last?.let { content(it) } }
}

/** The chat's width beside a page, the space between them, and how wide the two have to be to fit. */
private val ChatWidth = 380.dp
private val PanelGap = 8.dp
private val BesideFrom = 860.dp

/** A day asked for from the sidebar. */
internal class GoTo(val day: LocalDate)

/** A page made for a narrow screen, down the middle of a wide one. */
@Composable
private fun Centred(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) { Box(Modifier.widthIn(max = 640.dp).fillMaxSize()) { content() } }
}

/** A row of the sidebar, lit while it's where the user is. */
@Composable
internal fun SideRow(icon: Int, title: String, selected: Boolean, count: Int? = null, quiet: Boolean = false, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val lit by animateColorAsState(
        if (selected) colors.secondaryContainer else colors.onSurface.copy(alpha = if (hovered) 0.05f else 0f), MaterialTheme.motionScheme.fastEffectsSpec(), label = "lit",
    )
    Row(
        Modifier
            .padding(vertical = 1.dp)
            .fillMaxWidth()
            .height(40.dp)
            .clip(CircleShape)
            .background(lit)
            .hoverable(interaction)
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = 12.dp)
            .testTag("side-$title"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(icon), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Text(title, style = if (quiet) MaterialTheme.typography.bodyMedium else RowTitle, color = colors.onSurface, maxLines = 1, modifier = Modifier.weight(1f))
        if (count != null && count > 0) Text("$count", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
    }
}

@Composable
internal fun SideLabel(text: String) =
    Text(text, style = Label, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 12.dp, top = 18.dp, bottom = 6.dp))

/** A calendar, ticked while its events are shown. */
@Composable
private fun CalendarRow(c: Cal, onToggle: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val on = !c.hidden
    val tint = c.tint.color
    val fill by animateFloatAsState(if (on) 1f else 0f, MaterialTheme.motionScheme.fastEffectsSpec(), label = "ticked")
    Row(
        Modifier.fillMaxWidth().height(34.dp).clip(CircleShape).toggleable(on, role = Role.Checkbox) { onToggle() }.padding(horizontal = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val box = RoundedCornerShape(5.dp)
        Box(Modifier.size(17.dp).clip(box).background(tint.copy(alpha = tint.alpha * fill)).border(2.dp, tint, box), contentAlignment = Alignment.Center) {
            if (fill > 0f) Icon(painterResource(R.drawable.ic_check), null, tint = if (c.holidaysOf != null) c.tint.ink else colors.surface, modifier = Modifier.size(12.dp).graphicsLayer { alpha = fill; scaleX = 0.6f + 0.4f * fill; scaleY = scaleX })
        }
        Spacer(Modifier.width(13.dp))
        Text(c.name, style = MaterialTheme.typography.bodyMedium, color = if (on) colors.onSurface else colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        val country = c.holidaysOf
        // Windows has no flags in its emoji: they'd read as two letters.
        if (country != null && !onWindows) Text(flag(country), style = MaterialTheme.typography.bodySmall)
        else if (c.readOnly && country == null) Icon(painterResource(R.drawable.ic_link), "From a link", tint = colors.onSurfaceVariant, modifier = Modifier.size(14.dp))
    }
}

/** A small month to jump around with: the day the calendar is on is ringed, today is pink. */
@Composable
private fun MiniMonth(day: LocalDate, today: LocalDate, onPick: (LocalDate) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    // It follows the calendar, until it's turned by hand.
    var month by remember(YearMonth.from(day)) { mutableStateOf(YearMonth.from(day)) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp).testTag("mini-month")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${monthName(month.atDay(1))} ${month.year}", style = Label, color = colors.onSurface, modifier = Modifier.weight(1f).padding(start = 8.dp))
            Turn(-1) { month = month.minusMonths(1) }
            Turn(1) { month = month.plusMonths(1) }
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
            "MTWTFSS".forEach { Text("$it", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant, modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center) }
        }
        AnimatedContent(
            month,
            transitionSpec = {
                val way = if (targetState > initialState) 1 else -1
                fadeIn(motion.defaultEffectsSpec()) + slideInHorizontally(motion.defaultSpatialSpec()) { way * it / 8 } togetherWith
                    fadeOut(motion.fastEffectsSpec()) + slideOutHorizontally(motion.defaultSpatialSpec()) { -way * it / 8 } using null
            },
            label = "month",
        ) { month -> val first = month.atDay(1).weekStart(); Column { for (w in 0 until 6) Row(Modifier.fillMaxWidth()) {
            for (i in 0 until 7) {
                val d = first.plusDays(w * 7L + i)
                Box(
                    Modifier.weight(1f).aspectRatio(1f).padding(1.dp).clip(CircleShape)
                        .background(if (d == today) NuoPalette.Pink else Color.Transparent)
                        .then(if (d == day && d != today) Modifier.border(1.5.dp, colors.primary, CircleShape) else Modifier)
                        .clickable { onPick(d) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "${d.dayOfMonth}", style = MaterialTheme.typography.labelMedium,
                        color = if (d == today) NuoPalette.Ink else if (YearMonth.from(d) == month) colors.onSurface else colors.onSurfaceVariant.copy(alpha = 0.5f),
                    )
                }
            }
        } } }
    }
}

/** A small arrow back (-1) or on (1). */
@Composable
internal fun Turn(way: Int, size: androidx.compose.ui.unit.Dp = 28.dp, what: String = if (way < 0) "Back" else "On", onClick: () -> Unit) {
    NuoIconButton(R.drawable.ic_chevron, what, onClick, Modifier.size(size).then(if (way < 0) Modifier.mirrored() else Modifier), iconSize = size * 0.5f)
}

/** The .ics file the user picks; null if they didn't, or it can't be read. */
private fun chooseIcs(): PickedIcs? {
    val d = FileDialog(null as Frame?, "Choose a calendar file", FileDialog.LOAD).apply { file = "*.ics"; isVisible = true }
    val f = d.file?.let { File(d.directory, it) } ?: return null
    // The server takes up to 10 MB: a bigger file reads as one with no events.
    return runCatching { PickedIcs(f.name, if (f.length() > 10 * 1024 * 1024) "" else f.readText()) }.getOrNull()
}
