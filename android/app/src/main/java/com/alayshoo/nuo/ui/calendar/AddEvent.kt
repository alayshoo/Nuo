package com.alayshoo.nuo.ui.calendar

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import java.time.ZoneId
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.components.NuoField
import com.alayshoo.nuo.ui.components.NuoIconButton
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/**
 * A new event or task, rising over the calendar: a title, when it starts and
 * ends (or all day; a task only has a when) and in which time zone, whether
 * it repeats, which calendar and colour, where, notifications and a
 * description. The sheet keeps one height and its fields scroll inside it.
 * Dates and times open Nuo's own pickers; the time zone, repeat, calendar
 * and notifications open a second sheet stacked over the form, which steps
 * back while it's up. Saving only adds it here for now.
 */
@Composable
internal fun AddEventSheet(
    draft: LocalDateTime?,
    today: LocalDate,
    home: ZoneId,
    /** Saves what the form says; for a changed one, with what it would have said left as it was. */
    onSave: (CalEvent, CalEvent?) -> Unit,
    onDismiss: () -> Unit,
    /** An event or task being changed rather than a new one: the form opens filled in, and saving keeps its place. */
    editing: CalEvent? = null,
    /** What another app filled a new one in with. */
    fill: EventFill? = null,
    /** Deletes the event or task being changed. */
    onDelete: (CalEvent) -> Unit = {},
) {
    var last by remember { mutableStateOf(draft) }
    // Counts openings, so each one starts from a fresh form rather than what was left last time.
    var opens by rememberSaveable { mutableIntStateOf(0) }
    var wasOpen by rememberSaveable { mutableStateOf(false) }
    if ((draft != null) != wasOpen) { wasOpen = draft != null; if (wasOpen) opens++ }
    if (draft != null) last = draft
    val mine = LocalCalendars.current.filter { !it.readOnly }
    var lastEditing by remember { mutableStateOf(editing) }
    if (draft != null) lastEditing = editing
    // A date or time being picked: Nuo's picker opens over the whole page, the sheets included.
    var picking by remember { mutableStateOf<PickRequest?>(null) }
    // A fresh form for each new draft, kept through a rotation.
    val form = rememberSaveable(opens, last, lastEditing?.id, saver = EventForm.Saver) {
        lastEditing?.let { EventForm.of(it, home) } ?: EventForm(last ?: LocalDateTime.of(2000, 1, 1, 0, 0), home).apply {
            // A new one goes in the first calendar that can take it, in its colour.
            mine.firstOrNull()?.let { calendar = it.id; tint = it.tint }
            fill?.let(::fillIn)
        }
    }
    // Opened before the calendars came: it takes the first one once they do.
    androidx.compose.runtime.LaunchedEffect(form, mine) {
        if (form.calendar == 0L) mine.firstOrNull()?.let { form.calendar = it.id; form.tint = it.tint }
    }
    val open = draft != null
    com.alayshoo.nuo.ui.components.LostIfClosed(open, "The event isn't saved.")
    val listing = open && form.choosing != Choosing.None
    BottomSheet(open, onDismiss, "add-event", fraction = 0.92f, behind = listing) {
        Form(
            form, today, home, { picking = it }, { e ->
                val was = lastEditing
                if (was == null) onSave(e, null) else {
                    fun CalEvent.kept() = copy(id = was.id, done = was.done && task)
                    onSave(e.kept(), EventForm.of(was, home).event(home).kept())
                }
            }, onDismiss,
            onDelete = lastEditing?.let { was -> { onDelete(was) } },
            key = opens,
        )
    }
    // What the stacked sheet shows, kept while it slides away.
    var shown by remember { mutableStateOf(Choosing.None) }
    if (form.choosing != Choosing.None) shown = form.choosing
    BottomSheet(listing, { form.choosing = Choosing.None }, "choose", fraction = if (shown == Choosing.Zone) 0.86f else null) {
        Choices(form, shown, home) { picking = it }
    }
    PickerHost(picking, today) { picking = null }
}

/** Which list is stacked over the form, if any. */
internal enum class Choosing { None, Zone, Repeat, CustomRepeat, Calendar, Reminder, CustomReminder }

/** Everything on the form, in one place so the stacked sheet can change it too. */
internal class EventForm(at: LocalDateTime, home: ZoneId) {
    var task by mutableStateOf(false)
    var title by mutableStateOf("")
    var allDay by mutableStateOf(false)
    var start by mutableStateOf(at)
    var end by mutableStateOf(at.plusHours(1))
    var zone by mutableStateOf(home)
    var repeat by mutableStateOf(Repeat.Never)
    var rule by mutableStateOf<RepeatRule?>(null)
    var tint by mutableStateOf(EventTint.Pink)
    /** 0 until one is picked: a new form takes the first calendar that can take it. */
    var calendar by mutableStateOf(0L)
    var place by mutableStateOf("")
    var reminders by mutableStateOf(listOf(30))
    var notes by mutableStateOf("")
    var choosing by mutableStateOf(Choosing.None)

