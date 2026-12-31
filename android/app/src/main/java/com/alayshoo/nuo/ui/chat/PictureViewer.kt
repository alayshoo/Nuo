package com.alayshoo.nuo.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.ChatFile
import com.alayshoo.nuo.ui.components.NuoIconButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Sharper than in the chat, as it is looked at up close: held to what a phone
 * can draw by its size in all, so a long screenshot keeps its width.
 */
private const val MaxSide = 8192
private const val MaxPixels = 4096L * 4096

private sealed interface Picture {
    data object Loading : Picture
    data object Failed : Picture
    class Shown(val image: ImageBitmap) : Picture
}

/**
 * A picture from the chat over the whole screen, on black: pinch or double
 * tap to zoom, drag to move around, tap to hide or show the bar.
 */
@Composable
internal fun PictureViewer(file: ChatFile, bytes: suspend (ChatFile) -> ByteArray?, onClose: () -> Unit) {
    // Outside the window, so its save picker belongs to the activity.
    val actions = rememberFileActions(file, bytes)
    val picture by produceState<Picture>(Picture.Loading, file.id, file.name) {
        val b = bytes(file)
        val image = b?.let { withContext(Dispatchers.Default) { sharp(it)?.asImageBitmap() } }
        value = image?.let { Picture.Shown(it) } ?: Picture.Failed
    }
    // A window of its own, over the dock too. It is kept out of screenshots as the app is.
    Dialog(onDismissRequest = onClose, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val view = LocalView.current
        // The clock and battery in white, on the black.
        SideEffect {
            (view.parent as? DialogWindowProvider)?.window?.let { w ->
                WindowCompat.getInsetsController(w, view).run { isAppearanceLightStatusBars = false; isAppearanceLightNavigationBars = false }
            }
        }
        var bar by remember { mutableStateOf(true) }
        Box(Modifier.fillMaxSize().background(Color.Black).testTag("picture-viewer")) {
            when (val p = picture) {
                Picture.Loading -> CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color.White)
                Picture.Failed -> Text(
                    "Couldn't open ${file.name}.",
                    style = MaterialTheme.typography.bodyLarge, color = Color.White,
                    modifier = Modifier.align(Alignment.Center).padding(32.dp),
                )
                is Picture.Shown -> Zoomable(p.image, file.name, onTap = { bar = !bar })
            }
            // The bar can't be brought back without a picture to tap, but then it was never hidden.
            AnimatedVisibility(
                bar, Modifier.align(Alignment.TopCenter),
                enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()), exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
            ) { Bar(file, actions, onClose) }
        }
    }
}

@Composable
private fun Bar(file: ChatFile, actions: FileActions, onClose: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            // Dark enough behind the words for a white picture.
            .background(Brush.verticalGradient(0f to Color.Black.copy(alpha = 0.8f), 0.6f to Color.Black.copy(alpha = 0.6f), 1f to Color.Transparent))
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 24.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NuoIconButton(R.drawable.ic_close, "Close picture", onClose, tint = Color.White, modifier = Modifier.testTag("picture-close"))
        Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
            Text(file.name, style = MaterialTheme.typography.labelLarge, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(fileLine(file.name, file.mediaType, file.size), style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.8f), maxLines = 1)
        }
        NuoIconButton(R.drawable.ic_download, "Save ${file.name}", actions.save, tint = Color.White, iconSize = 22.dp)
        NuoIconButton(R.drawable.ic_share, "Share ${file.name}", actions.share, tint = Color.White, iconSize = 22.dp)
    }
}

@Composable
private fun Zoomable(image: ImageBitmap, name: String, onTap: () -> Unit) = BoxWithConstraints(Modifier.fillMaxSize()) {
    val view = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
    val zoom = remember(image) { Zoom(view, Size(image.width.toFloat(), image.height.toFloat())) }
    // The window can change size a little under the picture, as system bars come and go: that mustn't undo the zoom.
    zoom.resize(view)
    val scope = rememberCoroutineScope()
    var moving by remember { mutableStateOf<Job?>(null) }
    fun toggle(at: Offset) {
        val fromScale = zoom.scale
        val from = zoom.offset
        val toScale = if (zoom.zoomed) 1f else zoom.close
        val to = zoom.around(at, toScale)
        moving?.cancel()
        // No bounce: past the edges there is nothing to show.
        moving = scope.launch { animate(0f, 1f, animationSpec = spring(stiffness = 500f, visibilityThreshold = 0.001f)) { t, _ -> zoom.between(fromScale, from, toScale, to, t) } }
    }
    Box(
        Modifier
            .fillMaxSize()
            // A finger down takes over from a zoom still on its way.
            .pointerInput(zoom) { awaitEachGesture { awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial); moving?.cancel() } }
            .pointerInput(zoom) { detectTransformGestures { at, pan, by, _ -> zoom.transform(at, pan, by) } }
            .pointerInput(zoom) { detectTapGestures(onDoubleTap = { toggle(it) }, onTap = { onTap() }) }
            .semantics(mergeDescendants = true) { onClick("Show or hide the bar") { onTap(); true } }
            .testTag("picture-zoom"),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            image, contentDescription = name, contentScale = ContentScale.FillBounds,
            modifier = Modifier
                .size(with(LocalDensity.current) { zoom.fitted.toDpSize() })
                .graphicsLayer {
                    scaleX = zoom.scale; scaleY = zoom.scale
                    translationX = zoom.offset.x; translationY = zoom.offset.y
                }
                // A chart with a clear background is drawn for a white page.
                .background(Color.White),
        )
    }
}

/** As sharp as the phone's memory allows. */
internal fun sharp(bytes: ByteArray) = try {
    decode(bytes, MaxSide, MaxPixels)
} catch (_: OutOfMemoryError) {
    try { decode(bytes) } catch (_: OutOfMemoryError) { null }
}
