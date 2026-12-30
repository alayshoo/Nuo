package com.alayshoo.nuo.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.finance.Card
import com.alayshoo.nuo.ui.finance.IconBadge
import com.alayshoo.nuo.ui.finance.Line
import com.alayshoo.nuo.update.Updates
import com.alayshoo.nuo.update.Updates.Stage

/** The installed version, what a newer one is waiting for, and whether Nuo updates by itself. */
@Composable
internal fun UpdateCard(updates: Updates) {
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(updates.allowed()) }
    // Allowed in Android's settings meanwhile: checked again on the way back.
    LifecycleResumeEffect(Unit) {
        allowed = updates.allowed()
        onPauseOrDispose {}
    }
    Card {
        val (title, body) = words(updates.stage, updates.current)
        Line(
            title, if (updates.possible) body else "Built by hand, so it doesn't update itself",
            leading = { IconBadge(R.drawable.ic_download) },
            onClick = if (updates.possible) ({ updates.next() }) else null, subtitleLines = 3,
        )
        if (updates.possible) {
            SwitchRow(R.drawable.ic_refresh, "Update by itself", "Downloads on Wi-Fi, and installs while you're not using Nuo", updates.auto) { updates.auto = it }
            if (updates.auto && !allowed) Line(
                "Let Nuo install its updates", "Android wants you to allow this once. Until then it asks each time.",
                leading = { IconBadge(R.drawable.ic_warning) }, subtitleLines = 3,
                onClick = { runCatching { context.startActivity(updates.allowIntent()) } },
            )
        }
    }
}

private fun words(stage: Stage, current: String): Pair<String, String> = when (stage) {
    Stage.Idle -> "Nuo $current" to "Tap to check for an update"
    Stage.Checking -> "Nuo $current" to "Checking…"
    Stage.UpToDate -> "Nuo $current" to "This is the newest version"
    is Stage.Found -> "Nuo ${stage.release.version} is out" to "Tap to download and install it (${megabytes(stage.release.files["apk"]?.size ?: 0)})"
    is Stage.Downloading -> "Nuo ${stage.release.version} is out" to "Downloading…"
    is Stage.Ready -> "Nuo ${stage.release.version} is ready" to "Tap to install it now. Nuo closes while it does."
    is Stage.Installing -> "Nuo ${stage.release.version} is ready" to "Installing…"
    is Stage.Failed -> "Nuo $current" to "${stage.why.trimEnd('.')}. Tap to try again."
}

private fun megabytes(bytes: Long) = "${(bytes + 500_000) / 1_000_000} MB"