    /** Takes what another app said of a new event; its start is the one the form was opened with. */
    fun fillIn(f: EventFill) {
        title = f.title; place = f.place; notes = f.notes
        allDay = f.allDay; repeat = f.repeat; rule = f.rule
        f.zone?.let { zone = it }
        // A whole day with no end is one day, even opened late in the evening, when an hour on is tomorrow.
        end = f.end ?: if (f.allDay) start else end
    }

    // Moving the start carries the end with it; an end before the start pulls the start back.
    fun moveStart(s: LocalDateTime) { end = s.plus(Duration.between(start, end)); start = s }
    fun moveEnd(e: LocalDateTime) { end = e; if (end <= start && !(allDay && end.toLocalDate() == start.toLocalDate())) start = if (allDay) end else end.minusHours(1) }

    fun event(home: ZoneId) = CalEvent(
        id = System.nanoTime(), title = title.trim(),
        start = when {
            allDay -> start.toLocalDate().atStartOfDay()
            // A task keeps no zone of its own: the same moment, on the home clock.
            task -> start.atZone(zone).withZoneSameInstant(home).toLocalDateTime()
            else -> start
        },
        end = when {
            task && allDay -> start.toLocalDate().atStartOfDay()
            // Half an hour on the grid, but never past midnight into the next day.
            task -> start.atZone(zone).withZoneSameInstant(home).toLocalDateTime().let { s -> minOf(s.plusMinutes(30), s.toLocalDate().atTime(23, 59)) }
            allDay -> end.toLocalDate().atStartOfDay()
            else -> end
        },
        allDay = allDay, tint = tint, place = if (task) null else place.trim().ifEmpty { null }, calendar = calendar,
        zone = if (task || allDay || canonical(zone.id) == canonical(home.id)) null else zone,
        repeat = repeat,
        // An end date left behind by a later start moves up to it.
        rule = if (repeat == Repeat.Custom) rule?.let { r -> r.copy(until = r.until?.let { maxOf(it, start.toLocalDate()) }) } else null,
        reminders = reminders, notes = notes.trim().ifEmpty { null }, task = task,
    )

    companion object {
        /** A form filled in from [e], its times back in its own zone. */
        fun of(e: CalEvent, home: ZoneId) = EventForm(e.inOwnZone(e.start, home), e.zone ?: home).apply {
            task = e.task; title = e.title; allDay = e.allDay
            end = if (e.task) start.plusHours(1) else e.inOwnZone(e.end, home)
            repeat = e.repeat; rule = e.rule; tint = e.tint; calendar = e.calendar
            place = e.place.orEmpty(); reminders = e.reminders; notes = e.notes.orEmpty()
        }

        val Saver = androidx.compose.runtime.saveable.listSaver<EventForm, Any?>(
            save = { listOf(it.task, it.title, it.allDay, it.start, it.end, it.zone, it.repeat, it.rule, it.tint, it.calendar, it.place, ArrayList(it.reminders), it.notes, it.choosing) },
            restore = { v ->
                EventForm(v[3] as LocalDateTime, v[5] as ZoneId).apply {
                    task = v[0] as Boolean; title = v[1] as String; allDay = v[2] as Boolean; end = v[4] as LocalDateTime
                    repeat = v[6] as Repeat; rule = v[7] as RepeatRule?; tint = v[8] as EventTint; calendar = v[9] as Long
                    place = v[10] as String; @Suppress("UNCHECKED_CAST") run { reminders = v[11] as List<Int> }; notes = v[12] as String; choosing = v[13] as Choosing
                }
            },
        )
    }
}

/** Where the fields' text starts: past the icons, so every line reads from the same edge. */
private val TextStart = 72.dp

