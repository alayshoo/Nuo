@file:OptIn(ExperimentalFoundationApi::class)

package com.alayshoo.nuo.desktop

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.foundation.layout.offset
import kotlinx.coroutines.CoroutineScope
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.Doc
import com.alayshoo.nuo.server.LedgerSync
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.components.NuoMenu
import com.alayshoo.nuo.ui.docs.BinList
import com.alayshoo.nuo.ui.docs.DocEditor
import com.alayshoo.nuo.ui.docs.DocReader
import com.alayshoo.nuo.ui.docs.DocWidth
import com.alayshoo.nuo.ui.docs.DocsDesk
import com.alayshoo.nuo.ui.docs.FolderCard
import com.alayshoo.nuo.ui.docs.MdEdit
import com.alayshoo.nuo.ui.docs.MdKind
import com.alayshoo.nuo.ui.docs.OpenDoc
import com.alayshoo.nuo.ui.docs.Pictures
import com.alayshoo.nuo.ui.docs.Small
import com.alayshoo.nuo.ui.docs.SmallButtons
import com.alayshoo.nuo.ui.docs.SmallText
import com.alayshoo.nuo.ui.docs.SmallTitle
import com.alayshoo.nuo.ui.docs.matching
import com.alayshoo.nuo.ui.docs.mdLines
import com.alayshoo.nuo.ui.finance.SyncBadge
import com.alayshoo.nuo.ui.finance.SyncProblem
import com.alayshoo.nuo.ui.notes.wallSpring
import com.alayshoo.nuo.ui.theme.Poppins
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val Title = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.ExtraBold, fontSize = 32.sp, lineHeight = 42.sp)

/** What a small card over the page asks. */
internal sealed interface Asked {
    class Move(val key: String) : Asked
    class Rename(val key: String) : Asked
    class MoveFolder(val folder: String) : Asked
    /** [folder] would become [to], where there's one already. */
    class JoinFolder(val folder: String, val to: String) : Asked
    class RenameFolder(val folder: String) : Asked
    class Share(val key: String) : Asked
    class ShareFolder(val folder: String) : Asked
    class Forever(val keys: List<String>) : Asked
}

/** What can be done with a doc or a folder, from its row in the sidebar and from its page. */
internal class DocActs(val desk: DocsDesk, val shared: SharedFolder, private val keys: Shortcuts, private val files: DeskFiles, private val scope: CoroutineScope, private val today: () -> LocalDate) {
    /** Brings the page to the front, when a chat is over it. */
    var uncover: () -> Unit = {}
    fun show(key: String) { uncover(); desk.show(key) }
    /** A new doc in [folder], or beside the one that's open. */
    fun start(folder: String? = null) { uncover(); if (folder == null) desk.start() else desk.start(folder) }
    fun showBin() { uncover(); desk.showBin() }

    /** The card over the page. */
    var asked by mutableStateOf<Asked?>(null)

    /** Asks about a doc, once what's on the page is kept. */
    fun ask(key: String, what: (String) -> Asked) = desk.keep { if (desk.note(key) != null) asked = what(key) }
    fun ask(what: Asked) = desk.keep { asked = what }

    fun unshare(key: String) { scope.launch { shared.unshare(key) } }
    fun unshareFolder(folder: String) { scope.launch { shared.unshareFolder(folder) } }
    fun share(key: String) { scope.launch { shared.share(key) } }
    fun shareFolder(folder: String) { scope.launch { shared.shareFolder(folder) } }

    fun renameFolder(from: String, to: String) { if (to != from) scope.launch { shared.renaming(from, to) { desk.renameFolder(from, to) } } }

    /** Puts a doc in [folder], where it was dropped. */
    fun move(key: String, folder: String) {
        if (desk.note(key)?.folder == folder) return
        desk.change(key) { it.copy(folder = folder) }
        // Said, as it's a file any app can read from now on.
        if (shared.covers(folder) && key !in shared.paths) keys.notice = "Moved to “${folder.substringAfterLast('/')}”, which is shared on this computer."
    }

