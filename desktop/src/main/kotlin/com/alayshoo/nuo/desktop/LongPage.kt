package com.alayshoo.nuo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.awtTransferable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.activity.compose.BackHandler
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.LedgerSync
import com.alayshoo.nuo.server.LongNote
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.components.NuoMenu
import com.alayshoo.nuo.ui.finance.SyncBadge
import com.alayshoo.nuo.ui.finance.SyncProblem
import com.alayshoo.nuo.ui.longnotes.MdEdit
import com.alayshoo.nuo.ui.longnotes.MdKind
import com.alayshoo.nuo.ui.longnotes.NoteReader
import com.alayshoo.nuo.ui.longnotes.mdLines
import com.alayshoo.nuo.ui.longnotes.preview
import com.alayshoo.nuo.ui.theme.Poppins
import java.io.File
import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val PageWidth = 760.dp
private val Title = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.ExtraBold, fontSize = 32.sp, lineHeight = 42.sp)

/** What a small card over the page asks. */
private sealed interface Asked {
    class Move(val key: String) : Asked
    class RenameFolder(val folder: String) : Asked
    class Share(val key: String) : Asked
    class Forever(val keys: List<String>) : Asked
}

/** The long notes' part of the sidebar: every folder and note, or what a search finds. */
@Composable
internal fun LongTree(desk: LongDesk, shared: SharedFolder, search: FocusRequester) {
    val colors = MaterialTheme.colorScheme
    val notes = desk.store.notes.filter { !it.trashed }
    Spacer(Modifier.height(12.dp))
    Row(
        Modifier.fillMaxWidth().height(38.dp).clip(CircleShape).background(colors.surfaceContainerHigh).padding(start = 13.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_search), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(17.dp))
        Spacer(Modifier.width(9.dp))
        Box(Modifier.weight(1f)) {
            if (desk.query.isEmpty()) Text("Search long notes", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, maxLines = 1)
            BasicTextField(
                desk.query, { desk.query = it }, singleLine = true, textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface), cursorBrush = SolidColor(colors.primary),
                modifier = Modifier.fillMaxWidth().focusRequester(search).testTag("long-search"),
            )
        }
        if (desk.query.isNotEmpty()) NuoIconButton(R.drawable.ic_close, "Clear search", { desk.query = "" }, Modifier.size(30.dp), iconSize = 14.dp)
    }
    if (desk.query.isNotBlank()) {
        val found = remember(notes, desk.query) { notes.matching(desk.query) }
        SideLabel(if (found.isEmpty()) "Nothing found" else if (found.size == 1) "1 note" else "${found.size} notes")
        found.take(200).forEach { (n, line) ->
            Column(
                Modifier.fillMaxWidth().padding(vertical = 1.dp).clip(RoundedCornerShape(14.dp)).background(if (desk.open?.key == n.key) colors.secondaryContainer else Color.Transparent)
                    .clickable { desk.show(n.key) }.padding(horizontal = 12.dp, vertical = 7.dp).testTag("found-${n.title}"),
            ) {
                Text(n.title, style = MaterialTheme.typography.labelLarge, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (line.isNotEmpty()) Text(line, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        return
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
        Box(Modifier.weight(1f)) { SideLabel("Folders") }
        NuoIconButton(R.drawable.ic_plus, "New long note", { desk.start() }, Modifier.size(30.dp).testTag("new-long"), iconSize = 16.dp)
    }
    val folders = remember(notes) { LongDesk.folders(notes) }
    val byFolder = remember(notes) { notes.groupBy { it.folder }.mapValues { (_, l) -> l.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.title }) } }
    @Composable
    fun level(at: String, deep: Int) {
        folders.filter { it.substringBeforeLast('/', "") == at }.forEach { f ->
            key("f$f") {
                val shut = f in desk.folded
                TreeRow(f.substringAfterLast('/'), deep, folder = true, shut = shut, tag = "folder-$f", onPlus = { desk.folded.remove(f); desk.start(f) }) { if (shut) desk.folded.remove(f) else desk.folded.add(f) }
                if (!shut) level(f, deep + 1)
            }
        }
        byFolder[at].orEmpty().forEach { n ->
            key(n.key) { TreeRow(n.title, deep, selected = desk.open?.key == n.key && !desk.bin, shared = n.key in shared.paths, tag = "long-${n.title}") { desk.show(n.key) } }
        }
    }
    level("", 0)
    desk.open?.let { o -> if (o.isNew && desk.note(o.key) == null) TreeRow(o.name.ifBlank { "New note" }, 0, selected = true, tag = "long-new") {} }
    Spacer(Modifier.height(10.dp))
    SideRow(R.drawable.ic_trash, "Bin", desk.bin, desk.store.notes.count { it.trashed }, quiet = true) { desk.showBin() }
}

@Composable
private fun TreeRow(name: String, deep: Int, folder: Boolean = false, shut: Boolean = false, selected: Boolean = false, shared: Boolean = false, tag: String, onPlus: (() -> Unit)? = null, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Row(
        Modifier.padding(vertical = 1.dp).fillMaxWidth().height(32.dp).clip(CircleShape)
            .background(if (selected) colors.secondaryContainer else if (hovered) colors.onSurface.copy(alpha = 0.05f) else Color.Transparent)
            .hoverable(interaction).clickable(onClick = onClick).padding(start = (12 + deep * 16).dp, end = 4.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (folder) Icon(painterResource(R.drawable.ic_chevron), if (shut) "Closed" else "Open", tint = colors.onSurfaceVariant, modifier = Modifier.size(12.dp).graphicsLayer { rotationZ = if (shut) 0f else 90f })
        else Icon(painterResource(R.drawable.ic_file), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(if (folder) 9.dp else 7.dp))
        Text(name, style = if (folder) MaterialTheme.typography.labelLarge else MaterialTheme.typography.bodyMedium, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (onPlus != null && hovered) NuoIconButton(R.drawable.ic_plus, "New note in $name", onPlus, Modifier.size(26.dp), iconSize = 13.dp)
        if (shared) Icon(painterResource(R.drawable.ic_computer), "Shared on this computer", tint = colors.primary, modifier = Modifier.padding(end = 8.dp).size(14.dp))
    }
}

/** Notes with every word of [query] in them, however accented, with where the first is; those with it in their name first. */
internal fun List<LongNote>.matching(query: String): List<Pair<LongNote, String>> {
    val words = query.plainly().split(' ').filter { it.isNotEmpty() }
    if (words.isEmpty()) return emptyList()
    return mapNotNull { n ->
        val name = n.title.plainly()
        val body = n.body.plainly()
        if (words.any { it !in name && it !in body }) return@mapNotNull null
        // Without its accents the text can be of another length: the line it's on is found, not the letter.
        val at = words.map { body.indexOf(it) }.filter { it >= 0 }.minOrNull()
        val line = at?.let { a -> n.body.split('\n').getOrNull(body.substring(0, a).count { it == '\n' }) }
        Triple(n, line?.let { com.alayshoo.nuo.ui.longnotes.plain(it.trim().trimStart('#', '>', '-', '*', '+', ' ')).take(140) } ?: preview(n.body, n.name), words.all { it in name })
    }.sortedWith(compareByDescending<Triple<LongNote, String, Boolean>> { it.third }.thenByDescending { it.first.edited }).map { it.first to it.second }
}

private val Accents = Regex("\\p{Mn}+")
private fun String.plainly() = Normalizer.normalize(this, Normalizer.Form.NFD).replace(Accents, "").lowercase()

/** The long note being written or read, and the bin. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun LongPage(desk: LongDesk, shared: SharedFolder, keys: Shortcuts, today: LocalDate, zone: ZoneId, search: FocusRequester, files: DeskFiles = DeskFiles()) {
    val colors = MaterialTheme.colorScheme
    val store = desk.store
    val scope = rememberCoroutineScope()
    var asked by remember { mutableStateOf<Asked?>(null) }
    var explaining by remember { mutableStateOf(false) }
    var finding by remember { mutableStateOf(false) }
    var finds by remember { mutableIntStateOf(0) }
    val open = desk.open

    LaunchedEffect(desk.typed) { if (desk.typed > 0) { delay(1_000); desk.keep() } }
    LaunchedEffect(store.notes, open) {
        val o = open ?: return@LaunchedEffect
        val at = desk.note(o.key)
        if (at?.trashed == true) desk.close() else o.follow()
    }
    LaunchedEffect(open?.key) { finding = false }
    LaunchedEffect(store.syncProblem) { if (store.syncProblem == null) explaining = false }
    LaunchedEffect(shared.notice) { shared.notice?.let { keys.notice = it; shared.notice = null } }
    SideEffect {
        keys.keep = desk::keep
        keys.onPage[Key.F to false] = { if (desk.open != null && !desk.bin) { desk.reading = false; finding = true; finds++ } else search.requestFocus() }
        keys.onPage[Key.F to true] = { search.requestFocus() }
        keys.onPage[Key.N to false] = { desk.start() }
        keys.onPage[Key.S to false] = { desk.keep() }
        keys.onPage[Key.P to false] = { if (desk.open != null) desk.reading = !desk.reading }
    }
    DisposableEffect(Unit) { onDispose { desk.done(); keys.nothingOpen(); keys.onPage.clear() } }

    fun export(notes: List<LongNote>, name: String) {
        desk.keep {
            val to = files.folder("Export to a folder") ?: return@keep
            // As they are now that what was on the page is kept.
            val now = notes.mapNotNull { desk.note(it.key) }
            scope.launch {
                keys.notice = try {
                    val e = NoteFiles.export(now, to, name, store::file)
                    files.show(e.to)
                    if (e.missing.isEmpty()) "Exported to ${e.to.name}." else "Exported, but ${if (e.missing.size == 1) "1 file" else "${e.missing.size} files"} couldn't be fetched: ${e.missing.take(3).joinToString(", ")}."
                } catch (x: java.io.IOException) { "That couldn't be written there: ${x.message}" }
            }
        }
    }

    Box(Modifier.fillMaxSize().testTag("long-notes")) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().height(ToolRow).padding(start = 24.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    if (desk.bin) Text("Bin", style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
                    else if (open != null) Text(
                        open.folder.replace("/", "  /  ").ifEmpty { "No folder" }, style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false).clip(CircleShape).clickable(enabled = !open.isNew || open.value.text.isNotBlank(), onClickLabel = "Move to a folder") { desk.keep { asked = Asked.Move(open.key) } }.padding(horizontal = 10.dp, vertical = 6.dp).testTag("long-folder"),
                    )
                    if (open != null && !desk.bin && open.key in shared.paths) SharedMark(shared.paths.getValue(open.key), files)
                }
                SyncBadge(store.sync, { if (store.sync == LedgerSync.Failed && store.syncProblem != null) explaining = true else store.reload() })
                if (open != null && !desk.bin) {
                    Spacer(Modifier.width(6.dp))
                    WriteOrRead(desk.reading) { desk.reading = it }
                    PageMenu(
                        shared = open.key in shared.paths,
                        onAttach = { desk.reading = false; val picked = files.pick(); if (picked.isNotEmpty()) scope.launch { put(desk, keys, Dropped.Files(picked)) } },
                        onShare = { desk.keep { if (desk.note(open.key) != null) asked = Asked.Share(open.key) } },
                        onUnshare = { scope.launch { shared.unshare(open.key) } },
                        onExport = { export(listOfNotNull(desk.note(open.key)), open.name.ifBlank { "Untitled" }) },
                        onMove = { desk.keep { if (desk.note(open.key) != null) asked = Asked.Move(open.key) } },
                        onRenameFolder = open.folder.takeIf { it.isNotEmpty() }?.let { f -> { asked = Asked.RenameFolder(f) } },
                        onExportAll = { export(store.notes.filter { !it.trashed }, "Nuo notes $today") },
                        onBin = { desk.toBin(open.key); keys.notice = "Moved to the bin." },
                    )
                }
            }
            shared.problem?.let { said ->
                Text(said, style = MaterialTheme.typography.bodyMedium, color = colors.onErrorContainer, modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 8.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(colors.errorContainer).padding(horizontal = 16.dp, vertical = 10.dp))
            }
            when {
                desk.bin -> BinList(store.notes.filter { it.trashed }.sortedByDescending { it.edited }, zone, onRestore = { n -> store.save(n.copy(trashed = false), n) }, onDelete = { asked = Asked.Forever(it) })
                open == null -> Welcome(store.notes.none { !it.trashed }, store.loaded, onNew = { desk.start() })
                else -> key(open.key) { NotePage(desk, open, keys, files, finding, finds, onFound = { finding = false }) }
            }
        }
        Small(asked, { asked = null }) { a ->
            when (a) {
                is Asked.Move -> FolderCard("Move to a folder", desk.note(a.key)?.folder.orEmpty(), LongDesk.folders(store.notes), "Move") { f -> asked = null; desk.change(a.key) { it.copy(folder = f) } }
                is Asked.RenameFolder -> FolderCard("Rename the folder", a.folder, emptyList(), "Rename") { f -> asked = null; desk.renameFolder(a.folder, f) }
                is Asked.Share -> {
                    SmallTitle("Share on this computer?")
                    SmallText("Nuo keeps “${desk.note(a.key)?.title}” as a Markdown file too, with its pictures, in\n${shared.root}\nChange it there or here: both stay the same.")
                    SmallText("Anyone and any app on this computer can read that file, even while Nuo is locked.")
                    SmallButtons("Share", { asked = null }) { asked = null; scope.launch { shared.share(a.key) } }
                }
                is Asked.Forever -> {
                    SmallTitle(if (a.keys.size == 1) "Delete “${desk.note(a.keys[0])?.title}” for good?" else "Delete ${a.keys.size} notes for good?")
                    SmallText("There's no way back from this.")
                    SmallButtons("Delete", { asked = null }, danger = true) { asked = null; store.delete(a.keys) }
                }
            }
        }
        SyncProblem(store.unsaved != null, store.unsaved, store.asOf, onRetry = store::reload, onDismiss = store::clearUnsaved, title = "That change wasn't saved", retry = "Sync again")
        SyncProblem(explaining && store.syncProblem != null && store.unsaved == null, store.syncProblem, store.asOf, onRetry = store::reload, onDismiss = { explaining = false })
    }
}

/** Puts what was pasted or dropped where the caret is. */
private suspend fun put(desk: LongDesk, keys: Shortcuts, what: Dropped) {
    val o = desk.open ?: return
    for ((name, bytes) in what.read()) {
        if (bytes == null) { keys.notice = "“$name” is too large or can't be read: files up to ${LongNote.MaxFileBytes / (1024 * 1024)} MB go in a note."; continue }
        val md = desk.attach(name, bytes) ?: return
        if (desk.open !== o) return
        val picture = md.startsWith("!")
        val v = o.value
        o.write(if (picture) MdEdit.block(v, md) else v.copy(text = v.text.replaceRange(v.selection.min, v.selection.max, md), selection = TextRange(v.selection.min + md.length)), typing = false)
        desk.typed++
    }
}

/** The pictures of a note, made ready to draw once each. */
private class Pictures(private val desk: LongDesk, private val open: OpenLong) {
    val ready = mutableStateMapOf<String, ImageBitmap>()
    private val failed = HashSet<String>()

    private fun hash(path: String) = open.files.firstOrNull { it.name == path }?.hash
    fun at(path: String): ImageBitmap? = hash(path)?.let { ready[it] }

    suspend fun load(path: String): ImageBitmap? {
        val h = hash(path) ?: return null
        ready[h]?.let { return it }
        if (h in failed) return null
        val bytes = desk.store.file(h) ?: return null
        val b = decode(bytes)
        if (b == null) failed += h else ready[h] = b
        return b
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun NotePage(desk: LongDesk, open: OpenLong, keys: Shortcuts, files: DeskFiles, finding: Boolean, finds: Int, onFound: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val pictures = remember(open) { Pictures(desk, open) }
    val load: suspend (String) -> ImageBitmap? = remember(open, open.files) { { pictures.load(it) } }
    val scroll = rememberScrollState()
    val body = remember { FocusRequester() }
    val name = remember { FocusRequester() }
    fun edit(v: androidx.compose.ui.text.input.TextFieldValue, typing: Boolean) { if (open.write(v, typing)) desk.typed++ }

    if (desk.reading) {
        NoteReader(
            open.value.text, load, Modifier.fillMaxSize(), PaddingValues(start = 40.dp, end = 40.dp, bottom = 80.dp), PageWidth,
            onTick = { at -> edit(open.value.copy(text = MdEdit.tick(open.value.text, at)), typing = false) },
            onFile = { path ->
                open.files.firstOrNull { it.name == path }?.let { f ->
                    scope.launch {
                        val bytes = desk.store.file(f.hash)
                        if (bytes == null) keys.notice = "That file couldn't be fetched."
                        else files.saveAs(path.substringAfterLast('/'))?.let { to -> runCatching { NoteFiles.write(to, bytes) }.onFailure { keys.notice = "That couldn't be written there." } }
                    }
                }
            },
        ) { Text(open.name.ifBlank { "Untitled" }, style = Title, color = colors.onSurface, modifier = Modifier.padding(bottom = 14.dp)) }
        return
    }

    val paths = remember(open.value.text) { mdLines(open.value.text).mapNotNull { (it.kind as? MdKind.Image)?.path }.toSet() }
    LaunchedEffect(paths, open.files) { paths.forEach { launch { pictures.load(it) } } }
    LaunchedEffect(open) { if (open.isNew) name.requestFocus() }

    // What the find bar looks for, and where the text has it.
    var sought by remember { mutableStateOf("") }
    var foundAt by remember { mutableIntStateOf(0) }
    val found = remember(open.value.text, sought, finding) { if (finding) occurrences(open.value.text, sought) else emptyList() }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val density = LocalDensity.current
    suspend fun reveal(r: TextRange) {
        val l = layout?.takeIf { r.max < it.layoutInput.text.length } ?: return
        // The title stands above the text.
        val y = l.getLineTop(l.getLineForOffset(r.min)) + with(density) { 60.dp.toPx() }
        if (y < scroll.value + 40 || y > scroll.value + scroll.viewportSize * 0.8f) scroll.animateScrollTo((y - scroll.viewportSize / 3).toInt().coerceAtLeast(0))
    }
    fun turn(way: Int) { if (found.isNotEmpty()) { foundAt = Math.floorMod(foundAt + way, found.size); scope.launch { reveal(found[foundAt]) } } }
    LaunchedEffect(sought, finding) { foundAt = found.indexOfFirst { it.min >= open.value.selection.min }.coerceAtLeast(0); found.getOrNull(foundAt)?.let { reveal(it) } }

    var over by remember { mutableStateOf(false) }
    val drop by rememberUpdatedState<(Dropped) -> Unit>({ d -> scope.launch { put(desk, keys, d) } })
    val target = remember {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) { over = true }
            override fun onExited(event: DragAndDropEvent) { over = false }
            override fun onEnded(event: DragAndDropEvent) { over = false }
            override fun onDrop(event: DragAndDropEvent): Boolean {
                over = false
                val d = runCatching { dropped(event.awtTransferable, words = false) }.getOrNull() ?: return false
                drop(d)
                return true
            }
        }
    }
    fun key(e: KeyEvent): Boolean {
        if (!e.isCtrlPressed) return false
        return when (e.key) {
            Key.Z -> { if (if (e.isShiftPressed) open.redo() else open.undo()) desk.typed++; true }
            Key.Y -> { if (open.redo()) desk.typed++; true }
            Key.V -> files.clipboard()?.let { drop(it); true } ?: false
            else -> false
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().dragAndDropTarget({ e -> runCatching { dropped(e.awtTransferable, words = false) != null }.getOrDefault(true) }, target)) {
        val high = maxHeight
        Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            BasicTextField(
                open.name, { open.name = it.replace('\n', ' '); desk.typed++ },
                textStyle = Title.copy(color = colors.onSurface), cursorBrush = SolidColor(colors.primary), singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next), keyboardActions = KeyboardActions(onAny = { body.requestFocus() }),
                modifier = Modifier.widthIn(max = PageWidth).fillMaxWidth().padding(bottom = 14.dp).focusRequester(name)
                    .onPreviewKeyEvent { e -> (e.type == KeyEventType.KeyDown && (e.key == Key.DirectionDown || e.key == Key.Enter)).also { if (it) body.requestFocus() } }
                    .testTag("long-title"),
                decorationBox = { f -> Box { if (open.name.isEmpty()) Text("Title", style = Title, color = colors.onSurfaceVariant.copy(alpha = 0.5f)); f() } },
            )
            LongEditor(
                open.value, { edit(it, typing = true) }, pictures::at,
                Modifier.widthIn(max = PageWidth).focusRequester(body),
                onEdit = { edit(it, typing = false) }, onKey = ::key, onLayout = { layout = it },
                found = found, foundAt = foundAt, minHeight = (high - 140.dp).coerceAtLeast(120.dp),
            )
            Spacer(Modifier.height(80.dp))
        }
        if (over) Box(Modifier.fillMaxSize().padding(8.dp).border(2.dp, colors.primary, RoundedCornerShape(16.dp)).background(colors.primary.copy(alpha = 0.06f), RoundedCornerShape(16.dp)))
        if (finding) FindBar(sought, { sought = it }, if (sought.isEmpty()) "" else if (found.isEmpty()) "None" else "${foundAt + 1} of ${found.size}", finds, ::turn, Modifier.align(Alignment.TopEnd).padding(end = 24.dp)) {
            // Back to the text, where it was found.
            found.getOrNull(foundAt)?.let { open.write(open.value.copy(selection = it), typing = false) }
            onFound(); body.requestFocus()
        }
    }
}

/** Where [text] has [what], big letters or small. */
internal fun occurrences(text: String, what: String): List<TextRange> {
    if (what.isEmpty()) return emptyList()
    val out = ArrayList<TextRange>()
    var at = text.indexOf(what, 0, ignoreCase = true)
    while (at >= 0 && out.size < 2_000) { out += TextRange(at, at + what.length); at = text.indexOf(what, at + what.length, ignoreCase = true) }
    return out
}

@Composable
private fun FindBar(sought: String, onSought: (String) -> Unit, count: String, asks: Int, onTurn: (Int) -> Unit, modifier: Modifier, onClose: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    LaunchedEffect(asks) { focus.requestFocus() }
    BackHandler(onBack = onClose)
    Row(
        modifier.shadow(6.dp, CircleShape).clip(CircleShape).background(colors.surfaceContainerHigh).height(44.dp).padding(start = 18.dp, end = 4.dp).testTag("find-bar"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(200.dp)) {
            if (sought.isEmpty()) Text("Find in this note", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            BasicTextField(
                sought, onSought, singleLine = true, textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface), cursorBrush = SolidColor(colors.primary),
                modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("find").onPreviewKeyEvent { e -> (e.type == KeyEventType.KeyDown && e.key == Key.Enter).also { if (it) onTurn(if (e.isShiftPressed) -1 else 1) } },
            )
        }
        Text(count, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, modifier = Modifier.width(70.dp).padding(start = 8.dp))
        NuoIconButton(R.drawable.ic_arrow_up, "Previous", { onTurn(-1) }, Modifier.size(34.dp), iconSize = 16.dp)
        NuoIconButton(R.drawable.ic_arrow_down, "Next", { onTurn(1) }, Modifier.size(34.dp), iconSize = 16.dp)
        NuoIconButton(R.drawable.ic_close, "Close", onClose, Modifier.size(34.dp), iconSize = 14.dp)
    }
}

@Composable
private fun WriteOrRead(reading: Boolean, onChange: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.clip(CircleShape).background(colors.surfaceContainer).padding(3.dp)) {
        listOf("Write" to false, "Read" to true).forEach { (what, r) ->
            Text(
                what, style = MaterialTheme.typography.labelLarge, color = if (r == reading) colors.onSurface else colors.onSurfaceVariant,
                modifier = Modifier.clip(CircleShape).background(if (r == reading) colors.secondaryContainer else Color.Transparent).selectable(r == reading, role = Role.RadioButton) { onChange(r) }.padding(horizontal = 14.dp, vertical = 6.dp),
            )
        }
    }
}

/** Says a note is shared, and shows its file. */
@Composable
private fun SharedMark(file: File, files: DeskFiles) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.padding(start = 6.dp).clip(CircleShape).background(colors.primary.copy(alpha = 0.12f)).clickable(onClickLabel = "Show the file", role = Role.Button) { files.show(file) }.padding(horizontal = 12.dp, vertical = 6.dp).testTag("shared-mark"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_computer), null, tint = colors.primary, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(7.dp))
        Text("Shared", style = MaterialTheme.typography.labelLarge, color = colors.primary)
    }
}

