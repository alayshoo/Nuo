package com.alayshoo.nuo.ui.health

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.health.HealthArea
import com.alayshoo.nuo.health.HealthData
import com.alayshoo.nuo.health.HealthMetric
import com.alayshoo.nuo.health.HealthPeriod
import com.alayshoo.nuo.health.HealthRange
import com.alayshoo.nuo.health.HealthState
import com.alayshoo.nuo.health.figure
import com.alayshoo.nuo.health.hoursMinutes
import com.alayshoo.nuo.health.unitAfter
import com.alayshoo.nuo.ui.components.NuoButton
import com.alayshoo.nuo.ui.components.NuoTopBar
import com.alayshoo.nuo.ui.components.TopBarBottom
import com.alayshoo.nuo.ui.finance.ExpandMs
import com.alayshoo.nuo.ui.finance.LocalSharedTransition
import com.alayshoo.nuo.ui.finance.LocalViewAnimation
import com.alayshoo.nuo.ui.finance.SlidingToggle
import com.alayshoo.nuo.ui.finance.WidgetGrid
import com.alayshoo.nuo.ui.finance.expandKey
import com.alayshoo.nuo.ui.finance.expands
import com.alayshoo.nuo.ui.nuo.NuoBall
import com.alayshoo.nuo.ui.nuo.NuoMood
import com.alayshoo.nuo.ui.theme.NuoPalette
import com.alayshoo.nuo.ui.theme.Poppins
import com.alayshoo.nuo.ui.theme.onInk
import com.alayshoo.nuo.ui.theme.color
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

private val PageInset = 16.dp

/**
 * The Health tab: what Health Connect knows, on the same grid of widgets as
 * Finance, in cards a touch softer and coloured by area. Until Nuo may read
 * anything, it says what it needs and asks.
 */
@Composable
fun HealthTab(
    state: HealthState,
    widgets: List<HealthWidget>,
    onWidgets: (List<HealthWidget>) -> Unit,
    editing: Boolean,
    onEditing: (Boolean) -> Unit,
    onOpenMenu: () -> Unit,
    /** Asks Health Connect for read access. */
    onAllow: () -> Unit,
    /** Opens the store page for Health Connect, to install or update it. */
    onGetHealthConnect: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    when (state) {
        is HealthState.Loaded -> HealthViews(state.data, widgets, onWidgets, editing, onEditing, onOpenMenu, modifier)
        else -> HealthStatus(state, onOpenMenu, onAllow, onGetHealthConnect, onRetry, modifier)
    }
}