@Composable
private fun Form(f: EventForm, today: LocalDate, home: ZoneId, pick: (PickRequest) -> Unit, onSave: (CalEvent) -> Unit, onDismiss: () -> Unit, onDelete: (() -> Unit)?, key: Int) {
    val colors = MaterialTheme.colorScheme
    fun pickDate(of: LocalDateTime, from: LocalDate? = null, onPick: (LocalDateTime) -> Unit) = pick(PickRequest.Date(of.toLocalDate(), from) { onPick(it.atTime(of.toLocalTime())) })
    fun pickTime(of: LocalDateTime, onPick: (LocalDateTime) -> Unit) = pick(PickRequest.Time(of.toLocalTime()) { onPick(of.toLocalDate().atTime(it)) })

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 16.dp, top = 2.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            NuoIconButton(R.drawable.ic_close, "Close", onDismiss)
            Spacer(Modifier.weight(1f))
            KindSwitch(f.task) {
                f.task = it
                // A task has no zone of its own: show its time on the home clock, the same moment.
                if (it && f.zone != home) {
                    if (!f.allDay) {
                        f.start = f.start.atZone(f.zone).withZoneSameInstant(home).toLocalDateTime()
                        f.end = f.end.atZone(f.zone).withZoneSameInstant(home).toLocalDateTime()
                    }
                    f.zone = home
                }
            }
            Spacer(Modifier.weight(1f))
            // Only into a calendar of Nuo's own that's there: a link's can't take it.
            val into = LocalCalendars.current.any { it.id == f.calendar && !it.readOnly }
            SheetPill("Save", primary = true, enabled = f.title.isNotBlank() && into) { onSave(f.event(home)) }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Field(f.title, { f.title = it }, if (f.task) "What needs doing?" else "Add a title", CalTitle.copy(fontSize = 26.sp, lineHeight = 34.sp), Modifier.padding(start = TextStart, end = 20.dp, top = 6.dp, bottom = 14.dp).testTag("event-title"))

            Line(R.drawable.ic_clock) {
                Text("All day", style = MaterialTheme.typography.bodyLarge, color = colors.onSurface, modifier = Modifier.weight(1f))
                Switch(
                    checked = f.allDay,
                    onCheckedChange = {
                        f.allDay = it
                        // A late start an hour long ends tomorrow; as a whole day it shouldn't become two.
                        if (it && f.end.toLocalDate() > f.start.toLocalDate() && Duration.between(f.start, f.end) < Duration.ofDays(1)) f.end = f.start.toLocalDate().atTime(f.end.toLocalTime())
                        // A whole day given times again starts at 9, an hour long on its last day; never ending before it starts.
                        if (!it) {
                            if (f.start.toLocalTime() == LocalTime.MIDNIGHT) f.start = f.start.toLocalDate().atTime(9, 0)
                            if (f.end <= f.start || f.end.toLocalTime() == LocalTime.MIDNIGHT) {
                                val e = f.end.toLocalDate().atTime(f.start.toLocalTime()).plusHours(1)
                                f.end = if (e > f.start) e else f.start.plusHours(1)
                            }
                        }
                    },
                    colors = SwitchDefaults.colors(checkedTrackColor = colors.primary, checkedThumbColor = colors.onPrimary),
                )
            }
            When(f.start, f.allDay, { pickDate(f.start) { f.moveStart(it) } }, { pickTime(f.start) { f.moveStart(it) } })
            // A task is due at one time; an event runs to an end, and the end's picker shows where it starts.
            AnimatedVisibility(!f.task, enter = expandVertically(spring(stiffness = Spring.StiffnessMediumLow)) + fadeIn(), exit = shrinkVertically(spring(stiffness = Spring.StiffnessMediumLow)) + fadeOut()) {
                When(f.end, f.allDay, { pickDate(f.end, from = f.start.toLocalDate()) { f.moveEnd(it) } }, { pickTime(f.end) { f.moveEnd(it) } })
            }
            Spacer(Modifier.height(8.dp))
            // All-day events belong to the date wherever you are, so they have no zone; nor do tasks.
            AnimatedVisibility(!f.allDay && !f.task, enter = expandVertically(spring(stiffness = Spring.StiffnessMediumLow)) + fadeIn(), exit = shrinkVertically(spring(stiffness = Spring.StiffnessMediumLow)) + fadeOut()) {
                Column {
                    Divider()
                    Line(R.drawable.ic_globe, onClick = { f.choosing = Choosing.Zone }) {
                        Text("${city(f.zone)} (${gmt(f.zone, f.start)})", style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
                    }
                }
            }
            Divider()
            Line(R.drawable.ic_repeat, onClick = { f.choosing = Choosing.Repeat }) {
                Text(repeatLabel(f.repeat, f.rule), style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
            }
            Divider()
            Line(R.drawable.ic_cal_month, onClick = { f.choosing = Choosing.Calendar }) {
                val cal = LocalCalendars.current.firstOrNull { it.id == f.calendar }
                if (cal == null) {
                    Text("No calendar to add it to yet: make one from the menu", style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
                } else {
                    Dot(cal.tint.color)
                    Spacer(Modifier.width(12.dp))
                    Text(cal.name, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
                }
            }
            Divider()
            // Every colour at once, in a row across the middle: one tap, no list to open.
            Row(
                Modifier.fillMaxWidth().padding(vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                EventTint.choices.forEach { t -> Swatch(t, on = t == f.tint) { f.tint = t } }
            }
            AnimatedVisibility(!f.task, enter = expandVertically(spring(stiffness = Spring.StiffnessMediumLow)) + fadeIn(), exit = shrinkVertically(spring(stiffness = Spring.StiffnessMediumLow)) + fadeOut()) {
                Column {
                    Divider()
                    Line(R.drawable.ic_place) {
                        Field(f.place, { f.place = it }, "Add a place", MaterialTheme.typography.bodyLarge, Modifier.weight(1f))
                    }
                }
            }
            Divider()
            f.reminders.forEachIndexed { i, r ->
                key(r) {
                    Line(if (i == 0) R.drawable.ic_bell else null) {
                        Text(reminderLabel(r), style = MaterialTheme.typography.bodyLarge, color = colors.onSurface, modifier = Modifier.weight(1f))
                        NuoIconButton(R.drawable.ic_close, "Remove ${reminderLabel(r).lowercase()}", { f.reminders = f.reminders - r }, Modifier.padding(end = 0.dp), tint = colors.onSurfaceVariant)
                    }
                }
            }
            Line(if (f.reminders.isEmpty()) R.drawable.ic_bell else null, onClick = { f.choosing = Choosing.Reminder }) {
                Text("Add a notification", style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
            }
            Divider()
            Line(R.drawable.ic_notes, top = true) {
                Field(f.notes, { f.notes = it }, "Add a description", MaterialTheme.typography.bodyLarge, Modifier.weight(1f).testTag("event-notes"), single = false)
            }
            // Changing one that's already there: it can go from here, asking once more first.
            if (onDelete != null) {
                Spacer(Modifier.height(28.dp))
                DeleteLine(if (f.task) "Delete task" else "Delete event", key, onDelete)
            }
        }
    }
}

/** Asks once more before deleting: the first tap turns it into the question. */
@Composable
private fun DeleteLine(label: String, opens: Int, onDelete: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    var armed by rememberSaveable(opens) { mutableStateOf(false) }
    // Gone once deleted, so a quick extra tap as the sheet slides away doesn't delete it twice.
    var spent by remember(opens) { mutableStateOf(false) }
    Text(
        if (armed) "Tap again to delete" else label,
        style = MaterialTheme.typography.labelLarge,
        color = colors.error,
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        modifier = Modifier
            .padding(horizontal = 20.dp)
            .fillMaxWidth()
            .clip(CircleShape)
            .background(if (armed) colors.errorContainer else colors.surfaceContainer)
            .clickable(role = androidx.compose.ui.semantics.Role.Button) { if (spent) Unit else if (armed) { spent = true; onDelete() } else armed = true }
            .padding(vertical = 15.dp, horizontal = 16.dp)
            .testTag("delete"),
    )
}

/**
 * Event or task: two halves of a pill, the chosen one's colour sliding
 * across on a spring. A task wears its tick, an event its calendar.
 */
@Composable
private fun KindSwitch(task: Boolean, onTask: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val slide by animateFloatAsState(if (task) 1f else 0f, spring(dampingRatio = 0.7f, stiffness = 500f), label = "kind")
    val half = 92.dp
    Box(Modifier.width(half * 2).height(40.dp).clip(CircleShape).background(colors.surfaceContainer)) {
        Box(Modifier.offset(x = half * slide).padding(3.dp).width(half - 6.dp).fillMaxHeight().clip(CircleShape).background(colors.secondaryContainer))
        Row {
            listOf(false, true).forEach { t ->
                Row(
                    Modifier
                        .width(half)
                        .fillMaxHeight()
                        .clip(CircleShape)
                        .clickable(role = Role.Tab) { onTask(t) }
                        .semantics { selected = task == t },
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val tint = if (task == t) colors.onSecondaryContainer else colors.onSurfaceVariant
                    Icon(painterResource(if (t) R.drawable.ic_kind_task else R.drawable.ic_kind_event), null, tint = tint, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (t) "Task" else "Event", style = MaterialTheme.typography.labelLarge, color = tint)
                }
            }
        }
    }
}

/**
 * The stacked sheet's contents: one list, or a custom repeat or notification
 * past it. Going deeper slides in from the right; coming back, from the left.
 */
@Composable
private fun Choices(f: EventForm, c: Choosing, home: ZoneId, pick: (PickRequest) -> Unit) {
    val close = { f.choosing = Choosing.None }
    AnimatedContent(
        c,
        transitionSpec = {
            val deeper = targetState.ordinal > initialState.ordinal
            val sideways = (targetState == Choosing.CustomRepeat && initialState == Choosing.Repeat) || (targetState == Choosing.Repeat && initialState == Choosing.CustomRepeat) ||
                (targetState == Choosing.CustomReminder && initialState == Choosing.Reminder) || (targetState == Choosing.Reminder && initialState == Choosing.CustomReminder)
            if (sideways) {
                (slideInHorizontally(spring(dampingRatio = 0.9f, stiffness = 420f)) { if (deeper) it / 3 else -it / 3 } + fadeIn()) togetherWith
                    (slideOutHorizontally(spring(dampingRatio = 1f, stiffness = 600f)) { if (deeper) -it / 3 else it / 3 } + fadeOut()) using
                    SizeTransform(clip = false) { _, _ -> spring(dampingRatio = 0.9f, stiffness = 420f) }
            } else fadeIn() togetherWith fadeOut()
        },
        label = "choices",
    ) { now ->
        // Short lists scroll too, for a phone on its side; the zone list scrolls on its own.
        Column(if (now == Choosing.Zone) Modifier else Modifier.verticalScroll(rememberScrollState())) { when (now) {
            Choosing.Zone -> ZoneList(f.zone, f.start, onPick = { f.zone = it; close() })
            Choosing.Repeat -> Options(
                "Repeat", Repeat.entries.map { if (it == Repeat.Custom) Option("Custom", icon = R.drawable.ic_tune) else Option(it.label) },
                Repeat.entries.indexOf(f.repeat),
                { i -> if (Repeat.entries[i] == Repeat.Custom) f.choosing = Choosing.CustomRepeat else { f.repeat = Repeat.entries[i]; close() } },
            )
            Choosing.CustomRepeat -> CustomRepeat(
                f.rule ?: RepeatRule(days = setOf(f.start.dayOfWeek)), f.start.toLocalDate(), pick,
                onDone = { f.rule = it; f.repeat = Repeat.Custom; close() },
                onBack = { f.choosing = Choosing.Repeat },
                active = f.choosing == now,
            )
            Choosing.Calendar -> {
                // Only Nuo's own calendars take new events: a link's are only read.
                val mine = LocalCalendars.current.filter { !it.readOnly }
                Options("Calendar", mine.map { Option(it.name, it.tint.color) }, mine.indexOfFirst { it.id == f.calendar }, { f.calendar = mine[it].id; f.tint = mine[it].tint; close() })
            }
            Choosing.Reminder -> {
                val left = ReminderChoices.filter { it !in f.reminders }
                Options(
                    "Add a notification", left.map { Option(reminderLabel(it)) } + Option("Custom", icon = R.drawable.ic_tune), -1,
                    { if (it == left.size) f.choosing = Choosing.CustomReminder else { f.reminders = (f.reminders + left[it]).sorted(); close() } },
                )
            }
            Choosing.CustomReminder -> CustomReminder(
                onAdd = { if (it !in f.reminders) f.reminders = (f.reminders + it).sorted(); close() },
                onBack = { f.choosing = Choosing.Reminder },
                active = f.choosing == now,
            )
            Choosing.None -> Box(Modifier.height(1.dp))
        } }
    }
}

/** One line of the form: an icon in the margin (or something else there), then its content from the text edge. */
@Composable
private fun Line(icon: Int?, onClick: (() -> Unit)? = null, top: Boolean = false, content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) =
    Line(lead = { if (icon != null) Icon(painterResource(icon), null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(22.dp)) }, onClick, top, content)

@Composable
private fun Line(lead: @Composable () -> Unit, onClick: (() -> Unit)? = null, top: Boolean = false, content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(end = 20.dp, top = if (top) 14.dp else 0.dp),
        verticalAlignment = if (top) Alignment.Top else Alignment.CenterVertically,
    ) {
        Box(Modifier.width(TextStart).padding(top = if (top) 1.dp else 0.dp), contentAlignment = Alignment.Center) { lead() }
        content()
    }
}

/** A start or an end: the day spelled out, and the time at the far end. Each opens Nuo's picker. */
@Composable
private fun When(at: LocalDateTime, allDay: Boolean, onDate: () -> Unit, onTime: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().height(48.dp).padding(start = TextStart - 12.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            dayLong(at.toLocalDate()), style = MaterialTheme.typography.bodyLarge, color = colors.onSurface,
            modifier = Modifier.clip(CircleShape).clickable(role = Role.Button, onClick = onDate).padding(horizontal = 12.dp, vertical = 10.dp),
        )
        Spacer(Modifier.weight(1f))
        if (!allDay) Text(
            hm(at.toLocalTime()), style = MaterialTheme.typography.bodyLarge, color = colors.onSurface,
            modifier = Modifier.clip(CircleShape).clickable(role = Role.Button, onClick = onTime).padding(horizontal = 12.dp, vertical = 10.dp),
        )
    }
}

/** A bare text field with its hint in place: the form's lines are the frame. */
@Composable
private fun Field(value: String, onValue: (String) -> Unit, hint: String, style: androidx.compose.ui.text.TextStyle, modifier: Modifier, single: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    BasicTextField(
        value = value,
        onValueChange = onValue,
        singleLine = single,
        textStyle = style.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.onSurface),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        modifier = modifier.padding(bottom = if (single) 0.dp else 14.dp),
        decorationBox = { field ->
            Box {
                if (value.isEmpty()) Text(hint, style = style, color = colors.onSurfaceVariant)
                field()
            }
        },
    )
}

/** A colour to pick: a circle, ringed and a touch bigger when it's the one. */
@Composable
internal fun Swatch(t: EventTint, on: Boolean, onClick: () -> Unit) {
    val ring by androidx.compose.animation.animateColorAsState(if (on) MaterialTheme.colorScheme.onSurface else Color.Transparent, label = "ring")
    val grow by androidx.compose.animation.core.animateFloatAsState(
        if (on) 1f else 0.82f, androidx.compose.animation.core.spring(dampingRatio = 0.5f, stiffness = 500f), label = "swatch",
    )
    Box(
        Modifier
            .size(38.dp)
            .clip(CircleShape)
            .border(2.dp, ring, CircleShape)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = t.label; selected = on },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(28.dp).graphicsLayer { scaleX = grow; scaleY = grow }.clip(CircleShape).background(t.color))
    }
}

