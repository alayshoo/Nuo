package com.alayshoo.nuo.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.ui.theme.NuoVoice

// ---------------------------------------------------------------------------
// Parsing: a small Markdown subset, enough for Nuo's answers.
// Blocks: paragraphs, # headings, - / 1. lists, > quotes, ``` code, --- rules,
// and | pipe | tables |. Inline: **bold**, *italic*, `code`, [links](url).
// ---------------------------------------------------------------------------

@Immutable
sealed interface MdBlock {
    data class Paragraph(val text: String) : MdBlock
    data class Heading(val level: Int, val text: String) : MdBlock
    /** [start]: the number an ordered list counts from; one cut short by a blank line or bullets goes on in the next. */
    data class ListBlock(val ordered: Boolean, val items: List<String>, val start: Int = 1) : MdBlock
    data class Quote(val text: String) : MdBlock
    data class Code(val text: String) : MdBlock
    data object Rule : MdBlock
    data class Table(val header: List<String>, val align: List<TextAlign>, val rows: List<List<String>>) : MdBlock
}

private val Bullet = Regex("^\\s*[-*+]\\s+(.*)")
private val Numbered = Regex("^\\s*\\d+[.)]\\s+(.*)")
private val HeadingLine = Regex("^(#{1,6})\\s+(.*)")
internal val TableDivider = Regex("^\\s*\\|?\\s*:?-{3,}:?\\s*(\\|\\s*:?-{3,}:?\\s*)*\\|?\\s*$")

internal fun cells(line: String): List<String> =
    line.trim().removePrefix("|").removeSuffix("|").split("|").map { it.trim() }

fun parseMarkdown(source: String): List<MdBlock> = parseLines(source.lines()).map { it.first }

/**
 * Parses an answer again and again as it is written, keeping the blocks that
 * more text can no longer change, so only its end is read each time. Gives
 * what [parseMarkdown] gives; a text that isn't the last one written on is
 * parsed from its start.
 */
internal class GrowingMarkdown {
    private var source = ""
    private var settled = emptyList<MdBlock>()
    /** Where in [source] the text after the [settled] blocks starts. */
    private var from = 0

    fun parse(text: String): List<MdBlock> {
        if (!text.startsWith(source)) { settled = emptyList(); from = 0 }
        source = text
        val starts = lineStarts(text, from)
        val blocks = parseLines(text.substring(from).lines())
        // Where a block ends was settled by the line after it and the one after that (a table's divider). The last
        // line may still grow, so both have to come before it.
        val done = blocks.indexOfLast { (_, end) -> end + 1 < starts.lastIndex } + 1
        val all = settled + blocks.map { it.first }
        if (done > 0) {
            settled = all.subList(0, settled.size + done).toList()
            from = starts[blocks[done - 1].second]
        }
        return all
    }

    /** Where each line of [text] starts, from [from] on, as [String.lines] cuts them. */
    private fun lineStarts(text: String, from: Int): List<Int> = buildList {
        add(from)
        var i = from
        while (i < text.length) {
            val c = text[i++]
            if (c == '\r' && i < text.length && text[i] == '\n') i++
            if (c == '\r' || c == '\n') add(i)
        }
    }
}

