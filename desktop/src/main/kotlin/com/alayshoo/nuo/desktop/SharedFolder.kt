package com.alayshoo.nuo.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.alayshoo.nuo.server.LongNote
import com.alayshoo.nuo.server.LongNotesStore
import com.alayshoo.nuo.server.NoteFile
import com.alayshoo.nuo.server.bool
import com.alayshoo.nuo.server.sha256
import com.alayshoo.nuo.server.str
import com.alayshoo.nuo.ui.longnotes.filesIn
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The long notes shared with this computer: each is also a Markdown file in
 * [root], with its pictures beside it, that any app can open. Both ways are
 * kept the same while Nuo is open and unlocked: a change to the note goes to
 * its file, and a change to the file to its note. If both changed, the note
 * stays as Nuo has it and the file's text becomes a note of its own beside it.
 *
 * A file that's deleted takes nothing with it: its note just isn't shared any
 * more. A new `.md` put in the folder becomes a shared note. A file that can't
 * be read as text is never written over.
 *
 * Which notes are shared is this computer's own affair, kept sealed on it.
 */
internal class SharedFolder(
    val root: File,
    private val store: LongNotesStore,
    private val scope: CoroutineScope,
    private val load: suspend () -> JsonObject?,
    private val save: suspend (JsonObject) -> Unit,
) {
    /** [digest]: of the text both had last. [files]: what stands beside it, by path from the root, with its hash and what it looked like. */
    private data class Shared(val key: String, val path: String, val digest: String, val name: String, val folder: String, val crlf: Boolean, val files: Map<String, Pair<String, String>>)

    /** The shared notes, with where each one's file is. */
    var paths: Map<String, File> by mutableStateOf(emptyMap())
        private set
    /** Why something here couldn't be kept the same, until it can. */
    var problem: String? by mutableStateOf(null)
        private set
    /** Something the user should know happened. */
    var notice: String? by mutableStateOf(null)

    private var entries = LinkedHashMap<String, Shared>()
    private var loaded = false
    /** Whether a note was ever shared: until then the folder isn't looked at. */
    private var on = false
    private var job: Job? = null
    private val one = Mutex()
    /** What was gone the last time too: a file being saved by another app can be away for a moment. */
    private var missing = emptySet<String>()
    private var unsettled = emptyMap<String, String>()
    /** Each file as last read, by what it looked like then. */
    private val read = HashMap<String, Pair<String, Text?>>()
    private class Text(val text: String, val crlf: Boolean) { val digest = sha256(text.toByteArray()) }

    fun start(everyMs: Long = 3_000) {
        if (job?.isActive == true) return
        job = scope.launch { while (true) { pass(); delay(everyMs) } }
    }

    fun stop() {
        job?.cancel()
        entries = LinkedHashMap(); loaded = false; on = false; paths = emptyMap(); problem = null
        missing = emptySet(); unsettled = emptyMap(); read.clear()
    }

    /** Shares a note: its file is there when this returns, or [problem] says why not. */
    suspend fun share(key: String) {
        one.withLock {
            ready()
            val n = store.notes.firstOrNull { it.key == key && !it.trashed } ?: return
            if (key in entries) return
            on = true
            // Its own file may be there already, as from before this computer was paired again.
            val own = NoteFiles.path(n) { false }
            val left = File(root, own).takeIf { f -> entries.values.none { it.path.equals(own, true) } && withContext(Dispatchers.IO) { f.isFile } }?.let { runCatching { text(it) }.getOrNull() }?.takeIf { it.text == n.body }
            // Without a digest, the pass writes the file.
            entries[key] = if (left != null) Shared(key, own, left.digest, n.name, n.folder, left.crlf, emptyMap()) else Shared(key, free(n, null), "", n.name, n.folder, false, emptyMap())
            keep()
        }
        pass()
    }

    /** Stops sharing: the file goes, the note stays. One changed since it was last read is read first. */
    suspend fun unshare(key: String) {
        pass()
        one.withLock {
            val e = entries[key] ?: return
            if (!remove(e)) { problem = "The file is in use by another app. Close it there and try again."; return }
            entries.remove(key)
            keep()
            tidy(e.files)
        }
    }

    /** Deletes the files of the shared notes, as when this computer is removed on the phone; not ones changed since. */
    suspend fun clear() = one.withLock {
        val all = entries.values.toList()
        all.forEach { runCatching { remove(it) } }
        entries = LinkedHashMap()
        all.forEach { runCatching { tidy(it.files) } }
        withContext(Dispatchers.IO) { root.delete() }
        paths = emptyMap()
    }

    private suspend fun ready() {
        if (loaded) return
        val o = load()
        entries = LinkedHashMap()
        on = o?.bool("on") ?: false
        (o?.get("shared") as? JsonArray).orEmpty().map { it.jsonObject }.forEach { s ->
            val files = (s["files"] as? JsonObject).orEmpty().mapValues { (_, v) -> (v as JsonArray).let { it[0].jsonPrimitive.content to it[1].jsonPrimitive.content } }
            entries[s.str("key")] = Shared(s.str("key"), s.str("path"), s.str("digest"), s.str("name"), s.str("folder"), (s["crlf"] as? JsonPrimitive)?.contentOrNull == "true", files)
        }
        loaded = true
        show()
    }

    private fun show() { val now = entries.values.associate { it.key to File(root, it.path) }; if (now != paths) paths = now }

    private suspend fun keep() {
        show()
        save(buildJsonObject {
            put("on", on)
            put("shared", JsonArray(entries.values.map { e ->
                buildJsonObject {
                    put("key", e.key); put("path", e.path); put("digest", e.digest); put("name", e.name); put("folder", e.folder); put("crlf", e.crlf)
                    put("files", JsonObject(e.files.mapValues { (_, v) -> JsonArray(listOf(JsonPrimitive(v.first), JsonPrimitive(v.second))) }))
                }
            }))
        })
    }

    private fun free(n: LongNote, own: String?): String {
        val taken = entries.values.filter { it.key != n.key }.map { it.path.lowercase() }.toSet()
        return NoteFiles.path(n) { p -> p.lowercase() in taken || !p.equals(own, true) && File(root, p).exists() }
    }

    /** One look at both sides. */
    suspend fun pass() = one.withLock {
        try {
            ready()
            // Only with every note at hand and every change kept: one that isn't there yet isn't one that's gone.
            if (on && store.loaded && !store.saving) look()
        } catch (e: CancellationException) {
            throw e
        } catch (e: com.alayshoo.nuo.server.SignedOut) {
        } catch (e: Exception) {
            problem = "The shared folder couldn't be read or written: ${e.message ?: "something went wrong"}"
        }
    }

    private suspend fun look() {
        val there = withContext(Dispatchers.IO) { root.isDirectory }
        // Gone as a whole, as with a drive that isn't there: nothing is taken for deleted.
        if (!there && entries.values.any { it.digest.isNotEmpty() }) { problem = "The shared folder isn't there: $root. Put it back, or stop sharing the notes that were in it."; return }
        var trouble: String? = null
        val before = entries.values.toList()
        val found = if (there) withContext(Dispatchers.IO) { NoteFiles.notesIn(root).associateBy { it.relativeTo(root).invariantSeparatorsPath } } else emptyMap()
        val known = entries.values.map { it.path.lowercase() }.toSet()
        val new = found.filterKeys { it.lowercase() !in known }.toMutableMap()
        val gone = mutableSetOf<String>()

        for (e in before) try {
            val n = store.notes.firstOrNull { it.key == e.key }
            if (n == null || n.trashed) {
                if (e.digest.isEmpty() || remove(e)) { entries.remove(e.key); tidy(e.files) }
                // Changed by another app since: it isn't deleted, and comes back as a new note.
                else entries.remove(e.key)
                continue
            }
            if (e.digest.isEmpty()) { put(e, n, null); continue }
            val f = File(root, e.path)
            if (e.path !in found && !withContext(Dispatchers.IO) { f.exists() }) {
                if (e.key !in missing) { gone += e.key; continue }
                // Moved or renamed there, if a new file says just what it said.
                val to = new.entries.firstOrNull { (_, file) -> text(file)?.digest == e.digest }
                if (to == null) {
                    entries.remove(e.key); tidy(e.files)
                    notice = "“${n.title}” isn't shared any more: its file was deleted. The note is still here."
                } else {
                    new.remove(to.key)
                    val moved = n.copy(name = LongNote.tidyName(to.value.nameWithoutExtension), folder = LongNote.tidyFolder(to.key.substringBeforeLast('/', "")))
                    if (kept(moved, n)) entries[e.key] = e.copy(path = to.key, name = moved.name, folder = moved.folder)
                }
                continue
            }
            val said = text(f)
            if (said == null) { trouble = "“${e.path}” can't be read as text, so it isn't kept the same as its note."; continue }
            val mine = sha256(n.body.toByteArray())
            when {
                said.digest == mine -> {}
                said.digest == e.digest -> {}
                mine == e.digest -> {
                    val now = n.copy(body = said.text, files = collect(f, said.text, n.files))
                    if (!kept(now, n)) continue
                    entries[e.key] = e.copy(digest = said.digest, crlf = said.crlf)
                }
                else -> {
                    // Both changed: neither is lost.
                    val other = LongNote(LongNote.newKey(), LongNote.tidyName(n.title.take(180) + " (other version)"), n.folder, said.text, collect(f, said.text, n.files))
                    if (!kept(other, null)) continue
                    notice = "“${n.title}” was changed here and in its file. The file's text is kept as “${other.name}”."
                }
            }
            pictures(entries.getValue(e.key))
            val at = store.notes.firstOrNull { it.key == e.key } ?: continue
            put(entries.getValue(e.key), at, said)
        } catch (x: IOException) {
            // Held by another app for now: the next look tries again.
            trouble = "“${e.path}” couldn't be read or written. If another app has it open, close it there."
        }
        missing = gone

        // New ones, once they've stood still from one look to the next.
        val settled = HashMap<String, String>()
        // While a shared one is missing, a new file may be it.
        if (gone.isEmpty()) for ((path, f) in new) try {
            val stamp = withContext(Dispatchers.IO) { NoteFiles.stamp(f) }
            if (unsettled[path] != stamp) { settled[path] = stamp; continue }
            val said = text(f)
            if (said == null) { trouble = "“$path” can't be read as text, so it isn't a note here."; settled[path] = stamp; continue }
            val name = LongNote.tidyName(f.nameWithoutExtension)
            val folder = LongNote.tidyFolder(path.substringBeforeLast('/', ""))
            // One that was shared before, as before this computer was paired again: the same note, not another.
            val same = store.notes.firstOrNull { it.key !in entries && !it.trashed && it.body == said.text && NoteFiles.safe(it.title) == NoteFiles.safe(name) && NoteFiles.folder(it.folder) == NoteFiles.folder(folder) }
            val n = same ?: LongNote(LongNote.newKey(), name, folder, said.text, collect(f, said.text, emptyList()))
            if (same == null && !kept(n, null)) continue
            entries[n.key] = Shared(n.key, path, said.digest, n.name, n.folder, said.crlf, emptyMap())
            pictures(entries.getValue(n.key))
        } catch (x: IOException) { trouble = "“$path” couldn't be read. If another app has it open, close it there." }
        unsettled = settled
        problem = trouble
        if (entries.values.toList() != before) keep()
    }

    /** Has the file say what [n] does, where [n] is; [said] is what's there now. */
    private suspend fun put(e: Shared, n: LongNote, said: Text?) {
        val digest = sha256(n.body.toByteArray())
        val moved = e.digest.isEmpty() || n.name != e.name || n.folder != e.folder
        val path = if (moved) free(n, e.path.takeIf { e.digest.isNotEmpty() }) else e.path
        val f = NoteFiles.inside(root, root, path) ?: throw IOException("outside the folder")
        // Its pictures first, so whoever reads it finds them.
        val used = filesIn(n.body)
        val beside = LinkedHashMap<String, Pair<String, String>>()
        for (x in n.files) if (x.name in used) {
            val to = NoteFiles.inside(root, f.parentFile, x.name) ?: continue
            val rel = to.relativeTo(root).invariantSeparatorsPath
            val had = e.files[rel]
            val same = withContext(Dispatchers.IO) { to.exists() && (had?.first == x.hash || sha256(to.readBytes()) == x.hash) }
            if (!same) {
                // One that can't be fetched now is put there once it can.
                val bytes = store.file(x.hash) ?: continue
                // Another's by the same name stays as it is.
                if (had == null && withContext(Dispatchers.IO) { to.exists() }) continue
                withContext(Dispatchers.IO) { NoteFiles.write(to, bytes) }
            }
            beside[rel] = x.hash to (if (same && had != null) had.second else withContext(Dispatchers.IO) { NoteFiles.stamp(to) })
        }
        if (said?.digest != digest || moved) withContext(Dispatchers.IO) {
            val old = File(root, e.path)
            // Not over what another app wrote since it was read.
            if (said != null && old.exists() && NoteFiles.text(old.readBytes())?.let { sha256(it.toByteArray()) } != said.digest) throw IOException("changed meanwhile")
            if (e.digest.isEmpty() && f.exists()) throw IOException("there already")
            NoteFiles.write(f, (if (e.crlf) n.body.replace("\n", "\r\n") else n.body).toByteArray())
            if (moved && e.digest.isNotEmpty() && old.path != f.path) {
                // On Windows a name that only differs in its capitals is the same file, now with the new text in the old name.
                if (old.exists() && Files.isSameFile(old.toPath(), f.toPath())) old.renameTo(f) else old.delete()
            }
        }
        entries[e.key] = e.copy(path = path, digest = digest, name = n.name, folder = n.folder, files = beside)
        tidy(e.files)
    }

    /** A picture changed by another app is the note's new one. */
    private suspend fun pictures(e: Shared) {
        val n = store.notes.firstOrNull { it.key == e.key } ?: return
        val dir = File(root, e.path).parentFile
        var files = n.files
        val beside = HashMap(e.files)
        for (x in n.files) {
            val f = NoteFiles.inside(root, dir, x.name) ?: continue
            val rel = f.relativeTo(root).invariantSeparatorsPath
            val had = e.files[rel] ?: continue
            if (had.first != x.hash) continue
            val stamp = withContext(Dispatchers.IO) { if (f.isFile) NoteFiles.stamp(f) else null } ?: continue
            if (stamp == had.second) continue
            val hash = add(f) ?: continue
            beside[rel] = hash to stamp
            if (hash != x.hash) files = files.map { if (it.name == x.name) NoteFile(it.name, hash) else it }
        }
        if (files != n.files && !kept(n.copy(files = files), n)) return
        if (beside != e.files) entries[e.key] = e.copy(files = beside)
    }

    /** The files [text] shows, from beside [md]; those it had already stay as they are. */
    private suspend fun collect(md: File, text: String, had: List<NoteFile>): List<NoteFile> {
        val used = filesIn(text)
        val out = had.filter { it.name in used }.toMutableList()
        for (path in used) {
            if (out.any { it.name == path } || path.startsWith("#") || out.size >= LongNote.MaxFiles) continue
            // Another note isn't an attachment.
            if (path.endsWith(".md", true) || path.length > 300) continue
            val f = NoteFiles.inside(root, md.parentFile, path) ?: continue
            // The server keeps files below their note only.
            if (path.split('/').any { it == ".." || it == "." || it.isEmpty() }) continue
            add(f)?.let { out += NoteFile(path, it) }
        }
        return out
    }

    private suspend fun add(f: File): String? {
        val bytes = withContext(Dispatchers.IO) { if (f.isFile && f.length() in 1..LongNote.MaxFileBytes) runCatching { f.readBytes() }.getOrNull() else null } ?: return null
        return store.addFile(bytes)
    }

    /** Deletes the file of [e] unless another app changed it. False if it's still there. */
    private suspend fun remove(e: Shared): Boolean = withContext(Dispatchers.IO) {
        val f = File(root, e.path)
        if (!f.exists()) return@withContext true
        if (NoteFiles.text(f.readBytes())?.let { sha256(it.toByteArray()) } != e.digest) return@withContext false
        f.delete()
    }.also { if (it) tidyFolders(File(root, e.path).parentFile) }

    /** Deletes those of [files] no shared note has any more, if they're still what was put there. */
    private suspend fun tidy(files: Map<String, Pair<String, String>>) {
        val used = entries.values.flatMap { it.files.keys }.map { it.lowercase() }.toSet()
        for ((path, was) in files) if (path.lowercase() !in used) {
            val f = NoteFiles.inside(root, root, path) ?: continue
            withContext(Dispatchers.IO) { runCatching { if (f.isFile && sha256(f.readBytes()) == was.first) f.delete() } }
            tidyFolders(f.parentFile)
        }
    }

    /** Folders left empty go, up to the root: deleting one with something in it does nothing. */
    private suspend fun tidyFolders(from: File) = withContext(Dispatchers.IO) {
        var d: File? = from
        while (d != null && d != root && d.path.startsWith(root.path) && d.listFiles()?.isEmpty() != false) { d.delete(); d = d.parentFile }
    }

    private suspend fun text(f: File): Text? = withContext(Dispatchers.IO) {
        val stamp = NoteFiles.stamp(f)
        read[f.path]?.let { if (it.first == stamp) return@withContext it.second }
        // Bigger than any note, it isn't read at all.
        val bytes = if (f.length() > LongNote.MaxBody * 4L + 3) null else f.readBytes()
        val t = bytes?.let(NoteFiles::text)?.let { Text(it, bytes.toString(Charsets.ISO_8859_1).contains("\r\n")) }
        // A file just written may change again within the same tick of its clock.
        if (System.currentTimeMillis() - f.lastModified() > 2_000) read[f.path] = stamp to t else read.remove(f.path)
        t
    }

    private suspend fun kept(n: LongNote, from: LongNote?): Boolean = suspendCancellableCoroutine { c -> store.save(n, from) { ok -> if (c.isActive) c.resume(ok) } }
}
