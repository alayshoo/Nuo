package com.alayshoo.nuo.ui.docs

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.chat.Bleed
import com.alayshoo.nuo.ui.chat.MdBlock
import com.alayshoo.nuo.ui.chat.MdTable
import com.alayshoo.nuo.ui.chat.TableDivider
import com.alayshoo.nuo.ui.chat.cells
import com.alayshoo.nuo.ui.theme.Figtree
import com.alayshoo.nuo.ui.theme.Poppins

/** How a doc is set, the same while it's written and read. */
object NoteType {
    /** Every row as tall as the next, the first and last too. */
    private val Even = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)
    val Body = TextStyle(fontFamily = Figtree, fontSize = 16.sp, lineHeight = 26.sp, lineHeightStyle = Even)
    /** In a table. */
    val Cell = TextStyle(fontFamily = Figtree, fontSize = 14.sp, lineHeight = 20.sp, lineHeightStyle = Even)
    val Code = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 22.sp)

    fun heading(level: Int): TextStyle = when (level) {
        1 -> TextStyle(fontFamily = Poppins, fontWeight = FontWeight.ExtraBold, fontSize = 26.sp, lineHeight = 40.sp)
        2 -> TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 20.sp, lineHeight = 36.sp)
        3 -> TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 17.sp, lineHeight = 30.sp)
        else -> TextStyle(fontFamily = Figtree, fontWeight = FontWeight.Bold, fontSize = 16.sp, lineHeight = 28.sp)
    }
}

/** What marks look like. */
class MdStyles(val code: SpanStyle, val link: SpanStyle, val highlight: SpanStyle) {
    fun of(m: MdMark): SpanStyle = when (m) {
        MdMark.Code -> code
        MdMark.Link, MdMark.Url, MdMark.Image -> link
        MdMark.Bold -> SpanStyle(fontWeight = FontWeight.Bold)
        MdMark.Italic -> SpanStyle(fontStyle = FontStyle.Italic)
        MdMark.Strike -> SpanStyle(textDecoration = TextDecoration.LineThrough)
        MdMark.Highlight -> highlight
        MdMark.Escape -> SpanStyle()
    }
}

@Composable
fun mdStyles(): MdStyles {
    val colors = MaterialTheme.colorScheme
    return remember(colors) {
        MdStyles(
            code = SpanStyle(fontFamily = FontFamily.Monospace, fontSize = 0.88.em, background = colors.surfaceContainerHighest.copy(alpha = 0.7f)),
            link = SpanStyle(color = colors.primary, textDecoration = TextDecoration.Underline),
            highlight = SpanStyle(background = colors.tertiaryContainer, color = colors.onTertiaryContainer),
        )
    }
}

/** [line] as it's read: styled, and without its marks. */
internal fun readText(line: String, styles: MdStyles, onFile: ((String) -> Unit)? = null): AnnotatedString {
    val spans = mdSpans(line)
    if (spans.isEmpty()) return AnnotatedString(line)
    val hidden = BooleanArray(line.length)
    for (s in spans) {
        for (i in s.start until s.start + s.open) hidden[i] = true
        for (i in s.end - s.close until s.end) hidden[i] = true
        // A picture among words is drawn under them.
        if (s.mark == MdMark.Image) for (i in s.start until s.end) hidden[i] = true
    }
    val at = IntArray(line.length + 1)
    for (i in line.indices) at[i + 1] = at[i] + if (hidden[i]) 0 else 1
    return AnnotatedString.Builder(line.filterIndexed { i, _ -> !hidden[i] }).apply {
        for (s in spans) {
            val (a, z) = at[s.start] to at[s.end]
            if (a >= z || s.mark == MdMark.Image || s.mark == MdMark.Escape) continue
            // Only web pages open.
            if ((s.mark == MdMark.Link || s.mark == MdMark.Url) && isWeb(s.target)) addLink(LinkAnnotation.Url(s.target, TextLinkStyles(styles.link)), a, z)
            else if (s.mark == MdMark.Link && onFile != null && !s.target.contains(':')) addLink(LinkAnnotation.Clickable(s.target, TextLinkStyles(styles.link)) { onFile(s.target) }, a, z)
            else if (s.mark != MdMark.Link) addStyle(styles.of(s.mark), a, z)
        }
    }.toAnnotatedString()
}