/** The blocks [lines] make, each with the index of the line after it. */
private fun parseLines(lines: List<String>): List<Pair<MdBlock, Int>> {
    val blocks = mutableListOf<Pair<MdBlock, Int>>()
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val block: MdBlock? = when {
            line.isBlank() -> { i++; null }
            line.trimStart().startsWith("```") -> {
                val code = mutableListOf<String>()
                i++
                while (i < lines.size && !lines[i].trimStart().startsWith("```")) code += lines[i++]
                i++ // closing fence
                MdBlock.Code(code.joinToString("\n"))
            }
            HeadingLine.matches(line) -> {
                val m = HeadingLine.find(line)!!
                i++
                MdBlock.Heading(m.groupValues[1].length, m.groupValues[2].trim())
            }
            line.trim().matches(Regex("^([-*_])\\s*(\\1\\s*){2,}$")) -> {
                i++
                MdBlock.Rule
            }
            line.contains('|') && i + 1 < lines.size && TableDivider.matches(lines[i + 1]) -> {
                val header = cells(line)
                val align = cells(lines[i + 1]).map {
                    when {
                        it.startsWith(":") && it.endsWith(":") -> TextAlign.Center
                        it.endsWith(":") -> TextAlign.End
                        else -> TextAlign.Start
                    }
                }
                i += 2
                val rows = mutableListOf<List<String>>()
                while (i < lines.size && lines[i].contains('|') && lines[i].isNotBlank()) rows += cells(lines[i++])
                MdBlock.Table(header, align, rows)
            }
            line.trimStart().startsWith(">") -> {
                val quote = mutableListOf<String>()
                while (i < lines.size && lines[i].trimStart().startsWith(">")) {
                    quote += lines[i++].trimStart().removePrefix(">").trim()
                }
                MdBlock.Quote(quote.joinToString(" "))
            }
            Bullet.matches(line) || Numbered.matches(line) -> {
                val ordered = Numbered.matches(line)
                val pattern = if (ordered) Numbered else Bullet
                val items = mutableListOf<String>()
                while (i < lines.size && pattern.matches(lines[i])) {
                    var item = pattern.find(lines[i++])!!.groupValues[1]
                    // Indented continuation lines belong to the item.
                    while (i < lines.size && lines[i].startsWith("  ") && !Bullet.matches(lines[i]) && !Numbered.matches(lines[i])) {
                        item += " " + lines[i++].trim()
                    }
                    items += item
                }
                MdBlock.ListBlock(ordered, items, if (ordered) line.trim().takeWhile { it.isDigit() }.toIntOrNull() ?: 1 else 1)
            }
            else -> {
                val para = mutableListOf<String>()
                while (i < lines.size && lines[i].isNotBlank() && !startsBlock(lines, i)) para += lines[i++].trim()
                MdBlock.Paragraph(para.joinToString(" "))
            }
        }
        if (block != null) blocks += block to i
    }
    return blocks
}

private fun startsBlock(lines: List<String>, i: Int): Boolean {
    val line = lines[i]
    return line.trimStart().startsWith("```") || HeadingLine.matches(line) || line.trimStart().startsWith(">") ||
        Bullet.matches(line) || Numbered.matches(line) ||
        (line.contains('|') && i + 1 < lines.size && TableDivider.matches(lines[i + 1]))
}

/** Underscores mark only whole words: inside one (a file's name, a web address) they are part of it. */
private const val WordBefore = """(?<![\p{L}\p{N}_])"""
private const val WordAfter = """(?![\p{L}\p{N}_])"""

// Asterisks sit against what they mark: with spaces inside them they are a sum's, as in 3 * 4 * 5.
// Models do leave one before a closing **, as in "**Rent: **900".
private val Inline = Regex("""\*\*(?!\s)(.+?)\*\*|${WordBefore}__(.+?)__$WordAfter|\*(?![\s*])(.+?)(?<!\s)\*|${WordBefore}_(.+?)_$WordAfter|`([^`]+)`|\[([^\]]+)]\(([^)]+)\)""")