    /** Puts a folder, with all that's in it, in the folder [into]; "" is the top. */
    fun moveFolder(folder: String, into: String) {
        val to = if (into.isEmpty()) folder.substringAfterLast('/') else "$into/${folder.substringAfterLast('/')}"
        // Not into itself.
        if (to == folder || into == folder || into.startsWith("$folder/")) return
        if (desk.inside(folder).any { (to + it.folder.removePrefix(folder)).let { f -> Doc.tidyFolder(f) != f } }) { keys.notice = "That's too many folders inside each other."; return }
        if (putFolder(folder, to) && shared.covers(into) && !shared.covers(folder)) keys.notice = "Moved to “${into.substringAfterLast('/')}”, which is shared on this computer."
    }

    /** [folder] becomes [to]; false if it asks first, as there's one already. */
    fun putFolder(folder: String, to: String): Boolean {
        if (desk.inside(to).any { it.folder != folder && !it.folder.startsWith("$folder/") }) { ask(Asked.JoinFolder(folder, to)); return false }
        renameFolder(folder, to)
        return true
    }

    fun bin(key: String) { desk.toBin(key); keys.notice = "Moved to the bin." }
    fun binFolder(folder: String) {
        val n = desk.inside(folder).size
        desk.binFolder(folder)
        keys.notice = if (n == 1) "Moved 1 doc to the bin." else "Moved $n docs to the bin."
    }

    fun showFolder(folder: String) = files.show(File(shared.root, NoteFiles.folder(folder)))

    fun export(key: String) = desk.note(key)?.let { export(listOf(it), it.title) }
    fun exportFolder(folder: String) = export(desk.inside(folder), folder.substringAfterLast('/'), below = folder.length)
    fun exportAll() = export(desk.store.notes.filter { !it.trashed }, "Nuo docs ${today()}")

    /** [below]: how much of each one's folder the name of the export already says. */
    private fun export(notes: List<Doc>, name: String, below: Int = 0) {
        desk.keep {
            val to = files.folder("Export to a folder") ?: return@keep
            // As they are now that what was on the page is kept.
            val now = notes.mapNotNull { desk.note(it.key) }.map { it.copy(folder = it.folder.drop(below).trimStart('/')) }
            scope.launch {
                keys.notice = try {
                    val e = NoteFiles.export(now, to, name, desk.store::file)
                    files.show(e.to)
                    if (e.missing.isEmpty()) "Exported to ${e.to.name}." else "Exported, but ${if (e.missing.size == 1) "1 file" else "${e.missing.size} files"} couldn't be fetched: ${e.missing.take(3).joinToString(", ")}."
                } catch (x: java.io.IOException) { "That couldn't be written there: ${x.message}" }
            }
        }
    }
}

/** A doc or a folder on its way to another folder. [folder]: which one it is, if it's a folder. */
private data class Load(val key: String, val title: String, val folder: String? = null) {
    /** Whether [f] goes along with it. */
    fun has(f: String) = folder != null && (f == folder || f.startsWith("$folder/"))
}

/** A [load] held by the mouse. */
private class Carried(val load: Load, val at: Offset)

/** Where docs and folders can be dropped, and what is being carried there. Places are measured from the window's corner. */
private class Carrying {
    var now by mutableStateOf<Carried?>(null)
    /** Each row, with the folder it's of or in. */
    val rows = HashMap<String, Pair<String, LayoutCoordinates>>()
    /** The folder the mouse is over; "" is the top, null none. */
    val over: String? by derivedStateOf {
        val c = now ?: return@derivedStateOf null
        // A folder can't be put in itself.
        rows.values.firstOrNull { (_, row) -> row.isAttached && row.boundsInRoot().contains(c.at) }?.first?.takeIf { !c.load.has(it) }
    }
}

