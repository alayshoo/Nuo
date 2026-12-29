package com.alayshoo.nuo

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle

/**
 * The "Dictate" shortcut, from holding the app's icon. It shows nothing and
 * passes on to [MainActivity]: Android clears the task a shortcut opens, which
 * would close a Nuo already open, and its session with it. This one has a task
 * of its own to clear.
 */
class DictateActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(intent(this))
        finish()
    }

    companion object {
        private const val ExtraDictate = "com.alayshoo.nuo.DICTATE"

        /** Opens the app listening. Otherwise the launcher icon's own intent, for the reason CalendarRequest.intent gives. */
        fun intent(context: Context): Intent =
            Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .putExtra(ExtraDictate, java.util.UUID.randomUUID().toString().also { waiting = it })
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        /** The one [intent] not answered yet. MainActivity takes intents from any app; only this process knows this. */
        private var waiting: String? = null

        /** Whether [intent] is the shortcut's; true once. */
        fun asked(intent: Intent?): Boolean {
            val key = intent?.getStringExtra(ExtraDictate) ?: return false
            return (key == waiting).also { if (it) waiting = null }
        }
    }
}
