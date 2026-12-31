package com.alayshoo.nuo.ui.chat

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.Attachment
import com.alayshoo.nuo.server.ChatFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/** How tall a file's tile is, in the typing box and above a sent message. */
private val TileHeight = 64.dp
private val TileCorner = 16.dp

/** "PDF · 1.2 MB": what kind of file, and how big. */
internal fun fileLine(name: String, mediaType: String, size: Long): String {
    val kind = when {
        mediaType == "application/pdf" -> "PDF"
        mediaType == "text/csv" || name.endsWith(".csv", ignoreCase = true) -> "CSV"
        mediaType.startsWith("image/") -> "Image"
        mediaType.startsWith("text/") -> "Text"
        else -> name.substringAfterLast('.', "").takeIf { it.isNotEmpty() && it.length <= 5 }?.lowercase() ?: "File"
    }
    return "$kind · ${size(size)}"
}

/**
 * One file: a photo as its thumbnail, anything else as an icon with its name
 * and size. With [onRemove], a small cross takes it off the message. A photo
 * tapped is shown whole, by [onView].
 */
@Composable
internal fun FileTile(
    name: String,
    mediaType: String,
    size: Long,
    image: ImageBitmap?,
    background: Color,
    onView: () -> Unit,
    onRemove: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(TileCorner)
    Box(Modifier.testTag("file-tile")) {
        if (image != null) {
            Image(
                image, contentDescription = name, contentScale = ContentScale.Crop,
                modifier = Modifier.size(TileHeight).clip(shape).background(background)
                    .clickable(onClickLabel = "View", role = Role.Image, onClick = onView),
            )
        } else {
            Row(
                Modifier
                    .widthIn(max = 220.dp)
                    .clip(shape)
                    .background(background)
                    .padding(start = 10.dp, end = if (onRemove != null) 30.dp else 14.dp)
                    .height(TileHeight),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(colors.secondaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    val icon = if (mediaType.startsWith("image/")) R.drawable.ic_image else R.drawable.ic_file
                    Icon(painterResource(icon), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(22.dp))
                }
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(name, style = MaterialTheme.typography.labelLarge, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(fileLine(name, mediaType, size), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1)
                }
            }
        }
        if (onRemove != null) {
            // The corner around the cross takes the tap too, or the photo would open instead; not the middle, which is the photo.
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .size(30.dp)
                    .clickable(interactionSource = null, indication = null, role = Role.Button, onClick = onRemove)
                    .padding(4.dp),
                contentAlignment = Alignment.TopEnd,
            ) {
                Icon(
                    painterResource(R.drawable.ic_close), "Remove $name", tint = colors.onSurface,
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(colors.surfaceContainerLowest.copy(alpha = 0.9f))
                        .padding(4.dp),
                )
            }
        }
    }
}

/** A thumbnail of [bytes] when they are a picture; null while it is made, or when they aren't. */
@Composable
private fun thumbnail(key: Any, isImage: Boolean, bytes: suspend () -> ByteArray?): ImageBitmap? {
    if (!isImage) return null
    val image by produceState<ImageBitmap?>(null, key) {
        value = bytes()?.let { b -> withContext(Dispatchers.Default) { decode(b, max = 256)?.asImageBitmap() } }
    }
    return image
}

/** The files waiting in the typing box, in a row that scrolls when there are many. */
@Composable
internal fun WaitingFiles(files: List<Attachment>, onRemove: (Attachment) -> Unit, onView: (Attachment) -> Unit, modifier: Modifier = Modifier) {
    val background = MaterialTheme.colorScheme.surfaceContainerHighest
    LazyRow(
        modifier.testTag("waiting-files"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(horizontal = 12.dp),
    ) {
        itemsIndexed(files, key = { i, f -> "$i-${f.name}-${f.size}" }) { _, f ->
            val image = thumbnail(f, f.isImage) { f.bytes }
            FileTile(f.name, f.mediaType, f.size, image, background, onView = { onView(f) }, onRemove = { onRemove(f) })
        }
    }
}

/** The files sent with a message, above its bubble, aligned with it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SentFiles(files: List<ChatFile>, bytes: suspend (ChatFile) -> ByteArray?, onView: (ChatFile) -> Unit) {
    val background = MaterialTheme.colorScheme.surfaceContainer
    FlowRow(
        Modifier.widthIn(max = 300.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        files.forEach { f ->
            val image = thumbnail(f.id to f.name, f.isImage) { bytes(f) }
            FileTile(f.name, f.mediaType, f.size, image, background, onView = { onView(f) })
        }
    }
}

/** Why a picked file can't go, in words, for the person. */
class AttachmentProblem(message: String) : Exception(message)

/** The most a file may weigh once read; the server takes no more. */
const val MaxAttachmentBytes = 20 * 1024 * 1024

/** Photos are sent no larger than this on their longer side: plenty to read, and quick to send. */
private const val MaxImageSide = 2048

/**
 * Reads a file the person picked into an [Attachment]. Photos are mostly
 * re-encoded as upright JPEGs, at most [MaxImageSide] across (see [image]). Throws [AttachmentProblem] for what can't go.
 */
suspend fun readAttachment(context: Context, uri: Uri): Attachment = withContext(Dispatchers.IO) {
    val resolver = context.contentResolver
    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    }?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
    val mime = resolver.getType(uri) ?: guessMime(name)
    val bytes = resolver.openInputStream(uri)?.use { input ->
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            out.write(buffer, 0, n)
            // Photos are made smaller below, so they may start out larger.
            if (out.size() > MaxAttachmentBytes * if (mime.startsWith("image/")) 3 else 1) {
                throw AttachmentProblem("$name is larger than 20 MB.")
            }
        }
        out.toByteArray()
    } ?: throw AttachmentProblem("Couldn't open $name.")
    val type = when {
        isPdf(bytes) -> "application/pdf"
        else -> mime
    }
    val attachment = if (type.startsWith("image/") && type != "image/svg+xml") image(name, type, bytes) else Attachment(name, type, bytes)
    if (attachment.bytes.size > MaxAttachmentBytes) throw AttachmentProblem("$name is larger than 20 MB.")
    attachment
}