/** What this row is of can be picked up and dropped on a folder, or on a doc in it. */
@Composable
private fun Modifier.carried(carrying: Carrying, load: Load, onDrop: (String) -> Unit): Modifier {
    val held by rememberUpdatedState(load)
    val drop by rememberUpdatedState(onDrop)
    var place by remember { mutableStateOf<LayoutCoordinates?>(null) }
    DisposableEffect(Unit) { onDispose { if (carrying.now?.load?.key == held.key) carrying.now = null } }
    return onGloballyPositioned { place = it }.pointerInput(Unit) {
        awaitEachGesture {
            // Before the row, which would take the end of it for a click.
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (!currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
            try {
                while (true) {
                    val c = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                    // A hand that shakes a little as it clicks carries nothing.
                    if (carrying.now == null && (c.position - down.position).getDistance() < 6.dp.toPx()) { if (c.pressed) continue else break }
                    c.consume()
                    if (!c.pressed) {
                        val to = carrying.over
                        carrying.now = null
                        if (to != null) drop(to)
                        break
                    }
                    place?.takeIf { it.isAttached }?.let { carrying.now = Carried(held, it.localToRoot(c.position)) }
                }
            } finally { carrying.now = null }
        }
    }
}

/** The docs' part of the sidebar: every folder and note, or what a search finds. */
@Composable
internal fun DocsTree(acts: DocActs, search: FocusRequester, scroll: ScrollState) {
    val desk = acts.desk
    val shared = acts.shared
    val colors = MaterialTheme.colorScheme
    val notes = desk.store.notes.filter { !it.trashed }
    val carrying = remember { Carrying() }
    var top by remember { mutableStateOf<LayoutCoordinates?>(null) }
    Spacer(Modifier.height(12.dp).onGloballyPositioned { top = it })
    val folderOver = carrying.over
    // A closed folder opens when a doc is held over it.
    LaunchedEffect(folderOver) { if (!folderOver.isNullOrEmpty() && folderOver in desk.folded) { delay(700); desk.folded.remove(folderOver) } }
    // Near the top or the bottom the list goes on.
    val near = with(LocalDensity.current) { 28.dp.toPx() }
    val way by remember {
        derivedStateOf {
            val y = carrying.now?.at?.y
            val from = top?.takeIf { it.isAttached }?.positionInRoot()?.y?.plus(scroll.value)
            if (y == null || from == null) 0 else if (y < from + near) -1 else if (y > from + scroll.viewportSize - near) 1 else 0
        }
    }
    LaunchedEffect(way) { while (way != 0 && scroll.scrollBy(way * near / 4) != 0f) withFrameNanos { } }
    Row(
        Modifier.fillMaxWidth().height(38.dp).clip(CircleShape).background(colors.surfaceContainerHigh).padding(start = 13.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_search), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(17.dp))
        Spacer(Modifier.width(9.dp))
        Box(Modifier.weight(1f)) {
            if (desk.query.isEmpty()) Text("Search docs", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, maxLines = 1)
            BasicTextField(
                desk.query, { desk.query = it }, singleLine = true, textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface), cursorBrush = SolidColor(colors.primary),
                modifier = Modifier.fillMaxWidth().focusRequester(search).testTag("doc-search"),
            )
        }
        if (desk.query.isNotEmpty()) NuoIconButton(R.drawable.ic_close, "Clear search", { desk.query = "" }, Modifier.size(30.dp), iconSize = 14.dp)
    }
    if (desk.query.isNotBlank()) {
        val found = remember(notes, desk.query) { notes.matching(desk.query) }
        SideLabel(if (found.isEmpty()) "Nothing found" else if (found.size == 1) "1 doc" else "${found.size} docs")
        found.take(200).forEach { (n, line) ->
            WithMenu({ DocMenu(acts, n.key) }) { Column(
                Modifier.fillMaxWidth().padding(vertical = 1.dp).clip(RoundedCornerShape(14.dp)).background(if (desk.open?.key == n.key) colors.secondaryContainer else Color.Transparent)
                    .clickable { acts.show(n.key) }.padding(horizontal = 12.dp, vertical = 7.dp).testTag("found-${n.title}"),
            ) {
                Text(n.title, style = MaterialTheme.typography.labelLarge, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (line.isNotEmpty()) Text(line, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            } }
        }
        return
    }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(if (folderOver == "") colors.primary.copy(alpha = 0.14f) else Color.Transparent)
            .onGloballyPositioned { carrying.rows["top"] = "" to it }.testTag("folders"),
        verticalAlignment = Alignment.Bottom,
    ) {
        Box(Modifier.weight(1f)) { SideLabel("Folders") }
        NuoIconButton(R.drawable.ic_plus, "New doc", { acts.start() }, Modifier.size(30.dp).testTag("new-doc"), iconSize = 16.dp)
    }
    val folders = remember(notes) { DocsDesk.folders(notes) }
    val byFolder = remember(notes) { notes.groupBy { it.folder }.mapValues { (_, l) -> l.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.title }) } }
    val motion = MaterialTheme.motionScheme
    @Composable
    fun level(at: String, deep: Int) {
        folders.filter { it.substringBeforeLast('/', "") == at }.forEach { f ->
            key("f$f") {
                val shut = f in desk.folded
                DisposableEffect(Unit) { onDispose { carrying.rows.remove("f$f") } }
                Box(
                    Modifier.onGloballyPositioned { carrying.rows["f$f"] = f to it }.graphicsLayer { alpha = if (carrying.now?.load?.has(f) == true) 0.4f else 1f }
                        .carried(carrying, Load("f$f", f.substringAfterLast('/'), f)) { acts.moveFolder(f, it) },
                ) { TreeRow(f.substringAfterLast('/'), deep, folder = true, shut = shut, shared = shared.covers(f), over = folderOver == f, tag = "folder-$f", menu = { FolderMenu(acts, f) }, onPlus = { desk.folded.remove(f); acts.start(f) }) { if (shut) desk.folded.remove(f) else desk.folded.add(f) } }
                AnimatedVisibility(
                    !shut,
                    enter = fadeIn(motion.defaultEffectsSpec()) + expandVertically(wallSpring(IntSize.VisibilityThreshold), Alignment.Top),
                    exit = fadeOut(motion.fastEffectsSpec()) + shrinkVertically(wallSpring(IntSize.VisibilityThreshold), Alignment.Top),
                ) { Column { level(f, deep + 1) } }
            }
        }
        byFolder[at].orEmpty().forEach { n ->
            key(n.key) {
                DisposableEffect(Unit) { onDispose { carrying.rows.remove(n.key) } }
                Box(
                    Modifier.onGloballyPositioned { carrying.rows[n.key] = at to it }.graphicsLayer { alpha = if (carrying.now?.load?.let { it.key == n.key || it.has(at) } == true) 0.4f else 1f }
                        .carried(carrying, Load(n.key, n.title)) { acts.move(n.key, it) },
                ) { TreeRow(n.title, deep, selected = desk.open?.key == n.key && !desk.bin, shared = n.key in shared.paths, tag = "doc-${n.title}", menu = { DocMenu(acts, n.key) }) { acts.show(n.key) } }
            }
        }
    }
    carrying.now?.let { c ->
        // In a window of its own, as the sidebar ends where the page begins.
        Popup(remember(c.at) { AtMouse(c.at.round()) }) {
            Row(Modifier.padding(12.dp).shadow(6.dp, CircleShape).background(colors.surfaceContainerHigh, CircleShape).padding(horizontal = 12.dp, vertical = 6.dp).testTag("carried"), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(if (c.load.folder != null) R.drawable.ic_archive else R.drawable.ic_file), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(7.dp))
                Text(c.load.title, style = MaterialTheme.typography.bodyMedium, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 200.dp))
            }
        }
    }
    level("", 0)
    desk.open?.let { o -> if (o.isNew && desk.note(o.key) == null) TreeRow(o.name.ifBlank { "New doc" }, 0, selected = true, tag = "doc-new") {} }
    Spacer(Modifier.height(10.dp))
    SideRow(R.drawable.ic_trash, "Bin", desk.bin, desk.store.notes.count { it.trashed }, quiet = true) { acts.showBin() }
}

