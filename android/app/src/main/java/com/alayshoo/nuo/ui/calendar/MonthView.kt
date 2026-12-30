package com.alayshoo.nuo.ui.calendar

import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.ui.components.TopBarHeight
import com.alayshoo.nuo.ui.theme.NuoPalette
import com.alayshoo.nuo.ui.theme.Poppins
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit

private const val Pages = 2401
private const val Middle = Pages / 2
private val Chip = 17.dp
private val ChipGap = 2.dp

private val CellNumber = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, lineHeight = 16.sp)

/**
 * A month as a grid of weeks, Monday first. Each day shows as many of its
 * events as fit, then how many more; a tap on a day opens it.
 */
@Composable
internal fun MonthView(
    events: List<CalEvent>,
    today: LocalDate,
    anchor: LocalDate,
    /** Bumped by the Today button: the months glide back to this one. */
    jumps: Int,
    onFocus: (LocalDate) -> Unit,
    onPick: (LocalDate) -> Unit,
    /** Opens an event tapped in a wide enough cell; without it, the tap is the day's. */
    onOpen: ((CalEvent) -> Unit)? = null,
    /** Room at the foot for the add button, so it never covers a day. */
    foot: Dp = 84.dp,
) {
    val base = YearMonth.from(anchor)
    val pager = rememberPagerState(initialPage = Middle) { Pages }
    fun month(page: Int) = base.plusMonths((page - Middle).toLong())
    val seen = remember { jumps }
    // Once Today is tapped, its month is on today again, not on the day it was opened on.
    var home by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(jumps) {
        if (jumps == seen) return@LaunchedEffect
        home = true
        pager.animateScrollToPage(Middle + ChronoUnit.MONTHS.between(base, YearMonth.from(today)).toInt(), animationSpec = spring(stiffness = Spring.StiffnessLow))
        // Already on its page, nothing below would say so.
        onFocus(today)
    }
    LaunchedEffect(pager.currentPage) {
        val m = month(pager.currentPage)
        onFocus(if (home && YearMonth.from(today) == m) today else if (pager.currentPage == Middle) anchor else if (YearMonth.from(today) == m) today else m.atDay(1))
    }
    Column(Modifier.fillMaxSize().padding(top = TopBarHeight)) {
        Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal = 4.dp, vertical = 6.dp)) {
            DayOfWeek.entries.forEach { d ->
                Text(
                    weekdayShort(LocalDate.of(2024, 1, 1).plusDays(d.ordinal.toLong())),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
        }
        // One function for as long as the month is up: a new one would compose every day again.
        val picked by androidx.compose.runtime.rememberUpdatedState(onPick)
        val pick = remember { { d: LocalDate -> picked(d) } }
        HorizontalPager(pager, Modifier.fillMaxSize().testTag("month"), beyondViewportPageCount = 0) { page ->
            MonthPage(month(page), events, today, foot, pick, onOpen)
        }
    }
}

@Composable
private fun MonthPage(month: YearMonth, events: List<CalEvent>, today: LocalDate, foot: Dp, onPick: (LocalDate) -> Unit, onOpen: ((CalEvent) -> Unit)?) {
    val first = month.atDay(1).weekStart()
    val weeks = ((ChronoUnit.DAYS.between(first, month.atEndOfMonth()) / 7) + 1).toInt()
    val days = remember(events, month) { events.byDay(first, first.plusDays(weeks * 7L - 1)) }
    val line = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
    Column(Modifier.fillMaxSize().padding(start = 4.dp, end = 4.dp, bottom = foot)) {
        for (w in 0 until weeks) {
            Row(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .drawBehind { drawLine(line, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx()) },
            ) {
                for (i in 0 until 7) {
                    val d = first.plusDays(w * 7L + i)
                    MonthCell(d, d.month == month.month, days[d].orEmpty(), today, Modifier.weight(1f).fillMaxHeight(), onOpen) { onPick(d) }
                }
            }
        }
    }
}

@Composable
private fun MonthCell(day: LocalDate, inMonth: Boolean, events: List<CalEvent>, today: LocalDate, modifier: Modifier, onOpen: ((CalEvent) -> Unit)?, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val isToday = day == today
    Column(
        modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick).padding(horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.padding(top = 4.dp, bottom = 3.dp).size(24.dp).clip(CircleShape).background(if (isToday) NuoPalette.Pink else Color.Transparent),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "${day.dayOfMonth}", style = CellNumber,
                color = when {
                    isToday -> NuoPalette.Ink
                    inMonth -> colors.onSurface
                    else -> colors.onSurfaceVariant.copy(alpha = 0.6f)
                },
            )
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            // A cell this wide has room for a readable line, with the time.
            val wide = maxWidth >= 110.dp
            val chip = if (wide) 21.dp else Chip
            val text = MaterialTheme.typography.labelSmall.let { if (wide) it.copy(fontSize = 12.sp, lineHeight = 15.sp) else it.copy(fontSize = 10.sp, lineHeight = 12.sp) }
            val fit = ((maxHeight + ChipGap) / (chip + ChipGap)).toInt().coerceAtLeast(0)
            val shown = if (events.size > fit) (fit - 1).coerceAtLeast(0) else events.size
            Column(verticalArrangement = Arrangement.spacedBy(ChipGap)) {
                events.take(shown).forEach { e ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(chip)
                            .graphicsLayer { alpha = (if (inMonth) 1f else 0.45f) * (if (e.done) 0.5f else 1f) }
                            .calCard(e, 5.dp)
                            .then(if (wide && onOpen != null) Modifier.clickable { onOpen(e) } else Modifier)
                            .padding(horizontal = if (wide) 7.dp else if (e.task) 5.dp else 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            e.title, style = text.copy(textDecoration = if (e.done) androidx.compose.ui.text.style.TextDecoration.LineThrough else null),
                            color = e.ink(), maxLines = 1, overflow = if (wide) TextOverflow.Ellipsis else TextOverflow.Clip, softWrap = false,
                            modifier = if (wide) Modifier.weight(1f) else Modifier,
                        )
                        if (wide && !e.allDay && !e.multiDay) Text(hm(e.start.toLocalTime()), style = text, color = e.ink().copy(alpha = 0.7f), modifier = Modifier.padding(start = 4.dp))
                    }
                }
                if (events.size > shown) Text(
                    "+${events.size - shown}" + if (wide) " more" else "", style = text,
                    color = colors.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp),
                )
            }
        }
    }
}
