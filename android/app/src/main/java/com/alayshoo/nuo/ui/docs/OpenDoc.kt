package com.alayshoo.nuo.ui.docs

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.alayshoo.nuo.server.Doc
import com.alayshoo.nuo.server.DocsStore
import com.alayshoo.nuo.server.NoteFile
import com.alayshoo.nuo.server.cut
import com.alayshoo.nuo.server.sha256
import java.text.Normalizer

/** What was written before, to go back to. Letters typed one after the other are one step, up to the next word. */
internal class History(private val now: () -> Long = System::currentTimeMillis) {
    private val back = mutableStateListOf<TextFieldValue>()
    private val on = mutableStateListOf<TextFieldValue>()
    private var typedAt = 0L

    // removeLast is another function on newer Androids.
    private fun MutableList<TextFieldValue>.takeLast() = if (isEmpty()) null else removeAt(lastIndex)

    /** [was] is about to become [new]. */
    fun note(was: TextFieldValue, new: TextFieldValue, typing: Boolean) {
        val at = now()
        val letter = typing && was.selection.collapsed && new.text.length == was.text.length + 1 && new.selection.collapsed && new.text[(new.selection.start - 1).coerceAtLeast(0)].isLetterOrDigit()
        val same = letter && at - typedAt < 2_000 && back.isNotEmpty()
        typedAt = if (letter) at else 0
        on.clear()
        if (same) return
        back.add(was)
        while (back.size > 1 && (back.size > 500 || back.sumOf { it.text.length.toLong() } > 20_000_000)) back.removeAt(0)
    }

    val canUndo: Boolean get() = back.isNotEmpty()
    val canRedo: Boolean get() = on.isNotEmpty()
    fun undo(now: TextFieldValue): TextFieldValue? = back.takeLast()?.also { on.add(now); typedAt = 0 }
    fun redo(now: TextFieldValue): TextFieldValue? = on.takeLast()?.also { back.add(now); typedAt = 0 }
}

/**
 * The doc on the page. It's saved one save at a time, with the note as
 * last kept or opened ([base]) to tell what changed: what synced in meanwhile
 * isn't written over (see OfflineDocs.save). What couldn't be kept is
 * still here, and what was to follow, such as closing the page, doesn't happen.
 */
