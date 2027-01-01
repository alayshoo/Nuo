package com.alayshoo.nuo

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.view.animation.PathInterpolator
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.animation.doOnEnd
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.splashscreen.SplashScreenViewProvider
import androidx.activity.viewModels
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.alayshoo.nuo.server.KeystoreCredentialStore
import com.alayshoo.nuo.server.FileLedgerCache
import com.alayshoo.nuo.server.PrivateSealedFile
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.server.authenticate
import com.alayshoo.nuo.ui.connect.ConnectFlow
import com.alayshoo.nuo.ui.shell.NuoShell
import com.alayshoo.nuo.ui.chat.SharedFiles
import com.alayshoo.nuo.ui.theme.NuoTheme
import com.alayshoo.nuo.widget.CalendarRequest
import com.alayshoo.nuo.widget.CalendarWidget
import com.alayshoo.nuo.widget.WidgetCalendar
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Holds the session across rotations, so a turn of the phone doesn't ask for a fingerprint again. */
class SessionModel(app: android.app.Application) : AndroidViewModel(app) {
    /** The activity in front, if any. A prompt waits for one, so it never starts on a stopped or destroyed activity. */
    val resumed = MutableStateFlow<FragmentActivity?>(null)

    /** What a tap on the widget, or another app, asked for, until the app is unlocked and has shown it. */
    var request by mutableStateOf<CalendarRequest?>(null)

    /** The conversation a tapped notification came from, until the app is unlocked and has opened it. */
    var openConversation by mutableStateOf<Long?>(null)

    /** A note the notes widget asked for (see NoteRequest), until the app is unlocked and has opened it. */
    var openNote by mutableStateOf<Long?>(null)

    /** The Dictate shortcut was used, and the app isn't unlocked yet to answer it. */
    var dictate by mutableStateOf(false)
        private set
    private var dictateAskedAt = 0L

    fun askDictate() {
        dictateAskedAt = android.os.SystemClock.elapsedRealtime()
        dictate = true
    }

    fun dictateShown() { dictate = false }

    /** Asked for a while ago and never unlocked: opened again for something else, Nuo mustn't start recording. */
    fun dropOldDictate() {
        if (android.os.SystemClock.elapsedRealtime() - dictateAskedAt > 60_000) dictate = false
    }

    /** Reporting an issue, from a shake of the phone or Settings. */
    val reports = com.alayshoo.nuo.report.IssueReports(app)

    /** Whether screenshots are allowed, from Settings. */
    val screenshots = Screenshots(app)

    /** Newer versions of the app. */
    val updates = com.alayshoo.nuo.update.Updates.of(app)

    val session = Session(
        KeystoreCredentialStore(app), cache = FileLedgerCache(app), calendarFile = PrivateSealedFile(app, "calendar.sealed"),
        calendarCopyFile = PrivateSealedFile(app, "calendar-copy.sealed"), calendarChangesFile = PrivateSealedFile(app, "calendar-changes.sealed"),
        notesCopyFile = PrivateSealedFile(app, "notes-copy.sealed"), notesChangesFile = PrivateSealedFile(app, "notes-changes.sealed"),
        docsDir = java.io.File(app.noBackupFilesDir, "docs"),
        chatFile = PrivateSealedFile(app, "chats.sealed"),
        healthKept = { key -> com.alayshoo.nuo.health.SealedHealthStore(app, key) },
        shared = WidgetCalendar.orNull(app), sharedNotes = com.alayshoo.nuo.widget.WidgetNotesShared.orNull(app), scope = viewModelScope,
        clearHandedOver = { SharedFiles.clear(app) },
        pushToken = { com.alayshoo.nuo.push.Push.token() },
    ).apply {
        authenticate = { title ->
            var answer: Boolean? = null
            while (answer == null) {
                val activity = resumed.filterNotNull().first()
                // Between onSaveInstanceState and onPause a prompt would be dropped: wait for the next resume.
                if (activity.supportFragmentManager.isStateSaved) {
                    resumed.first { it !== activity }
                    continue
                }
                answer = activity.authenticate(title, confirmScreenLock = ::confirmScreenLock)
            }
            answer
        }
        start()
    }

