package com.alayshoo.nuo.ui.health

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.health.HealthArea
import com.alayshoo.nuo.health.HealthState
import com.alayshoo.nuo.ui.theme.Poppins
import com.alayshoo.nuo.ui.theme.color

private val Inset = 12.dp
private val RowHeight = 52.dp
private val DrawerShape = RoundedCornerShape(topEnd = Inset + RowHeight / 2, bottomEnd = Inset + RowHeight / 2)
private val RowTitle = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 20.sp)
private val LabelStyle = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, lineHeight = 18.sp)

/**
 * The menu on the Health tab: what Nuo reads from each area, when it last
 * read, and the ways to share more or read again.
 */
@Composable
fun HealthDrawer(
    state: HealthState,
    onAllow: () -> Unit,
    onRefresh: () -> Unit,
    onOpenHealthConnect: () -> Unit,
    /** How the backup to the server stands, in a few words; null before anything was read. */
    syncLine: String? = null,
    onSync: () -> Unit = {},
    /** How reading Health Connect stands, when there's something to say: how much of the year is in, or why it's waiting. */
    note: String? = null,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val loaded = state as? HealthState.Loaded
    Column(
        modifier
            .clip(DrawerShape)
            .background(colors.surface)
            .padding(Inset),
    ) {
        Text("From Health Connect", style = LabelStyle, color = colors.primary, modifier = Modifier.padding(start = 14.dp, top = 8.dp, bottom = 8.dp))
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val data = loaded?.data
            HealthArea.entries.forEach { area ->
                val kinds = data?.metrics?.count { it.area == area && it != com.alayshoo.nuo.health.HealthMetric.Diastolic }?.plus(
                    when (area) {
                        HealthArea.Cycle -> if (data.cycle.isNotEmpty()) 1 else 0
                        else -> 0
                    },
                ) ?: 0
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .clip(CircleShape)
                        .background(colors.surfaceContainer)
                        .padding(start = 16.dp, end = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(width = 12.dp, height = 7.dp).clip(CircleShape).background(area.color.copy(alpha = if (kinds > 0) 1f else 0.3f)))
                    Spacer(Modifier.width(12.dp))
                    Text(area.label, style = RowTitle, color = if (kinds > 0) colors.onSurface else colors.onSurfaceVariant, modifier = Modifier.weight(1f), maxLines = 1)
                    Text(
                        if (kinds == 0) "Nothing yet" else "$kinds kind${if (kinds == 1) "" else "s"}",
                        style = MaterialTheme.typography.labelMedium, color = colors.onSecondaryContainer, maxLines = 1,
                    )
                }
            }
            loaded?.let {
                Text(
                    (if (it.data.readAt == java.time.Instant.EPOCH) (if (it.refreshing) "From your server, reading Health Connect." else "From your server.")
                    else "Read at ${clockLabel(it.data.readAt)}.") + (note?.let { " $it" } ?: "") + " Nuo only reads, and backs up to your own server.",
                    style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 8.dp),
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (syncLine != null) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(RowHeight)
                        .clip(CircleShape)
                        .background(colors.surfaceContainer)
                        .clickable(onClick = onSync)
                        .padding(start = 18.dp, end = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Sync", style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = colors.onSurface, modifier = Modifier.weight(1f))
                    Text(syncLine, style = MaterialTheme.typography.labelMedium, color = colors.onSecondaryContainer, maxLines = 1)
                }
            }
            if (state is HealthState.Loaded && state.partial || state == HealthState.NotAllowed) {
                Action(if (state == HealthState.NotAllowed) "Choose what to share" else "Share more with Nuo", primary = true, onClick = onAllow)
            }
            if (state is HealthState.Loaded) Action(if (state.refreshing) "Reading…" else "Read again", onClick = onRefresh)
            Action("Open Health Connect", onClick = onOpenHealthConnect)
        }
    }
}

@Composable
private fun Action(label: String, primary: Boolean = false, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .fillMaxWidth()
            .height(RowHeight)
            .clip(CircleShape)
            .background(if (primary) colors.primary else colors.surfaceContainer)
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = if (primary) colors.onPrimary else colors.onSurface)
    }
}
