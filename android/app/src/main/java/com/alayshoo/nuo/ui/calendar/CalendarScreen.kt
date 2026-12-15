package com.alayshoo.nuo.ui.calendar

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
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
import com.alayshoo.nuo.ui.components.NuoTopBar
import com.alayshoo.nuo.ui.theme.NuoPalette
import com.alayshoo.nuo.ui.theme.Poppins
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

internal val CalTitle = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 20.sp, lineHeight = 26.sp)

/** An event's card colour: its tint, solid. */
@Composable
internal fun EventTint.fill(): Color = color

/** Text on an event's card: the cards are all light shades, so always a near-black. */
@Composable
internal fun EventTint.onFill(): Color = Color(0xFF141414)

/** The quieter second line on a card: the same colour, softened. */
@Composable
internal fun EventTint.onFillQuiet(): Color = onFill().copy(alpha = 0.82f)

/** A card for an event: filled with its colour, rounded. */
internal fun Modifier.eventBox(fill: Color, corner: androidx.compose.ui.unit.Dp) =
    clip(RoundedCornerShape(corner)).background(fill)

/**
 * The Calendar tab. A shell for now: the events are made up and kept in
 * memory, and nothing reaches the server. The menu picks the view; the title
 * follows the month in view; the pink button adds an event.
 */
@Composable
fun CalendarTab(
    view: CalendarView,
    onView: (CalendarView) -> Unit,
    events: List<CalEvent>,
    onAdd: (CalEvent) -> Unit,
    onDelete: (CalEvent) -> Unit,
    onOpenMenu: () -> Unit,
    today: LocalDate,
    now: LocalTime,
    /** The phone's time zone: new events start in it. */
    home: java.time.ZoneId,
    modifier: Modifier = Modifier,
) {
    // Where a view opens; the views report back what they show, so switching keeps the place.
    var anchor by rememberSaveable { mutableLongStateOf(today.toEpochDay()) }
    var focus by rememberSaveable { mutableLongStateOf(today.toEpochDay()) }
    // Bumped by Today, so the view starts over there even if the anchor didn't move.
    var jumps by rememberSaveable { mutableIntStateOf(0) }
    var draft by rememberSaveable { mutableStateOf<LocalDateTime?>(null) }
    var opened by rememberSaveable { mutableStateOf<Long?>(null) }
    // A view picked from the menu opens on the day the last one was showing.
    var shownView by rememberSaveable { mutableStateOf(view) }
    if (shownView != view) { anchor = focus; shownView = view }
    val focused = LocalDate.ofEpochDay(focus)
    val shown = events.firstOrNull { it.id == opened }

    fun switchTo(v: CalendarView, at: LocalDate) {
        focus = at.toEpochDay()
        onView(v)
    }

    Box(modifier.fillMaxSize().testTag("calendar")) {
        val bar = @Composable {
            NuoTopBar(
                title = monthName(focused) + if (focused.year != today.year) " ${focused.year}" else "",
                onOpenMenu = onOpenMenu,
                actions = { TodayButton(today) { anchor = today.toEpochDay(); focus = anchor; jumps++ } },
            )
        }
        val at = LocalDate.ofEpochDay(anchor)
        val onFocus: (LocalDate) -> Unit = { focus = it.toEpochDay() }
        val onOpen: (CalEvent) -> Unit = { opened = it.id }
        // The list scrolls under the bar's fade; the other views keep their own header over it.
        if (view != CalendarView.Agenda) bar()
        key(view, jumps, anchor) {
            when (view) {
                CalendarView.Agenda -> AgendaView(events, today, now, at, onFocus, onOpen)
                CalendarView.Month -> MonthView(events, today, at, onFocus, onPick = { switchTo(CalendarView.Day, it) })
                else -> TimeGridView(
                    view.days, events, today, now, at, onFocus, onOpen,
                    onCreate = { draft = it },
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

        EventSheet(shown, today, home, onDelete = { onDelete(it); opened = null }, onDismiss = { opened = null })
        AddEventSheet(draft, today, home, onSave = { onAdd(it); draft = null; focus = it.local(home).firstDay.toEpochDay(); anchor = focus }, onDismiss = { draft = null })
    }
}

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

/** The page behind a sheet: dimmed, and a tap on it closes the sheet. */
@Composable
internal fun Scrim(visible: Boolean, onDismiss: () -> Unit) {
    val motion = MaterialTheme.motionScheme
    AnimatedVisibility(visible, enter = fadeIn(motion.defaultEffectsSpec()), exit = fadeOut(motion.fastEffectsSpec())) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.32f))
                .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
        )
    }
}