/**
 * A photo as models take it. Camera photos (JPEG, WebP) are always drawn again
 * upright, which also leaves their EXIF (place, device) behind; PNG and GIF go
 * as they are when small, and anything else is re-encoded as JPEG.
 */
private fun image(name: String, type: String, bytes: ByteArray): Attachment {
    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw AttachmentProblem("Couldn't read $name as a picture.")
    val fits = maxOf(bounds.outWidth, bounds.outHeight) <= MaxImageSide && bytes.size <= 4 * 1024 * 1024
    if ((type == "image/png" || type == "image/gif") && fits) return Attachment(name, type, bytes)
    return try {
        val bitmap = decode(bytes, max = MaxImageSide * 2) ?: throw AttachmentProblem("Couldn't read $name as a picture.")
        val scale = minOf(1f, MaxImageSide.toFloat() / maxOf(bitmap.width, bitmap.height))
        val matrix = upright(bytes).apply { postScale(scale, scale) }
        val turned = if (!matrix.isIdentity) {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } else {
            bitmap
        }
        // A JPEG has no transparency: what was clear goes on white, not black.
        val drawn = if (turned.hasAlpha()) {
            Bitmap.createBitmap(turned.width, turned.height, Bitmap.Config.ARGB_8888).also {
                val canvas = android.graphics.Canvas(it)
                canvas.drawColor(android.graphics.Color.WHITE)
                canvas.drawBitmap(turned, 0f, 0f, null)
                if (turned !== bitmap) turned.recycle()
            }
        } else {
            turned
        }
        val out = ByteArrayOutputStream()
        drawn.compress(Bitmap.CompressFormat.JPEG, 88, out)
        if (drawn !== bitmap) drawn.recycle()
        bitmap.recycle()
        val jpeg = name.substringBeforeLast('.', name) + ".jpg"
        Attachment(jpeg, "image/jpeg", out.toByteArray())
    } catch (e: OutOfMemoryError) {
        throw AttachmentProblem("$name is too large a picture to send from this phone.")
    }
}

/** The turn (and flip) a photo's EXIF asks for, so it is seen the right way up. */
private fun upright(bytes: ByteArray): android.graphics.Matrix {
    val m = android.graphics.Matrix()
    val orientation = try {
        android.media.ExifInterface(java.io.ByteArrayInputStream(bytes))
            .getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL)
    } catch (e: Exception) {
        android.media.ExifInterface.ORIENTATION_NORMAL
    }
    when (orientation) {
        android.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.setScale(-1f, 1f)
        android.media.ExifInterface.ORIENTATION_ROTATE_180 -> m.setRotate(180f)
        android.media.ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.setScale(1f, -1f)
        android.media.ExifInterface.ORIENTATION_TRANSPOSE -> { m.setRotate(90f); m.postScale(-1f, 1f) }
        android.media.ExifInterface.ORIENTATION_ROTATE_90 -> m.setRotate(90f)
        android.media.ExifInterface.ORIENTATION_TRANSVERSE -> { m.setRotate(-90f); m.postScale(-1f, 1f) }
        android.media.ExifInterface.ORIENTATION_ROTATE_270 -> m.setRotate(-90f)
    }
    return m
}

private fun isPdf(bytes: ByteArray) =
    bytes.size > 4 && bytes[0] == '%'.code.toByte() && bytes[1] == 'P'.code.toByte() &&
        bytes[2] == 'D'.code.toByte() && bytes[3] == 'F'.code.toByte()

private fun guessMime(name: String) = when (name.substringAfterLast('.', "").lowercase()) {
    "pdf" -> "application/pdf"
    "csv" -> "text/csv"
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "webp" -> "image/webp"
    "heic", "heif" -> "image/heic"
    "json" -> "application/json"
    "md", "txt" -> "text/plain"
    else -> "application/octet-stream"
}
