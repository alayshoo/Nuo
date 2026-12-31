package com.alayshoo.nuo.ui.longnotes

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.LedgerSync
import com.alayshoo.nuo.server.LongNote
import com.alayshoo.nuo.server.LongNotesStore
import com.alayshoo.nuo.ui.chat.decode
import com.alayshoo.nuo.ui.components.NuoTopBar
import com.alayshoo.nuo.ui.components.TopBarBottom
import com.alayshoo.nuo.ui.finance.SyncBadge
import com.alayshoo.nuo.ui.finance.SyncProblem
import com.alayshoo.nuo.ui.notes.SearchPill
import com.alayshoo.nuo.ui.notes.SectionHead
import com.alayshoo.nuo.ui.theme.Poppins
import java.text.Normalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val SlideMs = 280

/** The long notes on the phone, to find and read: they're written on the computer. */
@Composable
fun LongNotesTab(store: LongNotesStore, onOpenMenu: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    var query by rememberSaveable { mutableStateOf("") }
    var openKey by rememberSaveable { mutableStateOf<String?>(null) }
    var explaining by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(store.syncProblem) { if (store.syncProblem == null) explaining = false }
    val notes = store.notes.filter { !it.trashed }
    val shown = remember(notes, query) { notes.having(query).groupBy { it.folder }.toSortedMap(String.CASE_INSENSITIVE_ORDER) }
    val open = notes.firstOrNull { it.key == openKey }
    // Deleted elsewhere while it was read.
    LaunchedEffect(open == null, store.loaded) { if (open == null && store.loaded) openKey = null }

    Box(modifier.fillMaxSize().testTag("long-notes")) {
        LazyColumn(
            Modifier.fillMaxSize().testTag("long-list"),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = TopBarBottom, bottom = 112.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "search") { SearchPill(query, "Search long notes") { query = it } }
            if (shown.isEmpty() && store.loaded) item(key = "empty") {
                Text(
                    if (query.isBlank()) "Longer notes you write on your computer can be read here." else "Nothing matches “${query.trim()}”.",
                    style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 64.dp, horizontal = 24.dp),
                )
            }
            shown.forEach { (folder, list) ->
                if (folder.isNotEmpty()) item(key = "f$folder") { SectionHead(folder.replace("/", "  /  ")) }
                items(list.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.title }), key = { it.key }) { n ->
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(colors.surfaceContainer).clickable(role = Role.Button) { openKey = n.key }
                            .padding(horizontal = 18.dp, vertical = 14.dp).testTag("long-${n.title}"),
                    ) {
                        Text(n.title, style = MaterialTheme.typography.titleMedium, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val words = remember(n.body) { preview(n.body, n.name) }
                        if (words.isNotEmpty()) Text(words, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
                    }
                }
            }
        }
        NuoTopBar("Long notes", onOpenMenu, actions = {
            SyncBadge(store.sync, { if (store.sync == LedgerSync.Failed && store.syncProblem != null) explaining = true else store.reload() })
        })

        // Kept while it slides away.
        var last by remember { mutableStateOf<LongNote?>(null) }
        if (open != null) last = open
        AnimatedVisibility(open != null, enter = slideInHorizontally(tween(SlideMs)) { it }, exit = slideOutHorizontally(tween(SlideMs)) { it }) {
            last?.let { Page(it, store) { openKey = null } }
        }
        SyncProblem(explaining && store.syncProblem != null, store.syncProblem, store.asOf, onRetry = store::reload, onDismiss = { explaining = false })
    }
    BackHandler(open != null) { openKey = null }
}

@Composable
private fun Page(n: LongNote, store: LongNotesStore, onBack: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    // Decoded once each, while the note is open.
    val ready = remember(n.key) { HashMap<String, ImageBitmap>() }
    val picture: suspend (String) -> ImageBitmap? = remember(n.key, n.files) {
        { path ->
            n.files.firstOrNull { it.name == path }?.hash?.let { h ->
                ready[h] ?: store.file(h)?.let { b -> withContext(Dispatchers.Default) { runCatching { decode(b, max = 1600)?.asImageBitmap() }.getOrNull() } }?.also { ready[h] = it }
            }
        }
    }
    Box(Modifier.fillMaxSize().background(colors.surface).testTag("long-page")) {
        NoteReader(n.body, picture, Modifier.fillMaxSize(), PaddingValues(start = 20.dp, end = 20.dp, top = TopBarBottom, bottom = 112.dp)) {
            Text(n.title, style = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.ExtraBold, fontSize = 28.sp, lineHeight = 36.sp), color = colors.onSurface, modifier = Modifier.padding(bottom = 12.dp))
        }
        NuoTopBar(n.folder.replace("/", "  /  ").ifEmpty { "Long notes" }, onBack, icon = R.drawable.ic_back, iconDescription = "Back")
    }
}

private val Accents = Regex("\\p{Mn}+")
private fun String.plainly() = Normalizer.normalize(this, Normalizer.Form.NFD).replace(Accents, "").lowercase()

/** Those with every word of [query] in them. */
private fun List<LongNote>.having(query: String): List<LongNote> {
    val words = query.plainly().split(' ').filter { it.isNotEmpty() }
    if (words.isEmpty()) return this
    return filter { n -> "${n.title}\n${n.folder}\n${n.body}".plainly().let { t -> words.all { it in t } } }
}
