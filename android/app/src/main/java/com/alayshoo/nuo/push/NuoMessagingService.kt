package com.alayshoo.nuo.push

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * Receives pushes: Nuo's notifications, calendar reminders and parcels' news. Calendar
 * reminders are data alone, so they come here with the app closed too, and are
 * always drawn by [Push]. The others Android shows itself with the app closed,
 * without calling this; with it open, they are shown here.
 */
class NuoMessagingService : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) {
        val data = message.data
        val title = message.notification?.title ?: data["title"] ?: return
        val body = message.notification?.body ?: data["body"]
        val (channel, id) = when (data["kind"]) {
            Push.CALENDAR_CHANNEL -> Push.CALENDAR_CHANNEL to data["reminder_id"]
            Push.PARCELS_CHANNEL -> Push.PARCELS_CHANNEL to data["news_id"]
            else -> Push.CHANNEL to data["notification_id"]
        }
        Push.show(applicationContext, channel, id?.toLongOrNull() ?: return, title, body, data)
    }

    /**
     * A new token (a reinstall, or Firebase rotating it). The app registers
     * the current token with the server each time it opens; until then the
     * server forgets the old one when Firebase says it no longer works.
     */
    override fun onNewToken(token: String) {}
}
