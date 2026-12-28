package com.alayshoo.nuo.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.notes.Note
import com.alayshoo.nuo.ui.notes.NoteShelf
import com.alayshoo.nuo.ui.notes.NotesView
import com.alayshoo.nuo.ui.theme.Poppins

private val Inset = 12.dp
private val RowHeight = 52.dp
private val DrawerShape = RoundedCornerShape(topEnd = Inset + RowHeight / 2, bottomEnd = Inset + RowHeight / 2)
private val TileTitle = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 20.sp)
private val LabelStyle = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, lineHeight = 18.sp)

/**
 * The menu behind the burger on the Notes tab: the wall and reminders as
 * page rows, the labels under them, then the archive and the bin.
 */
@Composable
fun NotesDrawer(
    view: NotesView,
    onView: (NotesView) -> Unit,
    notes: List<Note>,
    labels: List<String>,
    onEditLabels: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val live = notes.filter { it.shelf == NoteShelf.Notes }
    Column(
        modifier
            .clip(DrawerShape)
            .background(colors.surface)
            .padding(Inset),
    ) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                PageRow(R.drawable.ic_tab_notes, "Notes", live.size, view == NotesView.All) { onView(NotesView.All) }
                PageRow(R.drawable.ic_bell, "Reminders", live.count { it.reminder != null }, view == NotesView.Reminders) { onView(NotesView.Reminders) }
            }
            Text("Labels", style = LabelStyle, color = colors.primary, modifier = Modifier.padding(start = 14.dp, top = 22.dp, bottom = 6.dp))
            labels.forEach { l ->
                val on = view == NotesView.Label(l)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .clip(CircleShape)
                        .background(if (on) colors.secondaryContainer else colors.surface)
                        .selectable(on, role = Role.Tab) { onView(NotesView.Label(l)) }
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(painterResource(R.drawable.ic_label), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(14.dp))
                    Text(l, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface, modifier = Modifier.weight(1f), maxLines = 1)
                    Text("${live.count { l in it.labels }}", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onEditLabels)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(painterResource(R.drawable.ic_edit), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(14.dp))
                Text("Edit labels", style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
            }
        }
        Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            PageRow(R.drawable.ic_archive, "Archive", null, view == NotesView.Archive) { onView(NotesView.Archive) }
            PageRow(R.drawable.ic_trash, "Bin", null, view == NotesView.Trash) { onView(NotesView.Trash) }
        }
    }
}

@Composable
private fun PageRow(icon: Int, title: String, count: Int?, selected: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .height(RowHeight)
            .clip(CircleShape)
            .background(if (selected) colors.secondaryContainer else colors.surfaceContainer)
            .selectable(selected, role = Role.Tab, onClick = onClick)
            .padding(start = 16.dp, end = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(icon), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(14.dp))
        Text(title, style = TileTitle, color = colors.onSurface, modifier = Modifier.weight(1f), maxLines = 1)
        if (count != null) Text("$count", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
    }
}
