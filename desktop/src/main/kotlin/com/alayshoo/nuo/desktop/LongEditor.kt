package com.alayshoo.nuo.desktop

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.ui.longnotes.MdEdit
import com.alayshoo.nuo.ui.longnotes.MdKind
import com.alayshoo.nuo.ui.longnotes.MdLine
import com.alayshoo.nuo.ui.longnotes.MdMark
import com.alayshoo.nuo.ui.longnotes.MdStyles
import com.alayshoo.nuo.ui.longnotes.NoteType
import com.alayshoo.nuo.ui.longnotes.isWeb
import com.alayshoo.nuo.ui.longnotes.mdLine
import com.alayshoo.nuo.ui.longnotes.mdSpans
import com.alayshoo.nuo.ui.longnotes.mdStyles
import kotlin.math.roundToInt

/** The tallest a picture is drawn in the text. */
private val PictureHeight = 420.dp
/** Under a picture, where its Markdown shows while the caret is on it. */
private val PictureFoot = 26.dp

/**
 * The Markdown of a long note, looking like what it says while it's written:
 * marks are dimmed, tasks have a box to tick, and a picture stands above the
 * line that names it. What's in the field is always the plain text.
 *
 * Each line is laid out as a paragraph of its own, for its height and its
 * hanging indent; its line break is drawn as a space, which keeps every place
 * in the text the same as in what's drawn.
 */