    /** A widget placed while the app is open behind the launcher is filled at once. */
    private val fillWidget: () -> Unit = { session.republish() }

    /** On a network again, or on Tailscale: changes made meanwhile can be sent. */
    private val network = object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) { viewModelScope.launch { session.reconnected() } }
    }
    private val connectivity = app.getSystemService(android.net.ConnectivityManager::class.java)

    init {
        runCatching { connectivity.registerDefaultNetworkCallback(network) }
        CalendarWidget.placed = fillWidget
        com.alayshoo.nuo.widget.NotesWidget.placed = fillWidget
        com.alayshoo.nuo.push.Push.ensureChannels(app)
        viewModelScope.launch { reports.clearOnLock { session.phase is com.alayshoo.nuo.server.Phase.Ready } }
        // Any left by a restart of the phone, which forgets alarms.
        viewModelScope.launch(Dispatchers.IO) { SharedFiles.sweep(app) }
    }

    override fun onCleared() {
        runCatching { connectivity.unregisterNetworkCallback(network) }
        if (CalendarWidget.placed === fillWidget) CalendarWidget.placed = null
        if (com.alayshoo.nuo.widget.NotesWidget.placed === fillWidget) com.alayshoo.nuo.widget.NotesWidget.placed = null
        // The background timer goes with this: nothing else would wipe the master key.
        session.lockApp()
    }

    /**
     * The system's confirm-screen-lock screen, for phones before Android 11
     * without a strong fingerprint. Its result can arrive at a new activity
     * (after a rotation), so the answer waits here rather than in one.
     */
    private var screenLock: CompletableDeferred<Boolean>? = null
    private var pendingIntent: Intent? = null

    private suspend fun confirmScreenLock(intent: Intent): Boolean {
        val answer = CompletableDeferred<Boolean>()
        screenLock = answer
        pendingIntent = intent
        // Launched from the activity in front; if none is, the next one to resume launches it.
        (resumed.value as? MainActivity)?.launchPendingScreenLock()
        return try { answer.await() } finally { if (screenLock === answer) { screenLock = null; pendingIntent = null } }
    }

    /** Takes the intent waiting to be launched, if any. */
    fun takePendingIntent(): Intent? = pendingIntent.also { pendingIntent = null }

    fun screenLockAnswered(ok: Boolean) {
        screenLock?.complete(ok)
    }

    /** Locks the app again after a while away: the master key leaves memory, and a fingerprint opens it. */
    val relock = Relock(viewModelScope) { session.lockApp() }
}

/** A FragmentActivity, since the fingerprint prompt is a fragment. */
class MainActivity : FragmentActivity() {
    private val model: SessionModel by viewModels()

