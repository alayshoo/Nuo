package com.alayshoo.nuo.ui.calendar

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.components.NuoField
import com.alayshoo.nuo.ui.components.NuoIconButton
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.YearMonth
import java.time.temporal.ChronoUnit

/** Which picker is open under the start and end rows. */
private enum class Picking { None, StartDate, StartTime, EndDate, EndTime }

/**
 * A new event, rising over the calendar: a title, when it starts and ends
 * (or all day), its colour, which calendar, and where. Dates and times open
 * small pickers in place. Saving only adds it here for now.
 */
@Composable
internal fun AddEventSheet(draft: LocalDateTime?, today: LocalDate, onSave: (CalEvent) -> Unit, onDismiss: () -> Unit) {
    var last by remember { mutableStateOf(draft) }
    if (draft != null) last = draft
    BottomSheet(draft != null, onDismiss, "add-event") {
        val at = last ?: return@BottomSheet
        // A fresh form for each new draft.
        key(at) { Form(at, today, onSave, onDismiss) }
    }
}

@Composable
private fun Form(at: LocalDateTime, today: LocalDate, onSave: (CalEvent) -> Unit, onDismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    var title by rememberSaveable { mutableStateOf("") }
    var allDay by rememberSaveable { mutableStateOf(false) }
    var start by remember { mutableStateOf(at) }
    var end by remember { mutableStateOf(at.plusHours(1)) }
    var tint by rememberSaveable { mutableStateOf(EventTint.Pink) }
    var source by rememberSaveable { mutableStateOf(CalendarSource.Personal) }
    var place by rememberSaveable { mutableStateOf("") }
    var picking by remember { mutableStateOf(Picking.None) }
    fun pick(p: Picking) { picking = if (picking == p) Picking.None else p }
    // Moving the start carries the end with it; an end before the start pulls the start back.
    fun setStart(s: LocalDateTime) { end = s.plus(Duration.between(start, end)); start = s }
    fun setEnd(e: LocalDateTime) { end = e; if (end <= start && !(allDay && end.toLocalDate() == start.toLocalDate())) start = end.minusHours(1) }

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
                    ),
                )
            }
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            BasicTextField(
                value = title,
                onValueChange = { title = it },
                singleLine = true,
                textStyle = CalTitle.copy(fontSize = 26.sp, lineHeight = 34.sp, color = colors.onSurface),
                cursorBrush = SolidColor(colors.onSurface),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 10.dp).testTag("event-title"),
                decorationBox = { field ->
                    Box {
                        if (title.isEmpty()) Text("Add a title", style = CalTitle.copy(fontSize = 26.sp, lineHeight = 34.sp), color = colors.onSurfaceVariant)
                        field()
                    }
                },
            )
            Spacer(Modifier.height(6.dp))

            Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 20.dp).height(48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("All day", style = MaterialTheme.typography.bodyLarge, color = colors.onSurface, modifier = Modifier.weight(1f))
                Switch(
                    checked = allDay,
                    onCheckedChange = { allDay = it; if (it && picking in setOf(Picking.StartTime, Picking.EndTime)) picking = Picking.None },
                    colors = SwitchDefaults.colors(checkedTrackColor = colors.primary, checkedThumbColor = colors.onPrimary),
                )
            }
            WhenRow("Starts", start, allDay, today, picking == Picking.StartDate, picking == Picking.StartTime, { pick(Picking.StartDate) }, { pick(Picking.StartTime) })
            Pickers(picking == Picking.StartDate, picking == Picking.StartTime, start, today, ::setStart)
            WhenRow("Ends", end, allDay, today, picking == Picking.EndDate, picking == Picking.EndTime, { pick(Picking.EndDate) }, { pick(Picking.EndTime) })
            Pickers(picking == Picking.EndDate, picking == Picking.EndTime, end, today, ::setEnd)

            Label("Colour")
            Row(Modifier.padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                EventTint.entries.forEach { t ->
                    val on = t == tint
                    Box(
                        Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .border(2.dp, if (on) colors.onSurface else Color.Transparent, CircleShape)
                            .padding(5.dp)
                            .clip(CircleShape)
                            .background(t.color)
                            .clickable(role = Role.RadioButton) { tint = t }
                            .semantics { contentDescription = t.label },
                    )
                }
            }

            Label("Calendar")
            Row(Modifier.padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(CalendarSource.Personal, CalendarSource.Work).forEach { s ->
                    val on = s == source
                    Row(
                        Modifier
                            .height(40.dp)
                            .clip(CircleShape)
                            .background(if (on) colors.secondaryContainer else colors.surfaceContainer)
                            .clickable(role = Role.RadioButton) { source = s; tint = s.tint }
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(10.dp).clip(CircleShape).background(s.tint.color))
                        Spacer(Modifier.width(8.dp))
                        Text(s.label, style = MaterialTheme.typography.labelLarge, color = if (on) colors.onSurface else colors.onSecondaryContainer)
                    }
                }
            }

            Label("Place")
            NuoField(place, { place = it }, "Add a place", Modifier.padding(horizontal = 20.dp))
        }
    }
}

