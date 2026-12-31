package com.alayshoo.nuo.ui.docs

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.alayshoo.nuo.ui.chat.TableDivider

// Markdown as the docs read it, a line at a time: the editor styles the text where it stands, and the reading view
// draws it. A single line break is one, as people write notes, not a space as in strict Markdown.

/** What a line is. */
sealed interface MdKind {
    data object Blank : MdKind
    data object Text : MdKind
    data class Heading(val level: Int) : MdKind
    /** `-`, `*` or `+`; [done] when it's a task, `- [ ]` or `- [x]`. */
    data class Bullet(val done: Boolean?) : MdKind
    data class Numbered(val number: String) : MdKind
    data object Quote : MdKind
    /** The ``` before and after code. */
    data object Fence : MdKind
    data object Code : MdKind
    data object Rule : MdKind
    data object Table : MdKind
    /** A picture on a line of its own. */
    data class Image(val alt: String, val path: String) : MdKind
}

/** A line of the text from [start] to [end], without its line break. What it says starts at [content], after any mark. */
data class MdLine(val start: Int, val end: Int, val kind: MdKind, val content: Int, val indent: Int = 0) {
    /** Where the `[ ]` of a task is. */
    val box: IntRange? get() = if ((kind as? MdKind.Bullet)?.done != null) content - 4..content - 2 else null
}

private val HeadingMark = Regex("^(#{1,6})\\s+")
private val BulletMark = Regex("^(\\s*)[-*+]\\s+(\\[([ xX])]\\s)?")
private val NumberMark = Regex("^(\\s*)(\\d{1,9})[.)]\\s+")
private val QuoteMark = Regex("^\\s*>\\s?")
private val RuleLine = Regex("^\\s*([-*_])\\s*(?:\\1\\s*+){2,}+$")
private val ImageLine = Regex("^\\s*!\\[([^\\]\\n]*)]\\(((?:[^()\\n]++|\\([^()\\n]*+\\))++)\\)\\s*$")

/** What [line] is, by itself; [code] when it's between ``` fences. The place is the line's own, from 0. */
fun mdLine(line: String, code: Boolean = false): MdLine {
    fun of(kind: MdKind, content: Int = 0, indent: Int = 0) = MdLine(0, line.length, kind, content, indent)
    if (line.trimStart().startsWith("```")) return of(MdKind.Fence)
    if (code) return of(MdKind.Code)
    if (line.isBlank()) return of(MdKind.Blank)
    HeadingMark.find(line)?.let { return of(MdKind.Heading(it.groupValues[1].length), it.range.last + 1) }
    if (RuleLine.matches(line)) return of(MdKind.Rule)
    ImageLine.matchEntire(line)?.let { return of(MdKind.Image(it.groupValues[1], linkPath(it.groupValues[2]))) }
    BulletMark.find(line)?.let { m ->
        val done = m.groupValues[3].takeIf { it.isNotEmpty() }?.let { it != " " }
        return of(MdKind.Bullet(done), m.range.last + 1, width(m.groupValues[1]))
    }
    NumberMark.find(line)?.let { return of(MdKind.Numbered(it.groupValues[2]), it.range.last + 1, width(it.groupValues[1])) }
    QuoteMark.find(line)?.let { return of(MdKind.Quote, it.range.last + 1) }
    if (line.trimStart().startsWith("|")) return of(MdKind.Table)
    return of(MdKind.Text)
}

private fun width(indent: String) = indent.sumOf { (if (it == '\t') 4 else 1).toInt() }

/** Every line of [text]. */
fun mdLines(text: String): List<MdLine> = buildList {
    var at = 0
    var code = false
    while (true) {
        val end = text.indexOf('\n', at).let { if (it < 0) text.length else it }
        val l = mdLine(text.substring(at, end), code)
        if (l.kind == MdKind.Fence) code = !code
        add(l.copy(start = at, end = end, content = at + l.content))
        if (end == text.length) break
        at = end + 1
    }
}