/** Inline Markdown to styled text. [code] styles `code` spans. */
fun inlineMarkdown(text: String, code: SpanStyle, link: SpanStyle): AnnotatedString = buildAnnotatedString {
    var last = 0
    for (m in Inline.findAll(text)) {
        append(text.substring(last, m.range.first))
        val g = m.groupValues
        when {
            g[1].isNotEmpty() || g[2].isNotEmpty() -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                append(inlineMarkdown(g[1].ifEmpty { g[2] }, code, link))
            }
            g[3].isNotEmpty() || g[4].isNotEmpty() -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                append(inlineMarkdown(g[3].ifEmpty { g[4] }, code, link))
            }
            g[5].isNotEmpty() -> withStyle(code) { append(g[5]) }
            g[6].isNotEmpty() -> {
                // Only web pages open; anything else is shown as text.
                val url = g[7].trim().substringBefore(' ')
                if (url.startsWith("https://") || url.startsWith("http://")) {
                    withLink(LinkAnnotation.Url(url, TextLinkStyles(link))) { append(inlineMarkdown(g[6], code, link)) }
                } else withStyle(link) { append(g[6]) }
            }
        }
        last = m.range.last + 1
    }
    append(text.substring(last))
}

// ---------------------------------------------------------------------------
// Rendering. Prose stays in Nuo's serif voice; tables and code use sans and mono.
// ---------------------------------------------------------------------------

/**
 * Renders Nuo's Markdown answer. [bleed] is the horizontal padding around the
 * answer: tables too wide for the column grow into it, to the screen's edges,
 * and pan sideways under the finger.
 */
@Composable
fun Markdown(source: String, modifier: Modifier = Modifier, bleed: Dp = 20.dp) {
    // Belt and braces: Compose already ignores a link no app can open; this also covers a refused one.
    val uri = androidx.compose.ui.platform.LocalUriHandler.current
    val safe = remember(uri) {
        object : androidx.compose.ui.platform.UriHandler {
            override fun openUri(uri2: String) { runCatching { uri.openUri(uri2) } }
        }
    }
    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalUriHandler provides safe) { MarkdownBody(source, modifier, bleed) }
}

@Composable
private fun MarkdownBody(source: String, modifier: Modifier, bleed: Dp) {
    val parser = remember { GrowingMarkdown() }
    val blocks = remember(source) { parser.parse(source) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        for (block in blocks) MdBlockView(block, bleed)
    }
}

/** [text] with its inline Markdown styled, worked out once. */
@Composable
private fun inline(text: String): AnnotatedString {
    val behind = MaterialTheme.colorScheme.surfaceContainer
    return remember(text, behind) {
        inlineMarkdown(
            text,
            code = SpanStyle(fontFamily = FontFamily.Monospace, fontSize = 0.82.em, background = behind),
            link = SpanStyle(textDecoration = TextDecoration.Underline),
        )
    }
}

/** One block. On its own, so the ones that haven't changed are left alone while an answer is written. */
@Composable
private fun MdBlockView(block: MdBlock, bleed: Dp) {
    val colors = MaterialTheme.colorScheme
    when (block) {
        is MdBlock.Paragraph -> Text(inline(block.text), style = NuoVoice, color = colors.onSurface)
        is MdBlock.Heading -> Text(
            inline(block.text),
            style = NuoVoice.copy(
                fontWeight = FontWeight.SemiBold,
                fontSize = when (block.level) { 1 -> 26.sp; 2 -> 23.sp; else -> 21.sp },
                lineHeight = when (block.level) { 1 -> 32.sp; 2 -> 30.sp; else -> 28.sp },
            ),
            color = colors.onSurface,
            modifier = Modifier.padding(top = 4.dp),
        )
        is MdBlock.ListBlock -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            block.items.forEachIndexed { n, item -> MdItem(if (block.ordered) "${block.start + n}." else "•", item) }
        }
        is MdBlock.Quote -> Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            Box(
                Modifier
                    .width(3.dp)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(2.dp))
                    .background(colors.secondaryContainer),
            )
            Spacer(Modifier.width(12.dp))
            Text(inline(block.text), style = NuoVoice.copy(fontStyle = FontStyle.Italic), color = colors.onSurfaceVariant)
        }
        is MdBlock.Code -> Bleed(bleed) {
            Text(
                block.text,
                style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 20.sp),
                color = colors.onSurface,
                softWrap = false,
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surfaceContainer)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            )
        }
        MdBlock.Rule -> Box(
            Modifier.fillMaxWidth().height(1.dp).background(colors.secondaryContainer),
        )
        is MdBlock.Table -> Bleed(bleed, Modifier.testTag("table")) { MdTable(block) }
    }
}