@Composable
private fun Label(text: String) {
    Text(
        text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 24.dp, top = 22.dp, bottom = 10.dp),
    )
}

/** "Starts   Tue, 15 Dec   11:00": the date and time are pills that open their pickers. */
@Composable
private fun WhenRow(
    label: String, at: LocalDateTime, allDay: Boolean, today: LocalDate,
    dateOpen: Boolean, timeOpen: Boolean, onDate: () -> Unit, onTime: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 20.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
        Pill(dayLabel(at.toLocalDate(), today), dateOpen, onDate)
        if (!allDay) {
            Spacer(Modifier.width(8.dp))
            Pill(hm(at.toLocalTime()), timeOpen, onTime)
        }
    }
}

@Composable
private fun Pill(text: String, open: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .height(40.dp)
            .clip(CircleShape)
            .background(if (open) colors.secondaryContainer else colors.surfaceContainer)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
    }
}

@Composable
private fun Pickers(dateOpen: Boolean, timeOpen: Boolean, at: LocalDateTime, today: LocalDate, onPick: (LocalDateTime) -> Unit) {
    val motion = MaterialTheme.motionScheme
    AnimatedVisibility(dateOpen, enter = expandVertically(motion.defaultSpatialSpec()) + fadeIn(), exit = shrinkVertically(motion.fastSpatialSpec()) + fadeOut()) {
        MiniMonth(at.toLocalDate(), today) { onPick(it.atTime(at.toLocalTime())) }
    }
    AnimatedVisibility(timeOpen, enter = expandVertically(motion.defaultSpatialSpec()) + fadeIn(), exit = shrinkVertically(motion.fastSpatialSpec()) + fadeOut()) {
        TimeStrip(at.toLocalTime()) { onPick(at.toLocalDate().atTime(it)) }
    }
}

/** A small month to pick a day from, with arrows to the months either side. */
@Composable
private fun MiniMonth(selected: LocalDate, today: LocalDate, onPick: (LocalDate) -> Unit) {
    val colors = MaterialTheme.colorScheme
    var month by remember { mutableStateOf(YearMonth.from(selected)) }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(colors.surfaceContainer)
            .padding(horizontal = 8.dp, vertical = 6.dp)
            .testTag("date-picker"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            NuoIconButton(R.drawable.ic_back, "Previous month", { month = month.minusMonths(1) })
            Text(
                monthName(month.atDay(1)) + if (month.year != today.year) " ${month.year}" else "",
                style = MaterialTheme.typography.titleSmall, color = colors.onSurface,
                textAlign = TextAlign.Center, modifier = Modifier.weight(1f),
            )
            NuoIconButton(R.drawable.ic_back, "Next month", { month = month.plusMonths(1) }, Modifier.rotate(180f))
        }
        Row {
            DayOfWeek.entries.forEach { d ->
                Text(
                    weekdayShort(LocalDate.of(2024, 1, 1).plusDays(d.ordinal.toLong())).take(2),
                    style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
                    textAlign = TextAlign.Center, modifier = Modifier.weight(1f),
                )
            }
        }
        val first = month.atDay(1).weekStart()
        val weeks = ((ChronoUnit.DAYS.between(first, month.atEndOfMonth()) / 7) + 1).toInt()
        for (w in 0 until weeks) {
            Row {
                for (i in 0 until 7) {
                    val d = first.plusDays(w * 7L + i)
                    val inMonth = d.month == month.month
                    val on = d == selected
                    Box(Modifier.weight(1f).height(40.dp), contentAlignment = Alignment.Center) {
                        if (inMonth) Box(
                            Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(if (on) colors.primary else Color.Transparent)
                                .border(if (d == today && !on) 1.5.dp else 0.dp, if (d == today && !on) colors.primary else Color.Transparent, CircleShape)
                                .clickable { onPick(d) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                "${d.dayOfMonth}", style = MaterialTheme.typography.labelLarge.copy(fontWeight = if (d == today || on) FontWeight.Bold else FontWeight.Medium),
                                color = if (on) colors.onPrimary else colors.onSurface,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Times through the day every quarter of an hour, scrolled to the chosen one. */
@Composable
private fun TimeStrip(selected: LocalTime, onPick: (LocalTime) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val times = remember { (0 until 96).map { LocalTime.MIDNIGHT.plusMinutes(it * 15L) } }
    val index = (selected.hour * 4 + selected.minute / 15)
    val list = rememberLazyListState(initialFirstVisibleItemIndex = (index - 2).coerceAtLeast(0))
    LazyRow(
        state = list,
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.testTag("time-picker"),
    ) {
        items(times.size) { i ->
            val t = times[i]
            val on = t == selected
            Box(
                Modifier
                    .height(40.dp)
                    .clip(CircleShape)
                    .background(if (on) colors.primary else colors.surfaceContainer)
                    .clickable { onPick(t) }
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(hm(t), style = MaterialTheme.typography.labelLarge, color = if (on) colors.onPrimary else colors.onSurface)
            }
        }
    }
}
