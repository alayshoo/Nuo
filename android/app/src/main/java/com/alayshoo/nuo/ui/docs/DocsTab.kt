@file:OptIn(ExperimentalFoundationApi::class)

package com.alayshoo.nuo.ui.docs

import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.Doc
import com.alayshoo.nuo.server.DocsStore
import com.alayshoo.nuo.server.LedgerSync
import com.alayshoo.nuo.ui.chat.AttachmentProblem
import com.alayshoo.nuo.ui.chat.decode
import com.alayshoo.nuo.ui.chat.readAttachment
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.components.NuoMenu
import com.alayshoo.nuo.ui.components.NuoTopBar
import com.alayshoo.nuo.ui.components.TopBarBottom
import com.alayshoo.nuo.ui.finance.SyncBadge
import com.alayshoo.nuo.ui.finance.SyncProblem
import com.alayshoo.nuo.ui.notes.SearchPill
import com.alayshoo.nuo.ui.notes.SectionHead
import com.alayshoo.nuo.ui.theme.Poppins
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val SlideMs = 280
private val Title = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.ExtraBold, fontSize = 28.sp, lineHeight = 36.sp)

/** What a small card over the page asks. */
private sealed interface Asked {
    class Move(val key: String) : Asked
    class Forever(val keys: List<String>) : Asked
}

/** The docs on the phone: every one by folder, and the one open, to read or write. */
@Composable
fun DocsTab(store: DocsStore, onOpenMenu: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val desk = remember(store) { DocsDesk(store).apply { reading = true } }
    // Open again after the phone is turned.
    var openKey by rememberSaveable { mutableStateOf<String?>(null) }
    var wasReading by rememberSaveable { mutableStateOf(true) }
    var explaining by rememberSaveable { mutableStateOf(false) }
    var asked by remember { mutableStateOf<Asked?>(null) }
    val open = desk.open
    LaunchedEffect(store.syncProblem) { if (store.syncProblem == null) explaining = false }
    LaunchedEffect(store.loaded) { if (store.loaded && desk.open == null) openKey?.let { desk.reading = wasReading; desk.show(it) } }
    LaunchedEffect(open?.key, desk.reading) { if (open != null) { openKey = open.key; wasReading = desk.reading } }
    LaunchedEffect(desk.typed) { if (desk.typed > 0) { delay(1_000); desk.keep() } }
    LaunchedEffect(store.notes, open) {
        val o = open ?: return@LaunchedEffect
        val at = desk.note(o.key)
        if (at?.trashed == true || at == null && !o.isNew && store.loaded) desk.leave(o) else o.follow()
    }
    // Kept when the app goes to the background, where it may be locked or ended, and when the tab is left.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, desk) {
        val observer = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_STOP) desk.keep() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); desk.done() }
    }
    com.alayshoo.nuo.ui.components.KeptBeforeClosing {
        val kept = kotlinx.coroutines.CompletableDeferred<Unit>()
        desk.keep { kept.complete(Unit) }
        kept.await()
    }
    fun close() = desk.done { openKey = null; desk.close() }

    Box(modifier.fillMaxSize().testTag("docs")) {
        if (desk.bin) {
            BinList(
                store.notes.filter { it.trashed }.sortedByDescending { it.edited }, ZoneId.systemDefault(),
                onRestore = { n -> store.save(n.copy(trashed = false), n) }, onDelete = { asked = Asked.Forever(it) },
                padding = PaddingValues(start = 16.dp, end = 16.dp, top = TopBarBottom, bottom = 112.dp),
            )
            NuoTopBar("Bin", { desk.closeBin() }, icon = R.drawable.ic_back, iconDescription = "Back")
            BackHandler { desk.closeBin() }
        } else {
            DocList(store, desk) { desk.reading = true; desk.show(it) }
            NuoTopBar("Docs", onOpenMenu, actions = {
                SyncBadge(store.sync, { if (store.sync == LedgerSync.Failed && store.syncProblem != null) explaining = true else store.reload() })
            })
            Box(
                Modifier.align(Alignment.BottomEnd).padding(end = 20.dp, bottom = 20.dp).size(56.dp)
                    .shadow(6.dp, CircleShape, ambientColor = Color.Black.copy(alpha = 0.12f), spotColor = Color.Black.copy(alpha = 0.18f))
                    .clip(CircleShape).background(colors.secondaryContainer).clickable(role = Role.Button) { desk.start("") }.semantics { contentDescription = "New doc" },
                contentAlignment = Alignment.Center,
            ) { Icon(painterResource(R.drawable.ic_plus), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(26.dp)) }
        }

        // Kept while it slides away.
        var last by remember { mutableStateOf(open) }
        if (open != null) last = open
        AnimatedVisibility(open != null, enter = slideInHorizontally(tween(SlideMs)) { it }, exit = slideOutHorizontally(tween(SlideMs)) { it }) {
            last?.let { o -> androidx.compose.runtime.key(o.key) { Page(desk, o, onBack = ::close, onMove = { desk.keep { if (desk.note(o.key) != null) asked = Asked.Move(o.key) } }, onBin = { openKey = null; if (desk.note(o.key) == null) desk.close() else desk.toBin(o.key) }) } }
        }
        BackHandler(open != null) { close() }

        Small(asked, { asked = null }) { a ->
            when (a) {
                is Asked.Move -> FolderCard("Move to a folder", desk.note(a.key)?.folder.orEmpty(), DocsDesk.folders(store.notes), "Move") { f -> asked = null; desk.change(a.key) { it.copy(folder = f) } }
                is Asked.Forever -> {
                    SmallTitle(if (a.keys.size == 1) "Delete “${desk.note(a.keys[0])?.title}” for good?" else "Delete ${a.keys.size} docs for good?")
                    SmallText("There's no way back from this.")
                    SmallButtons("Delete", { asked = null }, danger = true) { asked = null; store.delete(a.keys) }
                }
            }
        }
        SyncProblem(store.unsaved != null, store.unsaved, store.asOf, onRetry = store::reload, onDismiss = store::clearUnsaved, title = "That change wasn't saved", retry = "Sync again")
        SyncProblem(explaining && store.syncProblem != null && store.unsaved == null, store.syncProblem, store.asOf, onRetry = store::reload, onDismiss = { explaining = false })
    }
}

