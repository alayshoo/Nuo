package com.alayshoo.nuo.ui.docs

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.ui.chat.TableDivider
import com.alayshoo.nuo.ui.chat.cells
import kotlin.math.abs
import kotlin.math.roundToInt

/** The tallest a picture is drawn in the text. */
private val PictureHeight = 420.dp
/** Under a picture: room for its Markdown while the caret is on it, and otherwise only a little air. */
private val PictureFoot = 26.dp
private val PictureAir = 6.dp
/** The widest a column of a table is before its words wrap. */
private val WidestColumn = 280.dp

/**
 * The Markdown of a doc, looking as it reads while it's written: only the
 * paragraph the caret is in shows its marks, and a table or a stretch of code
 * shows all of its own. Tasks have a box to tick, and a picture stands where
 * the line that names it is. What's in the field is always the plain text.
 *
 * Each line is laid out as a paragraph of its own, for its height and its
 * hanging indent; its line break is drawn as a space, which keeps every place
 * in the text the same as in what's drawn.
 */
@Composable
internal fun DocEditor(
    value: TextFieldValue,
    onValue: (TextFieldValue) -> Unit,
    /** The picture a path in the text shows, once it's loaded. */
    picture: (path: String) -> ImageBitmap?,
    modifier: Modifier = Modifier,
    /** Puts a change made by a key or a click, not by typing, in the note. */
    onEdit: (TextFieldValue) -> Unit = onValue,
    /** A key first offered to the page: true if it took it. */
    onKey: (KeyEvent) -> Boolean = { false },
    onLayout: (TextLayoutResult) -> Unit = {},
    found: List<TextRange> = emptyList(),
    foundAt: Int = -1,
    minHeight: Dp = 0.dp,
) {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val styles = mdStyles()
    val measurer = rememberTextMeasurer(64)
    val web = LocalUriHandler.current
    val dresser = remember(styles, colors, density, measurer) {
        Dresser(styles, density, measurer, ink = colors.onSurface, dim = colors.onSurfaceVariant.copy(alpha = 0.6f), quiet = colors.onSurfaceVariant)
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val width = constraints.maxWidth
        val sized = remember(value.text) { dresser.lines(value.text) }
        val shown = sized.mapNotNull { l -> (l.kind as? MdKind.Image)?.let { k -> picture(k.path)?.let { l.start to it } } }.toMap()
        var focused by remember { mutableStateOf(false) }
        // A finger or the mouse button is down.
        var held by remember { mutableStateOf(false) }
        val here = dresser.around(value.text, sized, listOfNotNull(value.selection.takeIf { focused }, found.getOrNull(foundAt)))
        // Nothing moves under a click or while words are being picked: the marks come and go once it's over.
        val was = remember { Shown() }
        if (!held || was.text != value.text) { was.text = value.text; was.open = here }
        val open = was.open
        val dressed = remember(value.text, dresser, width, shown, open) { dresser.dress(value.text, sized, shown, open, width) }
        var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
        // Where the mouse went down last, until a key is pressed: both its press and its release place the caret.
        val press = remember { arrayOfNulls<Offset>(1) }
        val now by rememberUpdatedState(value)
        val edit by rememberUpdatedState(onEdit)

        /** The task's box or the web page at [at], if it's one. */
        fun lineAt(at: Offset): Pair<MdLine, Int>? {
            val l = layout ?: return null
            if (l.layoutInput.text.length != now.text.length + 1 || at.y > l.size.height) return null
            val o = l.getOffsetForPosition(at).coerceAtMost(now.text.length)
            return dresser.lines(now.text).firstOrNull { o in it.start..it.end }?.let { it to o }
        }

        BasicTextField(
            value = value,
            onValueChange = { new ->
                val l = layout
                val at = press[0]
                val o = new.selection.start
                // A click past the end of a line lands on the space its break is drawn as, and so after it: it's meant for the line clicked on.
                if (new.text != value.text) press[0] = null
                val slipped = at != null && l != null && new.text == value.text && new.selection.collapsed && o in 1..new.text.length &&
                    new.text[o - 1] == '\n' && at.y < l.getLineTop(l.getLineForOffset(o))
                if (slipped) onValue(new.copy(selection = TextRange(o - 1))) else onValue(MdEdit.typed(value, new))
            },
            textStyle = NoteType.Body.copy(color = colors.onSurface),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            cursorBrush = SolidColor(colors.primary),
            visualTransformation = remember(dressed) {
                VisualTransformation { t -> if (t.text == dressed.of) dressed.shown else TransformedText(t, OffsetMapping.Identity) }
            },
            onTextLayout = { layout = it; onLayout(it) },
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = minHeight)
                .onFocusChanged { focused = it.isFocused }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        // Before the field has it.
                        val e = awaitPointerEvent(PointerEventPass.Initial)
                        val c = e.changes.first()
                        if (!c.pressed || c.previousPressed) return@awaitEachGesture
                        val touch = c.type == PointerType.Touch || c.type == PointerType.Stylus
                        if (!touch && !e.buttons.isPrimaryPressed) return@awaitEachGesture
                        held = true
                        try {
                            press[0] = c.position
                            val at = lineAt(c.position)
                            val box = at?.first?.takeIf { it.box != null && layout!!.boxOf(it).inflate((if (touch) 12.dp else 4.dp).toPx()).contains(c.position) }
                            fun tick(l: MdLine) { press[0] = null; edit(now.copy(text = MdEdit.tick(now.text, l.start))) }
                            if (box != null && !touch) { c.consume(); tick(box) }
                            else if (at != null && !touch && e.keyboardModifiers.isCtrlPressed) {
                                val (line, o) = at
                                mdSpans(now.text.substring(line.start, line.end)).lastOrNull { o - line.start in it.start until it.end && isWeb(it.target) }?.let { c.consume(); runCatching { web.openUri(it.target) } }
                            }
                            var still = true
                            while (true) {
                                val m = awaitPointerEvent(PointerEventPass.Initial)
                                val f = m.changes.first()
                                if ((f.position - c.position).getDistance() > viewConfiguration.touchSlop || m.changes.size > 1) still = false
                                if (m.changes.none { it.pressed }) {
                                    // A finger may have been on its way to scroll: it ticks the box as it leaves it.
                                    if (touch && box != null && still && f.uptimeMillis - c.uptimeMillis < viewConfiguration.longPressTimeoutMillis) { f.consume(); tick(box) }
                                    break
                                }
                            }
                        } finally { held = false }
                    }
                }
                .onPreviewKeyEvent { e -> press[0] = null; e.type == KeyEventType.KeyDown && (onKey(e) || editKey(e, value)?.let { onEdit(it); true } ?: false) }
                .testTag("doc-editor"),
            decorationBox = { field ->
                Box(Modifier.drawBehind {
                    val l = layout ?: return@drawBehind
                    if (l.layoutInput.text.length != dressed.of.length + 1) return@drawBehind
                    codeBoxes(l, sized, colors.surfaceContainer)
                    for (line in sized) when (val k = line.kind) {
                        MdKind.Quote -> l.rows(line).let { r -> drawRoundRect(colors.primary.copy(alpha = 0.5f), Offset(0f, r.top), Size(3.dp.toPx(), r.height), CornerRadius(2.dp.toPx())) }
                        is MdKind.Bullet -> if (k.done != null) tick(l.boxOf(line), k.done!!, colors.primary, colors.onPrimary, colors.onSurfaceVariant)
                        is MdKind.Image -> shown[line.start]?.let { picture(it, l.rows(line), if (line.start in dressed.open) colors.primary else null) }
                        MdKind.Rule -> if (line.start !in dressed.open) l.rows(line).let { r -> drawLine(colors.outlineVariant, Offset(0f, r.center.y), Offset(size.width, r.center.y), 1.dp.toPx()) }
                        else -> {}
                    }
                    for ((line, grid) in dressed.tables) table(grid, l.rows(line).top, colors.secondaryContainer, colors.surfaceContainer)
                    found.forEachIndexed { i, r ->
                        if (r.max <= dressed.of.length) drawPath(l.getPathForRange(r.min, r.max), if (i == foundAt) colors.tertiary.copy(alpha = 0.55f) else colors.tertiary.copy(alpha = 0.22f))
                    }
                }) {
                    if (value.text.isEmpty()) Text("Write here", style = NoteType.Body, color = colors.onSurfaceVariant.copy(alpha = 0.7f))
                    field()
                }
            },
        )
    }
}

