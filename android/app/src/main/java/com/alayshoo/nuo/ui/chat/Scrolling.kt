package com.alayshoo.nuo.ui.chat

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import kotlinx.coroutines.flow.first

/** Space between one turn and the next. */
internal val TurnGap = 20.dp

/** How much of the screen a long message keeps once sent; the rest of it goes up under the top bar. */
private const val LongMessage = 0.4f

/**
 * The turns gathered by what started them: each message (or check, or
 * report) with the answer and anything else that follows it. A group is
 * known by its first turn's key, which stays the same as its answer lands.
 */
internal fun exchangeGroups(turns: List<Turn>): List<List<Turn>> {
    val groups = mutableListOf<MutableList<Turn>>()
    turns.forEach { t ->
        if (groups.isEmpty() || t is Turn.User || t is Turn.Check || t is Turn.Wake) groups += mutableListOf(t)
        else groups.last() += t
    }
    return groups
}

/**
 * The groups with everything after the one known by [key] made part of it:
 * what Nuo writes of its own after that answer goes in the room left under
 * it, so the only empty space in a conversation is at its very end. What was
 * put together stays so, remembered in [joined], once a later message is the
 * one known by [key]: rows taken apart are built anew, and a picture in one
 * would lose its height for a moment, just as the list moves.
 */
internal fun gatheredFrom(key: String?, groups: List<List<Turn>>, joined: MutableSet<String>): List<List<Turn>> {
    val at = if (key == null) -1 else groups.indexOfFirst { it.first().key == key }
    if (at >= 0) groups.drop(at + 1).forEach { joined += it.first().key }
    if (joined.isEmpty()) return groups
    val rows = mutableListOf<List<Turn>>()
    groups.forEach { g ->
        if (rows.isNotEmpty() && g.first().key in joined) rows[rows.lastIndex] = rows.last() + g else rows += g
    }
    return rows
}

/** What the last row of the conversation measured to, for scrolling to it. */
internal class ConversationTail {
    /** How tall what is written in it is, without the room it holds for the rest of an answer. */
    var height by mutableIntStateOf(0)

    /** How far into the row its top goes: past the start of a message too long to show whole. */
    var lead by mutableIntStateOf(0)

    /** The room the row of the message last sent was last measured with. */
    var held by mutableIntStateOf(0)

    /** The space kept clear at the bottom for the typing box, without anything the list adds to it. */
    var below by mutableIntStateOf(0)
}

/**
 * One group's turns, one under another. Given [room] (the space between the
 * top bar and the typing box) the row is at least that tall: the message
 * just sent can then sit at the top with its answer written into the space
 * below it, and nothing moves as that space fills.
 */
@Composable
internal fun ExchangeRow(room: Int, last: Boolean, tail: ConversationTail, turns: @Composable () -> Unit) {
    // Settled when the message is sent: the keyboard going must not change how much of a long one shows.
    val sentRoom = rememberSaveable(room > 0) { room }
    Layout(turns) { measurables, constraints ->
        val rows = measurables.map { it.measure(constraints.copy(minHeight = 0)) }
        val gap = TurnGap.roundToPx()
        val height = rows.sumOf { it.height } + gap * (rows.size - 1).coerceAtLeast(0)
        val lead = if (room == 0) 0 else ((rows.firstOrNull()?.height ?: 0) - (sentRoom * LongMessage).toInt()).coerceAtLeast(0)
        if (last) {
            tail.height = height
            tail.lead = lead
        }
        if (room > 0) tail.held = room
        layout(rows.maxOfOrNull { it.width } ?: 0, maxOf(height, if (room == 0) 0 else room + lead)) {
            var y = 0
            rows.forEach { it.place(0, y); y += it.height + gap }
        }
    }
}

/** The space between the top bar and the typing box. */
internal fun LazyListState.room(tail: ConversationTail): Int = layoutInfo.run { viewportSize.height - beforeContentPadding } - tail.below

/** How far the end of what is written lies under the typing box; 0 or less when it is in view. */
internal fun LazyListState.belowEnd(tail: ConversationTail): Int {
    val last = layoutInfo.visibleItemsInfo.lastOrNull() ?: return 0
    if (last.index < layoutInfo.totalItemsCount - 1) return Int.MAX_VALUE
    return last.offset + tail.height - room(tail)
}

/**
 * Moves smoothly to row [index], by the [distance] measured as it goes: a
 * picture above, loading on the way, pushes the row down. From far away it
 * first cuts to nearby, so the way there is never longer than about a screen.
 */
internal suspend fun LazyListState.glideTo(index: Int, distance: (LazyListItemInfo) -> Int) {
    // The row, and the room it holds, may only have been asked for in this frame.
    withFrameNanos { }
    snapshotFlow { layoutInfo.totalItemsCount }.first { it > index }
    val screen = layoutInfo.viewportSize.height
    fun row() = layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
    if (row() == null) scrollToItem(index, scrollOffset = -(screen * 0.9f).toInt())
    val by = row()?.let(distance) ?: return
    // A row can be many screens long: all but the last screen of the way is cut too.
    val glide = by.coerceIn(-screen, screen)
    if (glide != by) scrollBy((by - glide).toFloat())
    var done = 0f
    scroll {
        animate(0f, 1f, animationSpec = tween(GlideMs, easing = FastOutSlowInEasing)) { now, _ ->
            // Out of sight for a moment, it is about a screen further the same way.
            val left = row()?.let(distance)?.toFloat() ?: if (glide < 0) -screen.toFloat() else screen.toFloat()
            if (done < 1f) scrollBy(left * ((now - done) / (1f - done)))
            done = now
        }
    }
    // Pushed out of sight at the very end, or moved by the last frame's layout.
    withFrameNanos { }
    if (row() == null) scrollToItem(index)
    row()?.let(distance)?.takeIf { it != 0 }?.let { scrollBy(it.toFloat()) }
}

/**
 * While the end of the conversation is in view, keeps it there as the
 * keyboard opens or the typing box grows over it. A reader further up is
 * left where they are.
 */
internal suspend fun LazyListState.keepEndInView(tail: ConversationTail) {
    var room = 0
    var inView = false
    snapshotFlow { room(tail) to belowEnd(tail) }.collect { (now, below) ->
        if (now < room && inView) {
            // Not a scroll of its own, so one already under way carries on.
            if (below == Int.MAX_VALUE) requestScrollToItem(layoutInfo.totalItemsCount - 1, Int.MAX_VALUE) // Wholly covered at once.
            else if (below > 0) dispatchRawDelta(below.toFloat())
        } else {
            inView = below <= 0
        }
        room = now
    }
}

/** Shown while there is more of the conversation below: back to the end of it. */
@Composable
internal fun JumpToLatest(onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    // The padding also gives the shadow room to draw while the button fades.
    Box(
        Modifier
            .padding(8.dp)
            .size(40.dp)
            .shadow(4.dp, CircleShape, ambientColor = Color.Black.copy(alpha = 0.10f), spotColor = Color.Black.copy(alpha = 0.16f))
            .clip(CircleShape)
            .background(colors.surfaceContainerHigh)
            .clickable(role = Role.Button, onClick = onClick)
            .testTag("jump-to-latest"),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(R.drawable.ic_arrow_down), "Jump to latest", tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
    }
}