/** Just off the mouse, which stays over what's under it. */
private class AtMouse(private val at: IntOffset) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize) = at + IntOffset(2, 2)
}

@Composable
private fun TreeRow(name: String, deep: Int, folder: Boolean = false, shut: Boolean = false, selected: Boolean = false, shared: Boolean = false, over: Boolean = false, tag: String, menu: (@Composable MenuItems.() -> Unit)? = null, onPlus: (() -> Unit)? = null, onClick: () -> Unit) = WithMenu(menu) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val turned by animateFloatAsState(if (shut) 0f else 90f, wallSpring(), label = "arrow")
    Row(
        Modifier.padding(vertical = 1.dp).fillMaxWidth().height(32.dp).clip(CircleShape)
            .lit(selected && !over, interaction).background(if (over) colors.primary.copy(alpha = 0.14f) else Color.Transparent)
            .clickable(interaction, indication = null, onClick = onClick).padding(start = (12 + deep * 16).dp, end = 4.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (folder) Icon(painterResource(R.drawable.ic_chevron), if (shut) "Closed" else "Open", tint = colors.onSurfaceVariant, modifier = Modifier.size(12.dp).graphicsLayer { rotationZ = turned })
        else Icon(painterResource(R.drawable.ic_file), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(if (folder) 9.dp else 7.dp))
        Text(name, style = if (folder) MaterialTheme.typography.labelLarge else MaterialTheme.typography.bodyMedium, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (onPlus != null && hovered) NuoIconButton(R.drawable.ic_plus, "New doc in $name", onPlus, Modifier.size(26.dp), iconSize = 13.dp)
        if (shared) Icon(painterResource(R.drawable.ic_computer), "Shared on this computer", tint = colors.primary, modifier = Modifier.padding(end = 8.dp).size(14.dp))
    }
}

/** The rows of a menu, each closing it: close together, as they're for a mouse and not a finger. */
internal class MenuItems(private val close: () -> Unit) {
    @Composable
    fun item(icon: Int, what: String, act: () -> Unit) = Row(
        Modifier.fillMaxWidth().padding(horizontal = 6.dp).height(30.dp).clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button) { close(); act() }.padding(start = 9.dp, end = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(icon), null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(10.dp))
        Text(what, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
    }
}

/** [content] with a [menu] where it's right-clicked. */
@Composable
private fun WithMenu(menu: (@Composable MenuItems.() -> Unit)?, content: @Composable () -> Unit) {
    if (menu == null) return content()
    var at by remember { mutableStateOf(Offset.Zero) }
    var open by remember { mutableStateOf(false) }
    Box(
        Modifier.pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    // Before the row, which would take it for a click.
                    val e = awaitPointerEvent(PointerEventPass.Initial)
                    if (e.type != PointerEventType.Press || !e.buttons.isSecondaryPressed) continue
                    e.changes.forEach { it.consume() }
                    at = e.changes.first().position
                    open = true
                }
            }
        },
    ) {
        content()
        Box(Modifier.offset { at.round() }) { NuoMenu(open, { open = false }) { MenuItems { open = false }.menu() } }
    }
}

