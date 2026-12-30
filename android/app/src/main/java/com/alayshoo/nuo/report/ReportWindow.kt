package com.alayshoo.nuo.report

import android.content.Intent
import android.net.Uri
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.alayshoo.nuo.ui.chat.ActionPill
import com.alayshoo.nuo.ui.chat.FieldLabel
import com.alayshoo.nuo.ui.chat.MemoryField

/** Listens for a shake while that's on, and shows the report window over whatever is open. [screen] names what that is. */
@Composable
fun ReportHost(reports: IssueReports, screen: () -> String) {
    val view = LocalView.current
    if (reports.shakeOpens) OnShake {
        if (!reports.open) {
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            reports.start(screen())
        }
    }
    if (reports.open) {
        // A window of its own, above the app's other dialogs. It is kept out of screenshots as the app is.
        Dialog(onDismissRequest = reports::close, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            Box(
                Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { reports.close() } }.safeDrawingPadding().padding(16.dp),
                contentAlignment = Alignment.Center,
            ) {
                // Taps on the window itself don't close it.
                ReportWindow(reports, Modifier.pointerInput(Unit) { detectTapGestures { } })
            }
        }
    }
}

@Composable
internal fun ReportWindow(reports: IssueReports, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    var failed by remember { mutableStateOf(false) }
    Column(
        modifier
            .testTag("report-window")
            .widthIn(max = 480.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(28.dp))
            .background(colors.surface)
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
    ) {
        Text("Report an issue", style = MaterialTheme.typography.titleLarge, color = colors.onSurface, modifier = Modifier.semantics { heading() })
        Spacer(Modifier.height(6.dp))
        Text(
            "GitHub opens with this filled in, and you submit it there. Issues are public, so leave out anything private.",
            style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer,
        )
        if (reports.handedOver) {
            Spacer(Modifier.height(12.dp))
            Text("This one was opened on GitHub already.", style = MaterialTheme.typography.bodyMedium, color = colors.onSurface)
            Spacer(Modifier.height(10.dp))
            ActionPill("Start a new one", primary = false, enabled = true, onClick = reports::clear)
        }
        FieldLabel("Title")
        MemoryField(reports.title, { reports.title = it }, "What's wrong", singleLine = true, tag = "report-title")
        FieldLabel("What happened")
        MemoryField(reports.text, { reports.text = it }, "What you did, and what you expected", singleLine = false, tag = "report-text")
        FieldLabel("Also included")
        Text(reports.details, style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer, modifier = Modifier.padding(horizontal = 4.dp))
        val problem = when {
            reports.tooLong -> "That's too long to hand to GitHub. Shorten it, and add the rest there."
            failed -> "No app on this phone could open GitHub."
            else -> null
        }
        if (problem != null) {
            Spacer(Modifier.height(12.dp))
            Text(problem, style = MaterialTheme.typography.bodyMedium, color = colors.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        Spacer(Modifier.height(18.dp))
        ActionPill("Continue on GitHub", primary = true, enabled = reports.title.isNotBlank() && !reports.tooLong) {
            val view = Intent(Intent.ACTION_VIEW, Uri.parse(reports.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            failed = runCatching { context.startActivity(view) }.isFailure
            if (!failed) reports.handOver()
        }
        ActionPill("Close", primary = false, enabled = true, quiet = true, onClick = reports::close)
    }
}