@Composable
internal fun LongEditor(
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
    val open = LocalUriHandler.current
    val dresser = remember(styles, colors, density, measurer) {
        Dresser(styles, density, measurer, dim = colors.onSurfaceVariant.copy(alpha = 0.6f), quiet = colors.onSurfaceVariant)
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val width = constraints.maxWidth
        val sized = remember(value.text) { dresser.lines(value.text) }
        // Which picture's line the caret is on: only that changes the look as the caret moves.
        val caretLine = sized.indexOfFirst { value.selection.end in it.start..it.end }
        val onPicture = if (caretLine >= 0 && sized[caretLine].kind is MdKind.Image) caretLine else -1
        val shown = sized.mapNotNull { l -> (l.kind as? MdKind.Image)?.let { k -> picture(k.path)?.let { l.start to it } } }.toMap()
        val dressed = remember(value.text, dresser, width, shown, onPicture) { dresser.dress(value.text, sized, shown, onPicture, width) }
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
                val slipped = at != null && l != null && new.text == value.text && new.selection.collapsed && o in 1..new.text.length &&
                    new.text[o - 1] == '\n' && at.y < l.getLineTop(l.getLineForOffset(o))
                if (slipped) onValue(new.copy(selection = TextRange(o - 1))) else onValue(MdEdit.typed(value, new))
            },
            textStyle = NoteType.Body.copy(color = colors.onSurface),
            cursorBrush = SolidColor(colors.primary),
            visualTransformation = remember(dressed) {
                VisualTransformation { t -> if (t.text == dressed.of) dressed.shown else TransformedText(t, OffsetMapping.Identity) }
            },
            onTextLayout = { layout = it; onLayout(it) },
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = minHeight)
                .pointerInput(Unit) {
                    awaitEachGesture {
                        // Before the field has it.
                        while (true) {
                            val e = awaitPointerEvent(PointerEventPass.Initial)
                            val c = e.changes.first()
                            if (!c.pressed || c.previousPressed || !e.buttons.isPrimaryPressed) continue
                            press[0] = c.position
                            val (line, o) = lineAt(c.position) ?: continue
                            val box = line.box
                            if (box != null && layout!!.boxOf(line).inflate(4.dp.toPx()).contains(c.position)) {
                                c.consume()
                                press[0] = null
                                edit(now.copy(text = MdEdit.tick(now.text, line.start)))
                            } else if (e.keyboardModifiers.isCtrlPressed) {
                                val s = now.text.substring(line.start, line.end)
                                mdSpans(s).lastOrNull { o - line.start in it.start until it.end && isWeb(it.target) }?.let { c.consume(); runCatching { open.openUri(it.target) } }
                            }
                        }
                    }
                }
                .onPreviewKeyEvent { e -> press[0] = null; e.type == KeyEventType.KeyDown && (onKey(e) || editKey(e, value)?.let { onEdit(it); true } ?: false) }
                .testTag("long-editor"),
            decorationBox = { field ->
                Box(Modifier.drawBehind {
                    val l = layout ?: return@drawBehind
                    if (l.layoutInput.text.length != dressed.of.length + 1) return@drawBehind
                    codeBoxes(l, sized, colors.surfaceContainer)
                    for (line in sized) when (val k = line.kind) {
                        MdKind.Quote -> l.rows(line).let { r -> drawRoundRect(colors.primary.copy(alpha = 0.5f), Offset(0f, r.top), Size(3.dp.toPx(), r.height), CornerRadius(2.dp.toPx())) }
                        is MdKind.Bullet -> if (k.done != null) tick(l.boxOf(line), k.done!!, colors.primary, colors.onPrimary, colors.onSurfaceVariant)
                        is MdKind.Image -> shown[line.start]?.let { picture(it, l.rows(line), if (onPicture >= 0 && sized[onPicture] == line) colors.primary else null) }
                        else -> {}
                    }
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
    return Rect(Offset(getHorizontalPosition(at, true), (getLineTop(row) + getLineBottom(row)) / 2 - side / 2), Size(side, side))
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

/** The text as the field draws it. [of]: the text it was made from. */
internal class Dressed(val of: String, val shown: TransformedText)

/** Gives Markdown its looks where it stands. What a line looks like is remembered, so a key pressed in a long note only works out its own line. */
internal class Dresser(private val styles: MdStyles, private val density: Density, private val measurer: TextMeasurer, private val dim: Color, private val quiet: Color) {
    private class Look(val spans: List<AnnotatedString.Range<SpanStyle>>, val para: ParagraphStyle, val dot: Int)

    private val looks = HashMap<Triple<String, Boolean, Boolean>, Look>()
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

    /** [pictures] by the start of the line each is on; [on]: the line whose picture the caret is at. */
    fun dress(text: String, lines: List<MdLine>, pictures: Map<Int, ImageBitmap>, on: Int, width: Int): Dressed {
        if (looks.size > 20_000) looks.clear()
        val plainly = text.length > Long
        val chars = CharArray(text.length + 1)
        text.toCharArray(chars)
        chars[text.length] = ' '
        val spans = ArrayList<AnnotatedString.Range<SpanStyle>>()
        val paras = ArrayList<AnnotatedString.Range<ParagraphStyle>>(lines.size)
        lines.forEachIndexed { i, l ->
            val s = text.substring(l.start, l.end)
            val b = pictures[l.start]
            val look = if (b != null) pictureLook(s, b, i == on, width) else looks.getOrPut(Triple(s, l.kind == MdKind.Code, plainly)) { look(s, l.copy(start = 0, end = s.length, content = l.content - l.start), plainly) }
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
        return Dressed(text, TransformedText(AnnotatedString(chars.concatToString(), spans, paras), map))
    }

    private fun para(height: TextUnit, hang: TextUnit = 0.sp, align: LineHeightStyle.Alignment = LineHeightStyle.Alignment.Center) =
        ParagraphStyle(lineHeight = height, lineHeightStyle = LineHeightStyle(align, LineHeightStyle.Trim.None), textIndent = if (hang.value > 0f) TextIndent(0.sp, hang) else null)

    /** Room for the picture, over its Markdown: small enough to stay on one row, and only seen with the caret there. */
    private fun pictureLook(s: String, b: ImageBitmap, on: Boolean, width: Int): Look = with(density) {
        val high = pictureSize(b, width, this).height + (6.dp + PictureFoot).toPx()
        val size = minOf(12f, width.toSp().value / (s.length * 0.66f)).coerceAtLeast(0.5f)
        Look(
            listOf(AnnotatedString.Range(SpanStyle(color = if (on) quiet else Color.Transparent, fontSize = size.sp, fontFamily = FontFamily.Monospace), 0, s.length)),
            para(high.toSp(), align = LineHeightStyle.Alignment.Bottom), -1,
        )
    }

    private fun look(s: String, l: MdLine, plainly: Boolean): Look {
        val spans = ArrayList<AnnotatedString.Range<SpanStyle>>()
        fun add(st: SpanStyle, a: Int, z: Int) { if (z > a) spans += AnnotatedString.Range(st, a, z) }
        fun inline(from: Int) {
            if (plainly) return
            for (m in mdSpans(s, from)) {
                add(styles.of(m.mark), m.start, m.end)
                // Its marks stay to be read and changed, out of the way of the words.
                val bare = SpanStyle(color = dim, textDecoration = TextDecoration.None)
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
                add(t.toSpanStyle(), 0, s.length); add(SpanStyle(color = dim), 0, l.content); inline(l.content)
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
            MdKind.Fence -> { add(code.copy(color = dim), 0, s.length); Look(spans, para(NoteType.Code.lineHeight, 14.sp).inset(), -1) }
            MdKind.Code -> { add(code, 0, s.length); Look(spans, para(NoteType.Code.lineHeight, 14.sp).inset(), -1) }
            MdKind.Table -> { add(code, 0, s.length); inline(0); Look(spans, para(NoteType.Code.lineHeight), -1) }
            MdKind.Rule -> { add(SpanStyle(color = dim), 0, s.length); Look(spans, para(NoteType.Body.lineHeight), -1) }
            else -> { inline(0); Look(spans, para(NoteType.Body.lineHeight), -1) }
        }
    }

    private fun ParagraphStyle.inset() = copy(textIndent = TextIndent(14.sp, 14.sp))

    private companion object {
        /** Letters past which bold, links and the like are left as they're typed: laying them all out again at each key would hold up the typing. */
        const val Long = 40_000
    }

    private val code = NoteType.Code.run { SpanStyle(fontFamily = fontFamily, fontSize = fontSize) }
}