/**
 * For the page a [DocEditor] scrolls in: the caret is kept in view, but not
 * the field as a whole, which on being clicked into would have the page go to
 * where the text starts.
 */
@OptIn(ExperimentalFoundationApi::class)
internal class CaretInView : BringIntoViewSpec {
    /** How high the field is. */
    var field = -1
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float) =
        if (abs(size - field) < 1f) 0f else super.calculateScrollDistance(offset, size, containerSize)
}

/** What a key changes in the text, or null when it's for the field itself. */
internal fun editKey(e: KeyEvent, v: TextFieldValue): TextFieldValue? {
    if (e.isAltPressed || e.isMetaPressed) return null
    if (e.key == Key.Tab && !e.isCtrlPressed) return if (e.isShiftPressed) MdEdit.outdent(v) else MdEdit.indent(v)
    if (!e.isCtrlPressed) return null
    return if (e.isShiftPressed) when (e.key) {
        Key.X -> MdEdit.wrap(v, "~~")
        Key.H -> MdEdit.wrap(v, "==")
        Key.Seven -> MdEdit.list(v, "1. ")
        Key.Eight -> MdEdit.list(v, "- ")
        Key.Nine -> MdEdit.list(v, "- [ ] ")
        Key.Period -> MdEdit.list(v, "> ")
        else -> null
    } else when (e.key) {
        Key.B -> MdEdit.wrap(v, "**")
        Key.I -> MdEdit.wrap(v, "*")
        Key.E -> MdEdit.wrap(v, "`")
        Key.K -> MdEdit.link(v)
        else -> null
    }
}

