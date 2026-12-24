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
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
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
 * Files Nuo made: a picture shown as itself, a table as its first rows, and
 * anything else as its name. Tapped, a file opens in an app that reads it;
 * beside it, save puts a copy where the person picks and share hands it on.
 */

private val CardShape = RoundedCornerShape(24.dp)

/** How many rows and columns of a table show before "and N more". */
private const val PreviewRows = 5
private const val PreviewColumns = 4

/** One file Nuo made, as a card in its answer. */
@Composable
internal fun NuoFile(file: ChatFile, bytes: suspend (ChatFile) -> ByteArray?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val table = isTable(file)
    // A picture and a table need their bytes to show; anything else only when it's opened.
    val loaded by produceState<ByteArray?>(null, file.id, file.name) {
        if (file.isImage || table) value = bytes(file)
    }
    val image = remember(loaded) { if (file.isImage) loaded?.let { b -> decode(b)?.asImageBitmap() } else null }
    val rows = remember(loaded) { if (table) loaded?.let { csvRows(it) } else null }

    fun withBytes(act: (ByteArray) -> Unit) {
        scope.launch {
            val b = loaded ?: bytes(file)
            if (b == null) Toast.makeText(context, "Couldn't get ${file.name} from the server.", Toast.LENGTH_SHORT).show() else act(b)
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(file.mediaType.ifEmpty { "application/octet-stream" })) { uri ->
        if (uri != null) withBytes { b -> scope.launch { saveTo(context, uri, b, file.name) } }
    }
    val actions = FileActions(
        open = { withBytes { b -> scope.launch { open(context, file, b) } } },
        save = { save.launch(file.name) },
        share = { withBytes { b -> scope.launch { share(context, file, b) } } },
    )

    when {
        image != null -> PictureCard(file, image, actions)
        rows != null && rows.isNotEmpty() -> TableCard(file, rows, actions)
        else -> FileRow(file, actions)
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

/** A table: its name, then its first rows and columns, numbers to the right. */
@Composable
private fun TableCard(file: ChatFile, rows: List<List<String>>, actions: FileActions) {
    val colors = MaterialTheme.colorScheme
    val header = rows.first()
    val body = rows.drop(1)
    val columns = header.size.coerceAtMost(PreviewColumns)
    val more = listOfNotNull(
        (body.size - PreviewRows).takeIf { it > 0 }?.let { "$it more ${if (it == 1) "row" else "rows"}" },
        (header.size - PreviewColumns).takeIf { it > 0 }?.let { "$it more ${if (it == 1) "column" else "columns"}" },
    )
    val count = "${body.size} ${if (body.size == 1) "row" else "rows"}"
    Column(
        Modifier
            .fillMaxWidth()
            .clip(CardShape)
            .background(colors.surfaceContainer)
            .clickable(onClickLabel = "Open", onClick = actions.open)
            .testTag("nuo-file"),
    ) {
        Header(file, actions, subtitle = "CSV · $count · ${size(file.size)}", icon = R.drawable.ic_table)
        // Numbers line up on the right, as in the chat's tables.
        val numeric = (0 until columns).map { c -> body.take(PreviewRows).all { r -> r.getOrNull(c)?.let(::looksNumeric) ?: true } }
        Column(
            Modifier
                .padding(horizontal = 12.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(colors.surfaceContainerLowest)
                .horizontalScroll(rememberScrollState())
                .padding(vertical = 4.dp),
        ) {
            @Composable
            fun line(cells: List<String>, head: Boolean) {
                Row(Modifier.padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    (0 until columns).forEach { c ->
                        Text(
                            cells.getOrElse(c) { "" },
                            style = if (head) MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold) else MaterialTheme.typography.bodySmall,
                            color = if (head) colors.onSurface else colors.onSecondaryContainer,
                            textAlign = if (numeric[c] && c > 0) TextAlign.End else TextAlign.Start,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.width(if (c == 0) 96.dp else 78.dp).padding(horizontal = 6.dp, vertical = 7.dp),
                        )
                    }
                }
            }
            line(header, head = true)
            body.take(PreviewRows).forEach { r ->
                HorizontalDivider(Modifier.padding(horizontal = 12.dp), thickness = 1.dp, color = colors.outlineVariant.copy(alpha = 0.5f))
                line(r, head = false)
            }
        }
        Text(
            if (more.isEmpty()) "Tap to open it in another app" else "And ${more.joinToString(" and ")}. Tap to open it all",
            style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
            modifier = Modifier.padding(start = 18.dp, end = 18.dp, top = 10.dp, bottom = 14.dp),
        )
    }
}

/** Any other file: its icon, name and size, tapped to open. */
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
        Header(file, actions, subtitle = fileLine(file.name, file.mediaType, file.size), icon = if (file.mediaType.startsWith("image/")) R.drawable.ic_image else R.drawable.ic_file)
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

/** A table the card can show: a CSV, by its type or its name. */
internal fun isTable(file: ChatFile) =
    file.mediaType == "text/csv" || file.mediaType == "text/comma-separated-values" || file.name.endsWith(".csv", ignoreCase = true)

/** Whether a cell reads as a number or an amount: "412.60", "−€38", "18%", "1,204". */
internal fun looksNumeric(cell: String): Boolean {
    val t = cell.trim()
    if (t.isEmpty()) return true
    return Regex("""^[+\-−]?[€$£¥]?\s?[+\-−]?\d[\d,.\s]*(%|k|M)?$""").matches(t)
}

/**
 * A CSV's rows, the first being its header: commas between cells, quotes
 * around cells that hold commas, quotes or line breaks. Only the start of a
 * large file is read; a preview needs no more.
 */
internal fun csvRows(bytes: ByteArray, maxRows: Int = 200): List<List<String>> {
    val text = String(bytes, 0, bytes.size.coerceAtMost(256 * 1024), Charsets.UTF_8).removePrefix("\uFEFF")
    val rows = mutableListOf<List<String>>()
    var row = mutableListOf<String>()
    val cell = StringBuilder()
    var quoted = false
    var i = 0
    fun endCell() { row += cell.toString(); cell.clear() }
    fun endRow() {
        endCell()
        if (row.any { it.isNotEmpty() }) rows += row
        row = mutableListOf()
    }
    while (i < text.length && rows.size < maxRows) {
        val c = text[i]
        when {
            quoted && c == '"' && text.getOrNull(i + 1) == '"' -> { cell.append('"'); i++ }
            c == '"' && (quoted || cell.isEmpty()) -> quoted = !quoted
            !quoted && c == ',' -> endCell()
            !quoted && (c == '\n' || c == '\r') -> {
                if (c == '\r' && text.getOrNull(i + 1) == '\n') i++
                endRow()
            }
            else -> cell.append(c)
        }
        i++
    }
    if (rows.size < maxRows && (cell.isNotEmpty() || row.isNotEmpty())) endRow()
    return rows
}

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
    val safe = file.name.replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), "_").take(120).ifBlank { "file" }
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
