package com.alayshoo.nuo.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.calendar.Cal
import com.alayshoo.nuo.ui.calendar.CalendarView
import com.alayshoo.nuo.ui.theme.Poppins

private val Inset = 12.dp
private val RowHeight = 52.dp
private val DrawerShape = RoundedCornerShape(topEnd = Inset + RowHeight / 2, bottomEnd = Inset + RowHeight / 2)
private val TileTitle = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 20.sp)
private val LabelStyle = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, lineHeight = 18.sp)

private val CalendarView.icon: Int
    get() = when (this) {
        CalendarView.Agenda -> R.drawable.ic_cal_agenda
        CalendarView.Day -> R.drawable.ic_cal_day
        CalendarView.ThreeDays -> R.drawable.ic_cal_3day
        CalendarView.Week -> R.drawable.ic_cal_week
        CalendarView.Month -> R.drawable.ic_cal_month
    }

/**
 * The menu behind the burger on the Calendar tab: the views, as in the other
 * menus' page rows, then the calendars, each of which can be hidden.
 */
@Composable
fun CalendarDrawer(
    view: CalendarView,
    onView: (CalendarView) -> Unit,
    calendars: List<Cal>,
    onToggle: (Cal) -> Unit,
    /** Opens the calendars page, to add, change or remove one. */
    onManage: () -> Unit,
    modifier: Modifier = Modifier,
    /** A fetch or change that didn't work, in words for the user. */
    notice: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier
            .clip(DrawerShape)
            .background(colors.surface)
            // With many calendars the list outgrows the menu, and Manage is at its end.
            .verticalScroll(rememberScrollState())
            .padding(Inset),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            CalendarView.entries.forEach { v ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(RowHeight)
                        .clip(CircleShape)
                        .background(if (v == view) colors.secondaryContainer else colors.surfaceContainer)
                        .selectable(v == view, role = Role.Tab) { onView(v) }
                        .padding(start = 16.dp, end = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(painterResource(v.icon), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(14.dp))
                    Text(v.label, style = TileTitle, color = colors.onSurface, modifier = Modifier.weight(1f), maxLines = 1)
                }
            }
        }
        if (notice != null) {
            Text(
                notice, style = MaterialTheme.typography.bodyMedium, color = colors.error,
                modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 16.dp),
            )
        }
        Text(
            "Calendars", style = LabelStyle, color = colors.primary,
            modifier = Modifier.padding(start = 14.dp, top = 22.dp, bottom = 6.dp),
        )
        calendars.forEach { s ->
            val on = !s.hidden
            val tint = s.tint.color
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(CircleShape)
                    .toggleable(on, role = Role.Checkbox) { onToggle(s) }
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(20.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (on) tint else Color.Transparent)
                        .border(2.dp, tint, RoundedCornerShape(6.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (on) Icon(painterResource(R.drawable.ic_check), null, tint = if (s.holidaysOf != null) s.tint.ink else colors.surface, modifier = Modifier.size(14.dp))
                }
                Spacer(Modifier.width(14.dp))
                Text(
                    s.name, style = MaterialTheme.typography.bodyLarge,
                    color = if (on) colors.onSurface else colors.onSurfaceVariant,
                    maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                val country = s.holidaysOf
                if (country != null) Text(com.alayshoo.nuo.ui.calendar.flag(country), style = MaterialTheme.typography.bodyMedium)
                else if (s.readOnly) Icon(painterResource(R.drawable.ic_link), "From a link", tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
            }
        }
        Row(
            Modifier
                .padding(top = 8.dp)
                .fillMaxWidth()
                .height(RowHeight)
                .clip(CircleShape)
                .background(colors.surfaceContainer)
                .clickable(role = Role.Button, onClick = onManage)
                .padding(start = 16.dp, end = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_settings), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(14.dp))
            Text("Manage calendars", style = TileTitle, color = colors.onSurface, modifier = Modifier.weight(1f), maxLines = 1)
        }
    }
}
