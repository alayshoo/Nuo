package com.alayshoo.nuo.desktop

import com.alayshoo.nuo.server.SealedFile
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * A file on this computer, written whole or not at all. Windows needs more
 * care than the phone does: a plain rename there won't replace a file, and an
 * antivirus or the search index can hold one for a moment, so what fails is
 * tried again for about a second. One that still can't be read is an error,
 * never taken for a file that isn't there: the next change would replace it.
 */
class DiskFile(private val file: File) : SealedFile {
    private val tmp = File(file.parentFile, "${file.name}.tmp")

    override fun read(): ByteArray? = patiently("read") {
        try { Files.readAllBytes(file.toPath()) } catch (e: NoSuchFileException) { null }
    }

    override fun write(blob: ByteArray) = patiently("replace") {
        // On the disk before it takes the old one's place, so a computer that dies meanwhile has one or the other.
        FileOutputStream(tmp).use { it.write(blob); it.fd.sync() }
        Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        Unit
    }

    override fun clear() {
        listOf(tmp, file).forEach { f -> patiently("delete") { Files.deleteIfExists(f.toPath()) } }
    }

    private fun <T> patiently(what: String, act: () -> T): T {
        for (wait in Waits) {
            try { return act() } catch (e: IOException) { Thread.sleep(wait) }
        }
        return try { act() } catch (e: IOException) {
            throw IOException("This computer couldn't $what a file Nuo keeps (${file.name}). Try again in a moment.", e)
        }
    }

    private companion object {
        val Waits = listOf(20L, 50L, 100L, 200L, 400L)
    }
}