@Composable
private fun Divider() = Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)))

@Composable
private fun Dot(color: Color, size: androidx.compose.ui.unit.Dp = 10.dp) = Box(Modifier.size(size).clip(CircleShape).background(color))

private class Option(val label: String, val color: Color? = null, val icon: Int? = null)

/** A short list to pick one from, in place of the form, with a way back. */
@Composable
private fun Options(title: String, options: List<Option>, selected: Int, onPick: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(bottom = 20.dp).testTag("options")) {
        SheetTitle(title)
        options.forEachIndexed { i, o ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(if (i == selected) colors.secondaryContainer else Color.Transparent)
                    .clickable { onPick(i) }
                    .semantics { if (selected >= 0) this.selected = i == selected }
                    .padding(horizontal = 16.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (o.color != null) { Dot(o.color, 20.dp); Spacer(Modifier.width(16.dp)) }
                if (o.icon != null) { Icon(painterResource(o.icon), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(22.dp)); Spacer(Modifier.width(16.dp)) }
                Text(o.label, style = OptionText, color = colors.onSurface, modifier = Modifier.weight(1f))
                if (i == selected) Icon(painterResource(R.drawable.ic_check), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(20.dp))
            }
        }
    }
}

/** A stacked sheet's title; with [onBack], an arrow back to the list it came from. */
@Composable
private fun SheetTitle(title: String, onBack: (() -> Unit)? = null, active: Boolean = true) {
    // Off while the page slides away, so Back then closes what is under it.
    if (onBack != null) BackHandler(enabled = active, onBack = onBack)
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(start = if (onBack != null) 8.dp else 24.dp, end = 16.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) { NuoIconButton(R.drawable.ic_back, "Back", onBack); Spacer(Modifier.width(4.dp)) }
        Text(title, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
    }
}

