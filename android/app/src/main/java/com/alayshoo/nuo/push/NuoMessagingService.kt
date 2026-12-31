package com.alayshoo.nuo.push

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * Receives pushes: Nuo's notifications, calendar reminders and parcels' news. With the app
 * closed Android shows them itself and this isn't called; with it open, it
 * shows them here.
 */
class NuoMessagingService : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) {
        val shown = message.notification ?: return
        val data = message.data
        val (channel, id) = when (data["kind"]) {
            Push.CALENDAR_CHANNEL -> Push.CALENDAR_CHANNEL to data["reminder_id"]
            Push.PARCELS_CHANNEL -> Push.PARCELS_CHANNEL to data["news_id"]
            else -> Push.CHANNEL to data["notification_id"]
        }
        Push.show(applicationContext, channel, id?.toLongOrNull() ?: return, shown.title ?: return, shown.body, data)
    }

    /**
     * A new token (a reinstall, or Firebase rotating it). The app registers
     * the current token with the server each time it opens; until then the
     * server forgets the old one when Firebase says it no longer works.
     */
    override fun onNewToken(token: String) {}
}