@Composable
private fun DocList(store: DocsStore, desk: DocsDesk, onOpen: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val docs = store.notes.filter { !it.trashed }
    val binned = store.notes.size - docs.size
    val folders = remember(docs) { docs.groupBy { it.folder }.toSortedMap(String.CASE_INSENSITIVE_ORDER).mapValues { (_, l) -> l.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.title }) } }
    val found = remember(docs, desk.query) { docs.matching(desk.query) }
    BackHandler(desk.open == null && desk.query.isNotEmpty()) { desk.query = "" }
    LazyColumn(
        Modifier.fillMaxSize().testTag("doc-list"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = TopBarBottom, bottom = 112.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "search") { SearchPill(desk.query, "Search docs") { desk.query = it } }
        val searching = desk.query.isNotBlank()
        if (store.loaded && if (searching) found.isEmpty() else docs.isEmpty()) item(key = "empty") {
            Text(
                if (searching) "Nothing matches “${desk.query.trim()}”." else "Your Markdown docs live here.",
                style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 64.dp, horizontal = 24.dp),
            )
        }
        if (searching) items(found, key = { it.first.key }) { (n, line) -> Card(n, line) { onOpen(n.key) } }
        else {
            folders.forEach { (folder, list) ->
                if (folder.isNotEmpty()) item(key = "f$folder") { SectionHead(folder.replace("/", "  /  ")) }
                items(list, key = { it.key }) { n -> Card(n, remember(n.body) { preview(n.body, n.name) }) { onOpen(n.key) } }
            }
            if (binned > 0) item(key = "bin") {
                Row(
                    Modifier.padding(top = 12.dp).fillMaxWidth().clip(CircleShape).clickable(role = Role.Button) { desk.showBin() }.padding(horizontal = 18.dp, vertical = 14.dp).testTag("docs-bin"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(painterResource(R.drawable.ic_trash), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
                    Text("Bin", style = MaterialTheme.typography.titleMedium, color = colors.onSurfaceVariant, modifier = Modifier.padding(start = 12.dp).weight(1f))
                    Text("$binned", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun Card(n: Doc, words: String, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(colors.surfaceContainer).clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 14.dp).testTag("doc-${n.title}"),
    ) {
        Text(n.title, style = MaterialTheme.typography.titleMedium, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (words.isNotEmpty()) Text(words, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
    }
}

/** A doc, to read, or with the pencil to write, with what the keyboard lacks in a row over it. */
@Composable
private fun Page(desk: DocsDesk, open: OpenDoc, onBack: () -> Unit, onMove: () -> Unit, onBin: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val pictures = remember(open) { Pictures(desk, open) { b -> withContext(Dispatchers.Default) { runCatching { decode(b, max = 1600)?.asImageBitmap() }.getOrNull() } } }
    val load: suspend (String) -> ImageBitmap? = remember(open, open.files) { { pictures.load(it) } }
    val name = remember { FocusRequester() }
    val body = remember { FocusRequester() }
    var more by remember { mutableStateOf(false) }
    fun edit(v: TextFieldValue, typing: Boolean) { if (open.write(v, typing)) desk.typed++ }

    val picked by rememberUpdatedState<(Uri?) -> Unit> { uri ->
        if (uri != null) scope.launch {
            try {
                val f = readAttachment(context, uri)
                desk.attach(f.name, f.bytes)?.let { edit(MdEdit.block(open.value, it), typing = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(context, (e as? AttachmentProblem)?.message ?: "That picture couldn't be opened.", Toast.LENGTH_LONG).show()
            }
        }
    }
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { picked(it) }

    Column(Modifier.fillMaxSize().background(colors.surface).testTag("doc-page")) {
        Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            NuoIconButton(R.drawable.ic_back, "Back", { focus.clearFocus(); onBack() })
            Text(open.folder.replace("/", "  /  "), style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(horizontal = 4.dp))
            if (!desk.reading) {
                val off = colors.onSecondaryContainer.copy(alpha = 0.32f)
                NuoIconButton(R.drawable.ic_undo, "Undo", { if (open.undo()) desk.typed++ }, tint = if (open.canUndo) colors.onSecondaryContainer else off, modifier = Modifier.semantics { if (!open.canUndo) disabled() })
                NuoIconButton(R.drawable.ic_redo, "Redo", { if (open.redo()) desk.typed++ }, tint = if (open.canRedo) colors.onSecondaryContainer else off, modifier = Modifier.semantics { if (!open.canRedo) disabled() })
            }
            if (desk.reading) NuoIconButton(R.drawable.ic_edit, "Write", { desk.reading = false })
            else NuoIconButton(R.drawable.ic_check, "Done writing", { focus.clearFocus(); desk.keep(); desk.reading = true })
            Box {
                NuoIconButton(R.drawable.ic_more, "More", { more = true })
                NuoMenu(more, { more = false }, alignEnd = true) {
                    @Composable
                    fun item(icon: Int, what: String, act: () -> Unit) = DropdownMenuItem(
                        text = { Text(what, style = MaterialTheme.typography.bodyLarge) },
                        leadingIcon = { Icon(painterResource(icon), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp)) },
                        onClick = { more = false; focus.clearFocus(); act() },
                    )
                    item(R.drawable.ic_archive, "Move to a folder", onMove)
                    item(R.drawable.ic_trash, "Move to the bin", onBin)
                }
            }
        }
        if (desk.reading) Reading(open, load) { at -> edit(open.value.copy(text = MdEdit.tick(open.value.text, at)), typing = false) }
        else {
            val paths = remember(open.value.text) { mdLines(open.value.text).mapNotNull { (it.kind as? MdKind.Image)?.path }.toSet() }
            LaunchedEffect(paths, open.files) { paths.forEach { launch { pictures.load(it) } } }
            LaunchedEffect(open) { if (open.isNew && open.name.isEmpty()) name.requestFocus() }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val high = maxHeight
                val inView = remember { CaretInView() }
                CompositionLocalProvider(LocalBringIntoViewSpec provides inView) { Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
                    BasicTextField(
                        open.name, { open.name = it.replace('\n', ' '); desk.typed++ },
                        textStyle = Title.copy(color = colors.onSurface), cursorBrush = SolidColor(colors.primary),
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Next), keyboardActions = KeyboardActions(onNext = { body.requestFocus() }),
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 12.dp).focusRequester(name).testTag("doc-title"),
                        decorationBox = { f -> Box { if (open.name.isEmpty()) Text("Title", style = Title, color = colors.onSurfaceVariant.copy(alpha = 0.5f)); f() } },
                    )
                    DocEditor(
                        open.value, { edit(it, typing = true) }, pictures::at, Modifier.focusRequester(body).onSizeChanged { inView.field = it.height },
                        onEdit = { edit(it, typing = false) }, minHeight = (high - 90.dp).coerceAtLeast(120.dp),
                    )
                    Spacer(Modifier.height(24.dp))
                } }
            }
            Tools(onEdit = { change -> edit(change(open.value), typing = false) }) { photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
        }
    }
}

@Composable
private fun Reading(open: OpenDoc, load: suspend (String) -> ImageBitmap?, onTick: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    DocReader(open.value.text, load, Modifier.fillMaxSize(), PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 112.dp), onTick = onTick) {
        Column {
            Text(open.name.ifBlank { "Untitled" }, style = Title, color = colors.onSurface, modifier = Modifier.padding(bottom = 12.dp))
            if (open.value.text.isBlank()) Text("Nothing written yet.", style = NoteType.Body, color = colors.onSurfaceVariant)
        }
    }
}

/** Marks a phone's keyboard has out of the way, a tap each. */
@Composable
private fun Tools(onEdit: ((TextFieldValue) -> TextFieldValue) -> Unit, onPicture: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    @Composable
    fun word(what: String, says: String, style: TextStyle, act: () -> Unit) = Box(
        Modifier.size(44.dp).clip(CircleShape).clickable(role = Role.Button, onClick = act).semantics { contentDescription = says }, contentAlignment = Alignment.Center,
    ) { Text(what, style = style.copy(fontSize = 18.sp), color = colors.onSecondaryContainer) }
    @Composable
    fun icon(icon: Int, says: String, act: () -> Unit) = NuoIconButton(icon, says, act, Modifier.size(44.dp), iconSize = 20.dp)
    val plain = NoteType.Body
    Row(
        Modifier.fillMaxWidth().background(colors.surfaceContainer).horizontalScroll(rememberScrollState()).height(52.dp).padding(horizontal = 8.dp).testTag("doc-tools"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        word("H", "Heading", plain.copy(fontFamily = Poppins, fontWeight = FontWeight.ExtraBold)) { onEdit(MdEdit::nextHeading) }
        word("B", "Bold", plain.copy(fontWeight = FontWeight.Bold)) { onEdit { MdEdit.wrap(it, "**") } }
        word("I", "Italic", plain.copy(fontStyle = FontStyle.Italic)) { onEdit { MdEdit.wrap(it, "*") } }
        icon(R.drawable.ic_checklist, "Tasks") { onEdit { MdEdit.list(it, "- [ ] ") } }
        icon(R.drawable.ic_bullets, "List") { onEdit { MdEdit.list(it, "- ") } }
        word("1.", "Numbered list", plain) { onEdit { MdEdit.list(it, "1. ") } }
        icon(R.drawable.ic_indent, "Further in") { onEdit(MdEdit::indent) }
        icon(R.drawable.ic_outdent, "Further out") { onEdit(MdEdit::outdent) }
        icon(R.drawable.ic_image, "Picture", onPicture)
        icon(R.drawable.ic_link, "Link") { onEdit(MdEdit::link) }
        icon(R.drawable.ic_quote, "Quote") { onEdit { MdEdit.list(it, "> ") } }
        word("S", "Struck out", plain.copy(textDecoration = TextDecoration.LineThrough)) { onEdit { MdEdit.wrap(it, "~~") } }
        word("<>", "Code", plain.copy(fontFamily = FontFamily.Monospace)) { onEdit { MdEdit.wrap(it, "`") } }
        Spacer(Modifier.width(8.dp))
    }
}