    /** Registered at creation, so a result that comes back after a rotation still finds it. */
    private val screenLock = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        model.screenLockAnswered(it.resultCode == RESULT_OK)
    }

    fun launchPendingScreenLock() {
        model.takePendingIntent()?.let(screenLock::launch)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)
        splash.setOnExitAnimationListener(::playSplashExit)

        // Nothing of the app in screenshots or screen recordings unless Settings allows it (doc 02, "Hygiene").
        // Set before anything is drawn, and again below when the setting changes.
        model.screenshots.applyTo(this)

        // Transparent system bars whose icons follow the light or dark theme.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
        )

        val session = model.session
        // A rotation, or opening from the recents list, comes back with the same intent, already answered.
        val again = savedInstanceState != null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (!again) {
            (CalendarRequest.of(intent) ?: reminderOf(intent))?.let { model.request = it }
            conversationOf(intent)?.let { model.openConversation = it }
            (com.alayshoo.nuo.widget.NoteRequest.of(intent) ?: parcelNoteOf(intent))?.let { model.openNote = it }
            if (DictateActivity.asked(intent)) model.askDictate()
        }

        setContent {
            androidx.compose.runtime.LaunchedEffect(model.screenshots.allowed) { model.screenshots.applyTo(this@MainActivity) }
            val unfinished = androidx.compose.runtime.remember { com.alayshoo.nuo.ui.components.Unfinished() }
            NuoTheme {
                ConnectFlow(session) {
                    NuoShell(
                        session, request = model.request, onRequestShown = { model.request = null },
                        openConversation = model.openConversation, onConversationShown = { model.openConversation = null },
                        openNote = model.openNote, onNoteShown = { model.openNote = null },
                        dictate = model.dictate, onDictateShown = { model.dictateShown() },
                        reports = model.reports, updates = model.updates, screenshots = model.screenshots, unfinished = unfinished,
                    )
                }
                // Over everything, so connecting and unlocking can be reported too.
                androidx.compose.runtime.CompositionLocalProvider(com.alayshoo.nuo.ui.components.LocalUnfinished provides unfinished) {
                    com.alayshoo.nuo.report.ReportHost(model.reports) {
                        if (session.phase is com.alayshoo.nuo.server.Phase.Ready) model.reports.screen else "Connecting or unlocking"
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        (CalendarRequest.of(intent) ?: reminderOf(intent))?.let { model.request = it }
        conversationOf(intent)?.let { model.openConversation = it }
        (com.alayshoo.nuo.widget.NoteRequest.of(intent) ?: parcelNoteOf(intent))?.let { model.openNote = it }
        if (DictateActivity.asked(intent)) model.askDictate()
    }

    /** A tapped notification's conversation: its push's data, which Android puts in the intent's extras. */
    private fun conversationOf(intent: Intent?): Long? = intent?.getStringExtra("conversation_id")?.toLongOrNull()

    /** A tapped parcel's news: the note that tracks it. */
    private fun parcelNoteOf(intent: Intent?): Long? = intent?.getStringExtra("note_id")?.toLongOrNull()

    /** A tapped calendar reminder: the calendar, on its day. */
    private fun reminderOf(intent: Intent?): CalendarRequest? = intent?.getStringExtra("calendar_day")
        ?.let { runCatching { java.time.LocalDate.parse(it) }.getOrNull() }
        ?.let { CalendarRequest(it, add = false) }

    override fun onStart() {
        super.onStart()
        model.dropOldDictate()
        model.relock.back()
        model.updates.opened()
    }

    override fun onResume() {
        super.onResume()
        model.resumed.value = this
        model.updates.inFront = true
        launchPendingScreenLock()
        // Back after a while, the ledger may have changed on the server.
        model.session.refreshIfStale()
    }

    override fun onPause() {
        if (model.resumed.value === this) model.resumed.value = null
        model.updates.inFront = false
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) model.relock.away()
    }

    /**
     * Nuo shrinks and fades away, then the splash dissolves into the app.
     * The splash and the app share the canvas colour, so only Nuo visibly moves.
     * Uses M3's emphasized-accelerate easing, the curve for elements leaving
     * the screen.
     */
    private fun playSplashExit(provider: SplashScreenViewProvider) {
        val icon: View = provider.iconView
        val emphasizedAccelerate = PathInterpolator(0.3f, 0f, 0.8f, 0.15f)
        val iconOut = AnimatorSet().apply {
            playTogether(
                ObjectAnimator.ofFloat(icon, View.SCALE_X, 1f, 0.7f),
                ObjectAnimator.ofFloat(icon, View.SCALE_Y, 1f, 0.7f),
                ObjectAnimator.ofFloat(icon, View.ALPHA, 1f, 0f),
            )
            duration = 200
            interpolator = emphasizedAccelerate
        }
        val viewOut = ObjectAnimator.ofFloat(provider.view, View.ALPHA, 1f, 0f).apply {
            duration = 150
        }
        AnimatorSet().apply {
            playSequentially(iconOut, viewOut)
            doOnEnd { provider.remove() }
            start()
        }
    }
}
