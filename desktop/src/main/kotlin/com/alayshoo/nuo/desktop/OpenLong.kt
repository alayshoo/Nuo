package com.alayshoo.nuo.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.alayshoo.nuo.server.LongNote
import com.alayshoo.nuo.server.LongNotesStore
import com.alayshoo.nuo.server.NoteFile
import com.alayshoo.nuo.server.sha256
import com.alayshoo.nuo.ui.longnotes.MdKind
import com.alayshoo.nuo.ui.longnotes.filesIn
import com.alayshoo.nuo.ui.longnotes.mdLines
import com.alayshoo.nuo.ui.longnotes.plain

/** What was written before, to go back to. Letters typed one after the other are one step, up to the next word. */
internal class History(private val now: () -> Long = System::currentTimeMillis) {
    private val back = ArrayDeque<TextFieldValue>()
    private val on = ArrayDeque<TextFieldValue>()
    private var typedAt = 0L

    /** [was] is about to become [new]. */
    fun note(was: TextFieldValue, new: TextFieldValue, typing: Boolean) {
        val at = now()
        val letter = typing && was.selection.collapsed && new.text.length == was.text.length + 1 && new.selection.collapsed && new.text[(new.selection.start - 1).coerceAtLeast(0)].isLetterOrDigit()
        val same = letter && at - typedAt < 2_000 && back.isNotEmpty()
        typedAt = if (letter) at else 0
        on.clear()
        if (same) return
        back.addLast(was)
        while (back.size > 1 && (back.size > 500 || back.sumOf { it.text.length.toLong() } > 20_000_000)) back.removeFirst()
    }

    fun undo(now: TextFieldValue): TextFieldValue? = back.removeLastOrNull()?.also { on.addLast(now); typedAt = 0 }
    fun redo(now: TextFieldValue): TextFieldValue? = on.removeLastOrNull()?.also { back.addLast(now); typedAt = 0 }
}

/**
 * The long note on the page. It's saved one save at a time, with the note as
 * last kept or opened ([base]) to tell what changed: what synced in meanwhile
 * isn't written over (see OfflineLongNotes.save). What couldn't be kept is
 * still here, and what was to follow, such as closing the page, doesn't happen.
 */
internal class OpenLong(
    start: LongNote,
    new: Boolean,
    private val stored: () -> LongNote?,
    private val save: (LongNote, from: LongNote?, onKept: (Boolean) -> Unit) -> Unit,
) {
    val key = start.key
    var isNew by mutableStateOf(new)
        private set
    private var base = start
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

    private val page: LongNote get() = base.copy(name = LongNote.tidyName(name), body = value.text, files = files)
    private fun same(a: LongNote, b: LongNote) = a.copy(edited = b.edited) == b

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

    fun undo(): Boolean = history.undo(value)?.let { value = it; true } ?: false
    fun redo(): Boolean = history.redo(value)?.let { value = it; true } ?: false

    fun attach(f: NoteFile) { if (files.none { it.name == f.name }) files = files + f }

    /** Keeps the note as its page closes: named by its first line if it has no name, and without the files it doesn't show any more. */
    fun done(then: (() -> Unit)? = null) {
        if (value.text != base.body || files != base.files) {
            if (name.isBlank()) name = firstWords(value.text)
            filesIn(value.text).let { used -> files = files.filter { it.name in used } }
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
            ?.let { l -> LongNote.tidyName(plain(text.substring(l.content, l.end)).take(60)) }.orEmpty()
}

/** The long notes in the window: the list in the sidebar, and the one open beside it. */
internal class LongDesk(val store: LongNotesStore) {
    var open by mutableStateOf<OpenLong?>(null)
        private set
    var query by mutableStateOf("")
    var bin by mutableStateOf(false)
        private set
    var reading by mutableStateOf(false)
    /** Folders folded up. */
    val folded = mutableStateListOf<String>()
    /** Goes up as what's on the page changes, so it's kept a moment after. */
    var typed by mutableStateOf(0)

    fun note(key: String): LongNote? = store.notes.firstOrNull { it.key == key }

    fun keep(then: (() -> Unit)? = null) { open.let { if (it == null) then?.invoke() else it.keep(then) } }
    fun done(then: () -> Unit = {}) { open.let { if (it == null) then() else it.done(then) } }

    fun show(key: String) {
        if (open?.key == key && !bin) return
        done {
            note(key)?.let { n ->
                bin = false
                open = OpenLong(n, false, { note(key) }, store::save)
            }
        }
    }

    fun start(folder: String = open?.takeIf { !bin }?.folder.orEmpty()) = done {
        val n = LongNote(LongNote.newKey(), "", folder)
        bin = false; reading = false; query = ""
        open = OpenLong(n, true, { note(n.key) }, store::save)
    }

    fun close() { open = null }
    fun showBin() = done { open = null; bin = true }

    /** Changes a note beside what's written in it, once that's kept. */
    fun change(key: String, what: (LongNote) -> LongNote) {
        fun act() { note(key)?.let { n -> store.save(what(n), n) } }
        if (open?.key == key) keep(::act) else act()
    }

    fun toBin(key: String) {
        if (open?.key == key) done { open = null; change(key) { it.copy(trashed = true) } } else change(key) { it.copy(trashed = true) }
    }

    /** [from] and all that's in it, as [to]. */
    fun renameFolder(from: String, to: String) = keep {
        store.saveAll(store.notes.filter { it.folder == from || it.folder.startsWith("$from/") }.map { it.copy(folder = LongNote.tidyFolder(to + it.folder.removePrefix(from))) })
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
        fun folders(notes: List<LongNote>): List<String> = notes.filter { !it.trashed && it.folder.isNotEmpty() }
            .flatMap { n -> n.folder.split('/').runningReduce { a, b -> "$a/$b" } }.distinct().sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it })
    }
}