/** A sheet rising from the bottom of the page, over a scrim. */
@Composable
internal fun BottomSheet(visible: Boolean, onDismiss: () -> Unit, tag: String, content: @Composable () -> Unit) {
    val motion = MaterialTheme.motionScheme
    BackHandler(enabled = visible, onBack = onDismiss)
    Box(Modifier.fillMaxSize()) {
        Scrim(visible, onDismiss)
        AnimatedVisibility(
            visible,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(motion.defaultSpatialSpec()) { it },
            exit = slideOutVertically(motion.fastSpatialSpec()) { it },
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .clickable(remember { MutableInteractionSource() }, indication = null) {}
                    .testTag(tag),
            ) {
                Box(
                    Modifier
                        .align(Alignment.CenterHorizontally)
                        .padding(top = 10.dp, bottom = 2.dp)
                        .size(36.dp, 4.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)),
                )
                content()
            }
        }
    }
}

/** An event, opened: what, when, where and which calendar. */
@Composable
private fun EventSheet(event: CalEvent?, today: LocalDate, home: java.time.ZoneId, onDelete: (CalEvent) -> Unit, onDismiss: () -> Unit) {
    // Kept through the closing slide, so the sheet doesn't empty as it leaves.
    var last by remember { mutableStateOf(event) }
    if (event != null) last = event
    val colors = MaterialTheme.colorScheme
    BottomSheet(event != null, onDismiss, "event") {
        val e = last ?: return@BottomSheet
        Column(Modifier.padding(start = 24.dp, end = 24.dp, top = 18.dp, bottom = 20.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Box(Modifier.padding(top = 7.dp).size(16.dp).clip(RoundedCornerShape(5.dp)).background(e.tint.color))
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(e.title, style = CalTitle.copy(fontSize = 22.sp, lineHeight = 28.sp), color = colors.onSurface)
                    Spacer(Modifier.height(4.dp))
                    Text(whenLong(e, today), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(18.dp))
            e.place?.let { DetailRow(R.drawable.ic_pin, it) }
            e.zone?.let { z ->
                // The times above are the phone's; here they are as the event's own zone reads them.
                val s = e.inOwnZone(e.start, home)
                val there = if (e.allDay || z.rules == home.rules) "" else
                    (if (s.toLocalDate() != e.start.toLocalDate()) "${weekdayShort(s.toLocalDate())} " else "") +
                        "${hm(s.toLocalTime())} – ${hm(e.inOwnZone(e.end, home).toLocalTime())}  ·  "
                DetailRow(R.drawable.ic_globe, "$there${city(z)} time  ·  ${gmt(z, s)}")
            }
            if (e.repeat != Repeat.Never) DetailRow(R.drawable.ic_repeat, e.repeat.label)
            e.reminders.forEach { DetailRow(R.drawable.ic_bell, reminderLabel(it)) }
            DetailRow(R.drawable.ic_cal_month, e.source.label)
            e.notes?.let { DetailRow(R.drawable.ic_notes, it) }
            Spacer(Modifier.height(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SheetPill("Delete", primary = false, modifier = Modifier.weight(1f)) { onDelete(e) }
                SheetPill("Done", primary = true, modifier = Modifier.weight(1f), onClick = onDismiss)
            }
        }
    }
}

/** "Tuesday, 15 December · 10:00 – 11:00", or the run of days for longer ones. */
private fun whenLong(e: CalEvent, today: LocalDate): String {
    fun d(x: LocalDate) = x.dayOfWeek.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH) +
        ", ${x.dayOfMonth} ${monthName(x)}" + if (x.year != today.year) " ${x.year}" else ""
    return when {
        e.allDay && e.multiDay -> "${dayLabel(e.firstDay, today)} – ${dayLabel(e.lastDay, today)}"
        e.allDay -> "${d(e.firstDay)}  ·  All day"
        e.multiDay -> "${dayLabel(e.firstDay, today)}, ${hm(e.start.toLocalTime())} – ${dayLabel(e.lastDay, today)}, ${hm(e.end.toLocalTime())}"
        else -> "${d(e.firstDay)}  ·  ${hm(e.start.toLocalTime())} – ${hm(e.end.toLocalTime())}"
    }
}

@Composable
private fun DetailRow(icon: Int, text: String) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.padding(vertical = 6.dp), verticalAlignment = Alignment.Top) {
        Icon(painterResource(icon), null, tint = colors.onSurfaceVariant, modifier = Modifier.padding(top = 3.dp).size(18.dp))
        Spacer(Modifier.width(14.dp))
        Text(text, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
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
