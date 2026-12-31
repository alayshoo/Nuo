package com.alayshoo.nuo.desktop

import androidx.activity.compose.BackStack
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.nuo.LocalNuoAsleep
import com.alayshoo.nuo.ui.theme.NuoTheme
import com.alayshoo.nuo.server.CalendarStore
import com.alayshoo.nuo.server.MemoryCalendarBackend
import com.alayshoo.nuo.server.MemoryNotesFiles
import com.alayshoo.nuo.server.MemoryNotesServer
import com.alayshoo.nuo.server.DocsStore
import com.alayshoo.nuo.server.MemoryDocsFiles
import com.alayshoo.nuo.server.NotesStore
import com.alayshoo.nuo.server.OfflineDocs
import com.alayshoo.nuo.ui.docs.DemoDocs
import com.alayshoo.nuo.server.OfflineNotes
import com.alayshoo.nuo.ui.calendar.DemoCalendar
import com.alayshoo.nuo.ui.notes.DemoNotes
import java.awt.AWTEvent
import java.awt.Dimension
import java.awt.Toolkit
import java.awt.event.WindowEvent
import java.awt.event.WindowFocusListener
import java.io.File
import java.io.RandomAccessFile
import java.time.LocalDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** The app's folder: on Windows in the local app data, which doesn't roam to other computers. */
private fun home(): File = System.getenv("NUO_HOME")?.let(::File)
    ?: if (onWindows) File(System.getenv("LOCALAPPDATA"), "NuoDesktop")
    else File(System.getProperty("user.home"), ".local/share/nuo-desktop")

/** Two of the app would write over each other's files: the second one brings up the first and goes. */
private class OnlyOne(dir: File) {
    private val ask = File(dir, "show")
    private val lock = dir.mkdirs().let { RandomAccessFile(File(dir, "lock"), "rw").channel.tryLock() }
    val first = lock != null

    init { if (!first) ask.createNewFile() else ask.delete() }

    /** Whether a second one asked since the last look. */
    fun asked(): Boolean = ask.delete()
}

/** Made-up events and notes, to look at the app with no server: `--demo`. */
internal fun demo(scope: CoroutineScope, at: LocalDateTime = LocalDateTime.now()) = DemoStores(
    CalendarStore(MemoryCalendarBackend { today, now -> DemoCalendar.calendars(now) to DemoCalendar.events(today) }, scope),
    NotesStore(OfflineNotes(MemoryNotesServer(DemoNotes.notes(at)), MemoryNotesFiles()), scope),
    DocsStore(OfflineDocs(DemoDocs.server(at), MemoryDocsFiles()), scope),
)

/** How long without the mouse or a key before Nuo falls asleep. */
private const val DozeAfterMs = 60_000L