/** Option lists: a touch over the form's body text, so a short list doesn't look lost in the sheet. */
private val OptionText @Composable get() = MaterialTheme.typography.bodyLarge.copy(fontSize = 18.sp, lineHeight = 24.sp)

/** The units a custom notification counts in, as minutes. */
private enum class ReminderUnit(val label: String, val minutes: Int, val max: Int) {
    Minutes("Minutes", 1, 59), Hours("Hours", 60, 23), Days("Days", 24 * 60, 30), Weeks("Weeks", 7 * 24 * 60, 4),
}

/**
 * A notification at any distance from the start: a big number with a round
 * minus and plus either side, the unit as chips below, and the sentence it
 * makes before it's added.
 */
@Composable
private fun CustomReminder(onAdd: (Int) -> Unit, onBack: () -> Unit, active: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    var count by rememberSaveable { mutableStateOf(3) }
    var unit by rememberSaveable { mutableStateOf(ReminderUnit.Hours) }
    val minutes = count * unit.minutes
    Column(Modifier.fillMaxWidth().padding(bottom = 20.dp).testTag("custom-reminder"), horizontalAlignment = Alignment.CenterHorizontally) {
        SheetTitle("Custom notification", onBack, active)
        Spacer(Modifier.height(20.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            Stepper(R.drawable.ic_minus, "Fewer", enabled = count > 1) { count -= 1 }
            AnimatedContent(
                count,
                transitionSpec = {
                    val up = targetState > initialState
                    (slideInVertically(bouncy()) { if (up) it / 2 else -it / 2 } + fadeIn()) togetherWith
                        (slideOutVertically { if (up) -it / 2 else it / 2 } + fadeOut())
                },
                contentAlignment = Alignment.Center,
                label = "count",
                modifier = Modifier.width(120.dp),
            ) { n ->
                Text(
                    "$n", style = Digits.copy(fontSize = 64.sp, lineHeight = 70.sp, textAlign = TextAlign.Center), color = colors.onSurface,
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "$n" },
                )
            }
            Stepper(R.drawable.ic_plus, "More", enabled = count < unit.max) { count += 1 }
        }
        Spacer(Modifier.height(20.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ReminderUnit.entries.forEach { u ->
                Chip(u.label, u == unit) { unit = u; count = count.coerceAtMost(u.max) }
            }
        }
        Spacer(Modifier.height(24.dp))
        Text(reminderLabel(minutes), style = OptionText, color = colors.onSurfaceVariant)
        Spacer(Modifier.height(24.dp))
        SheetPill("Add notification", primary = true, modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp)) { onAdd(minutes) }
    }
}

