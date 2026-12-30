package com.alayshoo.nuo.desktop

import com.alayshoo.nuo.ui.notes.Note
import com.alayshoo.nuo.ui.notes.NoteShelf
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenNoteTest {
    private val at = LocalDateTime.of(2026, 9, 16, 10, 20)
    /** The store: shows a save at once, and takes it back if it wasn't kept. */
    private var stored: Note? = null
    private val saves = mutableListOf<Pair<Note, Note?>>()
    private val answers = mutableListOf<(Boolean) -> Unit>()
    private fun note(body: String, title: String = "Trip") = Note(1, title, body, edited = at)
    private fun open(n: Note, new: Boolean = false): OpenNote {
        if (!new) stored = n
        return OpenNote(1, n, new, { stored }, { note, base, kept ->
            val before = stored
            stored = note
            saves += note to base
            answers += { ok -> if (!ok) stored = before; kept(ok) }
        }, { at })
    }
    private fun answer(kept: Boolean) = answers.removeAt(0)(kept)

    @Test
    fun whatSyncedInUnderThePageIsNotWhatItReplaces() {
        val o = open(note("A"))
        stored = note("A, and more")
        o.show(note("A!"))
        o.keep()
        assertEquals("A!", saves.single().first.body)
        assertEquals("A", saves.single().second!!.body)
    }

    @Test
    fun aNewNoteThatCouldntBeKeptIsStillThereToKeep() {
        val o = open(note(""), new = true)
        var closed = false
        o.show(note("Too long"))
        o.keep { closed = true }
        // More is typed, and kept again, before the answer.
        o.show(note("Too long still"))
        o.keep()
        assertEquals(1, saves.size)
        answer(false)
        assertFalse(closed)
        assertTrue(o.isNew)
        assertNull(stored)
        o.show(note("Short"))
        o.keep { closed = true }
        answer(true)
        assertEquals("Short", stored!!.body)
        assertTrue(closed)
        assertFalse(o.isNew)
    }

    @Test
    fun whatFailedGoesWithTheNextSave() {
        val o = open(note("words", title = "X"))
        o.show(note("words", title = "Y"))
        o.keep()
        o.show(note("more words", title = "Y"))
        o.keep()
        answer(false)
        o.keep()
        answer(true)
        assertEquals("Y" to "more words", stored!!.title to stored!!.body)
        assertEquals("X" to "words", saves.last().second!!.let { it.title to it.body })
    }

    @Test
    fun closingWaitsForASaveUnderWayAndTakesWhatWasTypedMeanwhile() {
        val o = open(note("A"))
        o.show(note("B"))
        o.keep()
        var closed = false
        o.show(note("C"))
        o.keep { closed = true }
        answer(true)
        assertFalse(closed)
        // It says it replaces what the first save made of it.
        assertEquals("C" to "B", saves.last().let { it.first.body to it.second!!.body })
        answer(true)
        assertTrue(closed)
    }

    @Test
    fun archivedOnTheWayOutItStaysSoThoughTheEditorStillShowsItWhereItWas() {
        val o = open(note("A"))
        o.leave(note("A").copy(shelf = NoteShelf.Archive)) {}
        o.show(note("A"))
        o.keep()
        answer(true)
        assertEquals(NoteShelf.Archive, stored!!.shelf)
        assertEquals(1, saves.size)
    }

    @Test
    fun takesWhatsNewerOnlyWithNothingOfItsOwn() {
        val o = open(note("A"))
        assertNull(o.newer(note("A")))
        stored = note("From the phone")
        assertNull(o.newer(note("A typed")))
        assertEquals("From the phone", o.newer(note("A"))!!.body)
        // Then what's typed counts from that.
        o.show(note("From the phone!"))
        o.keep()
        assertEquals("From the phone", saves.single().second!!.body)
    }

    @Test
    fun allThatWaitsForItIsKeptHappensInOrder() {
        val o = open(note("A"))
        val done = mutableListOf<String>()
        o.show(note("B"))
        o.keep { done += "open the next" }
        o.keep { done += "close" }
        answer(true)
        assertEquals(listOf("open the next", "close"), done)
    }
}
