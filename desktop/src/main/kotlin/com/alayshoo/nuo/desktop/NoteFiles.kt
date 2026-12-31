package com.alayshoo.nuo.desktop

import com.alayshoo.nuo.server.Doc
import com.alayshoo.nuo.server.cut
import com.alayshoo.nuo.server.sha256
import com.alayshoo.nuo.ui.docs.filesIn
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Docs as plain files: `.md`, in folders, with what they show beside them. */
internal object NoteFiles {
    private val Reserved = Regex("(?i)(con|prn|aux|nul|com[0-9¹²³]|lpt[0-9¹²³])(\\..*)?")

    /** A name Windows takes too, for [s]. */
    fun safe(s: String): String {
        val t = s.map { if (it in "<>:\"/\\|?*" || it.isISOControl()) '-' else it }.joinToString("").trim().cut(120).trimEnd('.', ' ')
        // A leading dot hides a file elsewhere, and such are left alone here.
        return t.trimStart('.').trim().ifEmpty { "Untitled" }.let { if (Reserved.matches(it)) "_$it" else it }
    }

    fun folder(f: String): String = f.split('/').filter { it.isNotEmpty() }.joinToString("/", transform = ::safe)

    /** Where a note goes: a path from the root that [taken] doesn't have, however it's written. */
    fun path(n: Doc, taken: (String) -> Boolean): String {
        val dir = folder(n.folder).let { if (it.isEmpty()) "" else "$it/" }
        val stem = safe(n.title)
        return generateSequence(1) { it + 1 }.map { i -> dir + stem + (if (i == 1) "" else " ($i)") + ".md" }.first { !taken(it) }
    }

    /** The file [path] says from [dir], if that's inside [root] and not by way of a link out of it. */
    fun inside(root: File, dir: File, path: String): File? {
        if (path.isEmpty() || path.contains('\\') || path.contains(':') || path.contains('\u0000') || path.startsWith("/")) return null
        val f = runCatching { dir.toPath().resolve(path).normalize() }.getOrNull() ?: return null
        val top = root.toPath().normalize()
        if (!f.startsWith(top) || f == top) return null
        var at = f.parent
        while (at != null && at != top) { if (Files.isSymbolicLink(at)) return null; at = at.parent }
        return f.toFile().takeIf { !Files.isSymbolicLink(f) }
    }

    /** What a text file says, with plain line breaks; null if it isn't text a note can be. */
    fun text(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').takeIf { '\u0000' !in it && it.codePointCount(0, it.length) <= Doc.MaxBody }
    } catch (e: CharacterCodingException) { null }

    /** Written whole or not at all. */
    fun write(f: File, bytes: ByteArray) {
        Files.createDirectories(f.parentFile.toPath())
        val tmp = Files.createTempFile(f.parentFile.toPath(), ".nuo", ".tmp")
        try {
            FileOutputStream(tmp.toFile()).use { it.write(bytes); it.fd.sync() }
            Files.move(tmp, f.toPath(), REPLACE_EXISTING)
        } finally { Files.deleteIfExists(tmp) }
    }

    /** What an export came to. [missing]: files that couldn't be fetched, by note. */
    class Exported(val to: File, val notes: Int, val missing: List<String>)

    /**
     * Writes [notes] as files in a new folder in [into], or a note with
     * nothing beside it as just its file. Nothing already there is changed.
     */
    suspend fun export(notes: List<Doc>, into: File, name: String, file: suspend (hash: String) -> ByteArray?): Exported {
        fun free(stem: String, ext: String) = generateSequence(1) { it + 1 }.map { File(into, stem + (if (it == 1) "" else " ($it)") + ext) }.first { !it.exists() }
        val alone = notes.singleOrNull()?.takeIf { n -> n.files.none { it.name in filesIn(n.body) } }
        if (alone != null) return withContext(Dispatchers.IO) {
            val f = free(safe(alone.title), ".md")
            write(f, alone.body.toByteArray())
            Exported(f, 1, emptyList())
        }
        val root = free(safe(name), "")
        val missing = mutableListOf<String>()
        val taken = HashSet<String>()
        for (n in notes) {
            // A folder of its own is place enough for one note.
            val path = path(if (notes.size == 1) n.copy(folder = "") else n) { it.lowercase() in taken }.also { taken += it.lowercase() }
            val md = File(root, path)
            withContext(Dispatchers.IO) { write(md, n.body.toByteArray()) }
            val used = filesIn(n.body)
            for (f in n.files) if (f.name in used) {
                val to = inside(root, md.parentFile, f.name)
                val bytes = try { file(f.hash) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
                val ok = to != null && bytes != null && withContext(Dispatchers.IO) {
                    if (to.exists()) sha256(to.readBytes()) == f.hash else runCatching { write(to, bytes) }.isSuccess
                }
                if (!ok) missing += "${n.title}: ${f.name}"
            }
        }
        return Exported(root, notes.size, missing)
    }

    /** Every note's file below [root], but in hidden folders. */
    fun notesIn(root: File): List<File> {
        val out = ArrayList<File>()
        fun walk(d: File, deep: Int) {
            for (f in d.listFiles().orEmpty().sortedBy { it.name }) {
                if (f.name.startsWith(".") || out.size >= 5_000) continue
                if (Files.isDirectory(f.toPath(), NOFOLLOW_LINKS)) { if (deep < 12) walk(f, deep + 1) }
                else if (f.name.endsWith(".md", true) && Files.isRegularFile(f.toPath(), NOFOLLOW_LINKS)) out += f
            }
        }
        walk(root, 0)
        return out
    }

    @Throws(IOException::class)
    fun stamp(f: File): String = Files.getLastModifiedTime(f.toPath()).toMillis().toString() + "/" + Files.size(f.toPath())
}