/** From the top of the line's first row to the foot of its last. */
private fun TextLayoutResult.rows(l: MdLine): Rect {
    val first = getLineForOffset(l.start)
    val last = getLineForOffset(l.end)
    return Rect(0f, getLineTop(first), size.width.toFloat(), getLineBottom(last))
}

/** Where a task's box is drawn: over its `[ ]`. */
private fun TextLayoutResult.boxOf(l: MdLine): Rect {
    val text = layoutInput.text
    // From the task's dash on: the mark is set as wide as its box.
    var at = l.start
    while (at < l.end && text[at].isWhitespace()) at++
    val row = getLineForOffset(at)
    val side = 18f * layoutInput.density.density
    // Halfway up the capitals beside it.
    val middle = getLineBaseline(row) - 5.6f * layoutInput.density.density * layoutInput.density.fontScale
    return Rect(Offset(getHorizontalPosition(at, true), middle - side / 2), Size(side, side))
}

private fun DrawScope.tick(r: Rect, done: Boolean, on: Color, mark: Color, edge: Color) {
    val round = CornerRadius(5.dp.toPx())
    if (!done) {
        val w = 1.8.dp.toPx()
        drawRoundRect(edge, r.topLeft + Offset(w / 2, w / 2), Size(r.width - w, r.height - w), round, Stroke(w))
        return
    }
    drawRoundRect(on, r.topLeft, r.size, round)
    val p = Path().apply {
        moveTo(r.left + r.width * 0.27f, r.top + r.height * 0.52f); lineTo(r.left + r.width * 0.44f, r.top + r.height * 0.69f); lineTo(r.left + r.width * 0.74f, r.top + r.height * 0.33f)
    }
    drawPath(p, mark, style = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
}

private fun DrawScope.picture(b: ImageBitmap, rows: Rect, ring: Color?) {
    val s = pictureSize(b, size.width.roundToInt(), this)
    val at = Offset(0f, rows.top + 6.dp.toPx())
    val area = RoundRect(Rect(at, Size(s.width.toFloat(), s.height.toFloat())), CornerRadius(12.dp.toPx()))
    clipPath(Path().apply { addRoundRect(area) }) {
        drawImage(b, dstOffset = IntOffset(at.x.roundToInt(), at.y.roundToInt()), dstSize = s, filterQuality = FilterQuality.Medium)
    }
    if (ring != null) drawPath(Path().apply { addRoundRect(area) }, ring, style = Stroke(2.dp.toPx()))
}

/** As wide as the text at most, as tall as [PictureHeight] at most, and never blown up. */
private fun pictureSize(b: ImageBitmap, width: Int, d: Density): IntSize {
    val by = with(d) { minOf(1f * density, width / b.width.toFloat(), PictureHeight.toPx() / b.height) }
    return IntSize((b.width * by).roundToInt().coerceAtLeast(1), (b.height * by).roundToInt().coerceAtLeast(1))
}

/** One box behind each stretch of code, with its fences. */
private fun DrawScope.codeBoxes(l: TextLayoutResult, lines: List<MdLine>, color: Color) {
    var i = 0
    while (i < lines.size) {
        if (lines[i].kind != MdKind.Fence) { i++; continue }
        val from = i++
        while (i < lines.size && lines[i].kind != MdKind.Fence) i++
        val top = l.rows(lines[from]).top
        val end = l.rows(lines[minOf(i, lines.size - 1)]).bottom
        drawRoundRect(color, Offset(0f, top), Size(size.width, end - top), CornerRadius(12.dp.toPx()))
        i++
    }
}

/** A table as it reads, over the lines that write it. */
private fun DrawScope.table(g: Grid, top: Float, line: Color, head: Color) {
    val area = RoundRect(Rect(Offset(0f, top), Size(g.widths.sum().toFloat(), g.heights.sum().toFloat())), CornerRadius(12.dp.toPx()))
    val shape = Path().apply { addRoundRect(area) }
    clipPath(shape) {
        var y = top
        g.cells.forEachIndexed { r, row ->
            if (r == 0) drawRect(head, Offset(0f, y), Size(area.width, g.heights[0].toFloat()))
            else drawLine(line, Offset(0f, y), Offset(area.width, y), 1.dp.toPx())
            var x = 0f
            row.forEachIndexed { c, t -> drawText(t, topLeft = Offset(x + CellSide.toPx(), y + CellTop.toPx())); x += g.widths[c] }
            y += g.heights[r]
        }
    }
    drawPath(shape, line, style = Stroke(1.dp.toPx()))
}

private val CellSide = 12.dp
private val CellTop = 9.dp

/** A table laid out: how wide its columns are, how high its rows, and the words in them. */
internal class Grid(val widths: IntArray, val heights: IntArray, val cells: List<List<TextLayoutResult>>)

/** The lines last shown with their marks, and the text they are of. */
private class Shown { var text = ""; var open: Set<Int> = emptySet() }

/** The text as the field draws it. [of]: the text it was made from. [open]: where the lines that show their marks start. [tables]: drawn over the lines from the one given. */
internal class Dressed(val of: String, val shown: TransformedText, val open: Set<Int>, val tables: List<Pair<MdLine, Grid>>)

/** Gives Markdown its looks where it stands. What a line looks like is remembered, so a key pressed in a doc only works out its own line. */
internal class Dresser(private val styles: MdStyles, private val density: Density, private val measurer: TextMeasurer, private val ink: Color, private val dim: Color, private val quiet: Color) {
    private class Look(val spans: List<AnnotatedString.Range<SpanStyle>>, val para: ParagraphStyle, val dot: Int)

    /** What a line looks like depends on: its text, whether it's in code or a table, whether its marks show, and whether the text is too long for inline ones. */
    private data class Key(val line: String, val code: Boolean, val table: Boolean, val open: Boolean, val plainly: Boolean)

    private val looks = HashMap<Key, Look>()
    private val grids = HashMap<Pair<String, Int>, Grid>()
    private val kinds = HashMap<Pair<String, Boolean>, MdLine>()
    private var last: Pair<String, List<MdLine>>? = null

    fun lines(text: String): List<MdLine> {
        last?.let { if (it.first == text) return it.second }
        if (kinds.size > 20_000) kinds.clear()
        val out = ArrayList<MdLine>()
        var at = 0
        var code = false
        while (true) {
            val end = text.indexOf('\n', at).let { if (it < 0) text.length else it }
            val s = text.substring(at, end)
            val l = kinds.getOrPut(s to code) { mdLine(s, code) }
            if (l.kind == MdKind.Fence) code = !code
            out += l.copy(start = at, end = end, content = at + l.content)
            if (end == text.length) break
            at = end + 1
        }
        last = text to out
        return out
    }

    private var lastTables: Pair<String, List<IntRange>>? = null

    /** Where the tables are, as lines: a head, the row of dashes under it, and the rows. */
    private fun tables(text: String, lines: List<MdLine>): List<IntRange> {
        lastTables?.let { if (it.first == text) return it.second }
        fun raw(l: MdLine) = text.substring(l.start, l.end)
        val out = ArrayList<IntRange>()
        var i = 0
        while (i < lines.size - 1) {
            val k = lines[i].kind
            if ((k == MdKind.Table || k == MdKind.Text) && lines[i + 1].kind.let { it == MdKind.Table || it == MdKind.Text } && '|' in raw(lines[i]) && TableDivider.matches(raw(lines[i + 1]))) {
                val from = i
                i += 2
                while (i < lines.size && lines[i].kind != MdKind.Blank && lines[i].kind != MdKind.Fence && '|' in raw(lines[i])) i++
                out += from until i
            } else i++
        }
        lastTables = text to out
        return out
    }

    /** Where the lines [at] touches start, and with one of a table or of code, all of it. Only those that have marks to show: moving among plain words changes nothing. */
    fun around(text: String, lines: List<MdLine>, at: List<TextRange>): Set<Int> {
        if (at.isEmpty()) return emptySet()
        val out = HashSet<Int>()
        val grids = tables(text, lines)
        fun touched(a: Int, z: Int) = at.any { it.min <= z && it.max >= a }
        for (r in grids) if (touched(lines[r.first].start, lines[r.last].end)) r.forEach { out += lines[it].start }
        var i = 0
        while (i < lines.size) {
            val l = lines[i]
            if (l.kind == MdKind.Fence) {
                val from = i++
                while (i < lines.size && lines[i].kind != MdKind.Fence) i++
                val to = minOf(i, lines.size - 1)
                if (touched(l.start, lines[to].end)) { out += l.start; out += lines[to].start }
            } else if (touched(l.start, l.end)) {
                val marked = when (l.kind) {
                    MdKind.Blank, MdKind.Code -> false
                    is MdKind.Heading, is MdKind.Image, MdKind.Rule -> true
                    else -> mdSpans(text.substring(l.start, l.end), l.content - l.start).any { it.open + it.close > 0 }
                }
                if (marked) out += l.start
            }
            i++
        }
        return out
    }

    /** [pictures] by the start of the line each is on; [open]: where the lines that show their marks start. */
    fun dress(text: String, lines: List<MdLine>, pictures: Map<Int, ImageBitmap>, open: Set<Int>, width: Int): Dressed {
        if (looks.size > 20_000) looks.clear()
        // A table that's read is laid out whole, and each of its lines made as high as its row.
        val inTable = HashSet<Int>()
        val rowHeights = HashMap<Int, Int>()
        val drawn = ArrayList<Pair<MdLine, Grid>>()
        for (r in tables(text, lines)) {
            r.forEach { inTable += lines[it].start }
            if (lines[r.first].start in open) continue
            val grid = grid(text.substring(lines[r.first].start, lines[r.last].end), width)
            r.forEachIndexed { n, i -> rowHeights[lines[i].start] = if (n == 1) 0 else grid.heights[if (n == 0) 0 else n - 1] }
            drawn += lines[r.first] to grid
        }
        val plainly = text.length > Long
        val chars = CharArray(text.length + 1)
        text.toCharArray(chars)
        chars[text.length] = ' '
        val spans = ArrayList<AnnotatedString.Range<SpanStyle>>()
        val paras = ArrayList<AnnotatedString.Range<ParagraphStyle>>(lines.size)
        for (l in lines) {
            val s = text.substring(l.start, l.end)
            val b = pictures[l.start]
            val marks = l.start in open
            val high = rowHeights[l.start]
            val look = if (b != null) pictureLook(s, b, marks, width) else if (high != null) rowLook(s, high)
            else looks.getOrPut(Key(s, l.kind == MdKind.Code, l.start in inTable, marks, plainly)) { look(s, l.copy(start = 0, end = s.length, content = l.content - l.start), l.start in inTable, marks, plainly) }
            for (r in look.spans) spans += AnnotatedString.Range(r.item, r.start + l.start, r.end + l.start)
            // With its line break, or the space at the very end.
            paras += AnnotatedString.Range(look.para, l.start, l.end + 1)
            if (look.dot >= 0) chars[l.start + look.dot] = '•'
            chars[l.end] = ' '
        }
        val map = object : OffsetMapping {
            override fun originalToTransformed(offset: Int) = offset
            override fun transformedToOriginal(offset: Int) = offset.coerceAtMost(text.length)
        }
        return Dressed(text, TransformedText(AnnotatedString(chars.concatToString(), spans, paras), map), open, drawn)
    }

    /** Proportional, so letters set to nothing have the same share of their row over and under them as the rest, and don't make it higher. */
    private fun para(height: TextUnit, hang: TextUnit = 0.sp, align: LineHeightStyle.Alignment = LineHeightStyle.Alignment.Proportional) =
        ParagraphStyle(lineHeight = height, lineHeightStyle = LineHeightStyle(align, LineHeightStyle.Trim.None), textIndent = if (hang.value > 0f) TextIndent(0.sp, hang) else null)

    /** Room for the picture, over its Markdown: small enough to stay on one row, and only seen with the caret there. */
    private fun pictureLook(s: String, b: ImageBitmap, on: Boolean, width: Int): Look = with(density) {
        val high = pictureSize(b, width, this).height + (6.dp + if (on) PictureFoot else PictureAir).toPx()
        val size = minOf(12f, width.toSp().value / (s.length * 0.66f)).coerceAtLeast(0.5f)
        Look(
            listOf(AnnotatedString.Range(SpanStyle(color = if (on) quiet else Color.Transparent, fontSize = size.sp, fontFamily = FontFamily.Monospace), 0, s.length)),
            para(high.toSp(), align = LineHeightStyle.Alignment.Bottom), -1,
        )
    }

    /** A row of a table that's drawn over it: only its height. */
    private fun rowLook(s: String, high: Int): Look = with(density) {
        Look(listOf(AnnotatedString.Range(Gone, 0, s.length)), para(high.coerceAtLeast(1).toSp()), -1)
    }

    private fun grid(raw: String, width: Int): Grid {
        if (grids.size > 200) grids.clear()
        return grids.getOrPut(raw to width) { with(density) {
            val lines = raw.split('\n')
            val rows = listOf(cells(lines[0])) + lines.drop(2).map(::cells)
            val align = cells(lines[1]).map { if (it.startsWith(":") && it.endsWith(":")) TextAlign.Center else if (it.endsWith(":")) TextAlign.End else TextAlign.Start }
            val columns = rows.maxOf { it.size }
            val side = 2 * CellSide.roundToPx()
            fun words(r: Int, c: Int): AnnotatedString {
                val t = readText(rows[r].getOrNull(c).orEmpty(), styles)
                return AnnotatedString.Builder(t.text).apply { t.spanStyles.forEach { addStyle(it.item, it.start, it.end) }; t.getLinkAnnotations(0, t.length).forEach { addStyle(styles.link, it.start, it.end) } }.toAnnotatedString()
            }
            fun type(r: Int, c: Int) = (if (r == 0) NoteType.Cell.copy(fontWeight = FontWeight.SemiBold) else NoteType.Cell).copy(color = ink, textAlign = align.getOrNull(c) ?: TextAlign.Start)
            val asked = IntArray(columns) { c -> rows.indices.maxOf { r -> measurer.measure(words(r, c), type(r, c), softWrap = false).size.width + 1 }.coerceAtMost(WidestColumn.roundToPx()) + side }
            val widths = fit(asked, width)
            val cells = rows.indices.map { r -> List(columns) { c -> measurer.measure(words(r, c), type(r, c), constraints = Constraints.fixedWidth((widths[c] - side).coerceAtLeast(1))) } }
            Grid(widths, IntArray(rows.size) { r -> cells[r].maxOf { it.size.height } + 2 * CellTop.roundToPx() }, cells)
        } }
    }

    /** Columns as wide as they ask, or, with no room for that, the wide ones sharing what the narrow ones leave. */
    private fun fit(asked: IntArray, width: Int): IntArray {
        if (asked.sum() <= width) return asked
        var left = width
        var over = asked.indices.toList()
        val out = asked.copyOf()
        while (over.isNotEmpty()) {
            val share = left / over.size
            val small = over.filter { asked[it] <= share }
            if (small.isEmpty()) { over.forEach { out[it] = share }; break }
            small.forEach { left -= asked[it] }
            over = over - small.toSet()
        }
        return out
    }

    /** [marks]: whether they're shown. */
    private fun look(s: String, l: MdLine, table: Boolean, marks: Boolean, plainly: Boolean): Look {
        val spans = ArrayList<AnnotatedString.Range<SpanStyle>>()
        fun add(st: SpanStyle, a: Int, z: Int) { if (z > a) spans += AnnotatedString.Range(st, a, z) }
        fun inline(from: Int) {
            if (plainly) return
            for (m in mdSpans(s, from)) {
                // A picture among words says only what it's of, or, if it doesn't say, shows its Markdown.
                val hide = !marks && (m.mark != MdMark.Image || m.end - m.close > m.start + m.open)
                if (!marks && !hide) { add(SpanStyle(color = dim), m.start, m.end); continue }
                add(styles.of(m.mark), m.start, m.end)
                // Shown, they can be read and changed, out of the way of the words.
                val bare = if (hide) Gone else SpanStyle(color = dim, textDecoration = TextDecoration.None)
                add(bare, m.start, m.start + m.open); add(bare, m.end - m.close, m.end)
            }
        }
        fun hang(): TextUnit = with(density) {
            // As drawn: the dot, the wider leading spaces, and no colour, which takes no room.
            val mark = AnnotatedString(s.substring(0, l.content).let { if (l.kind is MdKind.Bullet) it.replaceFirst(Regex("[-*+]"), "•") else it }, spans.filter { it.end <= l.content })
            measurer.measure(mark, NoteType.Body, softWrap = false).size.width.toSp()
        }
        val lead = s.length - s.trimStart().length
        return when (val k = l.kind) {
            is MdKind.Heading -> {
                val t = NoteType.heading(k.level)
                add(t.toSpanStyle(), 0, s.length); add(if (marks) SpanStyle(color = dim) else Gone, 0, l.content); inline(l.content)
                Look(spans, para(t.lineHeight), -1)
            }
            is MdKind.Bullet -> {
                add(SpanStyle(letterSpacing = 6.sp), 0, lead)
                if (k.done != null) {
                    // The box is drawn over this: as wide ticked as not, in letters that all are.
                    add(SpanStyle(color = Color.Transparent, fontFamily = FontFamily.Monospace, fontSize = 7.8.sp), lead, l.content)
                    if (k.done == true) add(SpanStyle(color = quiet, textDecoration = TextDecoration.LineThrough), l.content, s.length)
                } else add(SpanStyle(color = quiet, letterSpacing = 3.sp), lead, l.content)
                inline(l.content)
                Look(spans, para(NoteType.Body.lineHeight, hang()), if (k.done == null) lead else -1)
            }
            is MdKind.Numbered -> {
                add(SpanStyle(letterSpacing = 6.sp), 0, lead); add(SpanStyle(color = quiet), lead, l.content); inline(l.content)
                Look(spans, para(NoteType.Body.lineHeight, hang()), -1)
            }
            MdKind.Quote -> {
                // The bar stands where the mark is, which only makes the room for it.
                add(SpanStyle(color = quiet), 0, s.length); add(SpanStyle(color = Color.Transparent, letterSpacing = 3.sp), 0, l.content); inline(l.content)
                Look(spans, para(NoteType.Body.lineHeight, hang()), -1)
            }
            MdKind.Fence -> if (!marks) { add(Gone, 0, s.length); Look(spans, para(10.sp), -1) } else { add(code.copy(color = dim), 0, s.length); Look(spans, para(NoteType.Code.lineHeight, 14.sp).inset(), -1) }
            MdKind.Code -> { add(code, 0, s.length); Look(spans, para(NoteType.Code.lineHeight, 14.sp).inset(), -1) }
            MdKind.Rule -> { add(SpanStyle(color = if (marks) dim else Color.Transparent), 0, s.length); Look(spans, para(NoteType.Body.lineHeight), -1) }
            else -> if (table) { add(code, 0, s.length); inline(0); Look(spans, para(NoteType.Code.lineHeight), -1) } else { inline(0); Look(spans, para(NoteType.Body.lineHeight), -1) }
        }
    }

    private fun ParagraphStyle.inset() = copy(textIndent = TextIndent(14.sp, 14.sp))

    private companion object {
        /** Still in the text, for the caret and the clipboard, but taking no room. */
        val Gone = SpanStyle(color = Color.Transparent, fontSize = 0.01.sp, letterSpacing = 0.sp, background = Color.Transparent, textDecoration = TextDecoration.None)
        /** Letters past which bold, links and the like are left as they're typed: laying them all out again at each key would hold up the typing. */
        const val Long = 40_000
    }

    private val code = NoteType.Code.run { SpanStyle(fontFamily = fontFamily, fontSize = fontSize) }
}
