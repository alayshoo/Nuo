package com.alayshoo.nuo.desktop

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** Run on Windows too, where files behave unlike everywhere else. */
class DiskFileTest {
    private val dir = Files.createTempDirectory("nuo").toFile()

    @Test
    fun isWrittenOverAndOverAndCleared() {
        val f = DiskFile(File(dir, "notes.sealed"))
        assertNull(f.read())
        repeat(3) { n ->
            f.write(byteArrayOf(n.toByte()))
            assertArrayEquals(byteArrayOf(n.toByte()), DiskFile(File(dir, "notes.sealed")).read())
        }
        assertEquals(listOf("notes.sealed"), dir.list()!!.toList())
        f.clear()
        f.clear()
        assertNull(f.read())
    }

    @Test
    fun oneThatCantBeReadIsNotTakenForNone() {
        // A folder in its place stands for a file something else holds.
        File(dir, "notes.sealed").mkdirs()
        assertThrows(IOException::class.java) { DiskFile(File(dir, "notes.sealed")).read() }
    }
}