/**
 * A repeat of your own: every so many days, weeks, months or years; on which
 * weekdays, when weekly; and when it stops. The sentence it makes sits under
 * it all, before it's set.
 */
@Composable
private fun CustomRepeat(initial: RepeatRule, start: LocalDate, pick: (PickRequest) -> Unit, onDone: (RepeatRule) -> Unit, onBack: () -> Unit, active: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    var rule by remember { mutableStateOf(initial) }
    // How it ends: for ever, on a date or after so many times.
    var ends by remember { mutableIntStateOf(when { initial.until != null -> 1; initial.times != null -> 2; else -> 0 }) }
    var until by remember { mutableStateOf(maxOf(initial.until ?: start.plusMonths(3), start)) }
    var times by remember { mutableIntStateOf(initial.times ?: 10) }
    val made = rule.copy(until = until.takeIf { ends == 1 }, times = times.takeIf { ends == 2 }, days = if (rule.unit == RepeatUnit.Week) rule.days.ifEmpty { setOf(start.dayOfWeek) } else emptySet())
    Column(Modifier.fillMaxWidth().padding(bottom = 20.dp).testTag("custom-repeat")) {
        SheetTitle("Custom repeat", onBack, active)
        Text("Every", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant, modifier = Modifier.fillMaxWidth().padding(top = 4.dp), textAlign = TextAlign.Center)
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
            Stepper(R.drawable.ic_minus, "Less often", enabled = rule.every > 1, small = true) { rule = rule.copy(every = rule.every - 1) }
            AnimatedContent(
                rule.every,
                transitionSpec = {
                    val up = targetState > initialState
                    (slideInVertically(bouncy()) { if (up) it / 2 else -it / 2 } + fadeIn()) togetherWith (slideOutVertically { if (up) -it / 2 else it / 2 } + fadeOut())
                },
                contentAlignment = Alignment.Center,
                label = "every",
                modifier = Modifier.width(72.dp),
            ) { n ->
                Text("$n", style = Digits.copy(fontSize = 40.sp, lineHeight = 46.sp, textAlign = TextAlign.Center), color = colors.onSurface, modifier = Modifier.fillMaxWidth())
            }
            Stepper(R.drawable.ic_plus, "More often", enabled = rule.every < 99, small = true) { rule = rule.copy(every = rule.every + 1) }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
            RepeatUnit.entries.forEach { u ->
                Chip(if (rule.every == 1) u.one.replaceFirstChar { it.uppercase() } else u.many.replaceFirstChar { it.uppercase() }, u == rule.unit) { rule = rule.copy(unit = u) }
            }
        }
        // The weekdays, for a weekly repeat: round when off, squarer and pink when on.
        AnimatedVisibility(rule.unit == RepeatUnit.Week, enter = expandVertically(spring(stiffness = Spring.StiffnessMediumLow)) + fadeIn(), exit = shrinkVertically(spring(stiffness = Spring.StiffnessMediumLow)) + fadeOut()) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 18.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                java.time.DayOfWeek.entries.forEach { d ->
                    val on = d in made.days
                    WeekdayToggle(weekdayShort(start.with(java.time.temporal.TemporalAdjusters.nextOrSame(d))).take(2), on) {
                        rule = rule.copy(days = if (on) made.days - d else made.days + d)
                    }
                }
            }
        }
        Text("Ends", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant, modifier = Modifier.padding(start = 24.dp, top = 22.dp, bottom = 4.dp))
        EndChoice("Never", ends == 0) { ends = 0 }
        EndChoice("On ${dayLabel(until, start)}", ends == 1) {
            ends = 1
            pick(PickRequest.Date(maxOf(until, start), from = start) { until = maxOf(it, start) })
        }
        EndChoice("After $times time${if (times == 1) "" else "s"}", ends == 2) { ends = 2 }
        AnimatedVisibility(ends == 2, enter = expandVertically(spring(stiffness = Spring.StiffnessMediumLow)) + fadeIn(), exit = shrinkVertically(spring(stiffness = Spring.StiffnessMediumLow)) + fadeOut()) {
            Row(Modifier.fillMaxWidth().padding(start = 64.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Stepper(R.drawable.ic_minus, "Fewer times", enabled = times > 1, small = true) { times -= 1 }
                Stepper(R.drawable.ic_plus, "More times", enabled = times < 999, small = true) { times += 1 }
            }
        }
        Text(made.label(), style = OptionText, color = colors.onSurfaceVariant, modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 20.dp))
        SheetPill("Set repeat", primary = true, modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 20.dp)) { onDone(made) }
    }
}

