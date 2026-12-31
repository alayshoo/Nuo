package com.alayshoo.nuo.ui.parcels

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.ServerError
import com.alayshoo.nuo.server.describeProblem
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.components.rememberCopy
import com.alayshoo.nuo.ui.components.rememberPaste
import com.alayshoo.nuo.ui.notes.isDark
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** Lets something stick out [by] on each side of what holds it, so its rounded corners sit well with the text above. */
internal fun Modifier.stickOut(by: Dp): Modifier = layout { m, c ->
    val extra = by.roundToPx()
    val wide = m.measure(c.copy(minWidth = if (c.hasFixedWidth) c.maxWidth + 2 * extra else c.minWidth, maxWidth = c.maxWidth + 2 * extra))
    layout(wide.width - 2 * extra, wide.height) { wide.place(-extra, 0) }
}

/** How far along a parcel is: four short bars, filled up to where it's got to. */
@Composable
private fun Steps(p: Parcel, height: Dp = 4.dp) {
    val ink = MaterialTheme.colorScheme.primary
    val rest = ink.copy(alpha = if (isDark()) 0.24f else 0.18f)
    Row(
        Modifier.fillMaxWidth().semantics { stateDescription = "Step ${p.steps} of 4" },
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        repeat(4) { i -> Box(Modifier.weight(1f).height(height).clip(CircleShape).background(if (i < p.steps) ink else rest)) }
    }
}

@Composable
private fun ParcelMark(size: Dp, icon: Dp) {
    val ink = MaterialTheme.colorScheme.primary
    Box(
        Modifier.size(size).clip(CircleShape).background(ink.copy(alpha = if (isDark()) 0.11f else 0.07f)),
        contentAlignment = Alignment.Center,
    ) { Icon(painterResource(R.drawable.ic_parcel), null, tint = ink, modifier = Modifier.size(icon)) }
}

/** A note's parcel on its card on the wall: a box of its own, set in the card. */
@Composable
internal fun ParcelBox(p: Parcel, now: LocalDateTime, modifier: Modifier = Modifier) {
    val ink = MaterialTheme.colorScheme.primary
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(13.dp))
            .background(if (isDark()) Color(0xFF0C0C0B).copy(alpha = 0.42f) else Color.White.copy(alpha = 0.62f))
            .padding(start = 10.dp, end = 10.dp, top = 9.dp, bottom = 11.dp)
            .testTag("parcel-box"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_parcel), null, tint = ink, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                p.headline(now), style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold), color = ink,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Steps(p)
    }
}

/**
 * The parcel in its open note, under Linked: when it comes and where it's
 * at. A tap unfolds everything that has happened, its number to copy, and
 * a way to stop tracking it.
 */
@Composable
internal fun LinkedParcel(p: Parcel, now: LocalDateTime, zone: ZoneId, onStop: (() -> Unit)?, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    var open by rememberSaveable(p.number) { mutableStateOf(false) }
    val turn by animateFloatAsState(if (open) 270f else 90f, motion.fastSpatialSpec(), label = "parcelChevron")
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surface.copy(alpha = 0.55f)),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button, onClickLabel = if (open) "Hide its history" else "Show its history") { open = !open }
                .testTag("linked-parcel")
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ParcelMark(36.dp, 19.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(p.headline(now), style = MaterialTheme.typography.bodyLarge, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(p.line(now, zone), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.width(8.dp))
                Icon(painterResource(R.drawable.ic_chevron), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp).rotate(turn))
            }
            Steps(p)
            p.problem?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
        }
        AnimatedVisibility(
            open,
            enter = expandVertically(motion.defaultSpatialSpec()) + fadeIn(motion.defaultEffectsSpec()),
            exit = shrinkVertically(motion.fastSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
        ) {
            Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 12.dp)) {
                p.events.forEachIndexed { i, e -> HistoryLine(e, now, zone, first = i == 0, last = i == p.events.lastIndex) }
                Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    val copy = rememberCopy()
                    Row(
                        Modifier
                            .height(44.dp)
                            .clip(CircleShape)
                            .background(colors.primary.copy(alpha = if (isDark()) 0.11f else 0.07f))
                            .clickable(role = Role.Button) { copy(p.number) }
                            .semantics(mergeDescendants = true) { contentDescription = "Copy tracking number ${p.number}" }
                            .padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(painterResource(R.drawable.ic_copy), null, tint = colors.primary, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(7.dp))
                        Text(p.short, style = MaterialTheme.typography.labelLarge, color = colors.primary, maxLines = 1)
                    }
                    Spacer(Modifier.weight(1f))
                    if (onStop != null) Text(
                        "Stop tracking", style = MaterialTheme.typography.labelLarge, color = colors.primary,
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable(role = Role.Button, onClick = onStop)
                            .padding(start = 14.dp, end = 4.dp, top = 12.dp, bottom = 12.dp),
                    )
                }
            }
        }
    }
}

