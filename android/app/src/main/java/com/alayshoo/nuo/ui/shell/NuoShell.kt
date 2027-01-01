package com.alayshoo.nuo.ui.shell

import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import com.alayshoo.nuo.finance.Period
import com.alayshoo.nuo.ui.finance.ExpandMs
import com.alayshoo.nuo.ui.finance.LocalSharedTransition
import com.alayshoo.nuo.ui.finance.LocalViewAnimation
import com.alayshoo.nuo.ui.finance.WidgetDetail
import com.alayshoo.nuo.ui.finance.NetWorthWidget
import com.alayshoo.nuo.ui.finance.expandKey
import com.alayshoo.nuo.ui.finance.expands
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.offset
import androidx.compose.ui.layout.layout
import kotlin.math.roundToInt
import com.alayshoo.nuo.ui.chat.ChatScreen
import com.alayshoo.nuo.finance.Ledger
import com.alayshoo.nuo.server.FinanceState
import com.alayshoo.nuo.server.LocalSession
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.finance.FinanceStatus
import com.alayshoo.nuo.ui.settings.SettingsScreen
import com.alayshoo.nuo.ui.finance.FinanceScreen
import com.alayshoo.nuo.ui.finance.WidgetStore
import com.alayshoo.nuo.ui.finance.Widget
import com.alayshoo.nuo.ui.finance.DefaultWidgets
import com.alayshoo.nuo.ui.finance.has
import com.alayshoo.nuo.ui.finance.FinancePageScreen
import androidx.compose.ui.platform.LocalContext
import com.alayshoo.nuo.ui.theme.NuoPalette
import com.alayshoo.nuo.health.HealthConnectSource
import com.alayshoo.nuo.health.HealthModel
import com.alayshoo.nuo.health.HealthSource
import com.alayshoo.nuo.ui.health.DefaultHealthWidgets
import com.alayshoo.nuo.ui.health.HealthDrawer
import com.alayshoo.nuo.ui.calendar.CalendarTab
import com.alayshoo.nuo.ui.calendar.CalendarView
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.calendar.joinHolidays
import com.alayshoo.nuo.ui.calendar.local
import com.alayshoo.nuo.ui.health.summary
import com.alayshoo.nuo.ui.health.HealthTab
import com.alayshoo.nuo.ui.health.HealthWidget
import com.alayshoo.nuo.ui.health.HealthWidgetStore
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlinx.coroutines.launch

/** The brainstorm's sheet has 28 dp bottom corners: M3's extra-large shape. */
private val SheetCorner = 28.dp

// Material motion tokens for fade-through.
private const val FadeOutMs = 90
private const val FadeInMs = 210

/** Finance pages: a longer enter, and a short wait for the closing menu. */
private const val PageSlideMs = 450
private const val PageFadeMs = 260

/** Material's standard curve: an unhurried start and a long, soft landing, with no overshoot. */
private val PageEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)
private const val PageFadeOutMs = 120
private val EmphasizedDecelerate = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
private val EmphasizedAccelerate = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)

/**
 * What the Finance tab shows: its home, a page from the menu, or one widget opened up.
 * Each opening is numbered, so a page or widget starts fresh while the home keeps its place.
 */
private sealed interface FinanceView {
    val key: String
    data object Home : FinanceView { override val key = "home" }
    data class Page(val page: FinancePage, val n: Int) : FinanceView { override val key = "page-${page.name}-$n" }
    data class Detail(val id: String, val n: Int) : FinanceView { override val key = "widget-$id-$n" }
}

/** Space between the menu and the app beside it. */
private val MenuGap = 10.dp

/**
 * The whole app: a content sheet with rounded bottom corners above the dock.
 * Opening the menu dims the dock's surface (to pure black in dark mode, so
 * OLED screens switch those pixels off) while the sheet slides right and
 * insets, and the menu comes in from the left edge beside it at the same
 * height. The dock stays where it is. Nuo opens the chat mock-up; the rest
 * are placeholders.
 */
@Composable
fun NuoShell(
    session: Session,
    modifier: Modifier = Modifier,
    initial: Destination = Destination.Nuo,
    initialMenuOpen: Boolean = false,
    /** The dashboard before the user arranges their own. */
    defaultWidgets: List<Widget> = DefaultWidgets,
    /** Where health data comes from: Health Connect, unless the screenshots bring their own. */
    healthSource: HealthSource? = null,
    defaultHealthWidgets: List<HealthWidget> = DefaultHealthWidgets,
    /** Where health data is backed up: the session's server, unless the screenshots bring their own. */
    healthBackup: com.alayshoo.nuo.health.HealthBackupServer? = null,
    /** Back up after each full read; the screenshots turn it off to show what's still to send. */
    autoBackup: Boolean = true,
    /** What the calendar takes as now; the screenshots fix it. */
    clock: java.time.Clock = java.time.Clock.systemDefaultZone(),
    /** The microphone for dictation: the phone's own, unless the screenshots bring their own. */
    voiceInput: com.alayshoo.nuo.ui.chat.VoiceInput? = null,
    /** What a tap on the Home Screen widget, or another app, asked for, until it's shown. */
    request: com.alayshoo.nuo.widget.CalendarRequest? = null,
    onRequestShown: () -> Unit = {},
    /** The conversation a tapped notification came from, until it's open. */
    openConversation: Long? = null,
    onConversationShown: () -> Unit = {},
    /** What a tap on the notes widget asked for (see NoteRequest), until it's open. */
    openNote: Long? = null,
    onNoteShown: () -> Unit = {},
    /** The Dictate shortcut was used: the main chat opens, listening. */
    dictate: Boolean = false,
    onDictateShown: () -> Unit = {},
    /** Reporting an issue: told which screen is up, and offered in Settings. */
    reports: com.alayshoo.nuo.report.IssueReports? = null,
    updates: com.alayshoo.nuo.update.Updates? = null,
    /** Whether screenshots are allowed, offered in Settings. */
    screenshots: com.alayshoo.nuo.Screenshots? = null,
    /** What's being written, where more than the shell is up: an issue report is. */
    unfinished: com.alayshoo.nuo.ui.components.Unfinished = remember { com.alayshoo.nuo.ui.components.Unfinished() },
) {
    if (updates != null) HoldUpdates(updates, session, unfinished)
    CompositionLocalProvider(LocalSession provides session, com.alayshoo.nuo.ui.components.LocalUnfinished provides unfinished) { Shell(session, modifier, initial, initialMenuOpen, defaultWidgets, healthSource, defaultHealthWidgets, healthBackup, autoBackup, clock, voiceInput, request, onRequestShown, openConversation, onConversationShown, openNote, onNoteShown, dictate, onDictateShown, reports, updates, screenshots) }
}

