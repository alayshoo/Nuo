package com.alayshoo.nuo.ui.docs

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.Doc
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** How wide a doc is set, at most. */
internal val DocWidth = 760.dp

@Composable
internal fun BinList(notes: List<Doc>, zone: ZoneId, onRestore: (Doc) -> Unit, onDelete: (List<String>) -> Unit, padding: PaddingValues = PaddingValues(horizontal = 24.dp)) {
    val colors = MaterialTheme.colorScheme
    val day = remember { DateTimeFormatter.ofPattern("d MMMM", Locale.ENGLISH) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding).testTag("doc-bin"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.widthIn(max = DocWidth).fillMaxWidth().padding(start = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (notes.isEmpty()) "The bin is empty." else "Docs in the bin go for good after ${Doc.BinDays} days.", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, modifier = Modifier.weight(1f))
            if (notes.isNotEmpty()) TextPill("Empty bin", colors.primary) { onDelete(notes.map { it.key }) }
        }
        notes.forEach { n ->
            key(n.key) {
                Row(Modifier.widthIn(max = DocWidth).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(colors.surfaceContainer).padding(start = 18.dp, end = 8.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(n.title, style = MaterialTheme.typography.titleMedium, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val on = day.format(Instant.ofEpochMilli(n.edited).atZone(zone))
                        Text(listOf(n.folder, "changed $on").filter { it.isNotEmpty() }.joinToString("  ·  "), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                    TextPill("Put back", colors.primary) { onRestore(n) }
                    TextPill("Delete", colors.error) { onDelete(listOf(n.key)) }
                }
            }
        }
    }
}

@Composable
internal fun TextPill(what: String, color: Color, onClick: () -> Unit) =
    Text(what, style = MaterialTheme.typography.labelLarge, color = color, modifier = Modifier.clip(CircleShape).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp))

/** A small card over the page, for one question. */
@Composable
internal fun <T : Any> BoxScope.Small(what: T?, onDismiss: () -> Unit, width: Dp = 440.dp, content: @Composable (T) -> Unit) {
    com.alayshoo.nuo.ui.calendar.Scrim(what != null, onDismiss)
    if (what == null) return
    BackHandler(onBack = onDismiss)
    val shape = RoundedCornerShape(24.dp)
    Column(Modifier.align(Alignment.Center).imePadding().padding(24.dp).widthIn(max = width).fillMaxWidth().shadow(24.dp, shape).clip(shape).background(MaterialTheme.colorScheme.surface).clickable(remember { MutableInteractionSource() }, indication = null) {}.padding(24.dp).testTag("small-card")) { content(what) }
}

@Composable
internal fun SmallTitle(text: String) = Text(text, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)

@Composable
internal fun SmallText(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.padding(top = 10.dp))

@Composable
internal fun SmallButtons(act: String, onCancel: () -> Unit, danger: Boolean = false, onAct: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(top = 20.dp), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
        TextPill("Cancel", colors.onSurfaceVariant, onCancel)
        Spacer(Modifier.width(8.dp))
        Text(act, style = MaterialTheme.typography.labelLarge, color = if (danger) colors.onError else colors.onPrimary, modifier = Modifier.clip(CircleShape).background(if (danger) colors.error else colors.primary).clickable(role = Role.Button, onClick = onAct).padding(horizontal = 20.dp, vertical = 10.dp).testTag("small-act"))
    }
}

/** A folder to type, or one there already to pick. */
@Composable
internal fun FolderCard(title: String, now: String, folders: List<String>, act: String, hint: String = "Such as Work/Ideas; empty for none", tidy: (String) -> String = Doc::tidyFolder, onPick: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    var typed by remember { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(now, TextRange(0, now.length))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    fun done() = onPick(tidy(typed.text))
    SmallTitle(title)
    Box(Modifier.padding(top = 14.dp).fillMaxWidth().height(46.dp).clip(CircleShape).background(colors.surfaceContainer).padding(horizontal = 18.dp), contentAlignment = Alignment.CenterStart) {
        if (typed.text.isEmpty()) Text(hint, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        BasicTextField(
            typed, { typed = it }, singleLine = true, textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface), cursorBrush = SolidColor(colors.primary),
            modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("folder-field").onPreviewKeyEvent { e -> (e.type == KeyEventType.KeyDown && e.key == Key.Enter).also { if (it) done() } },
        )
    }
    if (folders.isNotEmpty()) Column(Modifier.padding(top = 10.dp).heightIn(max = 220.dp).verticalScroll(rememberScrollState())) {
        folders.forEach { f ->
            Row(Modifier.fillMaxWidth().clip(CircleShape).clickable { onPick(f) }.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_archive), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(10.dp))
                Text(f.replace("/", "  /  "), style = MaterialTheme.typography.bodyMedium, color = if (f == now) colors.primary else colors.onSurface)
            }
        }
    }
    SmallButtons(act, { onPick(now) }, onAct = ::done)
}
