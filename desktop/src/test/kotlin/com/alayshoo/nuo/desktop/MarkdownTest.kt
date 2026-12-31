package com.alayshoo.nuo.desktop

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.alayshoo.nuo.ui.docs.MdEdit
import com.alayshoo.nuo.ui.docs.MdKind
import com.alayshoo.nuo.ui.docs.linkPath
import com.alayshoo.nuo.ui.docs.mdLines
import com.alayshoo.nuo.ui.docs.mdSpans
import com.alayshoo.nuo.ui.docs.filesIn
import com.alayshoo.nuo.ui.docs.plain
import com.alayshoo.nuo.ui.docs.preview
import org.junit.Assert.assertEquals
import org.junit.Test

/** Texts here have the selection in them: `|` where the caret is, or at both its ends. */
class MarkdownTest {
    private fun at(s: String): TextFieldValue {
        val a = s.indexOf('|'); val z = s.lastIndexOf('|')
        return if (a == z) TextFieldValue(s.removeRange(a, a + 1), TextRange(a)) else TextFieldValue(s.replace("|", ""), TextRange(a, z - 1))
    }
    private fun said(v: TextFieldValue) = StringBuilder(v.text).apply { insert(v.selection.max, '|'); if (!v.selection.collapsed) insert(v.selection.min, '|') }.toString()
    private fun enter(s: String) = at(s).let { v ->
        said(MdEdit.typed(v, TextFieldValue(v.text.replaceRange(v.selection.min, v.selection.max, "\n"), TextRange(v.selection.min + 1))))
    }

    @Test fun linesAreWhatTheyLookLike() {
        val text = "# A\n## B\nwords\n- b\n  - [x] c\n12. d\n> q\n```kt\n- code\n```\n---\n![a b](x%20y.png)\n\n| a | b |\n#tag"
        assertEquals(
            listOf(
                MdKind.Heading(1), MdKind.Heading(2), MdKind.Text, MdKind.Bullet(null), MdKind.Bullet(true), MdKind.Numbered("12"), MdKind.Quote, MdKind.Fence, MdKind.Code,
                MdKind.Fence, MdKind.Rule, MdKind.Image("a b", "x y.png"), MdKind.Blank, MdKind.Table, MdKind.Text,
            ),
            mdLines(text).map { it.kind },
        )
        val task = mdLines(text)[4]
        assertEquals("[x]", text.substring(task.box!!)); assertEquals("c", text.substring(task.content, task.end)); assertEquals(2, task.indent)
    }

    @Test fun marksAreTakenOffTheWords() {
        assertEquals("bold and italic, code * x, a page", plain("**bold and *italic***, `code * x`, [a page](https://x.y/(z))"))
        assertEquals("snake_case_name 3 * 4 * 5", plain("snake_case_name 3 * 4 * 5"))
        assertEquals("gone new *not*", plain("~~gone~~ ==new== \\*not\\*"))
        assertEquals("https://x.y/a_b", mdSpans("see https://x.y/a_b.").single().target)
        assertEquals("two words.png", linkPath("<two words.png>")); assertEquals("á.png", linkPath("./%C3%A1.png \"title\"")); assertEquals("100%.png", linkPath("100%.png"))
        assertEquals(setOf("a.png", "b/c.png", "d e.pdf"), filesIn("![](a.png) and ![x](b/c.png)\n![](https://w.w/d.png) [d](d%20e.pdf)\n```\n![](e.png)\n```"))
        assertEquals("One two", preview("# Title\n\n**One**\n- two\n![](x.png)", "Title"))
    }

    @Test fun enterGoesOnWithAList() {
        assertEquals("- a\n- |", enter("- a|"))
        assertEquals("  * a\n  * |b", enter("  * a|b"))
        assertEquals("- [x] a\n- [ ] |", enter("- [x] a|"))
        assertEquals("9. a\n10. |", enter("9. a|"))
        assertEquals("> a\n> |", enter("> a|"))
        assertEquals("- a\n|", enter("- a\n- |"))
        assertEquals("words\n|", enter("words|"))
        assertEquals("```\n- a\n|", enter("```\n- a|"))
        assertEquals("\n|- a", enter("|- a"))
        // Pasting a line break among other things isn't pressing Enter.
        val v = at("- a|")
        assertEquals("- a\nb|", said(MdEdit.typed(v, TextFieldValue("- a\nb", TextRange(5)))))
    }

    @Test fun shortcutsMarkAndUnmark() {
        assertEquals("a **|b|** c", said(MdEdit.wrap(at("a |b| c"), "**")))
        assertEquals("a |b| c", said(MdEdit.wrap(at("a **|b|** c"), "**")))
        assertEquals("a ***|b|*** c", said(MdEdit.wrap(at("a **|b|** c"), "*")))
        assertEquals("a **|b|** c", said(MdEdit.wrap(at("a ***|b|*** c"), "*")))
        assertEquals("**|b|** c", said(MdEdit.wrap(at("|b |c"), "**")))
        assertEquals("a **|**", said(MdEdit.wrap(at("a |"), "**")))
        assertEquals("[b](|)", said(MdEdit.link(at("|b|")))); assertEquals("[|](https://x.y)", said(MdEdit.link(at("|https://x.y|"))))
        assertEquals("  - a|", said(MdEdit.indent(at("- a|")))); assertEquals("- a|", said(MdEdit.outdent(at("  - a|"))))
        assertEquals("  - |a\n  - b|", said(MdEdit.indent(at("- |a\n- b|"))))
        assertEquals("a  |b", said(MdEdit.indent(at("a|b"))))
        // From one blank line to another, what's between them is moved in, not written over.
        assertEquals("|\n  - a\n  b\n|", said(MdEdit.indent(at("|\n- a\nb\n|"))))
        assertEquals("## a|", said(MdEdit.heading(at("# a|"), 2))); assertEquals("a|", said(MdEdit.heading(at("## a|"), 2)))
        assertEquals("1. |a\n2. b|", said(MdEdit.list(at("- |a\n- b|"), "1. "))); assertEquals("a|", said(MdEdit.list(at("- [ ] a|"), "- [ ] ")))
        assertEquals("x\n- [x] a", MdEdit.tick("x\n- [ ] a", 2)); assertEquals("- [ ] a", MdEdit.tick("- [x] a", 0)); assertEquals("words", MdEdit.tick("words", 0))
        assertEquals("a\n![](x.png)\n|b", said(MdEdit.block(at("a|b"), "![](x.png)"))); assertEquals("![](x.png)\n|b", said(MdEdit.block(at("|\nb"), "![](x.png)")))
    }

    /** A picture written into the text itself, as some apps export them. */
    @Test fun aVeryLongLinkIsRead() {
        val data = "data:image/png;base64," + "iVBORw0KGgo/".repeat(25_000)
        for (t in listOf("![]($data)", "words [x]($data) ![](b.png)", "![](" + "(a)".repeat(50_000) + ")", "- ".repeat(50_000), "[x]($data")) { mdLines(t); mdSpans(t); filesIn(t) }
        assertEquals(setOf(data, "b.png"), filesIn("words [x]($data) ![](b.png)"))
        assertEquals(setOf("a (1).png"), filesIn("![](a (1).png)"))
    }
}