/** One thing that happened, on the line that joins them; the latest stands out. */
@Composable
private fun HistoryLine(e: ParcelEvent, now: LocalDateTime, zone: ZoneId, first: Boolean, last: Boolean) {
    val colors = MaterialTheme.colorScheme
    val rail = colors.primary.copy(alpha = if (isDark()) 0.24f else 0.18f)
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
        Column(Modifier.width(10.dp).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.padding(top = 6.dp).size(8.dp).clip(CircleShape).background(if (first) colors.primary else rail))
            if (!last) Box(Modifier.padding(top = 3.dp).width(2.dp).weight(1f).background(rail))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f).padding(bottom = 12.dp)) {
            Text(
                e.what, color = colors.onSurface,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = if (first) FontWeight.SemiBold else FontWeight.Normal),
            )
            e.whenAndWhere(now, zone).takeIf { it.isNotEmpty() }?.let {
                Text(it, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            }
        }
    }
}

/** A parcel on the link page: what was found for the number, or the one the note has. */
@Composable
private fun ParcelPreview(p: Parcel, now: LocalDateTime, zone: ZoneId, looking: Boolean) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(colors.surfaceContainer).padding(16.dp).testTag("parcel-preview"),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ParcelMark(44.dp, 22.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    if (looking) p.carrierName ?: "Looking it up" else p.headline(now),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = colors.primary,
                )
                Text(
                    if (looking) "Asking where it is…" else p.line(now, zone),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Steps(p, 5.dp)
        val last = p.events.firstOrNull()
        val words = p.problem ?: last?.let { e -> listOf(e.what, e.whenAndWhere(now, zone)).filter { it.isNotEmpty() }.joinToString(" · ") }
        words?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
    }
}

/** A field on the link page, with a button of its own at the end. */
@Composable
private fun NumberField(value: String, onValue: (String) -> Unit, hint: String, tag: String, onDone: () -> Unit = {}, end: @Composable () -> Unit = {}) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().height(60.dp).clip(RoundedCornerShape(20.dp)).background(colors.surfaceContainer).padding(start = 18.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            if (value.isEmpty()) Text(hint, style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicTextField(
                value, com.alayshoo.nuo.ui.components.lostIfClosed(value, onValue), singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onDone() }),
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = hint }.testTag(tag),
            )
        }
        end()
    }
}

@Composable
private fun WideButton(label: String, main: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val fill = if (main) colors.primary else colors.secondaryContainer
    val ink = if (main) colors.onPrimary else colors.onSecondaryContainer
    Box(
        Modifier
            .fillMaxWidth()
            .height(56.dp)
            .clip(CircleShape)
            .background(if (enabled) fill else fill.copy(alpha = 0.38f))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { if (!enabled) disabled() },
        contentAlignment = Alignment.Center,
    ) { Text(label, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = ink) }
}

/**
 * The link page's Parcel tab: a tracking number or link goes in, what it is
 * shows, and Track parcel ties it to the note. Tracking doesn't wait for
 * the carrier's answer, which can take a minute, nor for the server if the
 * number stands by itself. With a parcel already, it's shown, with a way to
 * stop.
 */