/** What the reading view draws, one under the other. [line]: where a task is in the text, to tick it. */
internal sealed interface MdPart {
    data class Words(val kind: MdKind, val text: String, val indent: Int, val line: Int) : MdPart
    data class Quote(val text: String) : MdPart
    data class Code(val text: String) : MdPart
    data class Table(val table: MdBlock.Table) : MdPart
    data class Picture(val alt: String, val path: String) : MdPart
    data object Rule : MdPart
    data object Gap : MdPart
}

internal fun mdParts(body: String): List<MdPart> = buildList {
    val lines = mdLines(body)
    var i = 0
    fun raw(l: MdLine) = body.substring(l.start, l.end)
    while (i < lines.size) {
        val l = lines[i]
        when (val k = l.kind) {
            MdKind.Blank -> { if (isNotEmpty() && last() != MdPart.Gap) add(MdPart.Gap); i++ }
            MdKind.Fence -> {
                val from = ++i
                while (i < lines.size && lines[i].kind != MdKind.Fence) i++
                add(MdPart.Code(lines.subList(from, i).joinToString("\n", transform = ::raw)))
                i++
            }
            MdKind.Rule -> { add(MdPart.Rule); i++ }
            is MdKind.Image -> { add(MdPart.Picture(k.alt, k.path)); i++ }
            MdKind.Quote -> {
                val from = i
                while (i < lines.size && lines[i].kind == MdKind.Quote) i++
                add(MdPart.Quote(lines.subList(from, i).joinToString("\n") { body.substring(it.content, it.end) }))
            }
            else -> {
                val head = raw(l)
                if ((k == MdKind.Table || k == MdKind.Text && '|' in head) && i + 1 < lines.size && TableDivider.matches(raw(lines[i + 1]))) {
                    val align = cells(raw(lines[i + 1])).map { if (it.startsWith(":") && it.endsWith(":")) TextAlign.Center else if (it.endsWith(":")) TextAlign.End else TextAlign.Start }
                    i += 2
                    val rows = mutableListOf<List<String>>()
                    while (i < lines.size && lines[i].kind != MdKind.Blank && '|' in raw(lines[i])) rows += cells(raw(lines[i++]))
                    add(MdPart.Table(MdBlock.Table(cells(head), align, rows)))
                } else {
                    val s = body.substring(l.content, l.end)
                    add(MdPart.Words(k, s, l.indent, l.start))
                    mdSpans(s).filter { it.mark == MdMark.Image }.forEach { add(MdPart.Picture(s.substring(it.start + it.open, it.end - it.close), it.target)) }
                    i++
                }
            }
        }
    }
    while (isNotEmpty() && last() == MdPart.Gap) removeAt(size - 1)
}

/**
 * A doc as it reads. [picture] finds what a path in it shows, or null.
 * With [onTick] its tasks can be ticked where they stand (the place in the
 * text); without, they're only shown. [onFile]: a link to a file beside the
 * note was clicked.
 */
@Composable
fun DocReader(
    body: String,
    picture: suspend (path: String) -> ImageBitmap?,
    modifier: Modifier = Modifier,
    padding: PaddingValues = PaddingValues(0.dp),
    width: Dp = 760.dp,
    onTick: ((at: Int) -> Unit)? = null,
    onFile: ((path: String) -> Unit)? = null,
    head: (@Composable () -> Unit)? = null,
) {
    val parts = remember(body) { mdParts(body) }
    val styles = mdStyles()
    LazyColumn(modifier.testTag("doc-reader"), contentPadding = padding, horizontalAlignment = Alignment.CenterHorizontally) {
        if (head != null) item(key = "head") { Box(Modifier.widthIn(max = width).fillMaxWidth()) { head() } }
        itemsIndexed(parts) { _, p -> Box(Modifier.widthIn(max = width).fillMaxWidth()) { Part(p, styles, picture, onTick, onFile) } }
    }
}

