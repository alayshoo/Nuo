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
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.finance.Analytics
import com.alayshoo.nuo.finance.DemoLedger
import com.alayshoo.nuo.finance.Ledger
import com.alayshoo.nuo.finance.Period
import com.alayshoo.nuo.finance.money
import com.alayshoo.nuo.finance.moneyDelta
import com.alayshoo.nuo.finance.percent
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
    ledger: Ledger = DemoLedger.ledger,
    widgets: List<Widget> = DefaultWidgets,
) {
    var period by rememberSaveable { mutableStateOf(Period.Year) }
    val data = remember(ledger, period) { Analytics(ledger, period) }

    Box(modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                .testTag("finance")
                .verticalScroll(rememberScrollState())
                .padding(start = PageInset, end = PageInset, top = TopBarBottom, bottom = PageInset + 8.dp),
        ) {
            NetWorthCard(data)
            Spacer(Modifier.height(14.dp))
            PeriodToggle(period, { period = it })
            Spacer(Modifier.height(14.dp))
            WidgetGrid(widgets) { WidgetBody(it, data) }
        }
        NuoTopBar(title = "Finance", onOpenMenu = onOpenMenu)
    }
}

/** The total, how it moved over the range, and its line, on the app's ink. */
@Composable
private fun NetWorthCard(data: Analytics) {
    // Nuo's ink in both themes, like Nuo's own colours; text in the light canvas colour.
    val onCard = NuoPalette.Canvas
    val change = data.netWorthChange
    val start = data.netWorthNow - change
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(CardCorner + 4.dp))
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

private fun sinceLabel(p: Period) = when (p) {
    Period.All -> "since you started"
    Period.Year -> "over the last year"
    Period.YearToDate -> "this year"
    Period.SixMonths -> "over six months"
    Period.ThreeMonths -> "over three months"
}

/** All, 1Y, YTD, 6M, 3M on a track; the chosen one sits on a raised pill that slides between them. */
@Composable
private fun PeriodToggle(selected: Period, onSelect: (Period) -> Unit) {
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
        val slot = maxWidth / Period.entries.size
        val x by animateDpAsState(slot * selected.ordinal, motion.fastSpatialSpec(), label = "period")
        Box(
            Modifier
                .offset(x = x)
                .width(slot)
                .fillMaxHeight()
                .shadow(2.dp, CircleShape, ambientColor = Color.Black.copy(alpha = 0.08f), spotColor = Color.Black.copy(alpha = 0.12f))
                .background(colors.surfaceContainerHigh),
        )
        Row(Modifier.fillMaxSize()) {
            Period.entries.forEach { p ->
                val tint by animateColorAsState(
                    if (p == selected) colors.onSurface else colors.onSurfaceVariant,
                    motion.fastEffectsSpec(), label = "periodTint",
                )
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clickable(remember { MutableInteractionSource() }, indication = null, role = Role.Tab) { onSelect(p) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(p.label, style = MaterialTheme.typography.labelLarge, color = tint)
                }
            }
        }
    }
}

/**
 * Four square columns. Widgets are packed in order, each into the first
 * place it fits, scanning rows top to bottom; a smaller widget later in the
 * list can fill a hole an earlier, bigger one left.
 */
@Composable
fun WidgetGrid(widgets: List<Widget>, content: @Composable (Widget) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Layout(
        content = {
            widgets.forEach { w ->
                Box(
                    Modifier
                        .shadow(3.dp, RoundedCornerShape(CardCorner), ambientColor = Color.Black.copy(alpha = 0.06f), spotColor = Color.Black.copy(alpha = 0.10f))
                        .background(colors.surfaceContainerHigh),
                ) { content(w) }
            }
        },
    ) { measurables, constraints ->
        val gap = GridGap.roundToPx()
        val cell = (constraints.maxWidth - gap * (Columns - 1)) / Columns
        val places = pack(widgets)
        val rows = places.maxOfOrNull { (p, w) -> p.second + w.h } ?: 0
        val placeables = measurables.mapIndexed { i, m ->
            val w = widgets[i]
            m.measure(Constraints.fixed(cell * w.w + gap * (w.w - 1), cell * w.h + gap * (w.h - 1)))
        }
        layout(constraints.maxWidth, (rows * cell + (rows - 1).coerceAtLeast(0) * gap)) {
            placeables.forEachIndexed { i, p ->
                val (col, row) = places[i].first
                p.place(col * (cell + gap), row * (cell + gap))
            }
        }
    }
}

/** First-fit packing: (column, row) for each widget, in order. */
internal fun pack(widgets: List<Widget>): List<Pair<Pair<Int, Int>, Widget>> {
    val taken = mutableSetOf<Pair<Int, Int>>()
    fun fits(c: Int, r: Int, w: Int, h: Int) = (0 until w).all { dx -> (0 until h).all { dy -> (c + dx to r + dy) !in taken } }
    return widgets.map { w ->
        val width = w.w.coerceIn(1, Columns)
        val (col, row) = generateSequence(0) { it + 1 }
            .firstNotNullOf { r -> (0..Columns - width).firstOrNull { c -> fits(c, r, width, w.h) }?.let { it to r } }
        for (dx in 0 until width) for (dy in 0 until w.h) taken += col + dx to row + dy
        (col to row) to w
    }
}