@Composable
internal fun ParcelTab(tracked: Parcel?, lookup: ParcelLookup, now: LocalDateTime, zone: ZoneId, onTrack: (Parcel) -> Unit, onStop: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    var text by rememberSaveable { mutableStateOf("") }
    // What the carrier asks for besides the number, once it has.
    var extra by rememberSaveable { mutableStateOf("") }
    var found by remember { mutableStateOf<Parcel?>(null) }
    var looking by remember { mutableStateOf(false) }
    var why by remember { mutableStateOf<String?>(null) }
    // The server found no number in it.
    var refused by remember { mutableStateOf(false) }
    fun with(p: Parcel, need: String?) = if (need != null && extra.isNotBlank()) p.copy(details = p.details + (need to extra.trim())) else p

    // Another number, and what was given for the last one goes.
    fun type(t: String) { if (t != text) extra = ""; text = t }

    LaunchedEffect(text) {
        found = null; why = null; refused = false; looking = false
        if (text.isBlank()) return@LaunchedEffect
        // Typed a letter at a time, it's looked up once it rests.
        delay(500)
        try {
            val f = lookup.find(text).parcel()
            found = f; looking = true
            found = lookup.look(f)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // No number in it is said; the server away, a plain number can be tracked all the same.
            refused = (e as? ServerError)?.code == "invalid_parcel"
            why = if (refused || plainNumber(text) == null) describeProblem(e)
            else "Nuo couldn't look it up now. It can still be tracked, and is looked up later."
        }
        looking = false
    }
    val need = found?.needs ?: tracked?.needs
    // The postcode, or what it was that was missing: asked again with it.
    LaunchedEffect(extra) {
        val p = found ?: return@LaunchedEffect
        // Changed while it was being asked: that lookup is off.
        looking = false
        if (need == null || extra.isBlank()) return@LaunchedEffect
        delay(900)
        looking = true
        val again = try { lookup.look(with(p, need)) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
        looking = false
        // Still asked for, the field stays with what's in it.
        if (again != null) found = again.copy(needs = again.needs ?: need)
    }

    // Known enough to track: looked up, or a number that stands by itself, unless the server says it's none.
    val ready = found?.let { with(it, need) } ?: plainNumber(text)?.takeIf { !refused }?.let { Parcel(it) }

    Column(Modifier.fillMaxSize().imePadding().padding(start = 20.dp, end = 20.dp, bottom = 20.dp)) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (tracked != null) {
                ParcelPreview(tracked, now, zone, looking = false)
                if (tracked.needs != null) NumberField(extra, { extra = it }, needHint(tracked.needs), "parcel-extra")
            } else {
                val paste = rememberPaste { type(it.trim().take(8_000)) }
                NumberField(text, ::type, "Tracking number or link", "parcel-number", onDone = { ready?.let(onTrack) }) {
                    if (text.isEmpty()) Box(
                        Modifier
                            .height(44.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(colors.surfaceContainerHigh)
                            .clickable(role = Role.Button, onClick = paste)
                            .padding(horizontal = 16.dp),
                        contentAlignment = Alignment.Center,
                    ) { Text("Paste", style = MaterialTheme.typography.labelLarge, color = colors.primary) }
                    else NuoIconButton(R.drawable.ic_close, "Clear", { type("") }, tint = colors.onSurfaceVariant, iconSize = 18.dp)
                }
                val p = found
                when {
                    p != null -> ParcelPreview(p, now, zone, looking)
                    why == null -> Text(
                        "Nuo works out the carrier. The note stays pinned while the parcel is on its way.",
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, modifier = Modifier.padding(horizontal = 6.dp),
                    )
                }
                if (p != null && need != null) NumberField(extra, { extra = it }, needHint(need), "parcel-extra")
                why?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, modifier = Modifier.padding(horizontal = 6.dp)) }
            }
        }
        Spacer(Modifier.height(16.dp))
        if (tracked != null) {
            if (tracked.needs != null) {
                WideButton("Look again", main = true, enabled = extra.isNotBlank()) { onTrack(with(tracked, tracked.needs).copy(needs = null, problem = null)) }
                Spacer(Modifier.height(10.dp))
            }
            WideButton("Stop tracking", main = false, onClick = onStop)
        } else {
            WideButton("Track parcel", main = true, enabled = ready != null) { ready?.let(onTrack) }
        }
    }
}