internal class OpenDoc(
    start: Doc,
    new: Boolean,
    private val stored: () -> Doc?,
    private val save: (Doc, from: Doc?, onKept: (Boolean) -> Unit) -> Unit,
) {
    val key = start.key
    var isNew by mutableStateOf(new)
        private set
    private var base = start
    /** Something written here was kept already, as it is a moment after each change. */
    private var written = false
    var name by mutableStateOf(start.name)
    var value by mutableStateOf(TextFieldValue(start.body))
        private set
    var files by mutableStateOf(start.files)
        private set
    val folder: String get() = stored()?.folder ?: base.folder
    private val history = History()

    private var saving = false
    private var again = false
    private val after = mutableListOf<() -> Unit>()

    private val page: Doc get() = base.copy(name = Doc.tidyName(name), body = value.text, files = files)
    private fun same(a: Doc, b: Doc) = a.copy(edited = b.edited) == b

    /** Typed, or changed by a shortcut. True if the text did. */
    fun write(v: TextFieldValue, typing: Boolean): Boolean {
        val new = if ('\r' in v.text) v.text.replace("\r\n", "\n").replace('\r', '\n').let { t ->
            fun at(o: Int) = o - v.text.substring(0, o).windowed(2).count { it == "\r\n" }
            TextFieldValue(t, TextRange(at(v.selection.start), at(v.selection.end)))
        } else v
        val changed = new.text != value.text
        if (changed) history.note(value, new, typing)
        value = new
        return changed
    }

    val canUndo: Boolean get() = history.canUndo
    val canRedo: Boolean get() = history.canRedo
    fun undo(): Boolean = history.undo(value)?.let { value = it; true } ?: false
    fun redo(): Boolean = history.redo(value)?.let { value = it; true } ?: false

    fun attach(f: NoteFile) { if (files.none { it.name == f.name }) files = files + f }

    /** Keeps the note as its page closes: named by its first line if it has no name, and without the files it doesn't speak of any more (one in a stretch of code left open is still its own). */
    fun done(then: (() -> Unit)? = null) {
        // Kept already, only while it's still as it was here: one deleted elsewhere isn't brought back
        // only to be named, nor one changed and binned there given back its old name and files.
        if (value.text != base.body || files != base.files || written && stored()?.let { same(it, base) } == true) {
            if (name.isBlank()) name = firstWords(value.text)
            filesIn(value.text).let { used -> files = files.filter { it.name in used || it.name.substringAfterLast('/') in value.text } }
        }
        keep(then)
    }

    fun keep(then: (() -> Unit)? = null) {
        if (then != null) after += then
        if (saving) again = true else step()
    }

    private fun step() {
        again = false
        val sent = page
        // Gone from the list while it was open, it comes back only if there's something new in it.
        if (same(sent, base) && !(isNew && (sent.name.isNotBlank() || sent.body.isNotBlank()))) {
            val then = after.toList()
            after.clear()
            then.forEach { it() }
            return
        }
        saving = true
        save(sent, base.takeIf { !isNew && stored() != null }) { kept ->
            saving = false
            if (kept) {
                if (sent.body != base.body || sent.files != base.files) written = true
                base = sent
                isNew = false
                if (again || after.isNotEmpty()) step()
            } else { again = false; after.clear() }
        }
    }

    /** Follows the note as it changed elsewhere, unless there's something on the page not kept yet. */
    fun follow() {
        val at = stored() ?: return
        if (isNew || saving || !same(page, base) || same(at, base)) { return }
        if (at.body != value.text) {
            val v = TextFieldValue(at.body, TextRange(value.selection.start.coerceAtMost(at.body.length)))
            history.note(value, v, typing = false)
            value = v
        }
        name = at.name; files = at.files; base = at
    }

    private fun firstWords(text: String): String =
        mdLines(text.take(4_000)).firstOrNull { it.kind != MdKind.Blank && it.kind !is MdKind.Image && it.kind != MdKind.Fence && it.kind != MdKind.Rule }
            ?.let { l -> Doc.tidyName(plain(text.substring(l.content, l.end)).cut(60)) }.orEmpty()
}

/** The docs in the window: the list in the sidebar, and the one open beside it. */
internal class DocsDesk(val store: DocsStore) {
    var open by mutableStateOf<OpenDoc?>(null)
        private set
    var query by mutableStateOf("")
    var bin by mutableStateOf(false)
        private set
    var reading by mutableStateOf(false)
    /** Folders folded up. */
    val folded = mutableStateListOf<String>()
    /** Goes up as what's on the page changes, so it's kept a moment after. */
    var typed by mutableStateOf(0)

    fun note(key: String): Doc? = store.notes.firstOrNull { it.key == key }

    fun keep(then: (() -> Unit)? = null) { open.let { if (it == null) then?.invoke() else it.keep(then) } }
    fun done(then: () -> Unit = {}) { open.let { if (it == null) then() else it.done(then) } }

    fun show(key: String) {
        if (open?.key == key && !bin) return
        done {
            note(key)?.let { n ->
                bin = false
                open = OpenDoc(n, false, { note(key) }, store::save)
            }
        }
    }

    fun start(folder: String = open?.takeIf { !bin }?.folder.orEmpty()) = done {
        val n = Doc(Doc.newKey(), "", folder)
        bin = false; reading = false; query = ""
        open = OpenDoc(n, true, { note(n.key) }, store::save)
    }

    fun close() { open = null }

    /** Closes [o], gone or binned elsewhere, once what was typed in it is kept. */
    fun leave(o: OpenDoc) = o.done { if (open === o) open = null }
    fun closeBin() { bin = false }
    fun showBin() = done { open = null; bin = true }

    /** Changes a note beside what's written in it, once that's kept. */
    fun change(key: String, what: (Doc) -> Doc) {
        fun act() { note(key)?.let { n -> store.save(what(n), n) } }
        if (open?.key == key) keep(::act) else act()
    }

    fun toBin(key: String) {
        if (open?.key == key) done { open = null; change(key) { it.copy(trashed = true) } } else change(key) { it.copy(trashed = true) }
    }

