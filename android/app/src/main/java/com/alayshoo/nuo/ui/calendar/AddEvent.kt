package com.alayshoo.nuo.ui.calendar

import androidx.activity.compose.BackHandler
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

/**
 * A new event, rising over the calendar: a title, when it starts and ends
 * (or all day) and in which time zone, whether it repeats, which calendar and
 * colour, where, notifications and a description.
 * Dates and times open Nuo's own pickers; the time zone, repeat,
 * calendar and notifications open short lists in place; the colours are all on
 * show. Saving only adds it here for now.
 */
@Composable
internal fun AddEventSheet(draft: LocalDateTime?, today: LocalDate, home: ZoneId, onSave: (CalEvent) -> Unit, onDismiss: () -> Unit) {
    var last by remember { mutableStateOf(draft) }
    if (draft != null) last = draft
    // A date or time being picked: Nuo's picker opens over the whole page, the sheet included.
    var picking by remember { mutableStateOf<PickRequest?>(null) }
    BottomSheet(draft != null, onDismiss, "add-event") {
        val at = last ?: return@BottomSheet
        // A fresh form for each new draft.
        key(at) { Form(at, today, home, { picking = it }, onSave, onDismiss) }
    }
    PickerHost(picking, today) { picking = null }
}

/** What the form shows in place of its fields while something is being picked from a list. */
private enum class Choosing { None, Zone, Repeat, Calendar, Reminder, CustomReminder }

/** Where the fields' text starts: past the icons, so every line reads from the same edge. */
private val TextStart = 72.dp