/** The home and an opened widget, one growing out of the other, as in Finance. */
@Composable
private fun HealthViews(
    data: HealthData,
    arranged: List<HealthWidget>,
    onWidgets: (List<HealthWidget>) -> Unit,
    editing: Boolean,
    onEditing: (Boolean) -> Unit,
    onOpenMenu: () -> Unit,
    modifier: Modifier,
) {
    var period by rememberSaveable { mutableStateOf(HealthPeriod.Month) }
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    var openCount by rememberSaveable { mutableIntStateOf(0) }
    val saved = rememberSaveableStateHolder()
    // Widgets with nothing behind them stay saved but aren't shown.
    val shown = remember(arranged, data) { arranged.filter { data.has(it.kind) } }
    val opened = open?.let { id -> shown.firstOrNull { it.id == id } }
    SharedTransitionLayout(modifier) {
        AnimatedContent(
            targetState = opened?.let { it.id to openCount },
            transitionSpec = { fadeIn(tween(ExpandMs / 2)) togetherWith fadeOut(tween(ExpandMs / 3)) },
            label = "health",
        ) { target ->
            saved.SaveableStateProvider(target?.let { "detail-${it.first}-${it.second}" } ?: "home") {
                CompositionLocalProvider(LocalSharedTransition provides this@SharedTransitionLayout, LocalViewAnimation provides this) {
                    val w = target?.let { (id, _) -> shown.firstOrNull { it.id == id } }
                    if (w == null) {
                        HealthHome(
                            data, shown,
                            onWidgets = { s -> onWidgets(s + arranged.filter { it !in shown && s.none { n -> n.id == it.id } }) },
                            editing = editing, onEditing = onEditing, onOpenMenu = onOpenMenu,
                            period = period, onPeriod = { period = it },
                            onOpen = { openCount++; open = it.id },
                        )
                    } else {
                        HealthDetail(
                            w, data, initialPeriod = period, onBack = { open = null },
                            modifier = Modifier
                                .expands(expandKey(w), RoundedCornerShape(28.dp))
                                .background(MaterialTheme.colorScheme.surface),
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun HealthHome(
    data: HealthData,
    widgets: List<HealthWidget>,
    onWidgets: (List<HealthWidget>) -> Unit,
    editing: Boolean,
    onEditing: (Boolean) -> Unit,
    onOpenMenu: () -> Unit,
    period: HealthPeriod,
    onPeriod: (HealthPeriod) -> Unit,
    onOpen: (HealthWidget) -> Unit,
    modifier: Modifier = Modifier,
) {
    val range = remember(data, period) { HealthRange(data, period) }
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    var adding by rememberSaveable { mutableStateOf(false) }
    var rootTop by remember { mutableFloatStateOf(0f) }
    BackHandler(enabled = editing) { onEditing(false) }

    BoxWithConstraints(modifier.fillMaxSize().onGloballyPositioned { rootTop = it.positionInRoot().y }) {
        val viewport = constraints.maxHeight.toFloat()
        Column(
            Modifier
                .fillMaxSize()
                .testTag("health")
                .verticalScroll(scroll)
                .padding(start = PageInset, end = PageInset, top = TopBarBottom, bottom = PageInset + 8.dp),
        ) {
            val zoom by animateFloatAsState(if (editing) 0.84f else 1f, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "zoom")
            val rest by animateFloatAsState(if (editing) 0.45f else 1f, MaterialTheme.motionScheme.defaultEffectsSpec(), label = "rest")
            Column(Modifier.zoomed { zoom }) {
                Column(Modifier.graphicsLayer { alpha = rest }) {
                    TodayCard(data)
                    Spacer(Modifier.height(14.dp))
                    SlidingToggle(HealthPeriod.entries.map { it.label }, period.ordinal) { onPeriod(HealthPeriod.entries[it]) }
                }
                Spacer(Modifier.height(14.dp))
                if (widgets.isEmpty() && !editing) {
                    Text(
                        "Nothing to show yet. Hold here to add widgets for what Health Connect has.",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().clickable { onEditing(true) }.padding(24.dp),
                    )
                }
                WidgetGrid(
                    widgets = widgets,
                    editing = editing,
                    onChange = onWidgets,
                    onStartEditing = { onEditing(true) },
                    onAdd = { adding = true },
                    onOpen = onOpen,
                    scrollBy = { scroll.scrollBy(it) },
                    viewportTop = { rootTop },
                    viewportHeight = viewport,
                    scale = { zoom },
                    look = HealthLook,
                ) { HealthWidgetBody(it, range) }
            }
        }
        NuoTopBar(title = if (editing) "Arrange widgets" else "Health", onOpenMenu = { onEditing(false); onOpenMenu() })
        AnimatedVisibility(
            editing,
            enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()) + scaleIn(MaterialTheme.motionScheme.fastSpatialSpec(), initialScale = 0.8f),
            exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) + scaleOut(MaterialTheme.motionScheme.fastSpatialSpec(), targetScale = 0.8f),
            modifier = Modifier.align(Alignment.TopEnd).padding(top = 10.dp, end = 16.dp),
        ) {
            Text(
                "Done",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary)
                    .clickable { onEditing(false) }
                    .padding(horizontal = 20.dp, vertical = 12.dp),
            )
        }
        AddHealthWidgetSheet(
            visible = adding,
            data = data,
            onDismiss = { adding = false },
            onAdd = { kind ->
                adding = false
                val (w, h) = kind.defaultSize
                onWidgets(widgets + HealthWidget("h${System.currentTimeMillis()}", kind, w, h))
                scope.launch {
                    kotlinx.coroutines.delay(350)
                    scroll.animateScrollTo(scroll.maxValue)
                }
            },
        )
    }
}

/** Drawn scaled about its top centre, taking only the scaled height: the page zooms out while arranging. */
private fun Modifier.zoomed(scale: () -> Float) = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    val s = scale()
    layout(placeable.width, (placeable.height * s).roundToInt()) {
        placeable.placeWithLayer(0, 0) {
            scaleX = s
            scaleY = s
            transformOrigin = TransformOrigin(0.5f, 0f)
        }
    }
}

private val TodayFigure = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 22.sp, lineHeight = 28.sp)
private val todayDate = DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.UK)

/** One of Today's three: which area, the figure and its unit, and when. */
private data class Glance(val area: HealthArea, val label: String, val figure: String, val unit: String, val note: String)

/** Today at a glance, on Nuo's ink like Finance's net worth: last night, steps so far, the heart at rest. */
@Composable
private fun TodayCard(data: HealthData) {
    val onCard = NuoPalette.Canvas
    val glances = remember(data) { glances(data) }
    Column(
        Modifier
            .fillMaxWidth()
            .testTag("today")
            .clip(RoundedCornerShape(32.dp))
            .background(NuoPalette.Ink)
            .padding(horizontal = 22.dp, vertical = 20.dp),
    ) {
        Text("Today", style = MaterialTheme.typography.labelLarge, color = onCard.copy(alpha = 0.75f))
        Text(todayDate.format(data.today), style = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 26.sp, lineHeight = 32.sp), color = onCard)
        Spacer(Modifier.height(16.dp))
        if (glances.isEmpty()) {
            Text("Nothing recorded today yet.", style = MaterialTheme.typography.bodyMedium, color = onCard.copy(alpha = 0.75f))
        } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            glances.forEach { g ->
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(width = 10.dp, height = 6.dp).clip(CircleShape).background(g.area.onInk))
                        Spacer(Modifier.width(6.dp))
                        Text(g.label, style = MaterialTheme.typography.labelMedium, color = onCard.copy(alpha = 0.75f), maxLines = 1)
                    }
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(g.figure, style = TodayFigure, color = onCard, maxLines = 1)
                        if (g.unit.isNotEmpty()) Text(" " + g.unit, style = MaterialTheme.typography.labelMedium, color = onCard.copy(alpha = 0.7f), modifier = Modifier.padding(bottom = 4.dp))
                    }
                    Text(g.note, style = MaterialTheme.typography.labelSmall, color = g.area.onInk, maxLines = 1)
                }
            }
        }
    }
}

