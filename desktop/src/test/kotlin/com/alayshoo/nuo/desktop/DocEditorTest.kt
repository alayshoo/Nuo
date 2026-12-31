package com.alayshoo.nuo.desktop

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.ui.docs.DocEditor
import com.alayshoo.nuo.ui.theme.NuoTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Writing in the editor with the keys and the mouse: the caret goes where it's sent, though the text is drawn as many paragraphs. */
@OptIn(ExperimentalTestApi::class)
class DocEditorTest {
    private var value by mutableStateOf(TextFieldValue())
    private lateinit var layout: TextLayoutResult

    private fun editor(text: String, picture: (() -> ImageBitmap)? = null, test: DesktopComposeUiTest.() -> Unit) = runDesktopComposeUiTest(1000, 1400) {
        value = TextFieldValue(text)
        val shown = picture?.invoke()
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                NuoTheme { Column(Modifier.verticalScroll(rememberScrollState())) { DocEditor(value, { value = it }, { shown }, Modifier.width(600.dp), onLayout = { layout = it }) } }
            }
        }
        waitForIdle()
        test()
    }

    private fun DesktopComposeUiTest.clickAt(x: Float, y: Float) { onNodeWithTag("doc-editor").performMouseInput { click(Offset(x, y)) }; waitForIdle(); mainClock.advanceTimeBy(700) }
    private fun DesktopComposeUiTest.keys(k: List<Key>) { onNodeWithTag("doc-editor").performKeyInput { k.forEach { pressKey(it) } }; waitForIdle() }
    /** The middle of the row that [offset] is on. */
    private fun row(offset: Int) = layout.getLineForOffset(offset).let { (layout.getLineTop(it) + layout.getLineBottom(it)) / 2 }

    private val text = "# Title\nfirst line\n\n- [ ] task\n- item\nlast"

    @Test fun aClickPastTheEndOfALineStaysOnIt() = editor(text) {
        for (line in listOf("# Title", "first line", "- item", "last")) {
            val at = text.indexOf(line)
            clickAt(550f, row(at))
            assertEquals(line, TextRange(at + line.length), value.selection)
        }
        // And on the empty line.
        val empty = text.indexOf("\n\n") + 1
        clickAt(300f, row(empty))
        assertEquals(TextRange(empty), value.selection)
    }

    @Test fun theArrowsAndHomeAndEndKeepToTheLines() = editor(text) {
        clickAt(550f, row(2))
        keys(listOf(Key.DirectionDown))
        assertTrue("${value.selection}", value.selection.start in 8..18)
        keys(listOf(Key.MoveEnd)); assertEquals(TextRange(18), value.selection)
        keys(listOf(Key.MoveHome)); assertEquals(TextRange(8), value.selection)
        keys(listOf(Key.DirectionDown)); assertEquals(TextRange(19), value.selection)
        keys(listOf(Key.DirectionDown)); assertTrue(value.selection.start in 20..30)
        keys(listOf(Key.DirectionRight, Key.MoveEnd, Key.DirectionRight)); assertEquals(TextRange(31), value.selection)
    }

    @Test fun aTasksBoxIsTickedWhereItStands() = editor(text) {
        val at = text.indexOf("[ ]")
        val r = layout.getBoundingBox(at + 1)
        val before = value.selection
        clickAt(r.center.x, r.center.y)
        assertEquals(text.replace("[ ]", "[x]"), value.text)
        assertEquals(before, value.selection)
        clickAt(r.center.x, r.center.y)
        assertEquals(text, value.text)
    }

    @Test fun listsGoOnAsTheyAreTyped() = editor("") {
        clickAt(20f, 10f)
        onNodeWithTag("doc-editor").performTextInput("- one")
        keys(listOf(Key.Enter))
        onNodeWithTag("doc-editor").performTextInput("two")
        keys(listOf(Key.Tab))
        assertEquals("- one\n  - two", value.text)
        onNodeWithTag("doc-editor").performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.Tab) } }
        keys(listOf(Key.Enter, Key.Enter))
        assertEquals("- one\n- two\n", value.text)
        onNodeWithTag("doc-editor").performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.B) } }
        onNodeWithTag("doc-editor").performTextInput("bold")
        assertEquals("- one\n- two\n**bold**", value.text)
    }

    /** How much room the letters from [a] to [z] take on their row. */
    private fun wide(a: Int, z: Int) = layout.getHorizontalPosition(z, true) - layout.getHorizontalPosition(a, true)

    @Test fun onlyTheParagraphWrittenInShowsItsMarks() {
        val t = "## Head\nsome **bold** words\na [link](https://x.y) here\nplain"
        editor(t) {
            val (head, bold, link) = listOf(t.indexOf("## "), t.indexOf("**"), t.indexOf("](https"))
            fun marks() = listOf(wide(head, head + 3), wide(bold, bold + 2), wide(link, link + 14)).map { it > 5f }
            assertEquals("not written in: it reads", listOf(false, false, false), marks())
            clickAt(550f, row(head)); assertEquals(listOf(true, false, false), marks())
            clickAt(550f, row(bold)); assertEquals(listOf(false, true, false), marks())
            keys(listOf(Key.DirectionDown)); assertEquals(listOf(false, false, true), marks())
            keys(listOf(Key.DirectionDown)); assertEquals(listOf(false, false, false), marks())
            assertEquals("the text itself is as it was", t, value.text)
        }
    }

    /** The marks showing move the words along: a click still puts the caret, and nothing else, where it was made. */
    @Test fun aClickAmongMarksOnlyPlacesTheCaret() {
        val t = "one\n**some** *marked* words to click on\nlast"
        editor(t) {
            val at = t.indexOf("words") + 2
            clickAt(layout.getHorizontalPosition(at, true), row(at))
            assertEquals(TextRange(at), value.selection)
        }
    }

    /** Marks taking no room take none of a row's height either: nothing moves up or down as they come and go. */
    @Test fun rowsAreAsHighWithTheirMarksHidden() {
        val t = "**bold** and `code`\n- [x] a [link](https://x.y)\n1. *one*\nplain\n## Head *of* it"
        editor(t) {
            fun rows() = (0 until layout.lineCount).map { layout.getLineBottom(it) - layout.getLineTop(it) }
            val read = rows()
            assertEquals("$read", read[3], read[0], 1.5f); assertEquals("$read", read[3], read[1], 1.5f); assertEquals("$read", read[3], read[2], 1.5f)
            for (n in listOf(0, 1, 2, 4)) { clickAt(550f, (layout.getLineTop(n) + layout.getLineBottom(n)) / 2); rows().zip(read).forEach { (a, b) -> assertEquals("$n: ${rows()} $read", b, a, 1.5f) } }
        }
    }

    @Test fun aTableIsDrawnUntilItsWrittenIn() {
        val t = "above\n| Paper | Price |\n| --- | ---: |\n| Matte | 12 |\n| **Card** | 30 |\nbelow"
        editor(t) {
            fun high(o: Int) = layout.getLineForOffset(o).let { layout.getLineBottom(it) - layout.getLineTop(it) }
            val dashes = t.indexOf("| ---")
            assertTrue("${high(dashes)}", high(dashes) < 9f)
            assertEquals("a row with air around it", 38f, high(t.indexOf("| Matte")), 2f)
            clickAt(100f, row(t.indexOf("| Matte")))
            assertTrue("the caret is in the row", value.selection.start in t.indexOf("| Matte")..t.indexOf("\n| **"))
            assertEquals("all of it is written out", 22f, high(dashes), 2f)
            clickAt(100f, row(0))
            assertTrue(high(dashes) < 9f)
        }
    }

    @Test fun codeHidesItsFencesUntilItsWrittenIn() {
        val t = "above\n```kotlin\nval a = 1\n```\nbelow"
        editor(t) {
            val f = t.indexOf("```")
            assertTrue(wide(f, f + 9) < 2f)
            clickAt(200f, row(t.indexOf("val")))
            assertTrue(wide(f, f + 9) > 30f)
        }
    }

    @Test fun aPictureStandsInTheTextWithRoomOfItsOwn() = editor("above\n![a](a.png)\nbelow", { org.jetbrains.skia.Bitmap().apply { allocN32Pixels(300, 200) }.asComposeImageBitmap() }) {
        val line = layout.getLineForOffset(8)
        assertEquals(200f + 6 + 6, layout.getLineBottom(line) - layout.getLineTop(line), 3f)
        assertEquals("on one row", line, layout.getLineForOffset(16))
        assertEquals(26f, layout.getLineBottom(0) - layout.getLineTop(0), 1f)
        clickAt(550f, row(8))
        assertEquals(TextRange(17), value.selection)
        assertEquals("room for its Markdown", 200f + 6 + 26, layout.getLineBottom(line) - layout.getLineTop(line), 3f)
        keys(listOf(Key.DirectionDown))
        assertTrue("${value.selection}", value.selection.start >= 18)
    }

    /** A doc, of about a hundred thousand letters: a key pressed in it isn't waited for. */
    @Test fun aDocIsStillQuickToTypeIn() = editor(List(1_200) { "Line $it with some **bold** words, a [link](https://x.y) and more to say about it, as people do." }.joinToString("\n")) {
        clickAt(300f, 40f)
        val times = List(12) { val at = System.nanoTime(); onNodeWithTag("doc-editor").performTextInput("x"); waitForIdle(); (System.nanoTime() - at) / 1_000_000 }
        assertTrue("$times", times.sorted()[6] < 400)
    }
}