@Composable
private fun MenuItems.FolderMenu(acts: DocActs, folder: String) {
    val shared = acts.shared.covers(folder)
    item(R.drawable.ic_plus, "New doc here") { acts.desk.folded.remove(folder); acts.start(folder) }
    if (shared) {
        item(R.drawable.ic_file, "Show its files") { acts.showFolder(folder) }
        item(R.drawable.ic_computer, "Stop sharing here") { acts.unshareFolder(folder) }
    } else item(R.drawable.ic_computer, "Share on this computer") { acts.ask(Asked.ShareFolder(folder)) }
    item(R.drawable.ic_share, "Export this folder") { acts.exportFolder(folder) }
    item(R.drawable.ic_edit, "Rename") { acts.ask(Asked.RenameFolder(folder)) }
    item(R.drawable.ic_archive, "Move to a folder") { acts.ask(Asked.MoveFolder(folder)) }
    item(R.drawable.ic_trash, "Move to the bin") { acts.binFolder(folder) }
}

@Composable
private fun MenuItems.DocMenu(acts: DocActs, key: String) {
    ShareItem(acts, key)
    item(R.drawable.ic_share, "Export this doc") { acts.export(key) }
    item(R.drawable.ic_edit, "Rename") { acts.ask(key, Asked::Rename) }
    item(R.drawable.ic_archive, "Move to a folder") { acts.ask(key, Asked::Move) }
    item(R.drawable.ic_trash, "Move to the bin") { acts.bin(key) }
}

