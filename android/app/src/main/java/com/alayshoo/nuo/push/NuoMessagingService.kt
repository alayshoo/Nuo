package com.alayshoo.nuo.push

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * Receives Nuo's pushes. With the app closed Android shows them itself and
 * this isn't called; with it open, it shows them here.
 */
class NuoMessagingService : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) {
        val shown = message.notification ?: return
        val id = message.data["notification_id"]?.toLongOrNull() ?: return
        Push.show(applicationContext, id, shown.title ?: return, shown.body, message.data["conversation_id"])
    }

    /**
     * A new token (a reinstall, or Firebase rotating it). The app registers
     * the current token with the server each time it opens; until then the
     * server forgets the old one when Firebase says it no longer works.
     */
    override fun onNewToken(token: String) {}
}