@Composable
private fun Form(at: LocalDateTime, today: LocalDate, home: ZoneId, pick: (PickRequest) -> Unit, onSave: (CalEvent) -> Unit, onDismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    var title by rememberSaveable { mutableStateOf("") }
    var allDay by rememberSaveable { mutableStateOf(false) }
    var start by rememberSaveable { mutableStateOf(at) }
    var end by rememberSaveable { mutableStateOf(at.plusHours(1)) }
    var zone by rememberSaveable { mutableStateOf(home) }
    var repeat by rememberSaveable { mutableStateOf(Repeat.Never) }
    var tint by rememberSaveable { mutableStateOf(EventTint.Pink) }
    var source by rememberSaveable { mutableStateOf(CalendarSource.Personal) }
    var place by rememberSaveable { mutableStateOf("") }
    var reminders by rememberSaveable { mutableStateOf(listOf(30)) }
    var notes by rememberSaveable { mutableStateOf("") }
    var choosing by rememberSaveable { mutableStateOf(Choosing.None) }
    // Moving the start carries the end with it; an end before the start pulls the start back.
    fun setStart(s: LocalDateTime) { end = s.plus(Duration.between(start, end)); start = s }
    fun setEnd(e: LocalDateTime) { end = e; if (end <= start && !(allDay && end.toLocalDate() == start.toLocalDate())) start = end.minusHours(1) }
    fun pickDate(of: LocalDateTime, onPick: (LocalDateTime) -> Unit) = pick(PickRequest.Date(of.toLocalDate()) { onPick(it.atTime(of.toLocalTime())) })
    fun pickTime(of: LocalDateTime, onPick: (LocalDateTime) -> Unit) = pick(PickRequest.Time(of.toLocalTime()) { onPick(of.toLocalDate().atTime(it)) })

    val back = { choosing = Choosing.None }
    when (choosing) {
        Choosing.Zone -> return ZoneList(zone, start, onPick = { zone = it; back() }, onBack = back)
        Choosing.Repeat -> return Options("Repeat", Repeat.entries.map { Option(it.label) }, Repeat.entries.indexOf(repeat), { repeat = Repeat.entries[it]; back() }, back)
        Choosing.Calendar -> {
            val mine = listOf(CalendarSource.Personal, CalendarSource.Work)
            return Options("Calendar", mine.map { Option(it.label, it.tint.color) }, mine.indexOf(source), { source = mine[it]; tint = source.tint; back() }, back)
        }
        Choosing.Reminder -> {
            val left = ReminderChoices.filter { it !in reminders }
            return Options(
                "Add a notification", left.map { Option(reminderLabel(it)) } + Option("Custom", icon = R.drawable.ic_tune), -1,
                { if (it == left.size) choosing = Choosing.CustomReminder else { reminders = (reminders + left[it]).sorted(); back() } }, back,
            )
        }
        Choosing.CustomReminder -> return CustomReminder(
            onAdd = { if (it !in reminders) reminders = (reminders + it).sorted(); back() },
            onBack = { choosing = Choosing.Reminder },
        )
        Choosing.None -> {}
    }

    Column(Modifier.fillMaxWidth().heightIn(max = 760.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 16.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            NuoIconButton(R.drawable.ic_close, "Close", onDismiss)
            Spacer(Modifier.weight(1f))
            SheetPill("Save", primary = true, enabled = title.isNotBlank()) {
                onSave(
                    CalEvent(
                        id = System.nanoTime(), title = title.trim(),
                        start = if (allDay) start.toLocalDate().atStartOfDay() else start,
                        end = if (allDay) end.toLocalDate().atStartOfDay() else end,
                        allDay = allDay, tint = tint, place = place.trim().ifEmpty { null }, source = source,
                        zone = if (allDay || canonical(zone.id) == canonical(home.id)) null else zone,
                        repeat = repeat, reminders = reminders, notes = notes.trim().ifEmpty { null },
                    ),
                )
            }
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Field(title, { title = it }, "Add a title", CalTitle.copy(fontSize = 26.sp, lineHeight = 34.sp), Modifier.padding(start = TextStart, end = 20.dp, top = 6.dp, bottom = 14.dp).testTag("event-title"))

            Line(R.drawable.ic_clock) {
                Text("All day", style = MaterialTheme.typography.bodyLarge, color = colors.onSurface, modifier = Modifier.weight(1f))
                Switch(
                    checked = allDay,
                    onCheckedChange = {
                        allDay = it
                        // A late start an hour long ends tomorrow; as a whole day it shouldn't become two.
                        if (it && end.toLocalDate() > start.toLocalDate() && Duration.between(start, end) < Duration.ofDays(1)) end = start.toLocalDate().atTime(end.toLocalTime())
                    },
                    colors = SwitchDefaults.colors(checkedTrackColor = colors.primary, checkedThumbColor = colors.onPrimary),
                )
            }
            When(start, allDay, { pickDate(start, ::setStart) }, { pickTime(start, ::setStart) })
            When(end, allDay, { pickDate(end, ::setEnd) }, { pickTime(end, ::setEnd) })
            Spacer(Modifier.height(8.dp))
            // All-day events belong to the date wherever you are, so they have no zone.
            if (!allDay) {
                Divider()
                Line(R.drawable.ic_globe, onClick = { choosing = Choosing.Zone }) {
                    Text("${city(zone)} (${gmt(zone, start)})", style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
                }
            }
            Divider()
            Line(R.drawable.ic_repeat, onClick = { choosing = Choosing.Repeat }) {
                Text(repeat.label, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
            }
            Divider()
            Line(R.drawable.ic_cal_month, onClick = { choosing = Choosing.Calendar }) {
                Dot(source.tint.color)
                Spacer(Modifier.width(12.dp))
                Text(source.label, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
            }
            Divider()
            // Every colour at once, in a row across the middle: one tap, no list to open.
            Row(
                Modifier.fillMaxWidth().padding(vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                EventTint.entries.forEach { t -> Swatch(t, on = t == tint) { tint = t } }
            }
            Divider()
            Line(R.drawable.ic_pin) {
                Field(place, { place = it }, "Add a place", MaterialTheme.typography.bodyLarge, Modifier.weight(1f))
            }
            Divider()
            reminders.forEachIndexed { i, r ->
                Line(if (i == 0) R.drawable.ic_bell else null) {
                    Text(reminderLabel(r), style = MaterialTheme.typography.bodyLarge, color = colors.onSurface, modifier = Modifier.weight(1f))
                    NuoIconButton(R.drawable.ic_close, "Remove ${reminderLabel(r).lowercase()}", { reminders = reminders - r }, Modifier.padding(end = 0.dp), tint = colors.onSurfaceVariant)
                }
            }
            run {
                Line(if (reminders.isEmpty()) R.drawable.ic_bell else null, onClick = { choosing = Choosing.Reminder }) {
                    Text("Add a notification", style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
                }
            }
            Divider()
            Line(R.drawable.ic_notes, top = true) {
                Field(notes, { notes = it }, "Add a description", MaterialTheme.typography.bodyLarge, Modifier.weight(1f).testTag("event-notes"), single = false)
            }
        }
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
private fun Swatch(t: EventTint, on: Boolean, onClick: () -> Unit) {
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
private fun Options(title: String, options: List<Option>, selected: Int, onPick: (Int) -> Unit, onBack: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxWidth().padding(bottom = 20.dp).testTag("options")) {
        Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 16.dp, top = 4.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            NuoIconButton(R.drawable.ic_back, "Back", onBack)
            Spacer(Modifier.width(4.dp))
            Text(title, style = MaterialTheme.typography.titleLarge, color = colors.onSurface)
        }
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
private fun CustomReminder(onAdd: (Int) -> Unit, onBack: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    var count by rememberSaveable { mutableStateOf(3) }
    var unit by rememberSaveable { mutableStateOf(ReminderUnit.Hours) }
    val minutes = count * unit.minutes
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxWidth().padding(bottom = 20.dp).testTag("custom-reminder"), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 16.dp, top = 4.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            NuoIconButton(R.drawable.ic_back, "Back", onBack)
            Spacer(Modifier.width(4.dp))
            Text("Custom notification", style = MaterialTheme.typography.titleLarge, color = colors.onSurface)
        }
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

/** A big round minus or plus, pressed in with a squish. */
@Composable
private fun Stepper(icon: Int, description: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val corner by animateDpAsState(if (pressed) 18.dp else 32.dp, bouncy(), label = "stepper")
    Box(
        Modifier
            .size(64.dp)
            .clip(RoundedCornerShape(corner))
            .background(colors.secondaryContainer)
            .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(icon), null, tint = colors.onSecondaryContainer.copy(alpha = if (enabled) 1f else 0.3f), modifier = Modifier.size(28.dp))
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
private fun ZoneList(selected: ZoneId, at: LocalDateTime, onPick: (ZoneId) -> Unit, onBack: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    var query by rememberSaveable { mutableStateOf("") }
    BackHandler(onBack = onBack)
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
    Column(Modifier.fillMaxWidth().height(640.dp).testTag("zone-list")) {
        Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 16.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            NuoIconButton(R.drawable.ic_back, "Back", onBack)
            Spacer(Modifier.width(4.dp))
            Text("Time zone", style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
        }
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