@Composable
private fun Part(p: MdPart, styles: MdStyles, picture: suspend (String) -> ImageBitmap?, onTick: ((Int) -> Unit)?, onFile: ((String) -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    when (p) {
        MdPart.Gap -> Spacer(Modifier.height(12.dp))
        MdPart.Rule -> Box(Modifier.padding(vertical = 12.dp).fillMaxWidth().height(1.dp).background(colors.outlineVariant))
        is MdPart.Picture -> NotePicture(p.path, p.alt, picture, Modifier.padding(vertical = 6.dp))
        is MdPart.Table -> Bleed(0.dp, Modifier.padding(vertical = 4.dp).testTag("table")) { MdTable(p.table) }
        is MdPart.Code -> Box(Modifier.padding(vertical = 4.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.surfaceContainer)) {
            Bleed(0.dp) { Text(p.text, style = NoteType.Code, color = colors.onSurface, softWrap = false, modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) }
        }
        is MdPart.Quote -> Row(Modifier.padding(vertical = 4.dp).height(IntrinsicSize.Min)) {
            Box(Modifier.width(3.dp).fillMaxHeight().clip(RoundedCornerShape(2.dp)).background(colors.primary.copy(alpha = 0.5f)))
            Spacer(Modifier.width(14.dp))
            Column { p.text.split('\n').forEach { Text(read(it, styles, onFile), style = NoteType.Body, color = colors.onSurfaceVariant) } }
        }
        is MdPart.Words -> when (val k = p.kind) {
            is MdKind.Heading -> Text(read(p.text, styles, onFile), style = NoteType.heading(k.level), color = colors.onSurface, modifier = Modifier.padding(top = if (k.level < 3) 6.dp else 2.dp))
            is MdKind.Bullet, is MdKind.Numbered -> Row(Modifier.padding(start = (p.indent * 11).coerceAtMost(110).dp)) {
                val done = (k as? MdKind.Bullet)?.done
                Box(Modifier.width(if (k is MdKind.Numbered && k.number.length > 2) (12 + 9 * k.number.length).dp else 28.dp).height(26.dp), contentAlignment = Alignment.CenterStart) {
                    when {
                        done != null -> TickBox(done, if (onTick == null) Modifier else Modifier.toggleable(done, role = Role.Checkbox) { onTick(p.line) })
                        k is MdKind.Numbered -> Text("${k.number}.", style = NoteType.Body, color = colors.onSurfaceVariant)
                        else -> Text("•", style = NoteType.Body, color = colors.onSurfaceVariant, modifier = Modifier.padding(start = 6.dp))
                    }
                }
                Text(
                    read(p.text, styles, onFile), style = NoteType.Body.copy(textDecoration = if (done == true) TextDecoration.LineThrough else null),
                    color = if (done == true) colors.onSurfaceVariant else colors.onSurface,
                )
            }
            else -> Text(read(p.text, styles, onFile), style = NoteType.Body, color = colors.onSurface)
        }
    }
}

@Composable
private fun read(text: String, styles: MdStyles, onFile: ((String) -> Unit)?): AnnotatedString {
    val file by rememberUpdatedState(onFile)
    return remember(text, styles) { readText(text, styles, if (onFile == null) null else { path -> file?.invoke(path) }) }
}

/** The box of a task, as it's drawn over the text in the editor too. */
@Composable
fun TickBox(done: Boolean, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(5.dp)
    Box(
        modifier.size(18.dp).clip(shape).background(if (done) colors.primary else Color.Transparent).border(1.8.dp, if (done) colors.primary else colors.onSurfaceVariant, shape),
        contentAlignment = Alignment.Center,
    ) { if (done) Icon(painterResource(R.drawable.ic_check), null, tint = colors.onPrimary, modifier = Modifier.size(13.dp)) }
}

/** A note's picture, or why there's none. Pictures on the web aren't fetched: that would tell their site when the note is read. */
@Composable
fun NotePicture(path: String, alt: String, picture: suspend (String) -> ImageBitmap?, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    var shown by remember(path) { mutableStateOf<ImageBitmap?>(null) }
    var missing by remember(path) { mutableStateOf(isWeb(path)) }
    LaunchedEffect(path, picture) { if (!isWeb(path)) { shown = picture(path); missing = shown == null } }
    val b = shown
    if (b != null) Image(
        b, alt.ifBlank { null }, contentScale = ContentScale.Fit, alignment = Alignment.CenterStart,
        modifier = modifier.heightIn(max = 520.dp).aspectRatio(b.width.toFloat() / b.height, matchHeightConstraintsFirst = b.height > b.width).clip(RoundedCornerShape(12.dp)).testTag("note-picture"),
    ) else Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.surfaceContainer).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_image), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Text(
            if (!missing) "Loading picture" else if (isWeb(path)) "A picture on the web, not loaded: $path" else "This picture isn't here, or can't be shown: $path",
            style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
        )
    }
}
