package com.alayshoo.nuo.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.alayshoo.nuo.server.Doc
import com.alayshoo.nuo.server.DocsStore
import com.alayshoo.nuo.server.LedgerSync
import com.alayshoo.nuo.server.NoteFile
import com.alayshoo.nuo.server.bool
import com.alayshoo.nuo.server.cut
import com.alayshoo.nuo.server.sha256
import com.alayshoo.nuo.server.str
import com.alayshoo.nuo.ui.docs.filesIn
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
 * The docs shared with this computer: each is also a Markdown file in
 * [root], with its pictures beside it, that any app can open. Both ways are
 * kept the same while Nuo is open and unlocked: a change to the note goes to
 * its file, and a change to the file to its note. If both changed, the note
 * stays as Nuo has it and the file's text becomes a note of its own beside it.
 *
 * A file that's deleted takes nothing with it: its note just isn't shared any
 * more. A new `.md` put in the folder becomes a shared note. A file that can't
 * be read as text is never written over.
 *
 * The folders are the app's own, by the same names. A folder can be shared as a
 * whole: then so is what's put in it later, and what's moved out of it isn't
 * any more, unless it was shared by itself.
 *
 * Which notes are shared is this computer's own affair, kept sealed on it.
 */
internal class SharedFolder(
    val root: File,
    private val store: DocsStore,
    private val scope: CoroutineScope,
    private val load: suspend () -> JsonObject?,
    private val save: suspend (JsonObject) -> Unit,
) {
    /** [digest]: of the text both had last. [files]: what stands beside it, by path from the root, with its hash and what it looked like. [own]: shared by itself, not only for the folder it's in. [theirs]: those of [files] that were there before Nuo had them, which it never deletes. */
    private data class Shared(val key: String, val path: String, val digest: String, val name: String, val folder: String, val crlf: Boolean, val files: Map<String, Pair<String, String>>, val own: Boolean = true, val theirs: Set<String> = emptySet())

    /** The shared notes, with where each one's file is. */
    var paths: Map<String, File> by mutableStateOf(emptyMap())
        private set
    /** Why something here couldn't be kept the same, until it can. */
    var problem: String? by mutableStateOf(null)
        private set
    /** Something the user should know happened. */
    var notice: String? by mutableStateOf(null)

    /** The folders shared as a whole, and (false) those in them that aren't after all. The nearest one above a note counts. */
    private var rules: Map<String, Boolean> by mutableStateOf(emptyMap())
    /** Notes in a shared folder that aren't shared. */
    private var out = emptySet<String>()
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
    /** The files each text shows, by its digest. */
    private val shows = HashMap<String, Set<String>>()
    private class Text(val text: String, val crlf: Boolean) { val digest = sha256(text.toByteArray()) }

    fun start(everyMs: Long = 3_000) {
        if (job?.isActive == true) return
        job = scope.launch { while (true) { pass(); delay(everyMs) } }
    }

    fun stop() {
        job?.cancel()
        entries = LinkedHashMap(); rules = emptyMap(); out = emptySet(); loaded = false; on = false; paths = emptyMap(); problem = null
        missing = emptySet(); unsettled = emptyMap(); read.clear(); shows.clear()
    }

    /** Whether what's in [folder] is shared for being there. */
    fun covers(folder: String): Boolean {
        var f = folder
        while (f.isNotEmpty()) { rules[f]?.let { return it }; f = above(f) }
        return false
    }

    private fun above(folder: String) = folder.substringBeforeLast('/', "")
    private fun within(folder: String, top: String) = folder == top || folder.startsWith("$top/")

    /** Shares all that's in [folder] and below it, now and later. */
    suspend fun shareFolder(folder: String) {
        one.withLock {
            ready()
            on = true
            rules = rules.filterKeys { !within(it, folder) }
            if (!covers(folder)) rules = rules + (folder to true)
            out = out - store.notes.filter { within(it.folder, folder) }.map { it.key }.toSet()
            keep()
        }
        pass()
    }

    /** Stops sharing all that's in [folder] and below it, also what was shared by itself. The notes stay. */
    suspend fun unshareFolder(folder: String) {
        pass()
        one.withLock {
            ready()
            rules = rules.filterKeys { !within(it, folder) }
            if (covers(folder)) rules = rules + (folder to false)
            // The look that follows takes their files away, and tries again if one is in use.
            for (e in entries.values.toList()) if (within(e.folder, folder)) entries[e.key] = e.copy(own = false)
            keep()
        }
        pass()
    }

    /** Does [act], which renames the folder [from], and all in it, to [to]: what was shared there still is. */
    suspend fun renaming(from: String, to: String, act: () -> Unit) = one.withLock {
        ready()
        val moved = rules.filterKeys { within(it, from) }
        if (moved.isNotEmpty()) {
            // Joining a folder that isn't shared doesn't share what was there already: only the notes that were are, by themselves.
            val joins = !covers(to) && store.notes.any { !it.trashed && within(it.folder, to) && !within(it.folder, from) }
            if (joins) for (e in entries.values.toList()) if (within(e.folder, from)) entries[e.key] = e.copy(own = true)
            rules = rules - moved.keys + if (joins) emptyMap() else moved.mapKeys { (f, _) -> Doc.tidyFolder(to + f.removePrefix(from)) }
            keep()
        }
        act()
    }

    /** Begins to share [n]; the look that follows writes its file, which it has no digest for yet. */
    private suspend fun begin(n: Doc) {
        // Its own file may be there already, as from before this computer was paired again.
        val path = NoteFiles.path(n) { false }
        val left = File(root, path).takeIf { f -> entries.values.none { it.path.equals(path, true) } && withContext(Dispatchers.IO) { f.isFile } }?.let { runCatching { text(it) }.getOrNull() }?.takeIf { it.text == n.body }
        entries[n.key] = Shared(n.key, if (left != null) path else free(n, null), left?.digest.orEmpty(), n.name, n.folder, left?.crlf ?: false, emptyMap(), own = !covers(n.folder))
        out = out - n.key
    }

    /** Shares a note: its file is there when this returns, or [problem] says why not. */
    suspend fun share(key: String) {
        one.withLock {
            ready()
            val n = store.notes.firstOrNull { it.key == key && !it.trashed } ?: return
            if (key in entries) return
            on = true
            begin(n)
            keep()
        }
        pass()
    }

    /** Stops sharing: the file goes, the note stays. One changed since it was last read is read first. */
    suspend fun unshare(key: String) {
        pass()
        one.withLock {
            val e = entries[key] ?: return
            if (!runCatching { remove(e) }.getOrDefault(false)) { problem = "The file is in use by another app. Close it there and try again."; return }
            entries.remove(key)
            if (covers(e.folder)) out = out + key
            keep()
            tidy(e)
        }
    }

    /** Deletes the files of the shared notes, as when this computer is removed on the phone; not ones changed since. */
    suspend fun clear() = one.withLock {
        val all = entries.values.toList()
        all.forEach { runCatching { remove(it) } }
        entries = LinkedHashMap(); rules = emptyMap(); out = emptySet()
        all.forEach { runCatching { tidy(it) } }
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
            entries[s.str("key")] = Shared(s.str("key"), s.str("path"), s.str("digest"), s.str("name"), s.str("folder"), (s["crlf"] as? JsonPrimitive)?.contentOrNull == "true", files, theirs = (s["theirs"] as? JsonArray).orEmpty().map { it.jsonPrimitive.content }.toSet(), own = (s["own"] as? JsonPrimitive)?.contentOrNull != "false")
        }
        rules = (o?.get("folders") as? JsonObject).orEmpty().mapValues { (_, v) -> v.jsonPrimitive.content == "true" }
        out = (o?.get("out") as? JsonArray).orEmpty().map { it.jsonPrimitive.content }.toSet()
        loaded = true
        show()
    }

    private fun show() { val now = entries.values.associate { it.key to File(root, it.path) }; if (now != paths) paths = now }

    private suspend fun keep() {
        show()
        save(buildJsonObject {
            put("on", on)
            put("folders", JsonObject(rules.mapValues { (_, v) -> JsonPrimitive(v) }))
            put("out", JsonArray(out.map(::JsonPrimitive)))
            put("shared", JsonArray(entries.values.map { e ->
                buildJsonObject {
                    put("key", e.key); put("path", e.path); put("digest", e.digest); put("name", e.name); put("folder", e.folder); put("crlf", e.crlf); put("own", e.own)
                    put("theirs", JsonArray(e.theirs.map(::JsonPrimitive)))
                    put("files", JsonObject(e.files.mapValues { (_, v) -> JsonArray(listOf(JsonPrimitive(v.first), JsonPrimitive(v.second))) }))
                }
            }))
        })
    }

    private fun free(n: Doc, own: String?): String {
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
        val was = Triple(entries.values.toList(), rules, out)
        // A folder with nothing in it any more, not even in the bin, is gone, and isn't shared if there's one by its name again.
        val here = store.notes.filter { !it.trashed }
        // Until the server has answered, one that couldn't be read here isn't one that's gone.
        val all = store.sync == LedgerSync.Synced
        if (all) rules = rules.filter { (f, yes) -> if (yes) store.notes.any { within(it.folder, f) } else covers(above(f)) }
        if (all) out = out.filter { k -> here.any { it.key == k && covers(it.folder) } }.toSet()
        for (n in here) if (n.key !in entries && n.key !in out && covers(n.folder)) begin(n)
        val before = entries.values.toList()
        val found = if (there) withContext(Dispatchers.IO) { NoteFiles.notesIn(root).associateBy { it.relativeTo(root).invariantSeparatorsPath } } else emptyMap()
        val known = entries.values.map { it.path.lowercase() }.toSet()
        // A Markdown file attached to a doc is its attachment, not a doc.
        val attached = entries.values.flatMap { it.files.keys }.map { it.lowercase() }.toSet()
        val new = found.filterKeys { it.lowercase() !in known && it.lowercase() !in attached }.toMutableMap()
        val gone = mutableSetOf<String>()

        for (e in before) try {
            val n = store.notes.firstOrNull { it.key == e.key }
            if (n == null && !all) continue
            if (n == null || n.trashed) {
                if (e.digest.isEmpty() || remove(e)) { entries.remove(e.key); tidy(e) }
                // Changed by another app since: it isn't deleted, and comes back as a new note.
                else entries.remove(e.key)
                continue
            }
            if (!e.own && !covers(n.folder)) {
                if (e.digest.isEmpty() || remove(e)) {
                    entries.remove(e.key); tidy(e)
                    if (n.folder != e.folder) notice = "“${n.title}” isn't shared any more: it was moved out of a shared folder."
                    continue
                }
                // Changed there, which is read first, or in use: the next look tries again.
                trouble = "“${e.path}” is still there. If another app has it open, close it there."
            }
            if (e.digest.isEmpty()) { put(e, n, null); continue }
            val f = File(root, e.path)
            if (e.path !in found && !withContext(Dispatchers.IO) { f.exists() }) {
                if (e.key !in missing) { gone += e.key; continue }
                // Moved or renamed there, if a new file says just what it said.
                val to = new.entries.firstOrNull { (_, file) -> text(file)?.digest == e.digest }
                if (to == null) {
                    entries.remove(e.key); tidy(e)
                    if (covers(n.folder)) out = out + e.key
                    notice = "“${n.title}” isn't shared any more: its file was deleted. The doc is still here."
                } else {
                    new.remove(to.key)
                    val moved = n.copy(name = Doc.tidyName(to.value.nameWithoutExtension), folder = Doc.tidyFolder(to.key.substringBeforeLast('/', "")))
                    if (kept(moved, n)) entries[e.key] = e.copy(path = to.key, name = moved.name, folder = moved.folder, own = e.own || !covers(moved.folder))
                }
                continue
            }
            val said = text(f)
            if (said == null) { trouble = "“${e.path}” can't be read as text, so it isn't kept the same as its doc."; continue }
            val mine = sha256(n.body.toByteArray())
            when {
                // One it shows may have come after the text did.
                said.digest == mine -> { val more = collect(f, said.text, n.files); if (more != n.files && !kept(n.copy(files = more), n)) continue }
                said.digest == e.digest -> {}
                mine == e.digest -> {
                    val now = n.copy(body = said.text, files = collect(f, said.text, n.files))
                    if (!kept(now, n)) continue
                    entries[e.key] = e.copy(digest = said.digest, crlf = said.crlf)
                }
                else -> {
                    // Both changed: neither is lost.
                    val other = Doc(Doc.newKey(), Doc.tidyName(n.title.cut(180) + " (other version)"), n.folder, said.text, collect(f, said.text, n.files))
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
            if (said == null) { trouble = "“$path” can't be read as text, so it isn't a doc here."; settled[path] = stamp; continue }
            val name = Doc.tidyName(f.nameWithoutExtension)
            val folder = Doc.tidyFolder(path.substringBeforeLast('/', ""))
            // One that was shared before, as before this computer was paired again: the same note, not another.
            val same = store.notes.firstOrNull { it.key !in entries && !it.trashed && it.body == said.text && NoteFiles.safe(it.title) == NoteFiles.safe(name) && NoteFiles.folder(it.folder) == NoteFiles.folder(folder) }
            val n = same ?: Doc(Doc.newKey(), name, folder, said.text, collect(f, said.text, emptyList()))
            if (same == null && !kept(n, null)) continue
            entries[n.key] = Shared(n.key, path, said.digest, n.name, n.folder, said.crlf, emptyMap(), own = !covers(n.folder))
            out = out - n.key
            pictures(entries.getValue(n.key))
        } catch (x: IOException) { trouble = "“$path” couldn't be read. If another app has it open, close it there." }
        unsettled = settled
        problem = trouble
        if (Triple(entries.values.toList(), rules, out) != was) keep()
    }

    /** Has the file say what [n] does, where [n] is; [said] is what's there now. */
    private suspend fun put(e: Shared, n: Doc, said: Text?) {
        val digest = sha256(n.body.toByteArray())
        val moved = e.digest.isEmpty() || n.name != e.name || n.folder != e.folder
        val path = if (moved) free(n, e.path.takeIf { e.digest.isNotEmpty() }) else e.path
        val f = NoteFiles.inside(root, root, path) ?: throw IOException("outside the folder")
        // Its pictures first, so whoever reads it finds them.
        val used = links(n.body, digest)
        val beside = LinkedHashMap<String, Pair<String, String>>()
        val theirs = mutableSetOf<String>()
        // One the text doesn't show for now stays where it is as long as it's the doc's.
        val still = withContext(Dispatchers.IO) { e.files.filterKeys { File(root, it).exists() } }.values.map { it.first }.toSet()
        for (x in n.files) if (x.name in used || x.hash in still) {
            val to = NoteFiles.inside(root, f.parentFile, x.name) ?: continue
            val rel = to.relativeTo(root).invariantSeparatorsPath
            val had = e.files[rel]
            val same = withContext(Dispatchers.IO) { to.exists() && (had?.first == x.hash || sha256(to.readBytes()) == x.hash) }
            if (!same) {
                // One that can't be fetched now is put there once it can.
                val bytes = store.file(x.hash) ?: continue
                // Another's by the same name stays as it is.
                if (had == null && withContext(Dispatchers.IO) { to.exists() }) continue
                // Nor is one that was drawn on here while it changed elsewhere written over.
                if (had != null && withContext(Dispatchers.IO) { to.exists() && sha256(to.readBytes()) != had.first }) continue
                withContext(Dispatchers.IO) { NoteFiles.write(to, bytes) }
            }
            // There before Nuo had it, unless Nuo put it there for another doc; also once it's moved.
            val found = same && had == null && entries.values.none { it.key != e.key && rel in it.files && rel !in it.theirs }
            if (found || rel in e.theirs || e.theirs.any { e.files[it]?.first == x.hash }) theirs += rel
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
        entries[e.key] = e.copy(path = path, digest = digest, name = n.name, folder = n.folder, files = beside, theirs = theirs)
        // Moved along with the doc, one isn't left behind.
        val along = if (moved) beside.values.map { it.first }.toSet() else emptySet()
        tidy(e.copy(theirs = e.theirs.filter { e.files[it]?.first !in along }.toSet()))
        // The folder it was in, if that's empty now.
        if (moved && e.digest.isNotEmpty()) tidyFolders(File(root, e.path).parentFile)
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

    /**
     * The files of a doc that says [text], from beside [md]. Those it had stay, shown or not: a
     * link cut in another app may be pasted back a moment later. They go once it's changed in Nuo without them.
     */
    private suspend fun collect(md: File, text: String, had: List<NoteFile>): List<NoteFile> {
        val used = links(text, sha256(text.toByteArray()))
        val out = had.toMutableList()
        for (path in used) {
            if (out.any { it.name == path } || path.startsWith("#")) continue
            // Another note isn't an attachment.
            if (path.endsWith(".md", true) || path.length > 300) continue
            val f = NoteFiles.inside(root, md.parentFile, path) ?: continue
            // The server keeps files below their note only.
            if (path.split('/').any { it == ".." || it == "." || it.isEmpty() }) continue
            val hash = add(f) ?: continue
            if (out.size >= Doc.MaxFiles) { val spare = out.firstOrNull { it.name !in used } ?: break; out -= spare }
            out += NoteFile(path, hash)
        }
        return out
    }

    /** [filesIn], once for each text: every shared doc is looked at every few seconds. */
    private suspend fun links(text: String, digest: String): Set<String> = shows[digest] ?: withContext(Dispatchers.Default) { filesIn(text) }.also {
        if (shows.size > 5_000) shows.clear()
        shows[digest] = it
    }

    private suspend fun add(f: File): String? {
        val bytes = withContext(Dispatchers.IO) { if (f.isFile && f.length() in 1..Doc.MaxFileBytes) runCatching { f.readBytes() }.getOrNull() else null } ?: return null
        return store.addFile(bytes)
    }

    /** Deletes the file of [e]. False if another app changed it; one that is in use throws. */
    private suspend fun remove(e: Shared): Boolean = withContext(Dispatchers.IO) {
        val f = File(root, e.path)
        if (!f.exists()) return@withContext true
        if (NoteFiles.text(f.readBytes())?.let { sha256(it.toByteArray()) } != e.digest) return@withContext false
        if (!f.delete() && f.exists()) throw IOException("in use")
        true
    }.also { if (it) tidyFolders(File(root, e.path).parentFile) }

    /** Deletes the files put there for [e] that no shared note has any more, if they're still what was put there. */
    private suspend fun tidy(e: Shared) {
        val used = entries.values.flatMap { it.files.keys }.map { it.lowercase() }.toSet()
        for ((path, was) in e.files) if (path.lowercase() !in used && path !in e.theirs) {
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
        val bytes = if (f.length() > Doc.MaxBody * 4L + 3) null else f.readBytes()
        val t = bytes?.let(NoteFiles::text)?.let { Text(it, bytes.toString(Charsets.ISO_8859_1).contains("\r\n")) }
        // A file just written may change again within the same tick of its clock.
        if (System.currentTimeMillis() - f.lastModified() > 2_000) read[f.path] = stamp to t else read.remove(f.path)
        t
    }

    private suspend fun kept(n: Doc, from: Doc?): Boolean = suspendCancellableCoroutine { c -> store.save(n, from) { ok -> if (c.isActive) c.resume(ok) } }
}