/** A weekday to repeat on: a circle when off; on, it turns pink and squares its corners. */
@Composable
private fun WeekdayToggle(label: String, on: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val bg by androidx.compose.animation.animateColorAsState(if (on) com.alayshoo.nuo.ui.theme.NuoPalette.Pink else colors.surfaceContainer, label = "weekday")
    val corner by animateDpAsState(if (on) 14.dp else 22.dp, bouncy(), label = "weekdayShape")
    Box(
        Modifier
            .size(44.dp)
            .clip(RoundedCornerShape(corner))
            .background(bg)
            .clickable(role = Role.Checkbox, onClick = onClick)
            .semantics { selected = on },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = if (on) com.alayshoo.nuo.ui.theme.NuoPalette.Ink else colors.onSurface)
    }
}

/** One way a repeat can end, with a dot that fills when it's the one. */
@Composable
private fun EndChoice(label: String, on: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val fill by androidx.compose.animation.core.animateFloatAsState(if (on) 1f else 0f, bouncy(), label = "end")
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .clip(RoundedCornerShape(18.dp))
            .clickable(role = Role.RadioButton, onClick = onClick)
            .semantics { selected = on }
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(22.dp).border(2.dp, if (on) colors.primary else colors.onSurfaceVariant, CircleShape), contentAlignment = Alignment.Center) {
            Box(Modifier.size(12.dp).graphicsLayer { scaleX = fill; scaleY = fill }.clip(CircleShape).background(colors.primary))
        }
        Spacer(Modifier.width(18.dp))
        Text(label, style = OptionText, color = colors.onSurface)
    }
}