@Composable
private fun Shell(
    session: Session,
    modifier: Modifier,
    initial: Destination,
    initialMenuOpen: Boolean,
    defaultWidgets: List<Widget>,
    healthSource: HealthSource?,
    defaultHealthWidgets: List<HealthWidget>,
    healthBackup: com.alayshoo.nuo.health.HealthBackupServer?,
    autoBackup: Boolean,
    clock: java.time.Clock,
    voiceInput: com.alayshoo.nuo.ui.chat.VoiceInput?,
    request: com.alayshoo.nuo.widget.CalendarRequest?,
    onRequestShown: () -> Unit,
    openConversation: Long?,
    onConversationShown: () -> Unit,
    openNote: Long?,
    onNoteShown: () -> Unit,
    dictate: Boolean,
    onDictateShown: () -> Unit,
    reports: com.alayshoo.nuo.report.IssueReports?,
    updates: com.alayshoo.nuo.update.Updates?,
    screenshots: com.alayshoo.nuo.Screenshots?,
) {
    var current by rememberSaveable { mutableStateOf(initial) }
    // Whether dictation is set up shows at the microphone, so the settings are read once on the way in.
    androidx.compose.runtime.LaunchedEffect(Unit) { if (session.settings == null) session.loadSettings() }
    // The clock ticks on the minute, so the now line moves and today turns over at midnight.
    var calendarNow by remember(clock) { mutableStateOf(java.time.LocalDateTime.now(clock)) }
    androidx.compose.runtime.LaunchedEffect(clock) {
        while (true) {
            kotlinx.coroutines.delay(60_000L - calendarNow.second * 1_000L - calendarNow.nano / 1_000_000)
            calendarNow = java.time.LocalDateTime.now(clock)
        }
    }
    // The wait stands still while the phone sleeps: read again on coming back, so the widget's today isn't yesterday.
    androidx.lifecycle.compose.LifecycleResumeEffect(clock) {
        calendarNow = java.time.LocalDateTime.now(clock)
        onPauseOrDispose { }
    }
    val today = calendarNow.toLocalDate()
    var calendarView by rememberSaveable { mutableStateOf(CalendarView.Agenda) }
    // The day the calendar's views are on.
    var calendarDay by remember { mutableStateOf(today) }
    // Notes: kept on the phone and synced with the server, as the calendar is.
    val notesStore = session.notes
    val notes = notesStore.notes
    var notesView by remember { mutableStateOf<com.alayshoo.nuo.ui.notes.NotesView>(com.alayshoo.nuo.ui.notes.NotesView.All) }
    val docs = session.docs
    // The docs in the Notes tab, in place of the wall.
    var inDocs by rememberSaveable { mutableStateOf(false) }
    // Crossing between a note and the calendar: what the other side is asked to open.
    var noteToOpen by remember { mutableStateOf<Long?>(null) }
    var eventToOpen by remember { mutableStateOf<com.alayshoo.nuo.ui.calendar.CalEvent?>(null) }
    // The link page, over whichever tab asked for it.
    var linking by remember { mutableStateOf<com.alayshoo.nuo.ui.links.LinkFrom?>(null) }
    // The calendars and events, from the server (or memory, for a demo); opened on today.
    val calendars = session.calendar
    val calendarList = calendars.calendars
    // What the views show of it. The same list as long as it says the same, so a sync that changes nothing leaves them alone.
    val shownEvents by remember(calendars, clock) {
        androidx.compose.runtime.derivedStateOf(androidx.compose.runtime.structuralEqualityPolicy()) {
            val shown = calendarList.filterNot { it.hidden }.map { it.id }.toSet()
            calendars.events.filter { it.calendar in shown }.map { it.local(clock.zone) }.joinHolidays(calendarList)
        }
    }
    val links = remember(calendars, notesStore) { com.alayshoo.nuo.ui.links.LinkKeys(calendars, notesStore) { shownEvents } }
    val notesShown = remember(notes, shownEvents) { notes.map(links::shown) }
    // Locking, the shell is still here while it fades out: it mustn't open anything, or answer the widget, for the next one.
    val ready = session.phase == com.alayshoo.nuo.server.Phase.Ready
    val asked = request.takeIf { ready }
    androidx.compose.runtime.LaunchedEffect(calendars, today, ready) { if (ready) calendars.open(today, clock.millis()) }
    androidx.compose.runtime.LaunchedEffect(notesStore, ready) { if (ready) notesStore.open() }
    androidx.compose.runtime.LaunchedEffect(docs, ready) { if (ready) docs.open() }
    // One asked for from the calendar or the widget is on the wall.
    androidx.compose.runtime.LaunchedEffect(noteToOpen) { if (noteToOpen != null) inDocs = false }
    // Whether the Home Screen widget leaves titles out; null where there's no widget to set.
    var widgetHides by remember { mutableStateOf(session.shared?.hideTitles) }
    var calendarsOpen by rememberSaveable { mutableStateOf(false) }
    // The file picker for an .ics import: what it hands back is read here and given to whoever asked.
    val pickContext = LocalContext.current
    var onPicked by remember { mutableStateOf<((com.alayshoo.nuo.ui.calendar.PickedIcs?) -> Unit)?>(null) }
    val icsPicker = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        onPicked?.invoke(uri?.let { readIcs(pickContext, it) }); onPicked = null
    }
    calendars.chooser = { done ->
        onPicked = done
        icsPicker.launch(arrayOf("text/calendar", "text/x-vcalendar", "application/ics", "application/octet-stream"))
    }
    // Let go of an .ics file from another app once its page has slid away.
    androidx.compose.runtime.LaunchedEffect(calendarsOpen) { if (!calendarsOpen) { kotlinx.coroutines.delay(PageSlideMs + 50L); calendars.openedIcs = null } }
    // The ledger once the server has sent it; until then the Finance tab says where things are.
    val ledger: Ledger? = (session.finance as? FinanceState.Loaded)?.ledger
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    var memoriesOpen by rememberSaveable { mutableStateOf(false) }
    var skillsOpen by rememberSaveable { mutableStateOf(false) }
    // A proposal under review beside the chat, which slides left to make room: the menu's mirror.
    var reviewing by rememberSaveable { mutableStateOf<Long?>(null) }
    // Whether the review is meant to be open: only setReview changes it, so a drag or back gesture in progress keeps it.
    var reviewShown by rememberSaveable { mutableStateOf(false) }
    // Restored midway through closing: it is closed.
    if (!reviewShown && reviewing != null) reviewing = null
    val review = remember { Animatable(if (reviewShown) 1f else 0f) }
    val context = LocalContext.current
    val widgetStore = remember { WidgetStore(context, defaultWidgets) }
    var arranged by remember { mutableStateOf(widgetStore.load()) }
    // Widgets whose account, category or goal is gone from the ledger stay saved but aren't shown.
    val widgets = remember(arranged, ledger) { ledger?.let { l -> arranged.filter { l.has(it.kind) } } ?: arranged }
    var editingWidgets by rememberSaveable { mutableStateOf(false) }
    // Health: read from Health Connect into a store on the phone while the app is open, and backed up to the server as it's read.
    val healthScope = rememberCoroutineScope()
    val backupServer = healthBackup ?: session.healthBackup
    val healthKept = remember { if (healthSource == null) session.healthStore() else com.alayshoo.nuo.health.MemoryHealthStore() }
    // The stand-ins keep their own calendar, so the screenshots look the same whatever day they're taken.
    val healthToday: () -> java.time.LocalDate = remember { healthSource?.today?.let { d -> { d } } ?: java.time.LocalDate::now }
    val healthSync = remember { com.alayshoo.nuo.health.HealthSync(backupServer, healthKept, healthScope, healthToday) }
    val health = remember {
        HealthModel(
            healthSource ?: HealthConnectSource(context), healthKept, healthScope,
            today = healthToday,
            backup = if (autoBackup) healthSync else null,
            server = backupServer,
            // The stand-ins answer at once: no need to spread their calls out.
            pace = if (healthSource == null) com.alayshoo.nuo.health.Pace() else null,
        )
    }
    var syncOpen by rememberSaveable { mutableStateOf(false) }
    val healthData = (health.state as? com.alayshoo.nuo.health.HealthState.Loaded)?.data
    val healthStore = remember { HealthWidgetStore(context, defaultHealthWidgets) }
    var healthArranged by remember { mutableStateOf(healthStore.load()) }
    var editingHealth by rememberSaveable { mutableStateOf(false) }
    val askHealth = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.health.connect.client.PermissionController.createRequestPermissionResultContract(),
    ) { health.refresh() }
    fun allowHealth() {
        // The first check fills in what to ask for; until then there's nothing to ask.
        if (health.wanted.isNotEmpty()) runCatching { askHealth.launch(health.wanted) } else health.refresh()
    }
    fun open(intent: android.content.Intent) = runCatching { context.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
    // On the Health tab, and each time the app comes back to the front, read what changed if it's been a while,
    // or carry on with what's left to read. Health Connect only answers apps on screen: stop asking once Nuo isn't.
    androidx.compose.runtime.LaunchedEffect(current) { if (current == Destination.Health) health.refresh(java.time.Duration.ofMinutes(1)) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, e ->
            when (e) {
                androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> session.chats.visible = false
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> {
                    session.chats.visible = current == Destination.Nuo
                    health.refresh(java.time.Duration.ofMinutes(5))
                    // A check may have written in the main chat meanwhile.
                    if (session.chats.mainId != null) session.chats.refreshList()
                }
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> { health.pause(); healthSync.pause() }
                else -> {}
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    var financePage by rememberSaveable { mutableStateOf<FinancePage?>(null) }
    var openWidget by rememberSaveable { mutableStateOf<String?>(null) }
    var financePeriod by rememberSaveable { mutableStateOf(Period.Year) }
    val saved = rememberSaveableStateHolder()
    // Counts openings of pages and widgets, so each starts from the top rather than where it was left.
    var openCount by rememberSaveable { mutableIntStateOf(0) }
    var menuOpen by rememberSaveable { mutableStateOf(initialMenuOpen) }
    val menu = remember { Animatable(if (menuOpen) 1f else 0f) }
    // Nuo's own side, on the right: the menu's mirror.
    var sideOpen by rememberSaveable { mutableStateOf(false) }
    // Open after a rotation if it was open before.
    val side = remember { Animatable(if (sideOpen) 1f else 0f) }
    val scope = rememberCoroutineScope()
    val openSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    // Closing lands softly, without the spring's bounce, on the same curve as the pages,
    // so a page opened from the menu arrives as the menu leaves, in one move.
    val closeSpec = remember { tween<Float>(PageSlideMs, easing = PageEasing) }
    val focus = LocalFocusManager.current
    fun setMenu(open: Boolean, velocity: Float = 0f) {
        // Closing also ends any search, so the keyboard goes with the menu.
        if (!open) focus.clearFocus()
        // Opening the chats shows them as they are now; a rename or delete notice is for the time it was open.
        if (open && !menuOpen && current != Destination.Finance && current != Destination.Health && current != Destination.Calendar && current != Destination.Notes) { session.chats.refreshList(); session.chats.clearNotice(); session.chats.refreshMemories(); session.chats.refreshSkills(); session.chats.refreshChecks() }
        menuOpen = open
        scope.launch { menu.animateTo(if (open) 1f else 0f, if (open) openSpec else closeSpec, velocity) }
    }

    // Closes the pages that cover the whole sheet, whichever tab they were opened from.
    fun uncover() { settingsOpen = false; memoriesOpen = false; skillsOpen = false; syncOpen = false; calendarsOpen = false; linking = null }

    // From the widget or another app: whatever covers the sheet makes way for the calendar, which takes it from there.
    androidx.compose.runtime.LaunchedEffect(asked) {
        if (asked == null) return@LaunchedEffect
        settingsOpen = false; memoriesOpen = false; skillsOpen = false; syncOpen = false; calendarsOpen = false
        if (menuOpen) setMenu(false)
        current = Destination.Calendar
        // An .ics file: read, then the calendars page opens on importing it. Turned meanwhile, it's still asked for, and read again.
        asked.file?.let { uri ->
            calendars.openedIcs = com.alayshoo.nuo.ui.calendar.IcsImport.opened(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { readIcs(pickContext, uri) })
            calendarsOpen = true
            onRequestShown()
        }
    }

    // From the notes widget: the Notes tab, on the note tapped or a new one.
    val tappedNote = openNote.takeIf { ready }
    androidx.compose.runtime.LaunchedEffect(tappedNote) {
        if (tappedNote == null) return@LaunchedEffect
        settingsOpen = false; memoriesOpen = false; skillsOpen = false; syncOpen = false; calendarsOpen = false
        if (menuOpen) setMenu(false)
        linking = null
        notesView = com.alayshoo.nuo.ui.notes.NotesView.All
        inDocs = false
        current = Destination.Notes
        noteToOpen = when (tappedNote) {
            com.alayshoo.nuo.widget.NoteRequest.Tab -> null
            com.alayshoo.nuo.widget.NoteRequest.New -> com.alayshoo.nuo.ui.notes.NewNoteRequest
            else -> notesStore.shownId(tappedNote)
        }
        onNoteShown()
    }

    fun setReview(id: Long?, velocity: Float = 0f) {
        if (id != null) focus.clearFocus()
        if (id != null) reviewing = id
        reviewShown = id != null
        scope.launch {
            review.animateTo(if (id != null) 1f else 0f, if (id != null) openSpec else closeSpec, velocity)
            // Closed: forget it only once it has slid away, so it leaves with its content.
            if (!reviewShown && review.value == 0f) reviewing = null
        }
    }
    val reviewOpen = reviewing != null && reviewShown
    // The proposal as it stands now; gone from the chat on screen (another opened), the review closes.
    val reviewed = reviewing?.let { id -> session.chats.exchanges.firstNotNullOfOrNull { e -> e.proposals.firstOrNull { it.id == id } } }
    androidx.compose.runtime.LaunchedEffect(reviewed == null, current) {
        val id = reviewing ?: return@LaunchedEffect
        // It closes under the person's hands, so say why.
        if (reviewed == null && reviewOpen && session.chats.wasCorrected(id)) {
            android.widget.Toast.makeText(context, com.alayshoo.nuo.server.Chats.Corrected, android.widget.Toast.LENGTH_LONG).show()
        }
        if (reviewed == null || current != Destination.Nuo) setReview(null)
    }
    PredictiveBackHandler(enabled = reviewOpen) { progress ->
        try {
            progress.collect { event -> review.snapTo(1f - event.progress * 0.25f) }
            setReview(null)
        } catch (e: CancellationException) {
            setReview(reviewing)
            throw e
        }
    }

    // Back from any other tab returns to the chat before leaving the app.
    BackHandler(enabled = current != Destination.Nuo && !menuOpen && !reviewOpen && !sideOpen) { current = Destination.Nuo }

    // The task open in Nuo's side, if one is; back returns to the list.
    var taskShown by rememberSaveable { mutableStateOf<Long?>(null) }
    BackHandler(enabled = sideOpen && taskShown != null) { taskShown = null }
    fun setSide(open: Boolean, velocity: Float = 0f) {
        if (open && !sideOpen) { session.chats.refreshChecks(); session.chats.refreshTasks(); focus.clearFocus() }
        sideOpen = open
        scope.launch { side.animateTo(if (open) 1f else 0f, if (open) openSpec else closeSpec, velocity) }
    }
    androidx.compose.runtime.LaunchedEffect(current) {
        session.chats.visible = current == Destination.Nuo
        // Taken elsewhere by a widget, say: the picture isn't there on coming back.
        if (current != Destination.Nuo) session.chats.closeView()
        // Back on the chat: what a check wrote meanwhile shows, and is read.
        if (current == Destination.Nuo && session.chats.mainId != null) session.chats.refreshList()
    }
    // Nuo's side belongs to the chat: leaving it, however, closes it.
    androidx.compose.runtime.LaunchedEffect(current) { if (current != Destination.Nuo && sideOpen) setSide(false) }
    // From a tapped notification: once unlocked, Nuo's chat, open on the conversation it came from.
    val tapped = openConversation.takeIf { ready }
    androidx.compose.runtime.LaunchedEffect(tapped) {
        if (tapped == null) return@LaunchedEffect
        settingsOpen = false; memoriesOpen = false; skillsOpen = false; syncOpen = false; calendarsOpen = false
        if (menuOpen) setMenu(false)
        if (sideOpen) setSide(false)
        current = Destination.Nuo
        session.chats.closeView()
        session.chats.open(tapped)
        onConversationShown()
    }

    // From the Dictate shortcut: once unlocked, the main chat with nothing over it, listening.
    var dictating by remember { mutableStateOf(false) }
    val dictateNow = dictate && ready
    androidx.compose.runtime.LaunchedEffect(dictateNow) {
        if (!dictateNow) return@LaunchedEffect
        settingsOpen = false; memoriesOpen = false; skillsOpen = false; syncOpen = false; calendarsOpen = false; linking = null
        if (menuOpen) setMenu(false)
        if (sideOpen) setSide(false)
        if (reviewing != null) setReview(null)
        focus.clearFocus()
        current = Destination.Nuo
        session.chats.openMain()
        // Open already, but its last fetch failed: tried again.
        if (session.chats.sync == com.alayshoo.nuo.server.LedgerSync.Failed) session.chats.resync()
        dictating = true
        onDictateShown()
    }
    PredictiveBackHandler(enabled = sideOpen && taskShown == null) { progress ->
        try {
            progress.collect { event -> side.snapTo(1f - event.progress * 0.25f) }
            setSide(false)
        } catch (e: CancellationException) {
            setSide(true)
            throw e
        }
    }

    // Predictive back: the menu leans towards closed as the gesture runs.
    PredictiveBackHandler(enabled = menuOpen) { progress ->
        try {
            progress.collect { event -> menu.snapTo(1f - event.progress * 0.25f) }
            setMenu(false)
        } catch (e: CancellationException) {
            setMenu(true)
            throw e
        }
    }

    // The dock surface dims as the menu opens: to pure black in dark mode, to a warm sand in light.
    val base = MaterialTheme.colorScheme.surfaceDim
    val dimmed = if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) Color.Black else NuoPalette.DockDimmed
    val progress = { maxOf(menu.value, review.value, side.value).coerceIn(0f, 1f) }

    // Whether each is on screen at all. Composing reads only these, not how far along they are, which changes every frame.
    val menuSeen by remember { androidx.compose.runtime.derivedStateOf { menu.value > 0f } }
    val reviewSeen by remember { androidx.compose.runtime.derivedStateOf { review.value > 0f } }
    val sideSeen by remember { androidx.compose.runtime.derivedStateOf { side.value > 0f } }

    // The calendar's views over the dock, from holding its tab; picked from another tab, they open the calendar.
    val viewStrip = remember { com.alayshoo.nuo.ui.calendar.ViewStripState() }
    val stripHaptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    fun pickView(v: CalendarView) {
        uncover()
        calendarView = v
        current = Destination.Calendar; editingWidgets = false; editingHealth = false
        if (menuOpen) setMenu(false)
        if (sideOpen) setSide(false)
    }

    AboveDock(
        modifier
            .fillMaxSize()
            .drawBehind { drawRect(lerp(base, dimmed, progress())) },
        page = {
        // The area above the dock: the sheet, and the menu beside it when open.
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val density = LocalDensity.current
            val menuWidth = min(maxWidth * 0.8f, 340.dp)
            val travelPx = with(density) { (menuWidth + MenuGap).toPx() }
            // The review is wider than the menu: it holds a whole batch of changes. A strip of the chat stays in view.
            val reviewWidth = min(maxWidth - 52.dp, 520.dp)
            val reviewPx = with(density) { (reviewWidth + MenuGap).toPx() }
            // Open, the sheet insets from the top until it clears the status bar.
            val statusBar = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
            val openScale = 1f - (statusBar + MenuGap) / maxHeight
            val cornerPx = with(density) { SheetCorner.toPx() }
            val statusBarPx = with(density) { statusBar.toPx() }
            val topBand = remember { com.alayshoo.nuo.ui.components.TopBand() }

            val drag = rememberDraggableState { delta ->
                scope.launch { menu.snapTo((menu.value + delta / travelPx).coerceIn(0f, 1f)) }
            }
            val dragModifier = Modifier.draggable(
                state = drag,
                orientation = Orientation.Horizontal,
                enabled = menuOpen,
                onDragStopped = { velocity ->
                    val v = velocity / travelPx
                    setMenu(if (abs(v) > 1.5f) v > 0 else menu.value > 0.5f, v)
                },
            )

            val sideDrag = rememberDraggableState { delta ->
                scope.launch { side.snapTo((side.value - delta / travelPx).coerceIn(0f, 1f)) }
            }
            val sideDragModifier = Modifier.draggable(
                state = sideDrag,
                orientation = Orientation.Horizontal,
                enabled = sideOpen,
                onDragStopped = { velocity ->
                    val v = -velocity / travelPx
                    setSide(if (abs(v) > 1.5f) v > 0 else side.value > 0.5f, v)
                },
            )

            val reviewDrag = rememberDraggableState { delta ->
                scope.launch { review.snapTo((review.value - delta / reviewPx).coerceIn(0f, 1f)) }
            }
            val reviewDragModifier = Modifier.draggable(
                state = reviewDrag,
                orientation = Orientation.Horizontal,
                enabled = reviewOpen,
                onDragStopped = { velocity ->
                    val v = -velocity / reviewPx
                    val open = if (abs(v) > 1.5f) v > 0 else review.value > 0.5f
                    setReview(if (open) reviewing else null, v)
                },
            )

            // The sheet slides right (menu) or left (review) and shrinks towards its bottom edge, which stays on the dock.
            UnderBanner(
                updates, topBand,
                // Beside the menu, Nuo's side or a review, the banner is part of the sheet: a tap brings that back.
                cover = when {
                    menuOpen -> dragModifier.pointerInput("menu") { detectTapGestures { setMenu(false) } }
                    sideOpen -> sideDragModifier.pointerInput("side") { detectTapGestures { setSide(false) } }
                    reviewOpen -> reviewDragModifier.pointerInput("review") { detectTapGestures { setReview(null) } }
                    else -> null
                },
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val r = review.value
                        val sv = side.value
                        val f = maxOf(menu.value, r, sv)
                        val scale = 1f - (1f - openScale) * f
                        scaleX = scale
                        scaleY = scale
                        transformOrigin = if (r > 0f || sv > 0f) TransformOrigin(1f, 1f) else TransformOrigin(0f, 1f)
                        translationX = menu.value * travelPx - r * reviewPx - sv * travelPx
                        // Radii are in unscaled pixels; divide so they land at their nominal size.
                        val top = cornerPx * progress() / scale
                        val bottom = cornerPx / scale
                        shape = RoundedCornerShape(
                            topStart = CornerSize(top), topEnd = CornerSize(top),
                            bottomEnd = CornerSize(bottom), bottomStart = CornerSize(bottom),
                        )
                        clip = true
                    }
                    .background(MaterialTheme.colorScheme.surface)
                    // The band under the status bar takes on what covers the top of the page: a scrim, an open note.
                    .drawWithContent {
                        drawContent()
                        val inset = statusBarPx * (1f - progress())
                        if (inset > 0f) topBand.colors.forEach { drawRect(it, size = androidx.compose.ui.geometry.Size(size.width, inset)) }
                    }
                    // The status-bar inset fades out as the menu opens: inset, the sheet sits
                    // below the status bar already, so keeping it would leave an empty band on top.
                    .layout { measurable, constraints ->
                        val inset = (statusBarPx * (1f - progress())).roundToInt()
                        val placeable = measurable.measure(constraints.offset(vertical = -inset))
                        layout(placeable.width, placeable.height + inset) { placeable.place(0, inset) }
                    },
            ) {
                androidx.compose.runtime.CompositionLocalProvider(com.alayshoo.nuo.ui.components.LocalTopBand provides topBand) {
                DestinationContent(
                    current,
                    chat = {
                        // Names for the model under each answer; fetched once a run.
                        androidx.compose.runtime.LaunchedEffect(Unit) { if (session.models !is com.alayshoo.nuo.server.ModelsState.Loaded) session.loadModels() }
                        val models = (session.models as? com.alayshoo.nuo.server.ModelsState.Loaded)?.models.orEmpty()
                        // Whether the server has checks: asked until it answers, then once a minute
                        // the list, so a check that writes while the app is open shows up, and what
                        // waits for the server goes once it is back.
                        androidx.compose.runtime.LaunchedEffect(Unit) {
                            while (true) {
                                if (session.chats.checksSupported == null) session.chats.refreshChecks()
                                else if (session.chats.checksSupported == true && session.chats.mainId != null || session.chats.queue.isNotEmpty()) {
                                    session.chats.refreshList()
                                    // The checks too while they're shown: one that ran has moved on or gone.
                                    if (sideOpen) { session.chats.refreshChecks(); session.chats.refreshTasks() }
                                }
                                kotlinx.coroutines.delay(if (session.chats.checksSupported == null) 15_000 else 60_000)
                            }
                        }
                        ChatScreen(
                            session.chats, onOpenMenu = { setMenu(true) }, onOpenSettings = { settingsOpen = true },
                            onReview = { setReview(it.id) },
                            modelName = { id -> models.firstOrNull { it.id == id }?.name ?: com.alayshoo.nuo.ui.chat.shortModelName(id) },
                            // Known once the settings are in: a server from before dictation, or one without a model, says so at the mic.
                            dictation = session.settings?.let { it.transcriptionSupported && it.transcriptionModel != null },
                            voiceInput = voiceInput,
                            dictate = dictating, onDictated = { dictating = false },
                            // Shown once the server turns out to have checks.
                            onChecks = if (session.chats.checksSupported == true) ({ setSide(true) }) else null,
                            onTask = { id -> if (session.chats.checksSupported == true) { taskShown = id; setSide(true) } },
                        )
                    },
                    calendar = {
                        CalendarTab(
                            view = calendarView,
                            onView = { calendarView = it },
                            events = shownEvents,
                            calendars = calendarList,
                            // A new one joins the list; an edited one takes the old one's place.
                            onSave = { e, opened -> calendars.save(e, opened) },
                            onDelete = calendars::delete,
                            onToggle = calendars::toggle,
                            onFocus = { calendarDay = it; calendars.near(it) },
                            onOpenMenu = { setMenu(true) },
                            today = today,
                            now = calendarNow.toLocalTime(),
                            home = clock.zone,
                            sync = calendars.sync,
                            onSync = calendars::reload,
                            syncProblem = calendars.syncProblem,
                            asOf = calendars.asOf,
                            unsaved = calendars.unsaved,
                            onUnsavedRead = calendars::clearUnsaved,
                            request = asked?.takeIf { it.file == null },
                            onRequestShown = onRequestShown,
                            noteLinks = com.alayshoo.nuo.ui.notes.NoteLinks(
                                linked = links::notesOf,
                                onOpen = { id -> noteToOpen = id; notesView = com.alayshoo.nuo.ui.notes.NotesView.All; current = Destination.Notes },
                                onUnlink = links::unlink,
                                onLinkPage = { linking = com.alayshoo.nuo.ui.links.LinkFrom.FromEvent(it) },
                            ),
                            openEvent = eventToOpen,
                            onOpenEventShown = { eventToOpen = null },
                        )
                    },
                    notes = {
                        if (inDocs) com.alayshoo.nuo.ui.docs.DocsTab(docs, onOpenMenu = { setMenu(true) })
                        else com.alayshoo.nuo.ui.notes.NotesTab(
                            notes = notesShown,
                            view = notesView,
                            onView = { notesView = it },
                            onSave = { n, base -> links.save(n, base) },
                            onDelete = { n -> notesStore.delete(n.id) },
                            onEmptyBin = notesStore::emptyBin,
                            onOpenMenu = { setMenu(true) },
                            now = calendarNow,
                            events = shownEvents,
                            onLink = { linking = com.alayshoo.nuo.ui.links.LinkFrom.FromNote(it) },
                            onOpenEvent = { eventToOpen = it; current = Destination.Calendar },
                            openRequest = noteToOpen,
                            onOpenRequestShown = { noteToOpen = null },
                            newId = notesStore::newId,
                            sync = notesStore.sync,
                            onSync = notesStore::reload,
                            syncProblem = notesStore.syncProblem,
                            asOf = notesStore.asOf,
                            unsaved = notesStore.unsaved,
                            onUnsavedRead = notesStore::clearUnsaved,
                        )
                    },
                    health = {
                        HealthTab(
                            state = health.state,
                            widgets = healthArranged,
                            onWidgets = { healthArranged = it; healthStore.save(it) },
                            editing = editingHealth,
                            onEditing = { editingHealth = it },
                            onOpenMenu = { setMenu(true) },
                            onAllow = ::allowHealth,
                            onGetHealthConnect = {
                                open(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("market://details?id=com.google.android.apps.healthdata&url=healthconnect%3A%2F%2Fonboarding")).setPackage("com.android.vending"))
                            },
                            onRetry = { health.refresh() },
                        )
                    },
                ) {
                    // The Finance pages and opened widgets replace its home in the sheet; back returns to it.
                    val view: FinanceView = when {
                        financePage != null -> FinanceView.Page(financePage!!, openCount)
                        openWidget != null && (widgets + NetWorthWidget).any { it.id == openWidget } -> FinanceView.Detail(openWidget!!, openCount)
                        else -> FinanceView.Home
                    }
                    SharedTransitionLayout {
                        AnimatedContent(
                            targetState = view,
                            transitionSpec = {
                                if (initialState is FinanceView.Detail || targetState is FinanceView.Detail) {
                                    // A widget opening or closing: the card itself carries the motion, and
                                    // the home behind it fades out as it grows, back in as it shrinks.
                                    fadeIn(tween(ExpandMs / 2)) togetherWith fadeOut(tween(ExpandMs / 3))
                                } else {
                                    // Material's shared axis on x: going into a page slides in from the right,
                                    // back slides out to it. Opened from the menu, it starts at once and runs as long
                                    // as the menu takes to close, so both move as one gesture rather than two steps.
                                    val dir = if (targetState is FinanceView.Page) 1 else -1
                                    (fadeIn(tween(PageFadeMs, easing = LinearEasing)) +
                                        slideInHorizontally(tween(PageSlideMs, easing = PageEasing)) { dir * it / 12 })
                                        .togetherWith(
                                            fadeOut(tween(PageFadeOutMs, easing = EmphasizedAccelerate)) +
                                                slideOutHorizontally(tween(PageSlideMs, easing = PageEasing)) { -dir * it / 12 },
                                        )
                                }
                            },
                            label = "finance",
                        ) { v ->
                            // The home keeps its state, so it is scrolled where it was on the way back and a
                            // closing widget lands in its own card; pages and widgets open fresh each time.
                            saved.SaveableStateProvider(v.key) {
                                CompositionLocalProvider(LocalSharedTransition provides this@SharedTransitionLayout, LocalViewAnimation provides this) {
                                    when {
                                        ledger == null || ledger.products.isEmpty() && v !is FinanceView.Page -> FinanceStatus(
                                            session.finance,
                                            onOpenMenu = { setMenu(true) },
                                            onRetry = session::refresh,
                                        )
                                        v == FinanceView.Home -> FinanceScreen(
                                            ledger = ledger,
                                            onOpenMenu = { setMenu(true) },
                                            widgets = widgets,
                                            onWidgets = { shown -> arranged = shown + arranged.filter { it !in widgets && shown.none { s -> s.id == it.id } }; widgetStore.save(arranged) },
                                            editing = editingWidgets,
                                            onEditing = { editingWidgets = it },
                                            period = financePeriod,
                                            onPeriod = { financePeriod = it },
                                            onOpen = { openCount++; openWidget = it.id },
                                            sync = session.sync,
                                            onSync = session::refresh,
                                            syncProblem = session.syncProblem,
                                            ledgerAsOf = session.ledgerAsOf,
                                        )
                                        v is FinanceView.Page -> FinancePageScreen(v.page, ledger, onBack = { financePage = null })
                                        v is FinanceView.Detail -> (widgets + NetWorthWidget).firstOrNull { it.id == v.id }?.let { w ->
                                          WidgetDetail(
                                            widget = w,
                                            ledger = ledger,
                                            initialPeriod = financePeriod,
                                            onBack = { openWidget = null },
                                            onChange = { changed -> arranged = arranged.map { if (it.id == changed.id) changed else it }.also(widgetStore::save) },
                                            modifier = Modifier
                                                .expands(expandKey(w), RoundedCornerShape(SheetCorner))
                                                .background(MaterialTheme.colorScheme.surface),
                                          )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                }
                // Which screen an issue report is about: its general name, never what is on it.
                androidx.compose.runtime.SideEffect {
                    reports?.screen = when {
                        settingsOpen -> "Settings"
                        memoriesOpen -> "Memories"
                        skillsOpen -> "Skills"
                        syncOpen -> "Health backup"
                        calendarsOpen -> "Calendars"
                        linking != null -> "Links"
                        reviewShown -> "Proposal review"
                        current == Destination.Nuo -> "Chat"
                        else -> current.name
                    }
                }
                // Settings cover the whole sheet, from the chat menu.
                androidx.compose.animation.AnimatedVisibility(
                    settingsOpen,
                    enter = fadeIn(tween(PageFadeMs)) + slideInHorizontally(tween(PageSlideMs, easing = PageEasing)) { it / 12 },
                    exit = fadeOut(tween(PageFadeOutMs)) + slideOutHorizontally(tween(PageSlideMs, easing = PageEasing)) { it / 12 },
                ) {
                    SettingsScreen(session, onBack = { settingsOpen = false }, reports = reports, updates = updates, screenshots = screenshots)
                }
                // The health backup covers the sheet too, from the Health menu.
                androidx.compose.animation.AnimatedVisibility(
                    syncOpen,
                    enter = fadeIn(tween(PageFadeMs)) + slideInHorizontally(tween(PageSlideMs, easing = PageEasing)) { it / 12 },
                    exit = fadeOut(tween(PageFadeOutMs)) + slideOutHorizontally(tween(PageSlideMs, easing = PageEasing)) { it / 12 },
                ) {
                    com.alayshoo.nuo.ui.health.HealthSyncScreen(healthSync, healthData, onBack = { syncOpen = false })
                }
                // Memories cover the sheet too, from the chat menu.
                androidx.compose.animation.AnimatedVisibility(
                    memoriesOpen,
                    enter = fadeIn(tween(PageFadeMs)) + slideInHorizontally(tween(PageSlideMs, easing = PageEasing)) { it / 12 },
                    exit = fadeOut(tween(PageFadeOutMs)) + slideOutHorizontally(tween(PageSlideMs, easing = PageEasing)) { it / 12 },
                ) {
                    com.alayshoo.nuo.ui.chat.MemoriesScreen(session.chats, onBack = { memoriesOpen = false })
                }
                // And the user's skills.
                androidx.compose.animation.AnimatedVisibility(
                    skillsOpen,
                    enter = fadeIn(tween(PageFadeMs)) + slideInHorizontally(tween(PageSlideMs, easing = PageEasing)) { it / 12 },
                    exit = fadeOut(tween(PageFadeOutMs)) + slideOutHorizontally(tween(PageSlideMs, easing = PageEasing)) { it / 12 },
                ) {
                    com.alayshoo.nuo.ui.chat.SkillsScreen(session.chats, onBack = { skillsOpen = false })
                }
                // The link page, from a note's or an event's chain button.
                androidx.compose.animation.AnimatedVisibility(
                    linking != null,
                    enter = fadeIn(tween(PageFadeMs)) + slideInHorizontally(tween(PageSlideMs, easing = PageEasing)) { it / 12 },
                    exit = fadeOut(tween(PageFadeOutMs)) + slideOutHorizontally(tween(PageSlideMs, easing = PageEasing)) { it / 12 },
                ) {
                    var last by remember { mutableStateOf(linking) }
                    if (linking != null) last = linking
                    last?.let { from ->
                        com.alayshoo.nuo.ui.links.LinkPageFor(
                            from = from,
                            notes = notesShown,
                            onNotes = { links.saveChanged(notesShown, it) },
                            newNoteId = notesStore::newId,
                            parcels = session.parcels,
                            events = shownEvents,
                            calendars = calendarList,
                            today = today,
                            now = calendarNow,
                            home = clock.zone,
                            onSaveEvent = { e ->
                                // Notes linked to its stand-in id follow it to the one the server gives it.
                                calendars.save(e)
                            },
                            onOpenNote = { id -> linking = null; noteToOpen = id; notesView = com.alayshoo.nuo.ui.notes.NotesView.All; current = Destination.Notes },
                            // The wheel may have taken the calendar's window months away: back to the day the calendar is on,
                            // or to today, for the notes' links.
                            onBack = { linking = null; calendars.near(calendarDay.takeIf { current == Destination.Calendar } ?: today) },
                            active = linking != null,
                            onMonth = { calendars.near(it.atDay(15)) },
                        )
                    }
                }
                // Leaving the tab that asked for it closes it.
                androidx.compose.runtime.LaunchedEffect(current) { linking = null }
                // And the calendars, from the Calendar menu.
                androidx.compose.animation.AnimatedVisibility(
                    calendarsOpen,
                    enter = fadeIn(tween(PageFadeMs)) + slideInHorizontally(tween(PageSlideMs, easing = PageEasing)) { it / 12 },
                    exit = fadeOut(tween(PageFadeOutMs)) + slideOutHorizontally(tween(PageSlideMs, easing = PageEasing)) { it / 12 },
                ) {
                    com.alayshoo.nuo.ui.calendar.CalendarsScreen(calendarList, calendars, clock.millis(), onBack = { calendarsOpen = false }, opened = calendars.openedIcs,
                        widgetHides = widgetHides,
                        onWidgetHides = { session.shared?.hideTitles = it; widgetHides = it; session.republish() })
                }
                if (reviewing != null && (reviewOpen || reviewSeen)) {
                    // The strip of chat beside the review: tapping or dragging it brings the chat back.
                    Box(
                        Modifier
                            .fillMaxSize()
                            .then(reviewDragModifier)
                            .pointerInput(Unit) { detectTapGestures { setReview(null) } },
                    )
                }
                if (sideOpen) {
                    // The strip of chat beside Nuo's side: tapping or dragging it closes it.
                    Box(
                        Modifier
                            .fillMaxSize()
                            .then(sideDragModifier)
                            .pointerInput(Unit) { detectTapGestures { setSide(false) } },
                    )
                }
                if (menuOpen) {
                    // Tapping or dragging the sheet beside the menu closes it.
                    Box(
                        Modifier
                            .fillMaxSize()
                            .then(dragModifier)
                            .pointerInput(Unit) { detectTapGestures { setMenu(false) } },
                    )
                }
            }

            // The review: on the right edge, the menu's mirror, as tall as the inset sheet.
            if (reviewing != null && (reviewSeen || reviewOpen)) {
                // What it last showed, so it slides away with its content.
                var last by remember { mutableStateOf(reviewed) }
                if (reviewed != null) last = reviewed
                last?.let { p ->
                    com.alayshoo.nuo.ui.chat.ProposalReview(
                        p, session.chats, ledger, onClose = { setReview(null) },
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .width(reviewWidth)
                            .fillMaxHeight(openScale)
                            .graphicsLayer { translationX = ((1f - review.value) * reviewPx).coerceAtLeast(0f) }
                            .clip(RoundedCornerShape(topStart = SheetCorner, bottomStart = SheetCorner))
                            .then(reviewDragModifier),
                    )
                }
            }

            // Nuo's side: on the right edge, as wide and tall as the menu.
            if (sideSeen || sideOpen) {
                NuoPanel(
                    session.chats,
                    onOpenThread = { id -> setSide(false); session.chats.open(id) },
                    taskShown = taskShown,
                    onTaskShown = { taskShown = it },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .width(menuWidth)
                        .fillMaxHeight(openScale)
                        .graphicsLayer { translationX = ((1f - side.value) * travelPx).coerceAtLeast(0f) }
                        .then(sideDragModifier),
                )
            }

            // The menu: on the left edge, as tall as the inset sheet and level with it.
            if (menuSeen || menuOpen) {
                val drawerModifier = Modifier
                    .align(Alignment.BottomStart)
                    .width(menuWidth)
                    .fillMaxHeight(openScale)
                    // Moves with the sheet; held at the left edge if the spring overshoots.
                    .graphicsLayer { translationX = ((menu.value - 1f) * travelPx).coerceAtMost(0f) }
                    .then(dragModifier)
                if (current == Destination.Health) {
                    HealthDrawer(
                        state = health.state,
                        onAllow = { setMenu(false); allowHealth() },
                        onRefresh = { health.refresh(full = true) },
                        onOpenHealthConnect = { health.expire(); open(android.content.Intent(androidx.health.connect.client.HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS)) },
                        syncLine = if (healthData != null) healthSync.summary() else null,
                        note = health.note,
                        onSync = { syncOpen = true; setMenu(false) },
                        modifier = drawerModifier,
                    )
                } else if (current == Destination.Calendar) {
                    CalendarDrawer(
                        view = calendarView,
                        onView = { calendarView = it; setMenu(false) },
                        calendars = calendarList,
                        onToggle = calendars::toggleHidden,
                        onManage = { calendars.openedIcs = null; calendarsOpen = true; setMenu(false) },
                        notice = calendars.notice,
                        modifier = drawerModifier,
                    )
                } else if (current == Destination.Notes) {
                    NotesDrawer(
                        view = notesView,
                        onView = { notesView = it; inDocs = false; setMenu(false) },
                        notes = notes,
                        docs = docs.notes.count { !it.trashed },
                        inDocs = inDocs,
                        onDocs = { inDocs = true; setMenu(false) },
                        modifier = drawerModifier,
                    )
                } else if (current == Destination.Finance) {
                    FinanceDrawer(
                        records = ledger?.records.orEmpty(),
                        ledger = ledger,
                        current = financePage,
                        onPage = { openCount++; financePage = it; openWidget = null; editingWidgets = false; setMenu(false) },
                        modifier = drawerModifier,
                    )
                } else {
                    val chats = session.chats
                    ChatDrawer(
                        state = chats.list,
                        selected = chats.openId,
                        onSelect = { chats.open(it); current = Destination.Nuo; setMenu(false) },
                        onNewChat = { chats.newChat(); current = Destination.Nuo; setMenu(false) },
                        onSettings = { settingsOpen = true; setMenu(false) },
                        onRename = chats::rename,
                        onDelete = chats::delete,
                        onMemories = { memoriesOpen = true; setMenu(false) },
                        onSkills = { skillsOpen = true; setMenu(false) },
                        notice = chats.notice,
                        onSearch = chats::search,
                        onOpenAt = { id, message -> chats.openAt(id, message); current = Destination.Nuo; setMenu(false) },
                        modifier = drawerModifier,
                    )
                }
            }
            com.alayshoo.nuo.ui.calendar.ViewStrip(viewStrip, calendarView.takeIf { current == Destination.Calendar }) { pickView(it) }
        }
        },
        // The dock stays put; picking a tab also closes the menu.
        dock = {
            Dock(
                selected = current,
                onSelect = {
                    uncover()
                    viewStrip.close()
                    // The open tab, tapped again: back to its first page.
                    if (it == current && it == Destination.Finance) { financePage = null; openWidget = null }
                    current = it; editingWidgets = false; editingHealth = false
                    if (menuOpen) setMenu(false)
                    if (sideOpen) setSide(false)
                },
                onHeldMove = { tab, at ->
                    if (tab == Destination.Calendar) {
                        if (at == null) viewStrip.release()?.let { pickView(it) }
                        else if (viewStrip.drag(at)) stripHaptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick)
                    }
                },
                onLongPress = { it, x ->
                    if (it == Destination.Calendar) viewStrip.show(x) else viewStrip.close()
                    if (it == Destination.Finance || it == Destination.Health) uncover()
                    // Holding Finance opens it, ready to arrange.
                    if (it == Destination.Finance) {
                        current = it
                        financePage = null
                        openWidget = null
                        if (menuOpen) setMenu(false)
                        editingWidgets = true
                    }
                    // Holding Health does the same for its widgets.
                    if (it == Destination.Health) {
                        current = it
                        if (menuOpen) setMenu(false)
                        editingHealth = true
                    }
                },
                modifier = Modifier.navigationBarsPadding(),
            )
        },
    )
}

/**
 * The [page] with the [dock] under it. The keyboard comes up over the dock,
 * which stays where it is, and the page ends at whichever is higher. So the
 * dock is already there as the keyboard goes down, however its height is
 * reported on the way: it can read as gone for a moment before it starts to close.
 */
@Composable
private fun AboveDock(modifier: Modifier, page: @Composable () -> Unit, dock: @Composable () -> Unit) {
    val keyboard = WindowInsets.ime
    androidx.compose.ui.layout.Layout(
        contents = listOf(
            // The page makes room for the keyboard here, so nothing in it does so again.
            { Box(Modifier.consumeWindowInsets(keyboard), propagateMinConstraints = true) { page() } },
            dock,
        ),
        modifier = modifier,
    ) { (pageM, dockM), constraints ->
        val w = constraints.maxWidth
        val h = constraints.maxHeight
        val bar = dockM.first().measure(androidx.compose.ui.unit.Constraints(minWidth = w, maxWidth = w, maxHeight = h))
        val room = (h - maxOf(bar.height, keyboard.getBottom(this))).coerceAtLeast(0)
        val sheet = pageM.first().measure(androidx.compose.ui.unit.Constraints.fixed(w, room))
        layout(w, h) {
            sheet.place(0, 0)
            bar.place(0, h - bar.height)
        }
    }
}

/**
 * Switching tabs uses Material's fade-through pattern for peer destinations,
 * with its published timings: the old page fades out over 90 ms, then the new
 * one fades in over 210 ms while settling from 92% scale. The two never
 * overlap, so there is no double image. One deviation: the scale is anchored
 * top-start rather than centre, so the page title does not drift.
 */
@Composable
private fun DestinationContent(current: Destination, chat: @Composable () -> Unit, calendar: @Composable () -> Unit, notes: @Composable () -> Unit, health: @Composable () -> Unit, finance: @Composable () -> Unit) {
    // The calendar keeps its place, and the day it was on, while another tab is up.
    val kept = rememberSaveableStateHolder()
    AnimatedContent(
        targetState = current,
        transitionSpec = {
            (fadeIn(tween(FadeInMs, delayMillis = FadeOutMs, easing = EmphasizedDecelerate)) +
                scaleIn(
                    tween(FadeInMs, delayMillis = FadeOutMs, easing = EmphasizedDecelerate),
                    initialScale = 0.92f,
                    transformOrigin = TransformOrigin(0f, 0f),
                ))
                .togetherWith(fadeOut(tween(FadeOutMs, easing = EmphasizedAccelerate)))
        },
        label = "destination",
    ) { destination ->
        when (destination) {
            Destination.Nuo -> chat()
            Destination.Calendar -> kept.SaveableStateProvider(destination.name) { calendar() }
            Destination.Notes -> notes()
            Destination.Finance -> finance()
            Destination.Health -> health()
        }
    }
}

/** The largest .ics file the server imports. */
private const val MaxIcsBytes = 10 * 1024 * 1024

/** An .ics file from the picker or another app; null when it can't be read. */
private fun readIcs(context: android.content.Context, uri: android.net.Uri): com.alayshoo.nuo.ui.calendar.PickedIcs? = runCatching {
    // Not every app that hands over a file will say its name.
    val name = runCatching {
        context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull() ?: "calendar.ics"
    // The server takes up to 10 MB: a bigger file reads as one with no events, not a phone out of memory.
    val bytes = context.contentResolver.openInputStream(uri)!!.use { it.readUpTo(MaxIcsBytes + 1) }
    com.alayshoo.nuo.ui.calendar.PickedIcs(name, if (bytes.size > MaxIcsBytes) "" else bytes.decodeToString())
}.getOrNull()

/** Up to [max] bytes of the stream (readNBytes needs Android 13). */
private fun java.io.InputStream.readUpTo(max: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(64 * 1024)
    while (out.size() < max) {
        val n = read(buf, 0, minOf(buf.size, max - out.size()))
        if (n < 0) break
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}
