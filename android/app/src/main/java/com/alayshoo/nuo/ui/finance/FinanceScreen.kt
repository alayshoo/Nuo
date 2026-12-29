package com.alayshoo.nuo.ui.finance

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.graphics.TransformOrigin
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.finance.Analytics
import com.alayshoo.nuo.finance.Ledger
import com.alayshoo.nuo.finance.Period
import com.alayshoo.nuo.finance.money
import com.alayshoo.nuo.finance.moneyDelta
import com.alayshoo.nuo.finance.percent
import com.alayshoo.nuo.server.LedgerSync
import com.alayshoo.nuo.ui.components.NuoTopBar
import com.alayshoo.nuo.ui.components.TopBarBottom
import com.alayshoo.nuo.ui.theme.NuoPalette
import com.alayshoo.nuo.ui.theme.Poppins

/** Space around the page and between widgets. */
private val PageInset = 16.dp
private val GridGap = 10.dp
private const val Columns = 4

private val CardCorner = 24.dp

private val NetWorthStyle = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.ExtraBold, fontSize = 40.sp, lineHeight = 46.sp)

/**
 * The Finance tab: net worth up top, the range every chart follows, then the
 * user's own grid of widgets.
 */
@Composable
fun FinanceScreen(
    modifier: Modifier = Modifier,
    onOpenMenu: () -> Unit = {},
    ledger: Ledger,
    widgets: List<Widget> = DefaultWidgets,
    onWidgets: (List<Widget>) -> Unit = {},
    editing: Boolean = false,
    onEditing: (Boolean) -> Unit = {},
    period: Period = Period.Year,
    onPeriod: (Period) -> Unit = {},
    onOpen: (Widget) -> Unit = {},
    sync: LedgerSync = LedgerSync.Synced,
    onSync: () -> Unit = {},
    /** Why the last sync failed, and when the ledger on screen came from the server. */
    syncProblem: String? = null,
    ledgerAsOf: Long? = null,
) {
    val data = ledger.analytics(period)
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    var adding by rememberSaveable { mutableStateOf(false) }
    var explaining by rememberSaveable { mutableStateOf(false) }
    // Synced meanwhile: the explanation closes, and a later failure doesn't open it by itself.
    androidx.compose.runtime.LaunchedEffect(syncProblem) { if (syncProblem == null) explaining = false }
    var rootTop by remember { mutableFloatStateOf(0f) }

    BackHandler(enabled = editing) { onEditing(false) }

    BoxWithConstraints(modifier.fillMaxSize().onGloballyPositioned { rootTop = it.positionInRoot().y }) {
        val viewport = constraints.maxHeight.toFloat()
        Column(
            Modifier
                .fillMaxSize()
                .testTag("finance")
                .verticalScroll(scroll)
                .padding(start = PageInset, end = PageInset, top = TopBarBottom, bottom = PageInset + 8.dp),
        ) {
            // While editing, the page zooms out, leaving margins to scroll by, and the fixed parts step back.
            val zoom by animateFloatAsState(if (editing) EditZoom else 1f, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "zoom")
            val rest by animateFloatAsState(if (editing) 0.45f else 1f, MaterialTheme.motionScheme.defaultEffectsSpec(), label = "rest")
            Column(Modifier.zoomed { zoom }) {
                Column(Modifier.graphicsLayer { alpha = rest }) {
                    NetWorthCard(data, enabled = !editing, onOpen = { onOpen(NetWorthWidget) })
                    Spacer(Modifier.height(14.dp))
                    PeriodToggle(period, onPeriod)
                }
                Spacer(Modifier.height(14.dp))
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
                ) { WidgetBody(it, data) }
            }
        }
        NuoTopBar(
            title = if (editing) "Arrange widgets" else "Finance",
            onOpenMenu = { onEditing(false); onOpenMenu() },
            // While arranging, Done takes this corner.
            // The warning opens what went wrong; otherwise a tap syncs again.
            actions = { if (!editing) SyncBadge(sync, { if (sync == LedgerSync.Failed && syncProblem != null) explaining = true else onSync() }, Modifier.offset(x = 10.dp)) },
        )

        AnimatedVisibility(
            editing,
            enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()) + scaleIn(MaterialTheme.motionScheme.fastSpatialSpec(), initialScale = 0.8f),
            exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) + scaleOut(MaterialTheme.motionScheme.fastSpatialSpec(), targetScale = 0.8f),
            modifier = Modifier.align(Alignment.TopEnd).padding(top = 2.dp, end = 16.dp),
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
        SyncProblem(explaining && syncProblem != null, syncProblem, ledgerAsOf, onRetry = onSync, onDismiss = { explaining = false })
        AddWidgetSheet(
            visible = adding,
            ledger = ledger,
            onDismiss = { adding = false },
            onAdd = { kind ->
                adding = false
                val (w, h) = kind.defaultSize
                onWidgets(widgets + Widget("w${System.currentTimeMillis()}", kind, w, h))
                // Show where it landed: the end of the grid.
                scope.launch {
                    kotlinx.coroutines.delay(350)
                    scroll.animateScrollTo(scroll.maxValue)
                }
            },
        )
    }

}