@Composable
private fun PageMenu(
    shared: Boolean, onAttach: () -> Unit, onShare: () -> Unit, onUnshare: () -> Unit, onExport: () -> Unit, onMove: () -> Unit, onRenameFolder: (() -> Unit)?, onExportAll: () -> Unit, onBin: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    @Composable
    fun item(icon: Int, what: String, act: () -> Unit) = DropdownMenuItem(
        text = { Text(what, style = MaterialTheme.typography.bodyMedium) },
        leadingIcon = { Icon(painterResource(icon), null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp)) },
        onClick = { open = false; act() },
    )
    Box {
        NuoIconButton(R.drawable.ic_more, "More", { open = true }, iconSize = 20.dp)
        NuoMenu(open, { open = false }, alignEnd = true) {
            item(R.drawable.ic_image, "Add a picture or file", onAttach)
            if (shared) item(R.drawable.ic_computer, "Stop sharing here", onUnshare) else item(R.drawable.ic_computer, "Share on this computer", onShare)
            item(R.drawable.ic_share, "Export this note", onExport)
            item(R.drawable.ic_download, "Export all long notes", onExportAll)
            item(R.drawable.ic_archive, "Move to a folder", onMove)
            if (onRenameFolder != null) item(R.drawable.ic_edit, "Rename its folder", onRenameFolder)
            item(R.drawable.ic_trash, "Move to the bin", onBin)
        }
    }
}