@Composable
private fun MenuItems.ShareItem(acts: DocActs, key: String) {
    if (key in acts.shared.paths) item(R.drawable.ic_computer, "Stop sharing here") { acts.unshare(key) }
    else item(R.drawable.ic_computer, "Share on this computer") { acts.ask(key, Asked::Share) }
}

/** The doc being written or read, and the bin. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun DocsPage(acts: DocActs, keys: Shortcuts, zone: ZoneId, search: FocusRequester, files: DeskFiles) {
    val desk = acts.desk
    val shared = acts.shared
    val colors = MaterialTheme.colorScheme
    val store = desk.store
    val scope = rememberCoroutineScope()
    var explaining by remember { mutableStateOf(false) }
    var finding by remember { mutableStateOf(false) }
    var finds by remember { mutableIntStateOf(0) }
    val open = desk.open

    LaunchedEffect(desk.typed) { if (desk.typed > 0) { delay(1_000); desk.keep() } }
    LaunchedEffect(store.notes, open) {
        val o = open ?: return@LaunchedEffect
        val at = desk.note(o.key)
        if (at?.trashed == true || at == null && !o.isNew && store.loaded) desk.leave(o) else o.follow()
    }
    LaunchedEffect(open?.key) { finding = false }
    LaunchedEffect(store.syncProblem) { if (store.syncProblem == null) explaining = false }
    LaunchedEffect(shared.notice) { shared.notice?.let { keys.notice = it; shared.notice = null } }
    SideEffect {
        keys.keep = desk::keep
        keys.onPage[Key.F to false] = { acts.uncover(); if (desk.open != null && !desk.bin) { desk.reading = false; finding = true; finds++ } else search.requestFocus() }
        keys.onPage[Key.F to true] = { search.requestFocus() }
        keys.onPage[Key.N to false] = { acts.start() }
        keys.onPage[Key.S to false] = { desk.keep() }
        keys.onPage[Key.P to false] = { acts.uncover(); if (desk.open != null) desk.reading = !desk.reading }
    }
    DisposableEffect(Unit) { onDispose { desk.done(); keys.nothingOpen(); keys.onPage.clear() } }

    Box(Modifier.fillMaxSize().testTag("docs")) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().height(ToolRow).padding(start = 24.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    if (desk.bin) Text("Bin", style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
                    else if (open != null) Text(
                        open.folder.replace("/", "  /  ").ifEmpty { "No folder" }, style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false).clip(CircleShape).clickable(enabled = !open.isNew || open.value.text.isNotBlank(), onClickLabel = "Move to a folder") { acts.ask(open.key, Asked::Move) }.padding(horizontal = 10.dp, vertical = 6.dp).testTag("doc-folder"),
                    )
                    if (open != null && !desk.bin && open.key in shared.paths) SharedMark(shared.paths.getValue(open.key), files)
                }
                SyncBadge(store.sync, { if (store.sync == LedgerSync.Failed && store.syncProblem != null) explaining = true else store.reload() })
                if (open != null && !desk.bin) {
                    Spacer(Modifier.width(6.dp))
                    WriteOrRead(desk.reading) { desk.reading = it }
                    PageMenu(acts, open) { desk.reading = false; val picked = files.pick(); if (picked.isNotEmpty()) scope.launch { put(desk, keys, Dropped.Files(picked)) } }
                }
            }
            shared.problem?.let { said ->
                Text(said, style = MaterialTheme.typography.bodyMedium, color = colors.onErrorContainer, modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 8.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(colors.errorContainer).padding(horizontal = 16.dp, vertical = 10.dp))
            }
            when {
                desk.bin -> BinList(store.notes.filter { it.trashed }.sortedByDescending { it.edited }, zone, onRestore = { n -> store.save(n.copy(trashed = false), n) }, onDelete = { acts.asked = Asked.Forever(it) })
                open == null -> Welcome(store.notes.none { !it.trashed }, store.loaded, onNew = { acts.start() })
                else -> key(open.key) { NotePage(desk, open, keys, files, finding, finds, onFound = { finding = false }) }
            }
        }
        Small(acts.asked, { acts.asked = null }) { a -> Card(acts, a) { acts.asked = null } }
        SyncProblem(store.unsaved != null, store.unsaved, store.asOf, onRetry = store::reload, onDismiss = store::clearUnsaved, title = "That change wasn't saved", retry = "Sync again")
        SyncProblem(explaining && store.syncProblem != null && store.unsaved == null, store.syncProblem, store.asOf, onRetry = store::reload, onDismiss = { explaining = false })
    }
}

@Composable
private fun Card(acts: DocActs, a: Asked, close: () -> Unit) {
    val desk = acts.desk
    val store = desk.store
    @Composable
    fun plainly(what: String) {
        SmallText("$what\n${acts.shared.root}\nChange it there or here: both stay the same.")
        SmallText("Anyone and any app on this computer can read what's there, even while Nuo is locked.")
    }
    when (a) {
        is Asked.Move -> FolderCard("Move to a folder", desk.note(a.key)?.folder.orEmpty(), DocsDesk.folders(store.notes), "Move") { f -> close(); desk.change(a.key) { it.copy(folder = f) } }
        is Asked.Rename -> {
            val now = desk.note(a.key)?.name.orEmpty()
            FolderCard("Rename the doc", now, emptyList(), "Rename", hint = "Its name", tidy = Doc::tidyName) { to -> close(); if (to.isNotEmpty() && to != now) desk.change(a.key) { it.copy(name = to) } }
        }
        is Asked.MoveFolder -> {
            val name = a.folder.substringAfterLast('/')
            val others = DocsDesk.folders(store.notes).filter { it != a.folder && !it.startsWith("${a.folder}/") }
            FolderCard("Move “$name” to a folder", a.folder.substringBeforeLast('/', ""), others, "Move") { f ->
                close()
                acts.moveFolder(a.folder, f)
            }
        }
        is Asked.JoinFolder -> {
            val name = a.to.substringAfterLast('/')
            SmallTitle("Join the two “$name” folders?")
            SmallText("There's a “$name” in ${a.to.substringBeforeLast('/', "").substringAfterLast('/').let { if (it.isEmpty()) "the top folders" else "“$it”" }} already. What's in both ends up together.")
            SmallButtons("Join", close) { close(); acts.renameFolder(a.folder, a.to) }
        }
        is Asked.RenameFolder -> {
            val above = a.folder.substringBeforeLast('/', "")
            FolderCard("Rename the folder", a.folder.substringAfterLast('/'), emptyList(), "Rename", hint = "Its name") { f -> close(); if (f.isNotEmpty()) acts.putFolder(a.folder, Doc.tidyFolder("$above/$f")) }
        }
        is Asked.Share -> {
            SmallTitle("Share on this computer?")
            plainly("Nuo keeps “${desk.note(a.key)?.title}” as a Markdown file too, with its pictures, in")
            SmallButtons("Share", close) { close(); acts.share(a.key) }
        }
        is Asked.ShareFolder -> {
            val n = desk.inside(a.folder).size
            SmallTitle("Share “${a.folder.substringAfterLast('/')}” on this computer?")
            plainly("Nuo keeps ${if (n == 1) "the doc" else "the $n docs"} in it as Markdown files too, and any you add later, in the same folders as here, in")
            SmallButtons("Share", close) { close(); acts.shareFolder(a.folder) }
        }
        is Asked.Forever -> {
            SmallTitle(if (a.keys.size == 1) "Delete “${desk.note(a.keys[0])?.title}” for good?" else "Delete ${a.keys.size} docs for good?")
            SmallText("There's no way back from this.")
            SmallButtons("Delete", close, danger = true) { close(); store.delete(a.keys) }
        }
    }
}

/** Puts what was pasted or dropped where the caret is. */
private suspend fun put(desk: DocsDesk, keys: Shortcuts, what: Dropped) {
    val o = desk.open ?: return
    for ((name, bytes) in what.read()) {
        if (bytes == null) { keys.notice = "“$name” is too large or can't be read: files up to ${Doc.MaxFileBytes / (1024 * 1024)} MB go in a doc."; continue }
        val md = desk.attach(name, bytes) ?: return
        if (desk.open !== o) return
        val picture = md.startsWith("!")
        val v = o.value
        o.write(if (picture) MdEdit.block(v, md) else v.copy(text = v.text.replaceRange(v.selection.min, v.selection.max, md), selection = TextRange(v.selection.min + md.length)), typing = false)
        desk.typed++
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun NotePage(desk: DocsDesk, open: OpenDoc, keys: Shortcuts, files: DeskFiles, finding: Boolean, finds: Int, onFound: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val pictures = remember(open) { Pictures(desk, open, ::decode) }
    val load: suspend (String) -> ImageBitmap? = remember(open, open.files) { { pictures.load(it) } }
    val scroll = rememberScrollState()
    val body = remember { FocusRequester() }
    val name = remember { FocusRequester() }
    fun edit(v: androidx.compose.ui.text.input.TextFieldValue, typing: Boolean) { if (open.write(v, typing)) desk.typed++ }

    if (desk.reading) {
        DocReader(
            open.value.text, load, Modifier.fillMaxSize(), PaddingValues(start = 40.dp, end = 40.dp, bottom = 80.dp), DocWidth,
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
        // Ctrl with Alt is AltGr, which types letters.
        if (!e.isCtrlPressed || e.isAltPressed) return false
        return when (e.key) {
            Key.Z -> { if (if (e.isShiftPressed) open.redo() else open.undo()) desk.typed++; true }
            Key.Y -> { if (open.redo()) desk.typed++; true }
            Key.V -> files.clipboard()?.let { drop(it); true } ?: false
            else -> false
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().dragAndDropTarget({ e -> runCatching { dropped(e.awtTransferable, words = false) != null }.getOrDefault(true) }, target)) {
        val high = maxHeight
        val inView = remember { com.alayshoo.nuo.ui.docs.CaretInView() }
        CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides inView) { Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            BasicTextField(
                open.name, { open.name = it.replace('\n', ' '); desk.typed++ },
                textStyle = Title.copy(color = colors.onSurface), cursorBrush = SolidColor(colors.primary), singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next), keyboardActions = KeyboardActions(onAny = { body.requestFocus() }),
                modifier = Modifier.widthIn(max = DocWidth).fillMaxWidth().padding(bottom = 14.dp).focusRequester(name)
                    .onPreviewKeyEvent { e -> (e.type == KeyEventType.KeyDown && (e.key == Key.DirectionDown || e.key == Key.Enter)).also { if (it) body.requestFocus() } }
                    .testTag("doc-title"),
                decorationBox = { f -> Box { if (open.name.isEmpty()) Text("Title", style = Title, color = colors.onSurfaceVariant.copy(alpha = 0.5f)); f() } },
            )
            DocEditor(
                open.value, { edit(it, typing = true) }, pictures::at,
                Modifier.widthIn(max = DocWidth).focusRequester(body).onSizeChanged { inView.field = it.height },
                onEdit = { edit(it, typing = false) }, onKey = ::key, onLayout = { layout = it },
                found = found, foundAt = foundAt, minHeight = (high - 140.dp).coerceAtLeast(120.dp),
            )
            Spacer(Modifier.height(80.dp))
        } }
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
            if (sought.isEmpty()) Text("Find in this doc", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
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
private fun PageMenu(acts: DocActs, doc: OpenDoc, onAttach: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        NuoIconButton(R.drawable.ic_more, "More", { open = true }, iconSize = 20.dp)
        NuoMenu(open, { open = false }, alignEnd = true) {
            MenuItems { open = false }.run {
                item(R.drawable.ic_image, "Add a picture or file", onAttach)
                ShareItem(acts, doc.key)
                item(R.drawable.ic_share, "Export this doc") { acts.export(doc.key) }
                item(R.drawable.ic_download, "Export all docs") { acts.exportAll() }
                item(R.drawable.ic_archive, "Move to a folder") { acts.ask(doc.key, Asked::Move) }
                if (doc.folder.isNotEmpty()) item(R.drawable.ic_edit, "Rename its folder") { acts.ask(Asked.RenameFolder(doc.folder)) }
                item(R.drawable.ic_trash, "Move to the bin") { acts.bin(doc.key) }
            }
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
        Text(if (none) "Your Markdown docs live here." else "Pick a doc, or start one.", style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
        Spacer(Modifier.height(18.dp))
        NewButton("New doc", "welcome-new", onNew)
    }
}