/** How far the page zooms out while arranging widgets. */
private const val EditZoom = 0.84f

/**
 * Draws the content scaled about its top centre, and takes up only the
 * scaled height, so the page scrolls over what is actually drawn. Touches
 * land where they look like they land.
 */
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

/** The total, how it moved over the range, and its line, on the app's ink. */
@Composable
private fun NetWorthCard(data: Analytics, enabled: Boolean, onOpen: () -> Unit) {
    // Nuo's ink in both themes, like Nuo's own colours; text in the light canvas colour.
    val onCard = NuoPalette.Canvas
    val change = data.netWorthChange
    val start = data.netWorthNow - change
    // Tapped, it opens like any widget: the card grows into its page. Pressed, it gives a little.
    var pressed by remember { mutableStateOf(false) }
    val press by animateFloatAsState(if (pressed) 1f else 0f, MaterialTheme.motionScheme.fastSpatialSpec(), label = "press")
    val shape = RoundedCornerShape(CardCorner + 4.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .graphicsLayer { val k = 1f - 0.02f * press; scaleX = k; scaleY = k }
            .testTag("net-worth")
            // While widgets are being arranged the card stays put.
            .pointerInput(enabled) {
                if (enabled) detectTapGestures(
                    onPress = { pressed = true; tryAwaitRelease(); pressed = false },
                    onTap = { onOpen() },
                )
            }
            .semantics { if (enabled) onClick(label = "Open net worth") { onOpen(); true } }
            .expands(expandKey(NetWorthWidget), shape)
            .clip(shape)
            .background(NuoPalette.Ink)
            .padding(top = 20.dp, bottom = 16.dp),
    ) {
        Column(Modifier.padding(horizontal = 22.dp)) {
            Text("Net worth", style = MaterialTheme.typography.labelLarge, color = onCard.copy(alpha = 0.75f))
            Text(money(data.netWorthNow), style = NetWorthStyle, color = onCard)
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${moneyDelta(change)}  ·  ${if (start != 0.0) percent(change / start) else "—"}",
                    style = MaterialTheme.typography.labelLarge,
                    color = onCard,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(onCard.copy(alpha = 0.12f))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(sinceLabel(data.period), style = MaterialTheme.typography.labelMedium, color = onCard.copy(alpha = 0.75f))
            }
        }
        Spacer(Modifier.height(14.dp))
        // Nuo's pink: the one place the brand colour carries data.
        LineChart(
            listOf(data.netWorth.map { it.value }),
            listOf(NuoPalette.Pink),
            Modifier.fillMaxWidth().height(72.dp).padding(horizontal = 14.dp),
        )
    }
}

internal fun sinceLabel(p: Period) = when (p) {
    Period.All -> "since you started"
    Period.Year -> "over the last year"
    Period.YearToDate -> "this year"
    Period.SixMonths -> "over six months"
    Period.ThreeMonths -> "over three months"
    Period.LastMonth -> "last month"
}

/** All, 1Y, YTD, 6M, 3M on a track; the chosen one sits on a raised pill that slides between them. */
@Composable
internal fun PeriodToggle(selected: Period, onSelect: (Period) -> Unit) =
    SlidingToggle(Period.choices.map { it.label }, Period.choices.indexOf(selected)) { onSelect(Period.choices[it]) }

/** Choices on a track; the chosen one sits on a raised pill that slides between them. */
@Composable
internal fun SlidingToggle(labels: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(CircleShape)
            .background(colors.surfaceContainer)
            .padding(4.dp),
    ) {
        val slot = maxWidth / labels.size
        val x by animateDpAsState(slot * selected, motion.fastSpatialSpec(), label = "period")
        Box(
            Modifier
                .offset(x = x)
                .width(slot)
                .fillMaxHeight()
                .shadow(2.dp, CircleShape, ambientColor = Color.Black.copy(alpha = 0.08f), spotColor = Color.Black.copy(alpha = 0.12f))
                // In the dark a raised box is barely lighter than the track; a track's colour stands out.
                .background(if (colors.surface.luminance() < 0.5f) colors.surfaceContainerHighest else colors.surfaceContainerHigh),
        )
        Row(Modifier.fillMaxSize()) {
            labels.forEachIndexed { i, label ->
                val tint by animateColorAsState(
                    if (i == selected) colors.onSurface else colors.onSurfaceVariant,
                    motion.fastEffectsSpec(), label = "periodTint",
                )
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clickable(remember { MutableInteractionSource() }, indication = null, role = Role.Tab) { onSelect(i) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label, style = MaterialTheme.typography.labelLarge, color = tint)
                }
            }
        }
    }
}
