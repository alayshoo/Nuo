package com.alayshoo.nuo.ui.health

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.health.HealthArea
import com.alayshoo.nuo.health.HealthData
import com.alayshoo.nuo.health.HealthSync
import com.alayshoo.nuo.health.KindSync
import com.alayshoo.nuo.health.SyncState
import com.alayshoo.nuo.ui.components.NuoTopBar
import com.alayshoo.nuo.ui.components.TopBarBottom
import com.alayshoo.nuo.ui.theme.color
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale

private val windowDate = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.UK)

/**
 * What the Health tab read for the last year, kind by kind, and how much of
 * it is backed up to the server's health vault; and a way to back up the rest.
 */
@Composable
fun HealthSyncScreen(sync: HealthSync, data: HealthData?, onBack: () -> Unit, modifier: Modifier = Modifier) {
    BackHandler(onBack = onBack)
    // Opening the page compares with the server; sending is a tap away (or happens after each read).
    LaunchedEffect(data) { if (data != null) sync.sync(data, send = false) }
    val colors = MaterialTheme.colorScheme
    Box(modifier.fillMaxSize().background(colors.surface)) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = TopBarBottom, bottom = 24.dp)
                .testTag("health-sync"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "What Nuo read from Health Connect for the last 12 months, and how much of it is backed up to your Nuo server, in its encrypted health vault.",
                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp),
            )
            if (data == null) {
                Text("Nothing read yet. Open the Health tab to read from Health Connect first.", style = MaterialTheme.typography.bodyMedium, color = colors.onSurface, modifier = Modifier.padding(horizontal = 4.dp))
            } else {
                Summary(sync, onSend = { sync.sync(data) })
                HealthArea.entries.forEach { area ->
                    val rows = sync.kinds.filter { it.kind.area == area }
                    if (rows.isNotEmpty()) {
                        Text(area.label, style = MaterialTheme.typography.titleSmall, color = area.color, modifier = Modifier.padding(start = 6.dp, top = 6.dp))
                        Card(Modifier.padding(vertical = 8.dp)) { rows.forEach { KindLine(it) } }
                    }
                }
            }
        }
        NuoTopBar(title = "Sync", onOpenMenu = onBack, icon = R.drawable.ic_back, iconDescription = "Back")
    }
}

@Composable
private fun Summary(sync: HealthSync, onSend: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val state = sync.state
    Card(Modifier.padding(vertical = 18.dp)) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(grouped(sync.backedUp), style = MaterialTheme.typography.displaySmall, color = colors.onSurface)
            Spacer(Modifier.width(8.dp))
            Text(
                if (sync.read == 0) "backed up" else "of ${grouped(sync.read)} backed up",
                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, modifier = Modifier.padding(bottom = 6.dp),
            )
        }
        Spacer(Modifier.height(14.dp))
        val fraction by animateFloatAsState(
            if (sync.read == 0) 0f else sync.backedUp.toFloat() / sync.read,
            MaterialTheme.motionScheme.slowEffectsSpec(), label = "backed-up",
        )
        Box(Modifier.fillMaxWidth().height(8.dp).clip(CircleShape).background(colors.surfaceContainerHighest)) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).clip(CircleShape).background(colors.primary))
        }
        Spacer(Modifier.height(10.dp))
        val (line, tone) = when (state) {
            SyncState.Idle -> "Not compared with the server yet" to colors.onSurfaceVariant
            SyncState.Checking -> "Comparing with the server…" to colors.onSurfaceVariant
            is SyncState.Sending -> "Sending ${grouped(state.sent)} of ${grouped(state.total)}…" to colors.primary
            is SyncState.Synced -> (if (sync.pending == 0) "All backed up" else "${grouped(sync.pending)} to back up") + " · checked ${ago(state.at)}" to colors.onSurfaceVariant
            is SyncState.Failed -> "Couldn't back up: ${state.message}" to colors.error
        }
        Text(line, style = MaterialTheme.typography.labelMedium, color = tone)
        sync.window?.let { (from, to) ->
            Text("${windowDate.format(from)} to ${windowDate.format(to)}", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        }
        Spacer(Modifier.height(16.dp))
        val busy = state == SyncState.Checking || state is SyncState.Sending
        val can = !busy && (sync.pending > 0 || state is SyncState.Failed || state == SyncState.Idle)
        Box(
            Modifier
                .fillMaxWidth()
                .height(48.dp)
                .clip(CircleShape)
                .background(if (can) colors.primary else colors.surfaceContainerHighest)
                .clickable(enabled = can, onClick = onSend)
                .testTag("health-sync-send"),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                when {
                    busy -> "Backing up…"
                    sync.pending > 0 -> "Back up ${grouped(sync.pending)} now"
                    state is SyncState.Failed -> "Try again"
                    state == SyncState.Idle -> "Compare with the server"
                    else -> "Everything is backed up"
                },
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                color = if (can) colors.onPrimary else colors.onSurfaceVariant,
            )
        }
    }
}

/** One kind: how much was read, and how much of it the server has. */
@Composable
private fun KindLine(k: KindSync) {
    val colors = MaterialTheme.colorScheme
    val (note, tone) = when {
        k.read == 0 -> "Only on the server: ${amount(k.onServer, k.kind.unit)}" to colors.onSurfaceVariant
        k.pending == 0 -> "All backed up" to colors.primary
        k.backedUp == 0 -> "Not backed up yet" to colors.error
        else -> "${grouped(k.pending)} to back up" to colors.error
    }
    val extra = (k.onServer - k.backedUp).takeIf { k.read > 0 && it > 0 }?.let { " · ${grouped(it)} more on the server" }.orEmpty()
    Row(Modifier.fillMaxWidth().padding(vertical = 9.dp), verticalAlignment = Alignment.Top) {
        Box(Modifier.padding(top = 7.dp).size(width = 10.dp, height = 6.dp).clip(CircleShape).background(k.kind.area.color))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(k.kind.label, style = MaterialTheme.typography.bodyMedium, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(note + extra, style = MaterialTheme.typography.labelSmall, color = tone, maxLines = 2)
        }
        Spacer(Modifier.width(12.dp))
        Text(amount(k.read, k.kind.unit), style = MaterialTheme.typography.labelMedium, color = colors.onSurface, maxLines = 1)
    }
}

@Composable
private fun Card(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(HealthCardCorner))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(horizontal = 20.dp)
            .then(modifier),
    ) { content() }
}

/** For the menu: one line on how the backup stands. */
fun HealthSync.summary(): String = when (val s = state) {
    SyncState.Idle -> "Not checked yet"
    SyncState.Checking -> "Comparing…"
    is SyncState.Sending -> "Sending ${grouped(s.sent)} of ${grouped(s.total)}"
    is SyncState.Synced -> if (pending == 0) "All backed up" else "${grouped(pending)} to back up"
    is SyncState.Failed -> "Couldn't back up"
}

private fun grouped(n: Int) = String.format(Locale.UK, "%,d", n)

private fun amount(n: Int, unit: String) = "${grouped(n)} ${if (n == 1) unit.removeSuffix("s") else unit}"

private fun ago(at: Instant): String {
    val s = Duration.between(at, Instant.now()).seconds.coerceAtLeast(0)
    return when {
        s < 60 -> "just now"
        s < 3600 -> "${s / 60} min ago"
        else -> "at ${clockLabel(at)}"
    }
}
