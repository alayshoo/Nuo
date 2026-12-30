package com.alayshoo.nuo.desktop

import com.alayshoo.nuo.ui.notes.Note
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenNoteTest {
    private val at = LocalDateTime.of(2026, 9, 16, 10, 20)
    private val saves = mutableListOf<Triple<Note, Note?, (Boolean) -> Unit>>()
    private fun open(n: Note, new: Boolean = false) = OpenNote(n.id, n, { note, base, kept -> saves += Triple(note, base, kept) }, { at }).also { it.isNew = new }
    private fun note(body: String) = Note(1, "Trip", body, edited = at)

    @Test
    fun whatSyncedInUnderThePageIsNotWhatItReplaces() {
        val o = open(note("A"))
        o.page = note("A!")
        o.keep(note("A, and more"))
        assertEquals("A!", saves.single().first.body)
        assertEquals("A", saves.single().second!!.body)
    }

    @Test
    fun aNewNoteThatCouldntBeKeptIsStillThereToKeep() {
        val o = open(note(""), new = true)
        var closed = false
        o.page = note("Too long")
        o.keep(null) { closed = true }
        assertFalse(closed)
        saves.single().third(false)
        assertFalse(closed)
        assertTrue(o.isNew)
        o.page = note("Short")
        o.keep(null) { closed = true }
        saves.last().third(true)
        assertEquals("Short", saves.last().first.body)
        assertTrue(closed)
        assertFalse(o.isNew)
    }

    @Test
    fun anEditThatCouldntBeKeptIsTriedAgain() {
        val o = open(note("A"))
        o.page = note("B")
        o.keep(note("A"))
        saves.single().third(false)
        o.keep(note("A"))
        assertEquals("B", saves.last().first.body)
        assertEquals("A", saves.last().second!!.body)
    }

    @Test
    fun closingWaitsForASaveUnderWay() {
        val o = open(note("A"))
        o.page = note("B")
        o.keep(note("A"))
        var closed = false
        o.keep(note("B")) { closed = true }
        assertFalse(closed)
        saves.single().third(true)
        assertTrue(closed)
    }

    @Test
    fun takesWhatsNewerOnlyWithNothingOfItsOwn() {
        val o = open(note("A"))
        assertNull(o.newer(note("A typed"), note("From the phone")))
        assertNull(o.newer(note("A"), note("A")))
        assertEquals("From the phone", o.newer(note("A"), note("From the phone"))!!.body)
        // Then what's typed counts from that.
        o.page = note("From the phone!")
        o.keep(note("From the phone"))
        assertEquals("From the phone", saves.single().second!!.body)
    }
}