fun main(args: Array<String>) {
    val dir = home()
    val one = OnlyOne(dir)
    if (!one.first) return
    application {
        val scope = rememberCoroutineScope()
        val session = remember { DeskSession(dir, scope, demo = if ("--demo" in args) demo(scope) else null) }
        val window = rememberWindowState(size = DpSize(1240.dp, 820.dp))
        val keys = remember { Shortcuts() }
        var shown by remember { mutableStateOf(true) }
        // What was just written is on the disk before the app is gone.
        fun end(then: () -> Unit = {}) { if (shown) { shown = false; scope.launch { session.written(); then(); exitApplication() } } }
        val quit = { keys.leaving { end() } }
        val updates = remember {
            DeskUpdates(WindowsInstaller.build.takeIf { onWindows && "--demo" !in args }, File(dir, "update"), scope) { msi ->
                keys.leaving { end { WindowsInstaller.exe?.let { WindowsInstaller.start(msi, it) } } }
            }.apply { look() }
        }
        // When the user last did anything, for the idle lock and for Nuo, who dozes off.
        var active by remember { mutableStateOf(System.currentTimeMillis()) }
        var dozing by remember { mutableStateOf(false) }
        fun here() { active = System.currentTimeMillis(); dozing = false }
        remember {
            Toolkit.getDefaultToolkit().addAWTEventListener({ here() }, AWTEvent.KEY_EVENT_MASK or AWTEvent.MOUSE_EVENT_MASK or AWTEvent.MOUSE_MOTION_EVENT_MASK or AWTEvent.MOUSE_WHEEL_EVENT_MASK)
            // It comes on AWT's own thread, which is where the interface runs.
            WindowsWindow.onAway { java.awt.EventQueue.invokeLater { leave(session, keys) } }
        }
        // Unlocking counts as being here: the answer to Windows Hello isn't a key or the mouse in this window.
        LaunchedEffect(session.phase) { if (session.phase == DeskPhase.Ready) here() }
        LaunchedEffect(Unit) {
            while (true) {
                delay(5_000)
                if (System.currentTimeMillis() - active > DozeAfterMs) dozing = true
                val after = session.settings.lockAfter * 60_000L
                if (after > 0 && System.currentTimeMillis() - active > after) leave(session, keys)
            }
        }
        Window(
            onCloseRequest = quit,
            visible = shown,
            state = window,
            title = "Nuo",
            icon = painterResource(R.drawable.nuo_mark),
            // The app draws its own frame (see WindowBar).
            undecorated = true,
            onPreviewKeyEvent = { e -> e.type == KeyEventType.KeyDown && keys.control(e) },
            onKeyEvent = { e ->
                e.type == KeyEventType.KeyDown && (if (e.key == Key.Escape) BackStack.back() else !BackStack.busy && keys.plain(e))
            },
        ) {
            val dark = isSystemInDarkTheme()
            session.window = { this.window.windowHandle }
            LaunchedEffect(Unit) {
                this@Window.window.minimumSize = Dimension(900, 560)
                while (true) {
                    delay(700)
                    if (one.asked()) {
                        // On the window itself: its state would only reach it after the lines below.
                        this@Window.window.isMinimized = false; this@Window.window.toFront(); this@Window.window.requestFocus()
                        askToUnlock(session, this@Window.window)
                    }
                }
            }
            // Opening the app asks to unlock it at once. A lock later on waits for the button: there may be nobody there.
            LaunchedEffect(Unit) { askToUnlock(session, this@Window.window) }
            var frame by remember { mutableStateOf<WindowsWindow.Frame?>(null) }
            LaunchedEffect(Unit) {
                // Windows has nothing to work on until the window is made.
                while (!this@Window.window.isDisplayable) delay(10)
                frame = WindowsWindow.Frame(this@Window.window)
            }
            LaunchedEffect(session.settings.hideFromCapture, frame) { if (frame != null) WindowsWindow.hideFromCapture(this@Window.window.windowHandle, session.settings.hideFromCapture) }
            // Back from another window: what changed elsewhere meanwhile is fetched.
            remember {
                this.window.addWindowFocusListener(object : WindowFocusListener {
                    override fun windowGainedFocus(e: WindowEvent) { here(); if (session.phase == DeskPhase.Ready) { session.calendar.refreshIfStale(); session.notes.refreshIfStale(); session.docs.refreshIfStale(); session.chats.refreshIfStale() } }
                    override fun windowLostFocus(e: WindowEvent) = keys.keep(null)
                })
            }
            NuoTheme(dark) {
                val bar = MaterialTheme.colorScheme.surfaceDim
                LaunchedEffect(bar, dark, frame) { if (frame != null) WindowsWindow.edge(this@Window.window.windowHandle, bar, dark) }
                // What shows for a moment where the page isn't drawn yet, as when the window is made larger.
                val behind = if (session.phase == DeskPhase.Ready) bar else MaterialTheme.colorScheme.surface
                remember(behind) { this@Window.window.paintBehind(java.awt.Color(behind.toArgb())) }
                LaunchedEffect(behind, frame) { frame?.behind(java.awt.Color(behind.toArgb())) }
                val controls = remember(window.placement, frame) {
                    WindowControls(
                        maximized = window.placement == WindowPlacement.Maximized,
                        minimize = { window.isMinimized = true },
                        maximize = {
                            frame?.fitScreen()
                            window.placement = if (window.placement == WindowPlacement.Maximized) WindowPlacement.Floating else WindowPlacement.Maximized
                        },
                        close = quit,
                        drag = { frame?.drag() },
                    )
                }
                CompositionLocalProvider(LocalWindow provides controls, LocalNuoAsleep provides dozing) { DeskApp(session, keys, updates = updates) }
            }
        }
    }
}

/** Gives this and all it holds [color] for a background: left alone, Swing's own is a light grey, in the dark too. */
private fun java.awt.Component.paintBehind(color: java.awt.Color) {
    background = color
    if (this is java.awt.Container) components.forEach { it.paintBehind(color) }
}

/** Asks to unlock, if it's locked, once [window] is the one in use: only then does Windows bring the prompt to the front. */
private suspend fun askToUnlock(session: DeskSession, window: java.awt.Window) {
    if (session.phase != DeskPhase.Locked) return
    withTimeoutOrNull(2_000) { while (!window.isActive) delay(20) }
    if (session.phase == DeskPhase.Locked) session.unlock()
}

/** Locks, once the note being written is kept. */
private fun leave(session: DeskSession, keys: Shortcuts) {
    keys.keep(null)
    session.lock()
}
