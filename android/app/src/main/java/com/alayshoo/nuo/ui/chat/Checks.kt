package com.alayshoo.nuo.ui.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.Check
import com.alayshoo.nuo.server.Chats
import com.alayshoo.nuo.server.ChecksState
import com.alayshoo.nuo.ui.components.NuoTopBar
import com.alayshoo.nuo.ui.components.TopBarBottom
import com.alayshoo.nuo.ui.finance.Card
import com.alayshoo.nuo.ui.finance.IconBadge
import com.alayshoo.nuo.ui.finance.Intro
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.launch

/**
 * In place of the person's message, above the answer a check wrote: a small
 * bell, when it ran, and what Nuo had set itself to do.
 */
@Composable
internal fun CheckLine(check: Check, at: Long, today: LocalDate = LocalDate.now()) {
    val colors = MaterialTheme.colorScheme
    val ran = at.takeIf { it > 0 }?.let { LocalDateTime.ofInstant(Instant.ofEpochMilli(it), ZoneId.systemDefault()) }
    val heading = listOfNotNull(
        repeatLabel(check.repeat)?.let { "Nuo's check, $it" } ?: "Nuo's check",
        ran?.let { checkTime(it, today) },
    ).joinToString("  ·  ")
    Row(Modifier.fillMaxWidth().testTag("check-line"), verticalAlignment = Alignment.Top) {
        Icon(
            painterResource(R.drawable.ic_bell), null,
            tint = colors.onSecondaryContainer, modifier = Modifier.padding(top = 1.dp).size(16.dp),
        )
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(heading, style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer)
            if (check.what.isNotBlank()) {
                Text(
                    check.what, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Under an answer, like a memory change: a check it scheduled or cancelled. Opens the checks. */
@Composable
internal fun CheckChip(change: CheckChange, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val local = change.`when`?.let { runCatching { LocalDateTime.parse(it.replace(' ', 'T')) }.getOrNull() }
    val label = when {
        change.cancelled -> "Cancelled a check"
        local != null -> "Check set for " + checkTime(local).replaceFirstChar { it.lowercase() }
        else -> "Set a check"
    }
    val detail = listOfNotNull(repeatLabel(change.repeat), change.what.takeIf { it.isNotBlank() }).joinToString(", ")
    Row(
        Modifier
            .clip(CircleShape)
            .background(colors.surfaceContainer.copy(alpha = 0.7f))
            .clickable(role = Role.Button, onClickLabel = "Show the checks", onClick = onClick)
            .padding(start = 10.dp, end = 14.dp, top = 7.dp, bottom = 7.dp)
            .testTag("check-change"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_bell), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(color = colors.onSecondaryContainer, fontWeight = FontWeight.Medium)) { append(label) }
                if (detail.isNotEmpty()) {
                    withStyle(SpanStyle(color = colors.onSurfaceVariant)) { append("  ·  ") }
                    withStyle(SpanStyle(color = colors.onSurfaceVariant)) { append(detail) }
                }
            },
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * The checks Nuo has waiting: what each will do and when, soonest first.
 * Tapping one offers to cancel it.
 */
@Composable
fun ChecksScreen(chats: Chats, onBack: () -> Unit, modifier: Modifier = Modifier, today: LocalDate = LocalDate.now()) {
    LaunchedEffect(Unit) { chats.refreshChecks() }
    BackHandler(onBack = onBack)
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var problem by remember { mutableStateOf<String?>(null) }
    Box(modifier.fillMaxSize().background(colors.surface)) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = TopBarBottom, bottom = 24.dp).testTag("checks"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Intro("Things Nuo set itself to look at later. When one is due, Nuo does it and writes to you in the main chat. Ask Nuo there to set or change one.")
            problem?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.error, modifier = Modifier.padding(horizontal = 4.dp)) }
            when (val s = chats.checks) {
                ChecksState.Loading -> Intro("Loading checks")
                is ChecksState.Failed -> Text(s.message, style = MaterialTheme.typography.bodyMedium, color = colors.error, modifier = Modifier.padding(horizontal = 4.dp))
                is ChecksState.Loaded -> {
                    if (s.checks.isEmpty()) Intro("Nothing waiting.")
                    else Card {
                        s.checks.forEach { c ->
                            CheckRow(c, today, onCancel = {
                                problem = null
                                scope.launch { chats.cancelCheck(c.id).onFailure { e -> problem = "Couldn't cancel that check. ${com.alayshoo.nuo.server.Session.describe(e)}" } }
                            })
                        }
                    }
                }
            }
        }
        NuoTopBar(title = "Checks", onOpenMenu = onBack, icon = R.drawable.ic_back, iconDescription = "Back")
    }
}

@Composable
private fun CheckRow(c: Check, today: LocalDate, onCancel: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    var menu by remember { mutableStateOf(false) }
    val next = LocalDateTime.ofInstant(Instant.ofEpochMilli(c.dueAt), ZoneId.systemDefault())
    Box {
        Row(
            Modifier.fillMaxWidth().clickable(onClickLabel = "Cancel it") { menu = true }.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.Top,
        ) {
            IconBadge(if (c.repeat != null) R.drawable.ic_repeat else R.drawable.ic_bell, 36.dp)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    c.what,
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                    color = colors.onSurface, maxLines = 3, overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    listOfNotNull(checkTime(next, today), repeatLabel(c.repeat)).joinToString(", "),
                    style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
                )
            }
        }
        DropdownMenu(
            expanded = menu,
            onDismissRequest = { menu = false },
            shape = RoundedCornerShape(20.dp),
            containerColor = colors.surfaceContainerHigh,
        ) {
            Text(
                if (c.repeat != null) "Stop this check for good?" else "Cancel this check?",
                style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            DropdownMenuItem(text = { Text("Cancel check", style = MaterialTheme.typography.bodyLarge, color = colors.error) }, onClick = { menu = false; onCancel() })
            DropdownMenuItem(text = { Text("Keep it", style = MaterialTheme.typography.bodyLarge) }, onClick = { menu = false })
        }
    }
}