/** A link's target as written, `<a path>`, `a%20path` or `path "title"`, as the path it stands for. */
fun linkPath(raw: String): String {
    val s = raw.trim()
    val path = if (s.startsWith("<") && '>' in s) s.substring(1, s.indexOf('>')) else s.replace(Regex("\\s+(\"[^\"]*\"|'[^']*')$"), "")
    if (isWeb(path) || '%' !in path) return path.removePrefix("./")
    val out = java.io.ByteArrayOutputStream()
    var i = 0
    while (i < path.length) {
        val hex = if (path[i] == '%' && i + 2 < path.length) path.substring(i + 1, i + 3).takeIf { h -> h.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' } } else null
        if (hex != null) { out.write(hex.toInt(16)); i += 3 } else {
            val n = Character.charCount(path.codePointAt(i))
            out.write(path.substring(i, i + n).toByteArray()); i += n
        }
    }
    return out.toByteArray().decodeToString().removePrefix("./")
}

fun isWeb(url: String) = url.startsWith("https://", true) || url.startsWith("http://", true)

enum class MdMark { Escape, Code, Image, Link, Bold, Strike, Highlight, Italic, Url }

/** [mark] from [start] to [end], of which the first [open] and last [close] characters are the mark's own. [target]: a link's. */
data class MdSpan(val mark: MdMark, val start: Int, val end: Int, val open: Int, val close: Int, val target: String = "")

// Possessive: a picture written into the text itself, hundreds of thousands of characters, would overflow the stack otherwise.
private const val Path = """((?:[^()\n]++|\([^()\n]*+\))++)"""
private const val Before = """(?<![\p{L}\p{N}_])"""
private const val After = """(?![\p{L}\p{N}_])"""
private val Inline = Regex(
    listOf(
        """\\[\\`*_~=\[\]()#!>.-]""", // 0
        """(`+)([^`]+?)\1(?!`)""", // 1, 2
        """!\[([^\]\n]*)]\($Path\)""", // 3, 4
        """\[([^\]\n]+)]\($Path\)""", // 5, 6
        """\*\*(?!\s)(.+?)(?<!\s)\*\*(?!\*)""", // 7
        """${Before}__(?!\s)(.+?)(?<!\s)__$After""", // 8
        """~~(?!\s)(.+?)(?<!\s)~~""", // 9
        """==(?!\s)(.+?)(?<!\s)==""", // 10
        """\*(?![\s*])(.+?)(?<![\s*])\*(?!\*)""", // 11
        """${Before}_(?![\s_])(.+?)(?<!\s)_$After""", // 12
        """(https?://[^\s<>)\]]*[^\s<>)\].,;:!?'"])""", // 13
    ).joinToString("|"),
)

/** The marks in [text], outer before inner, from [from] on. */
fun mdSpans(text: String, from: Int = 0): List<MdSpan> = buildList { spans(text, from, text.length, 0) }

private fun MutableList<MdSpan>.spans(text: String, from: Int, to: Int, depth: Int) {
    if (to - from < 2) return
    val part = text.substring(from, to)
    for (m in Inline.findAll(part)) {
        val a = from + m.range.first
        val z = from + m.range.last + 1
        fun has(g: Int) = m.groups[g] != null
        fun mark(k: MdMark, n: Int) { add(MdSpan(k, a, z, n, n)); if (depth < 4) spans(text, a + n, z - n, depth + 1) }
        when {
            has(1) -> m.groupValues[1].length.let { add(MdSpan(MdMark.Code, a, z, it, it)) }
            has(3) -> add(MdSpan(MdMark.Image, a, z, 2, m.groupValues[4].length + 3, linkPath(m.groupValues[4])))
            has(5) -> {
                val close = m.groupValues[6].length + 3
                add(MdSpan(MdMark.Link, a, z, 1, close, linkPath(m.groupValues[6])))
                if (depth < 4) spans(text, a + 1, z - close, depth + 1)
            }
            has(7) || has(8) -> mark(MdMark.Bold, 2)
            has(9) -> mark(MdMark.Strike, 2)
            has(10) -> mark(MdMark.Highlight, 2)
            has(11) || has(12) -> mark(MdMark.Italic, 1)
            has(13) -> add(MdSpan(MdMark.Url, a, z, 0, 0, m.value))
            else -> add(MdSpan(MdMark.Escape, a, z, 1, 0))
        }
    }
}

/** The files [text] shows or links to, as the paths it has for them, the web left out. */
fun filesIn(text: String): Set<String> = mdLines(text).filter { it.kind != MdKind.Code }.flatMap { l ->
    mdSpans(text.substring(l.start, l.end)).filter { (it.mark == MdMark.Image || it.mark == MdMark.Link) && !isWeb(it.target) }.map { it.target }
}.toSet()

/** The first words of a note, without its marks or its title, for a list. */
fun preview(body: String, title: String, max: Int = 140): String {
    val out = StringBuilder()
    for (l in mdLines(body.take(4_000))) {
        if (l.kind is MdKind.Image || l.kind == MdKind.Fence || l.kind == MdKind.Rule || l.kind == MdKind.Blank || l.kind == MdKind.Table) continue
        val s = plain(body.substring(l.content, l.end)).trim()
        if (s.isEmpty() || out.isEmpty() && s.equals(title, true)) continue
        if (out.isNotEmpty()) out.append(' ')
        out.append(s)
        if (out.length > max) return out.substring(0, max).trimEnd() + "…"
    }
    return out.toString()
}

/** A line's words without the marks. */
fun plain(line: String): String {
    val hidden = BooleanArray(line.length)
    for (s in mdSpans(line)) { for (i in s.start until s.start + s.open) hidden[i] = true; for (i in s.end - s.close until s.end) hidden[i] = true }
    return line.filterIndexed { i, _ -> !hidden[i] }
}

/** What typing does beside putting in letters, and what the shortcuts do. */
object MdEdit {
    private fun lineAt(text: String, at: Int): IntRange {
        val start = text.lastIndexOf('\n', at - 1) + 1
        val end = text.indexOf('\n', at).let { if (it < 0) text.length else it }
        return start until end
    }

    private fun inCode(text: String, at: Int) = mdLines(text.substring(0, at)).count { it.kind == MdKind.Fence } % 2 == 1

    /** [new] as typed over [old]: Enter in a list goes on with the list, or ends it on a line with nothing in it. */
    fun typed(old: TextFieldValue, new: TextFieldValue): TextFieldValue {
        val at = new.selection.start
        val was = old.selection
        val entered = new.selection.collapsed && at > 0 && was.min == at - 1 && new.text.length == old.text.length - was.length + 1 &&
            new.text[at - 1] == '\n' && new.composition == null
        if (!entered) return new
        val line = lineAt(new.text, at - 1)
        val s = new.text.substring(line.first, at - 1)
        val l = mdLine(s)
        if (l.kind !is MdKind.Bullet && l.kind !is MdKind.Numbered && l.kind != MdKind.Quote || inCode(new.text, line.first)) return new
        if (s.length < l.content) return new
        if (s.substring(l.content).isBlank() && new.text.substring(at).let { it.isEmpty() || it[0] == '\n' }) {
            // Nothing in it: the list ends here.
            return TextFieldValue(new.text.removeRange(line.first, at), TextRange(line.first))
        }
        val mark = s.substring(0, l.content)
        val next = when (val k = l.kind) {
            is MdKind.Numbered -> mark.replaceFirst(k.number, "${k.number.toLong() + 1}")
            is MdKind.Bullet -> if (k.done != null) mark.replace(Regex("\\[[xX]]"), "[ ]") else mark
            else -> mark
        }
        return TextFieldValue(new.text.substring(0, at) + next + new.text.substring(at), TextRange(at + next.length))
    }

    /** Puts [mark] around the selection, or takes it off; with nothing selected, around where the words will go. */
    fun wrap(v: TextFieldValue, mark: String): TextFieldValue {
        val (a, z) = v.selection.min to v.selection.max
        val t = v.text
        val n = mark.length
        // One asterisk of two isn't italics.
        fun marked(from: Int, to: Int) = from >= n && to + n <= t.length && t.startsWith(mark, from - n) && t.startsWith(mark, to) &&
            (n > 1 || t.getOrNull(from - 2) != mark[0] || t.getOrNull(from - 3) == mark[0])
        if (marked(a, z)) return TextFieldValue(t.substring(0, a - n) + t.substring(a, z) + t.substring(z + n), TextRange(a - n, z - n))
        val s = t.substring(a, z)
        // Marks don't hold with a space inside them.
        val lead = s.length - s.trimStart().length
        val trail = if (s.isBlank()) 0 else s.length - s.trimEnd().length
        val from = a + if (s.isBlank()) 0 else lead
        val to = z - trail
        return TextFieldValue(t.substring(0, from) + mark + t.substring(from, to) + mark + t.substring(to), TextRange(from + n, to + n))
    }

    fun link(v: TextFieldValue): TextFieldValue {
        val (a, z) = v.selection.min to v.selection.max
        val s = v.text.substring(a, z)
        val web = isWeb(s) && s.none { it.isWhitespace() }
        val put = if (web) "[]($s)" else "[$s]()"
        val caret = if (web || s.isEmpty()) a + 1 else a + put.length - 1
        return TextFieldValue(v.text.replaceRange(a, z, put), TextRange(caret))
    }

    /** Runs [change] on every line the selection touches. */
    private fun lines(v: TextFieldValue, change: (String) -> String): TextFieldValue {
        val first = lineAt(v.text, v.selection.min).first
        val last = lineAt(v.text, v.selection.max).let { it.last + 1 }
        val was = v.text.substring(first, last).split('\n')
        val now = was.map(change)
        val text = v.text.replaceRange(first, last, now.joinToString("\n"))
        // Each end of the selection stays by the letter it was at.
        fun moved(at: Int): Int {
            var from = first
            var to = first
            for (i in was.indices) {
                if (at <= from + was[i].length) return to + (at - from + now[i].length - was[i].length).coerceIn(0, now[i].length)
                from += was[i].length + 1; to += now[i].length + 1
            }
            return text.length
        }
        return TextFieldValue(text, TextRange(moved(v.selection.start), moved(v.selection.end)))
    }

    fun indent(v: TextFieldValue): TextFieldValue {
        // By where they begin: any two empty ranges are equal, so two blank lines would pass for one.
        val one = lineAt(v.text, v.selection.min).first == lineAt(v.text, v.selection.max).first
        val l = lineAt(v.text, v.selection.min).let { mdLine(v.text.substring(it.first, it.last + 1)) }
        // In plain words, Tab is only some space.
        if (one && l.kind !is MdKind.Bullet && l.kind !is MdKind.Numbered) {
            return TextFieldValue(v.text.replaceRange(v.selection.min, v.selection.max, "  "), TextRange(v.selection.min + 2))
        }
        return lines(v) { if (it.isBlank()) it else "  $it" }
    }

    fun outdent(v: TextFieldValue) = lines(v) { it.removePrefix(if (it.startsWith("\t")) "\t" else if (it.startsWith("  ")) "  " else if (it.startsWith(" ")) " " else "") }

    /** Makes the lines headings of [level], or, if they are, plain again. */
    fun heading(v: TextFieldValue, level: Int) = lines(v) { s ->
        val l = mdLine(s)
        val bare = if (l.kind is MdKind.Heading) s.substring(l.content) else s
        if (l.kind == MdKind.Heading(level)) bare else "#".repeat(level) + " " + bare
    }

    /** From plain to the largest heading, down to the third, and to plain again. */
    fun nextHeading(v: TextFieldValue): TextFieldValue {
        val level = (mdLine(lineAt(v.text, v.selection.min).let { v.text.substring(it.first, it.last + 1) }).kind as? MdKind.Heading)?.level ?: 0
        return if (level >= 3) heading(v, level) else heading(v, level + 1)
    }

    /** Makes the lines a list with [mark] (`- `, `- [ ] `, `1. ` or `> `), or, if they are one, plain again. */
    fun list(v: TextFieldValue, mark: String): TextFieldValue {
        val kind = mdLine(mark + "x").kind
        fun same(k: MdKind) = when (k) {
            is MdKind.Bullet -> kind is MdKind.Bullet && (k.done == null) == (kind.done == null)
            is MdKind.Numbered -> kind is MdKind.Numbered
            else -> k == kind
        }
        val first = lineAt(v.text, v.selection.min)
        val off = same(mdLine(v.text.substring(first.first, first.last + 1)).kind)
        var n = 1
        return lines(v) { s ->
            val l = mdLine(s)
            val lead = s.takeWhile { it == ' ' || it == '\t' }
            val bare = if (l.kind is MdKind.Bullet || l.kind is MdKind.Numbered || l.kind == MdKind.Quote || l.kind is MdKind.Heading) s.substring(l.content) else s.substring(lead.length)
            if (off) lead + bare else lead + (if (kind is MdKind.Numbered) "${n++}. " else mark) + bare
        }
    }

    /** [text] with the task on the line at [start] ticked, or not. */
    fun tick(text: String, start: Int): String {
        val l = lineAt(text, start)
        val at = l.first + (mdLine(text.substring(l.first, l.last + 1)).box ?: return text).first + 1
        return text.replaceRange(at, at + 1, if (text[at] == ' ') "x" else " ")
    }

    /** Puts [block] on a line of its own where the caret is. */
    fun block(v: TextFieldValue, block: String): TextFieldValue {
        val (a, z) = v.selection.min to v.selection.max
        val before = if (a == 0 || v.text[a - 1] == '\n') "" else "\n"
        val put = "$before$block\n"
        val rest = v.text.substring(z).let { if (it.startsWith("\n")) it.drop(1) else it }
        return TextFieldValue(v.text.substring(0, a) + put + rest, TextRange(a + put.length))
    }
}
