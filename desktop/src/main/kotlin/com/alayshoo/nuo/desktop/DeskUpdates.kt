package com.alayshoo.nuo.desktop

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.ui.chat.ActionPill
import com.alayshoo.nuo.update.Release
import com.alayshoo.nuo.update.Releases
import java.io.File
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * A newer version of the app: looked for once, as the app starts, and offered
 * on a card. Nothing is downloaded or installed until the user presses it.
 */
class DeskUpdates(
    /** The build running; null when it isn't an installed one, and nothing is looked for. */
    private val build: Int?,
    private val dir: File,
    private val scope: CoroutineScope,
    private val releases: Releases = Releases(),
    /** Closes the app and installs this file. It may hold back, to say what isn't saved. */
    private val install: (File) -> Unit,
) {
    var offer: Release? by mutableStateOf(null)
        private set
    var downloading by mutableStateOf(false)
        private set
    var error: String? by mutableStateOf(null)
        private set

    fun look() {
        val build = build ?: return
        scope.launch {
            // Left by the last update.
            dir.listFiles()?.forEach { it.delete() }
            // No way to GitHub: the next start looks again.
            val r = try { releases.newest() } catch (_: IOException) { return@launch }
            if (r.build > build && r.files["msi"] != null) offer = r
        }
    }

    fun later() { offer = null }

    fun update() {
        val r = offer ?: return
        if (downloading) return
        downloading = true
        error = null
        scope.launch {
            try {
                val to = File(dir, "nuo-${r.build}.msi")
                releases.download(r, r.files.getValue("msi"), to)
                install(to)
            } catch (e: IOException) {
                error = if (e.message?.startsWith("The ") == true) e.message else "The update couldn't be downloaded. Try again."
            } finally {
                downloading = false
            }
        }
    }
}

@Composable
internal fun UpdateCard(updates: DeskUpdates, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    // Kept while it goes, so it doesn't empty first.
    var last by remember { mutableStateOf(updates.offer) }
    updates.offer?.let { last = it }
    AnimatedVisibility(
        updates.offer != null, modifier,
        enter = fadeIn(motion.defaultEffectsSpec()) + slideInVertically(motion.defaultSpatialSpec()) { it / 3 }, exit = fadeOut(motion.fastEffectsSpec()),
    ) {
        val r = last ?: return@AnimatedVisibility
        val shape = RoundedCornerShape(24.dp)
        Column(Modifier.padding(24.dp).width(320.dp).clip(shape).background(colors.surface).border(1.dp, colors.onSurface.copy(alpha = 0.14f), shape).padding(20.dp).testTag("update")) {
            Text("An update is ready", style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
            Spacer(Modifier.height(4.dp))
            Text("Nuo ${r.version}, build ${r.build}. Nuo closes, installs it and opens again.", style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer)
            updates.error?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.error)
            }
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) { ActionPill("Later", primary = false, enabled = !updates.downloading, onClick = updates::later) }
                Box(Modifier.weight(1f)) { ActionPill(if (updates.downloading) "Downloading…" else "Update", primary = true, enabled = !updates.downloading, onClick = updates::update) }
            }
        }
    }
}

/** Installs over the running app, which has to be gone by then: a hidden PowerShell waits for that, and opens the new one. */
internal object WindowsInstaller {
    /** The installed app's own launcher and build, which it tells the app it starts; null when run from the code. */
    val exe: String? get() = System.getProperty("jpackage.app-path")
    val build: Int? get() = if (exe == null) null else System.getProperty("jpackage.app-version")?.substringAfterLast('.')?.toIntOrNull()?.takeIf { it > 0 }

    private val script = """
        ${'$'}n = 0
        while ((Get-Process | Where-Object { ${'$'}_.Path -eq ${'$'}env:NUO_EXE }) -and ${'$'}n++ -lt 120) { Start-Sleep -Milliseconds 500 }
        Start-Process msiexec.exe -Wait -ArgumentList ('/i "' + ${'$'}env:NUO_MSI + '" /passive /norestart')
        Start-Process ${'$'}env:NUO_EXE
    """.trimIndent()

    fun start(msi: File, exe: String) {
        val encoded = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
        ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-EncodedCommand", encoded).apply {
            environment()["NUO_MSI"] = msi.absolutePath
            environment()["NUO_EXE"] = exe
            // Left by the launcher for the app it starts: with it, the new one would take itself for that.
            environment().keys.removeIf { it.startsWith("_JPACKAGE", ignoreCase = true) }
            // Not the app's own folder, which is replaced.
            directory(msi.parentFile)
            redirectErrorStream(true)
            redirectOutput(ProcessBuilder.Redirect.DISCARD)
        }.start()
    }
}