@Composable
private fun Welcome(none: Boolean, loaded: Boolean, onNew: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    if (!loaded) return
    Column(Modifier.fillMaxSize().padding(bottom = 80.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(painterResource(R.drawable.ic_file), null, tint = colors.onSurfaceVariant.copy(alpha = 0.6f), modifier = Modifier.size(40.dp))
        Spacer(Modifier.height(14.dp))
        Text(if (none) "Longer notes, in Markdown, live here." else "Pick a note, or start one.", style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
        Spacer(Modifier.height(18.dp))
        NewButton("New long note", "welcome-new", onNew)
    }
}

@Composable
private fun BinList(notes: List<LongNote>, zone: ZoneId, onRestore: (LongNote) -> Unit, onDelete: (List<String>) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val day = remember { DateTimeFormatter.ofPattern("d MMMM", Locale.ENGLISH) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).testTag("long-bin"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.widthIn(max = PageWidth).fillMaxWidth().padding(start = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (notes.isEmpty()) "The bin is empty." else "Long notes in the bin go for good after ${LongNote.BinDays} days.", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, modifier = Modifier.weight(1f))
            if (notes.isNotEmpty()) TextPill("Empty bin", colors.primary) { onDelete(notes.map { it.key }) }
        }
        notes.forEach { n ->
            key(n.key) {
                Row(Modifier.widthIn(max = PageWidth).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(colors.surfaceContainer).padding(start = 18.dp, end = 8.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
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
private fun TextPill(what: String, color: Color, onClick: () -> Unit) =
    Text(what, style = MaterialTheme.typography.labelLarge, color = color, modifier = Modifier.clip(CircleShape).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp))

/** A small card over the page, for one question. */
@Composable
private fun <T : Any> BoxScope.Small(what: T?, onDismiss: () -> Unit, width: Dp = 440.dp, content: @Composable (T) -> Unit) {
    com.alayshoo.nuo.ui.calendar.Scrim(what != null, onDismiss)
    if (what == null) return
    BackHandler(onBack = onDismiss)
    val shape = RoundedCornerShape(24.dp)
    Column(Modifier.align(Alignment.Center).padding(24.dp).widthIn(max = width).fillMaxWidth().shadow(24.dp, shape).clip(shape).background(MaterialTheme.colorScheme.surface).clickable(remember { MutableInteractionSource() }, indication = null) {}.padding(24.dp).testTag("small-card")) { content(what) }
}

@Composable
private fun SmallTitle(text: String) = Text(text, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)

@Composable
private fun SmallText(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.padding(top = 10.dp))

@Composable
private fun SmallButtons(act: String, onCancel: () -> Unit, danger: Boolean = false, onAct: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(top = 20.dp), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
        TextPill("Cancel", colors.onSurfaceVariant, onCancel)
        Spacer(Modifier.width(8.dp))
        Text(act, style = MaterialTheme.typography.labelLarge, color = if (danger) colors.onError else colors.onPrimary, modifier = Modifier.clip(CircleShape).background(if (danger) colors.error else colors.primary).clickable(role = Role.Button, onClick = onAct).padding(horizontal = 20.dp, vertical = 10.dp).testTag("small-act"))
    }
}

/** A folder to type, or one there already to pick. */
@Composable
private fun FolderCard(title: String, now: String, folders: List<String>, act: String, onPick: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    var typed by remember { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(now, TextRange(0, now.length))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    fun done() = onPick(LongNote.tidyFolder(typed.text))
    SmallTitle(title)
    Box(Modifier.padding(top = 14.dp).fillMaxWidth().height(46.dp).clip(CircleShape).background(colors.surfaceContainer).padding(horizontal = 18.dp), contentAlignment = Alignment.CenterStart) {
        if (typed.text.isEmpty()) Text("Such as Work/Ideas; empty for none", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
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