@Composable
private fun MdItem(mark: String, text: String) {
    val colors = MaterialTheme.colorScheme
    Row {
        Text(
            mark,
            style = NuoVoice,
            color = colors.onSurfaceVariant,
            // Room for "10."; a longer number, as a year, takes what it needs.
            modifier = if (mark.length <= 3) Modifier.width(24.dp) else Modifier.padding(end = 6.dp),
        )
        Text(inline(text), style = NuoVoice, color = colors.onSurface)
    }
}

/**
 * Lays [content] out wider than the column by [bleed] on each side, so a wide
 * table runs to the screen's edges, and scrolls it sideways. At rest it lines
 * up with the text around it.
 */
@Composable
internal fun Bleed(bleed: Dp, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(
        modifier
            .layout { measurable, constraints ->
                val extra = (bleed * 2).roundToPx()
                val wide = constraints.copy(
                    minWidth = constraints.maxWidth + extra,
                    maxWidth = constraints.maxWidth + extra,
                )
                val placeable = measurable.measure(wide)
                layout(constraints.maxWidth, placeable.height) { placeable.place(-extra / 2, 0) }
            }
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = bleed),
    ) {
        content()
    }
}

/** Columns narrower than this never wrap; wider cells wrap at [MaxCell]. */
private val MaxCell = 220.dp

/**
 * A table in Figtree: header on a tinted band, hairlines between rows, inside
 * a rounded outline. Each column is as wide as its widest cell (wrapping past
 * [MaxCell]); each row is as tall as its tallest cell.
 */
@Composable
internal fun MdTable(table: MdBlock.Table) {
    val colors = MaterialTheme.colorScheme
    val body = MaterialTheme.typography.bodyMedium
    val head = MaterialTheme.typography.labelLarge
    val columns = maxOf(table.header.size, table.rows.maxOfOrNull { it.size } ?: 0)
    val rows = listOf(table.header) + table.rows
    val line = colors.secondaryContainer
    val shape = RoundedCornerShape(12.dp)

    Layout(
        modifier = Modifier.clip(shape).border(1.dp, line, shape),
        content = {
            rows.forEachIndexed { r, row ->
                for (c in 0 until columns) {
                    val align = table.align.getOrNull(c) ?: TextAlign.Start
                    val cell = if (r == 0) {
                        Modifier.background(colors.surfaceContainer)
                    } else {
                        Modifier.drawBehind { drawLine(line, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx()) }
                    }
                    Text(
                        inline(row.getOrNull(c).orEmpty()),
                        style = (if (r == 0) head else body).copy(textAlign = align),
                        color = colors.onSurface,
                        modifier = cell.padding(horizontal = 12.dp, vertical = 9.dp),
                    )
                }
            }
        },
    ) { measurables, _ ->
        val maxCell = MaxCell.roundToPx()
        val grid = measurables.chunked(columns)
        val widths = IntArray(columns) { c ->
            grid.maxOf { it[c].maxIntrinsicWidth(Constraints.Infinity) }.coerceAtMost(maxCell)
        }
        val heights = grid.map { row -> row.mapIndexed { c, m -> m.minIntrinsicHeight(widths[c]) }.max() }
        val placeables = grid.mapIndexed { r, row ->
            row.mapIndexed { c, m -> m.measure(Constraints.fixed(widths[c], heights[r])) }
        }
        layout(widths.sum(), heights.sum()) {
            var y = 0
            placeables.forEachIndexed { r, row ->
                var x = 0
                row.forEachIndexed { c, p ->
                    p.place(x, y)
                    x += widths[c]
                }
                y += heights[r]
            }
        }
    }
}