    /** The notes in [folder] and below it, but for the bin's. */
    fun inside(folder: String): List<Doc> = store.notes.filter { !it.trashed && (it.folder == folder || it.folder.startsWith("$folder/")) }

    /** All that's in [folder], to the bin: put back, they're in it again. */
    fun binFolder(folder: String) {
        fun act() = store.saveAll(inside(folder).map { it.copy(trashed = true) })
        if (inside(folder).any { it.key == open?.key }) done { open = null; act() } else act()
    }

    /** [from] and all that's in it, as [to]. */
    fun renameFolder(from: String, to: String) = keep {
        val shut = folded.filter { it == from || it.startsWith("$from/") }
        folded.removeAll(shut)
        folded.addAll(shut.map { Doc.tidyFolder(to + it.removePrefix(from)) })
        store.saveAll(store.notes.filter { it.folder == from || it.folder.startsWith("$from/") }.map { it.copy(folder = Doc.tidyFolder(to + it.folder.removePrefix(from))) })
    }

    /** Puts a file with the note that's open: the Markdown for it, or null if it couldn't be kept. */
    suspend fun attach(name: String, bytes: ByteArray): String? {
        val o = open ?: return null
        val hash = store.addFile(bytes) ?: return null
        val f = NoteFile(attachmentName(name, hash), hash)
        o.attach(f)
        val stem = name.substringBeforeLast('.').filterNot { it in "[]\n\r" }
        return if (isPicture(name)) "![$stem](${f.name})" else "[${name.filterNot { it in "[]\n\r" }}](${f.name})"
    }

    companion object {
        fun isPicture(name: String) = name.substringAfterLast('.', "").lowercase() in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")

        /** A name a link can have as it is, and that no other file has. */
        fun attachmentName(name: String, hash: String): String {
            val ext = name.substringAfterLast('.', "").filter { it.isLetterOrDigit() }.take(8).lowercase()
            val stem = name.substringBeforeLast('.').map { if (it.isLetterOrDigit() || it == '_') it else '-' }.joinToString("").replace(Regex("-+"), "-").trim('-').take(60)
            return "attachments/" + listOf(stem, hash.take(8)).filter { it.isNotEmpty() }.joinToString("-") + if (ext.isEmpty()) "" else ".$ext"
        }

        /** Every folder there is, those only holding other folders too. */
        fun folders(notes: List<Doc>): List<String> = notes.filter { !it.trashed && it.folder.isNotEmpty() }
            .flatMap { n -> n.folder.split('/').runningReduce { a, b -> "$a/$b" } }.distinct().sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it })
    }
}

/** Notes with every word of [query] in them, however accented, with where the first is; those with it in their name first. */
internal fun List<Doc>.matching(query: String): List<Pair<Doc, String>> {
    val words = query.plainly().split(' ').filter { it.isNotEmpty() }
    if (words.isEmpty()) return emptyList()
    return mapNotNull { n ->
        val name = n.title.plainly()
        val body = n.body.plainly()
        if (words.any { it !in name && it !in body }) return@mapNotNull null
        // Without its accents the text can be of another length: the line it's on is found, not the letter.
        val at = words.map { body.indexOf(it) }.filter { it >= 0 }.minOrNull()
        val line = at?.let { a -> n.body.split('\n').getOrNull(body.substring(0, a).count { it == '\n' }) }
        Triple(n, line?.let { plain(it.trim().trimStart('#', '>', '-', '*', '+', ' ')).take(140) } ?: preview(n.body, n.name), words.all { it in name })
    }.sortedWith(compareByDescending<Triple<Doc, String, Boolean>> { it.third }.thenByDescending { it.first.edited }).map { it.first to it.second }
}

private val Accents = Regex("\\p{Mn}+")
private fun String.plainly() = Normalizer.normalize(this, Normalizer.Form.NFD).replace(Accents, "").lowercase()

/** The pictures of a note, made ready to draw once each. */
internal class Pictures(private val desk: DocsDesk, private val open: OpenDoc, private val decode: suspend (ByteArray) -> ImageBitmap?) {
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
