package com.alayshoo.nuo

import android.app.Activity
import android.content.Context
import android.os.Build
import android.view.WindowManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Whether Nuo can be in screenshots and screen recordings: not unless it's turned on in Settings. Kept on this phone. */
class Screenshots(context: Context) {
    private val prefs = context.getSharedPreferences("screenshots", Context.MODE_PRIVATE)

    private var allowedState by mutableStateOf(prefs.getBoolean("allowed", false))
    var allowed: Boolean
        get() = allowedState
        set(on) {
            allowedState = on
            prefs.edit().putBoolean("allowed", on).apply()
        }

    /** Sets [activity]'s window to match. Dialogs follow the window they open over. */
    fun applyTo(activity: Activity) {
        // The recents list keeps a picture of its own, which stays blank either way.
        if (Build.VERSION.SDK_INT >= 33) activity.setRecentsScreenshotEnabled(false)
        if (allowed) activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    companion object {
        /** Before Android 13, only what blocks screenshots keeps Nuo out of the recents list. */
        val showsInRecents = Build.VERSION.SDK_INT < 33
    }
}
