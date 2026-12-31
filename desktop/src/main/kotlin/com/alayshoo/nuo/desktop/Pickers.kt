package com.alayshoo.nuo.desktop

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.alayshoo.nuo.server.LongNote
import java.awt.Desktop
import java.awt.FileDialog
import java.awt.Frame
import java.awt.Image
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import javax.swing.JFileChooser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode

/** What's pasted or dropped on a note, other than words. */
internal sealed interface Dropped {
    class Files(val files: List<File>) : Dropped
    class Picture(val image: Image) : Dropped
}

/** The computer's own parts a long note needs: its clipboard, its file windows. Tests put others in their place. */
internal open class DeskFiles {
    /** What the clipboard has that isn't words; null leaves the paste to the field. */
    open fun clipboard(): Dropped? = runCatching { dropped(Toolkit.getDefaultToolkit().systemClipboard.getContents(null) ?: return null, words = true) }.getOrNull()

    /** Files to put in a note; none if the user thinks better of it. */
    open fun pick(): List<File> = FileDialog(null as Frame?, "Add to the note", FileDialog.LOAD).run { isMultipleMode = true; isVisible = true; files.toList() }

    open fun folder(title: String): File? = JFileChooser().run {
        dialogTitle = title; fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        if (showDialog(null, "Export here") == JFileChooser.APPROVE_OPTION) selectedFile else null
    }

    open fun saveAs(name: String): File? = FileDialog(null as Frame?, "Save a copy", FileDialog.SAVE).run { file = name; isVisible = true; file?.let { File(directory, it) } }

    /** Shows a folder, or a file in its folder. */
    open fun show(f: File) {
        runCatching {
            if (onWindows && f.isFile) ProcessBuilder("explorer.exe", "/select,\"${f.absolutePath}\"").start()
            else Desktop.getDesktop().open(if (f.isDirectory) f else f.parentFile)
        }
    }
}

/** With [words], text beside a picture wins, as Word and spreadsheets put both there. */
internal fun dropped(t: Transferable, words: Boolean): Dropped? = when {
    t.isDataFlavorSupported(DataFlavor.javaFileListFlavor) -> @Suppress("UNCHECKED_CAST") Dropped.Files((t.getTransferData(DataFlavor.javaFileListFlavor) as List<File>).filter { it.isFile })
    words && t.isDataFlavorSupported(DataFlavor.stringFlavor) -> null
    t.isDataFlavorSupported(DataFlavor.imageFlavor) -> Dropped.Picture(t.getTransferData(DataFlavor.imageFlavor) as Image)
    else -> null
}

/** Each file dropped, by name, as bytes; one too large for a note comes without. */
internal suspend fun Dropped.read(): List<Pair<String, ByteArray?>> = withContext(Dispatchers.IO) {
    when (this@read) {
        is Dropped.Files -> files.map { f -> f.name to if (f.length() in 1..LongNote.MaxFileBytes) runCatching { f.readBytes() }.getOrNull() else null }
        is Dropped.Picture -> listOf("picture.png" to runCatching {
            val b = image as? BufferedImage ?: BufferedImage(image.getWidth(null), image.getHeight(null), BufferedImage.TYPE_INT_ARGB).also { it.createGraphics().run { drawImage(image, 0, 0, null); dispose() } }
            ByteArrayOutputStream().also { ImageIO.write(b, "png", it) }.toByteArray().takeIf { it.isNotEmpty() }
        }.getOrNull())
    }
}

/** A picture to draw, no larger than a screen needs; null if it can't be made out. */
internal suspend fun decode(bytes: ByteArray, most: Int = 2_000): ImageBitmap? = withContext(Dispatchers.Default) {
    runCatching {
        val i = org.jetbrains.skia.Image.makeFromEncoded(bytes)
        // A small file can say it's a picture of any size.
        if (i.width.toLong() * i.height > 120_000_000) return@runCatching null
        val by = minOf(1f, most / maxOf(i.width, i.height).toFloat())
        if (by == 1f) return@runCatching i.toComposeImageBitmap()
        val b = Bitmap().apply { allocN32Pixels((i.width * by).toInt().coerceAtLeast(1), (i.height * by).toInt().coerceAtLeast(1)) }
        Canvas(b).drawImageRect(i, Rect.makeWH(i.width.toFloat(), i.height.toFloat()), Rect.makeWH(b.width.toFloat(), b.height.toFloat()), SamplingMode.MITCHELL, null, true)
        b.setImmutable()
        b.asComposeImageBitmap()
    }.getOrNull()
}