/** A big round minus or plus, pressed in with a squish. */
@Composable
private fun Stepper(icon: Int, description: String, enabled: Boolean, small: Boolean = false, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val big = if (small) 48.dp else 64.dp
    val corner by animateDpAsState(if (pressed) big * 0.28f else big / 2, bouncy(), label = "stepper")
    Box(
        Modifier
            .size(big)
            .clip(RoundedCornerShape(corner))
            .background(colors.secondaryContainer)
            .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(icon), null, tint = colors.onSecondaryContainer.copy(alpha = if (enabled) 1f else 0.3f), modifier = Modifier.size(if (small) 22.dp else 28.dp))
    }
}

/** ICU's one id for a place, whatever name it's given by. */
private fun canonical(id: String): String = runCatching { android.icu.util.TimeZone.getCanonicalID(id) }.getOrNull() ?: id

/** Places renamed since ICU fixed its ids: the id it keeps, and the name to show. */
private val Renamed = mapOf(
    "Asia/Calcutta" to "Asia/Kolkata", "Asia/Saigon" to "Asia/Ho_Chi_Minh", "Europe/Kiev" to "Europe/Kyiv",
    "Asia/Katmandu" to "Asia/Kathmandu", "Asia/Rangoon" to "Asia/Yangon", "America/Godthab" to "America/Nuuk",
    "Atlantic/Faeroe" to "Atlantic/Faroe", "Africa/Asmera" to "Africa/Asmara", "Pacific/Truk" to "Pacific/Chuuk",
    "Pacific/Ponape" to "Pacific/Pohnpei", "Pacific/Enderbury" to "Pacific/Kanton", "America/Coral_Harbour" to "America/Atikokan",
)

/** The zones people pick from: one per city, under the continents and oceans. */
internal val Zones: List<ZoneId> by lazy {
    val regions = setOf("Africa", "America", "Asia", "Atlantic", "Australia", "Europe", "Indian", "Pacific")
    ZoneId.getAvailableZoneIds()
        .filter { id -> id.substringBefore('/') in regions && id.count { it == '/' } >= 1 }
        // Names for one place share an ICU id. That id is usually the right one, and the others are
        // old links (Australia/ACT, Europe/Belfast); a few places were renamed since, and some
        // cities have a fuller name (America/Argentina/Buenos_Aires).
        .groupBy(::canonical)
        .map { (canonical, ids) ->
            Renamed[canonical]?.takeIf { it in ids }
                ?: ids.filter { it.substringAfterLast('/') == canonical.substringAfterLast('/') }.sortedWith(compareBy<String>({ -it.count { c -> c == '/' } }, { it != canonical }, { it })).firstOrNull()
                ?: canonical.takeIf { it in ids }
                ?: ids.sorted().first()
        }
        .map { ZoneId.of(it) }
}

/** Every time zone by city, west to east, with the chosen one in view; typing narrows them by city or region. */
@Composable
private fun ZoneList(selected: ZoneId, at: LocalDateTime, onPick: (ZoneId) -> Unit) {
    val colors = MaterialTheme.colorScheme
    var query by rememberSaveable { mutableStateOf("") }
    val sorted = remember(at, selected) {
        // The zone in use is always there, under whichever name it goes by, in place of its other names.
        (Zones.filter { canonical(it.id) != canonical(selected.id) } + selected)
            .sortedWith(compareBy<ZoneId>({ it.rules.getOffset(at).totalSeconds }, { city(it) }))
    }
    val shown = remember(query, sorted) {
        val q = query.trim()
        if (q.isEmpty()) sorted else sorted.filter { city(it).contains(q, ignoreCase = true) || it.id.contains(q.replace(' ', '_'), ignoreCase = true) }
    }
    val list = rememberLazyListState(initialFirstVisibleItemIndex = (sorted.indexOf(selected) - 3).coerceAtLeast(0))
    val searched = rememberLazyListState()
    Column(Modifier.fillMaxSize().testTag("zone-list")) {
        SheetTitle("Time zone")
        NuoField(query, { query = it }, "Search for a city", Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 6.dp).testTag("zone-search"))
        LazyColumn(state = if (query.isEmpty()) list else searched, contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 24.dp)) {
            items(shown, key = { it.id }) { z ->
                val on = z == selected
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(if (on) colors.secondaryContainer else Color.Transparent)
                        .clickable { onPick(z) }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(city(z), style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = colors.onSurface)
                        Text(region(z), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    }
                    Text(gmt(z, at), style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer)
                }
            }
            if (shown.isEmpty()) item {
                Text(
                    "No city by that name", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(start = 14.dp, top = 12.dp),
                )
            }
        }
    }
}