/** Up to three of: last night's sleep, today's steps, the latest resting heart rate; others fill in where those are missing. */
private fun glances(data: HealthData): List<Glance> {
    val out = mutableListOf<Glance>()
    data.lastNight?.let { out += Glance(HealthArea.Sleep, "Sleep", hoursMinutes(it.asleep), "", "last night") }
    fun day(metric: HealthMetric, label: String, todayNote: String) {
        val v = data.latest(metric) ?: return
        if (v.date.isBefore(data.today.minusDays(6))) return
        out += Glance(metric.area, label, metric.figure(v.value), metric.unitAfter(v.value).takeIf { it != "steps" }.orEmpty(), if (v.date == data.today) todayNote else if (v.date == data.today.minusDays(1)) "yesterday" else dayLabel(v.date, data.today))
    }
    day(HealthMetric.Steps, "Steps", "so far")
    day(HealthMetric.RestingHeartRate, "Resting", "today")
    if (out.size < 3) day(HealthMetric.HeartRate, "Heart rate", "today")
    if (out.size < 3) day(HealthMetric.ActiveEnergy, "Active", "so far")
    if (out.size < 3) day(HealthMetric.Weight, "Weight", "today")
    return out.take(3)
}

/** Before there's anything to show: Health Connect missing, not yet allowed, or a read that failed. */
@Composable
private fun HealthStatus(state: HealthState, onOpenMenu: () -> Unit, onAllow: () -> Unit, onGet: () -> Unit, onRetry: () -> Unit, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Box(modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().padding(horizontal = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            NuoBall(if (state == HealthState.Checking) NuoMood.Working else NuoMood.Idle, size = 52.dp, seed = 5)
            Spacer(Modifier.height(28.dp))
            val (title, body) = when (state) {
                HealthState.Checking -> "Looking for Health Connect" to "Where your phone and watch keep what they record."
                is HealthState.Unavailable ->
                    if (state.updateNeeded) "Health Connect needs an update" to "Update it from the Play Store, then come back here."
                    else "Health Connect isn't on this phone" to "It's where apps and watches keep steps, sleep, heart rate and the rest. Install it, then come back here."
                HealthState.NotAllowed -> "Your health, in one place" to "Nuo can read what Health Connect already knows: activity, heart, sleep, body, vitals, nutrition and more. It only reads, and for now nothing leaves your phone."
                is HealthState.Failed -> "Couldn't read Health Connect" to state.message
                is HealthState.Loaded -> "" to ""
            }
            Text(title, style = MaterialTheme.typography.titleLarge, color = colors.onSurface, textAlign = TextAlign.Center)
            Spacer(Modifier.height(8.dp))
            Text(body, style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer, textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 340.dp))
            if (state == HealthState.NotAllowed) {
                Spacer(Modifier.height(22.dp))
                AreaDots()
            }
            val action = when (state) {
                is HealthState.Unavailable -> (if (state.updateNeeded) "Update Health Connect" else "Get Health Connect") to onGet
                HealthState.NotAllowed -> "Choose what to share" to onAllow
                is HealthState.Failed -> "Try again" to onRetry
                else -> null
            }
            action?.let { (label, go) ->
                Spacer(Modifier.height(28.dp))
                NuoButton(label, go, Modifier.widthIn(max = 260.dp).fillMaxWidth())
            }
        }
        NuoTopBar(title = "Health", onOpenMenu = onOpenMenu)
    }
}

/** The areas, each in its colour: what there is to share. */
@Composable
private fun AreaDots() {
    val areas = HealthArea.entries
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        areas.chunked(4).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { a -> AreaChip(a) }
            }
        }
    }
}

@Composable
internal fun AreaChip(area: HealthArea, modifier: Modifier = Modifier) {
    val c = area.color
    Row(
        modifier
            .clip(CircleShape)
            .background(c.copy(alpha = 0.12f))
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(c))
        Spacer(Modifier.width(6.dp))
        Text(area.label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
    }
}
