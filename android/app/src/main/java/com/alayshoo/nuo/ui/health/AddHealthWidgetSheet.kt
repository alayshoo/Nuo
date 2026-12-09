package com.alayshoo.nuo.ui.health

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.health.HealthArea
import com.alayshoo.nuo.health.HealthData
import com.alayshoo.nuo.health.HealthMetric
import com.alayshoo.nuo.health.format
import com.alayshoo.nuo.health.hoursMinutes
import com.alayshoo.nuo.ui.theme.color

/** One line in the picker: a special widget, or a metric that can be a figure or a chart. */
private sealed interface Pick {
    val area: HealthArea
    data class Special(val kind: HealthWidgetKind, val note: String) : Pick { override val area get() = kind.area }
    data class Metric(val metric: HealthMetric, val note: String) : Pick { override val area get() = metric.area }
}

/**
 * The widget picker, rising over the page: everything Health Connect has
 * data for, by area. Metrics come as a figure or a chart.
 */
@Composable
fun AddHealthWidgetSheet(visible: Boolean, data: HealthData, onAdd: (HealthWidgetKind) -> Unit, onDismiss: () -> Unit) {
    val motion = MaterialTheme.motionScheme
    BackHandler(enabled = visible, onBack = onDismiss)
    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(visible, enter = fadeIn(motion.defaultEffectsSpec()), exit = fadeOut(motion.fastEffectsSpec())) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.32f))
                    .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
            )
        }
        AnimatedVisibility(
            visible,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(motion.defaultSpatialSpec()) { it },
            exit = slideOutVertically(motion.fastSpatialSpec()) { it },
        ) {
            SheetContent(data, onAdd)
        }
    }
}

private fun picks(data: HealthData): List<Pair<HealthArea, List<Pick>>> {
    val out = mutableListOf<Pick>()
    data.lastNight?.let { out += Pick.Special(HealthWidgetKind.LastNight, "${hoursMinutes(it.asleep)}, stage by stage") }
    if (data.has(HealthMetric.Systolic)) out += Pick.Special(HealthWidgetKind.BloodPressure, "Systolic over diastolic")
    if (data.workouts.isNotEmpty()) out += Pick.Special(HealthWidgetKind.Workouts, "${data.workouts.size} this year")
    if (data.cycle.isNotEmpty()) out += Pick.Special(HealthWidgetKind.Cycle, "The last four weeks")
    data.metrics.filter { it != HealthMetric.Systolic && it != HealthMetric.Diastolic }.forEach { m ->
        val v = data.latest(m)!!
        out += Pick.Metric(m, "${m.format(v.value)}  ·  ${dayLabel(v.date, data.today)}")
    }
    return HealthArea.entries.mapNotNull { a -> out.filter { it.area == a }.takeIf { it.isNotEmpty() }?.let { a to it } }
}

@Composable
private fun SheetContent(data: HealthData, onAdd: (HealthWidgetKind) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val groups = remember(data) { picks(data) }
    Column(
        Modifier
            .fillMaxWidth()
            .fillMaxHeight(0.82f)
            .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
            .background(colors.surface)
            .clickable(remember { MutableInteractionSource() }, indication = null) {}
            .testTag("add-health-widget"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.padding(top = 10.dp, bottom = 2.dp).size(36.dp, 4.dp).clip(CircleShape).background(colors.onSurfaceVariant.copy(alpha = 0.4f)))
        Text(
            "Add a widget", style = MaterialTheme.typography.titleMedium, color = colors.onSurface,
            modifier = Modifier.fillMaxWidth().padding(start = 24.dp, top = 14.dp, bottom = 2.dp),
        )
        Text(
            "Everything Health Connect has data for.", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth().padding(start = 24.dp, bottom = 6.dp),
        )
        LazyColumn(contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 24.dp)) {
            groups.forEach { (area, rows) ->
                item(key = "area-${area.name}") {
                    AreaChip(area, Modifier.padding(start = 8.dp, top = 14.dp, bottom = 6.dp))
                }
                items(rows, key = { p -> when (p) { is Pick.Special -> "s-${p.kind}"; is Pick.Metric -> "m-${p.metric.key}" } }) { p ->
                    when (p) {
                        is Pick.Special -> PickRow(p.kind.title, p.note, area) { Choice("Add") { onAdd(p.kind) } }
                        is Pick.Metric -> PickRow(p.metric.label, p.note, area) {
                            Choice("Figure") { onAdd(HealthWidgetKind.Stat(p.metric)) }
                            Spacer(Modifier.width(6.dp))
                            Choice("Chart") { onAdd(HealthWidgetKind.Trend(p.metric)) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PickRow(title: String, note: String, area: HealthArea, actions: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(width = 4.dp, height = 30.dp).clip(CircleShape).background(area.color.copy(alpha = 0.6f)))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(note, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        actions()
    }
}

@Composable
private fun Choice(label: String, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Text(
        label,
        style = MaterialTheme.typography.labelLarge,
        color = colors.onSecondaryContainer,
        modifier = Modifier
            .clip(CircleShape)
            .background(colors.surfaceContainer)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    )
}
