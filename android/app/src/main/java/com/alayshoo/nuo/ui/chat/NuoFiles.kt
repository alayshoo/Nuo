package com.alayshoo.nuo.ui.chat

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.ChatFile
import com.alayshoo.nuo.ui.components.NuoIconButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/*
 * Files Nuo made: a picture shown as itself, anything else as its name (a
 * table too: Nuo puts the rows worth reading into its answer). Tapped, a
 * file opens in an app that reads it; beside it, save puts a copy where the
 * person picks and share hands it on.
 */

private val CardShape = RoundedCornerShape(24.dp)

/** One file Nuo made, as a card in its answer. */
@Composable
internal fun NuoFile(file: ChatFile, bytes: suspend (ChatFile) -> ByteArray?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // A picture is fetched and decoded off the main thread to show; its bytes
    // aren't kept: opening, saving or sharing fetches them again.
    val image by produceState<ImageBitmap?>(null, file.id, file.name) {
        if (file.isImage) value = bytes(file)?.let { b -> withContext(Dispatchers.Default) { decode(b)?.asImageBitmap() } }
    }

    fun withBytes(act: suspend (ByteArray) -> Unit) {
        scope.launch {
            val b = bytes(file)
            if (b == null) {
                Toast.makeText(context, "Couldn't get ${file.name} from the server.", Toast.LENGTH_SHORT).show()
                return@launch
            }
            // A full disk, say, while the copy is written: say so rather than crash.
            try {
                act(b)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                Toast.makeText(context, "Couldn't hand on ${file.name}.", Toast.LENGTH_SHORT).show()
            }
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(file.mediaType.ifEmpty { "application/octet-stream" })) { uri ->
        if (uri != null) withBytes { b -> saveTo(context, uri, b, file.name) }
    }
    val actions = FileActions(
        open = { withBytes { b -> open(context, file, b) } },
        save = { save.launch(file.name) },
        share = { withBytes { b -> share(context, file, b) } },
    )

    when (val shown = image) {
        null -> FileRow(file, actions)
        else -> PictureCard(file, shown, actions)
    }
}

private class FileActions(val open: () -> Unit, val save: () -> Unit, val share: () -> Unit)

/** A chart or photo: the picture, then its name with save and share. */
@Composable
private fun PictureCard(file: ChatFile, image: ImageBitmap, actions: FileActions) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().clip(CardShape).background(colors.surfaceContainer).testTag("nuo-file")) {
        Image(
            image, contentDescription = "Image from Nuo: ${file.name}",
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(image.width.toFloat() / image.height.coerceAtLeast(1))
                .background(Color.White)
                .clickable(onClickLabel = "Open", role = Role.Image, onClick = actions.open),
        )
        Header(file, actions, subtitle = fileLine(file.name, file.mediaType, file.size), icon = R.drawable.ic_image)
    }
}

/** Any other file, tables included: its icon, name and size, tapped to open. */
@Composable
private fun FileRow(file: ChatFile, actions: FileActions) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .widthIn(max = 360.dp)
            .clip(CardShape)
            .background(colors.surfaceContainer)
            .clickable(onClickLabel = "Open", onClick = actions.open)
            .testTag("nuo-file"),
    ) {
        Header(file, actions, subtitle = fileLine(file.name, file.mediaType, file.size), icon = when {
                file.mediaType.startsWith("image/") -> R.drawable.ic_image
                isTable(file) -> R.drawable.ic_table
                else -> R.drawable.ic_file
            },
        )
    }
}

/** A file's icon, name and kind, with save and share at the end. */
@Composable
private fun Header(file: ChatFile, actions: FileActions, subtitle: String, icon: Int) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(colors.secondaryContainer), contentAlignment = Alignment.Center) {
            Icon(painterResource(icon), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(22.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f, fill = false)) {
            Text(file.name, style = MaterialTheme.typography.labelLarge, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1)
        }
        Spacer(Modifier.width(4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(0.dp)) {
            NuoIconButton(R.drawable.ic_download, "Save ${file.name}", actions.save, tint = colors.onSurfaceVariant, iconSize = 20.dp, modifier = Modifier.testTag("file-save"))
            NuoIconButton(R.drawable.ic_share, "Share ${file.name}", actions.share, tint = colors.onSurfaceVariant, iconSize = 20.dp, modifier = Modifier.testTag("file-share"))
        }
    }
}

/** A table: a CSV, by its type or its name. */
internal fun isTable(file: ChatFile) =
    file.mediaType == "text/csv" || file.mediaType == "text/comma-separated-values" || file.name.endsWith(".csv", ignoreCase = true)

/**
 * A copy of [bytes] in the folder other apps may be handed, under the
 * file's own name. Older copies go as a new one comes in, so a file shared
 * once doesn't stay on the phone.
 */
private suspend fun shared(context: Context, file: ChatFile, bytes: ByteArray): Uri = withContext(Dispatchers.IO) {
    val dir = File(context.cacheDir, "shared").apply { mkdirs() }
    val now = System.currentTimeMillis()
    dir.listFiles()?.filter { now - it.lastModified() > 10 * 60_000 }?.forEach { it.deleteRecursively() }
    // Its own folder per copy, so the name stays the file's and two of the same name don't meet.
    val safe = file.name.replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), "_").take(120)
        .takeUnless { it.isBlank() || it.all { c -> c == '.' } } ?: "file"
    val out = File(File(dir, "${file.id}-$now").apply { mkdirs() }, safe)
    out.writeBytes(bytes)
    androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.files", out)
}

private suspend fun open(context: Context, file: ChatFile, bytes: ByteArray) {
    val uri = shared(context, file, bytes)
    val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, file.mediaType.ifEmpty { "application/octet-stream" })
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(view)
    } catch (_: ActivityNotFoundException) {
        // Nothing on the phone opens this kind of file: hand it on instead.
        share(context, file, bytes)
    }
}

private suspend fun share(context: Context, file: ChatFile, bytes: ByteArray) {
    val uri = shared(context, file, bytes)
    val send = Intent(Intent.ACTION_SEND).setType(file.mediaType.ifEmpty { "application/octet-stream" })
        .putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, file.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

private suspend fun saveTo(context: Context, uri: Uri, bytes: ByteArray, name: String) {
    val ok = withContext(Dispatchers.IO) {
        runCatching { context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } != null }.getOrDefault(false)
    }
    Toast.makeText(context, if (ok) "Saved $name" else "Couldn't save $name", Toast.LENGTH_SHORT).show()
}
