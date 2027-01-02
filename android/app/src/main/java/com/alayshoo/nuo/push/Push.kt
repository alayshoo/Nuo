package com.alayshoo.nuo.push

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.compose.ui.graphics.toArgb
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.alayshoo.nuo.MainActivity
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.CalendarJson
import com.google.firebase.messaging.FirebaseMessaging
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Pushes through Firebase Cloud Messaging, so they arrive with the app
 * closed (see the server's `push`): Nuo's notifications, calendar
 * reminders, and what happens to parcels. Each kind has its own channel, which the user can set apart
 * in Android's settings. The app registers this phone's FCM token with the
 * server each time it opens; with the app closed Android shows a push
 * itself, in the channel the push names, and with it open
 * [NuoMessagingService] shows it. Calendar reminders it always shows.
 */
object Push {
    /** Nuo's notifications; also the manifest's default channel. */
    const val CHANNEL = "nuo"

    /** Calendar reminders. */
    const val CALENDAR_CHANNEL = "calendar"

    /** A parcel's news. */
    const val PARCELS_CHANNEL = "parcels"

    /**
     * Each kind's accent colour: the brand teal, the palette's magenta (for a reminder that
     * doesn't say its event's own colour), and a parcel's brown.
     * The server's pushes name the same colours and icons (`Queue` in its
     * `push`), for when Android draws them; change them together.
     */
    private const val COLOR = 0xFF006574.toInt()
    private const val CALENDAR_COLOR = 0xFFD6407F.toInt()
    private const val PARCELS_COLOR = 0xFFB4690E.toInt()

    /** The channels pushes arrive in; made once, harmless again. */
    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL, context.getString(R.string.push_channel), NotificationManager.IMPORTANCE_HIGH).apply {
                    description = context.getString(R.string.push_channel_description)
                },
                NotificationChannel(CALENDAR_CHANNEL, context.getString(R.string.push_calendar_channel), NotificationManager.IMPORTANCE_HIGH).apply {
                    description = context.getString(R.string.push_calendar_channel_description)
                },
                NotificationChannel(PARCELS_CHANNEL, context.getString(R.string.push_parcels_channel), NotificationManager.IMPORTANCE_HIGH).apply {
                    description = context.getString(R.string.push_parcels_channel_description)
                },
            ),
        )
    }

    /** Whether Android lets the app show notifications: asked for from Android 13. */
    fun allowed(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** This phone's FCM token; null where Firebase can't give one (no Play services, offline). */
    suspend fun token(): String? = try {
        suspendCancellableCoroutine { done ->
            FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                done.resume(if (task.isSuccessful) task.result else null)
            }
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        // Firebase not set up on this phone (no Play services): no pushes.
        null
    }

    /** Shows a push, in [channel]; with the app closed Android shows all but calendar reminders itself. */
    fun show(context: Context, channel: String, id: Long, title: String, body: String?, data: Map<String, String>) {
        if (!allowed(context)) return
        ensureChannels(context)
        try {
            // The same tag as the server's, so a retried push replaces this rather than doubling it.
            NotificationManagerCompat.from(context).notify("$channel-$id", 0, build(context, channel, id, title, body, data))
        } catch (e: SecurityException) {
            // Permission taken away since the check: nothing to show.
        }
    }

    /**
     * A push as it's shown, with its [data] in the tap's extras, as Android puts them.
     * A calendar reminder has the calendar's icon on its event's colour.
     */
    internal fun build(context: Context, channel: String, id: Long, title: String, body: String?, data: Map<String, String>): Notification {
        val calendar = channel == CALENDAR_CHANNEL
        val (icon, color) = when (channel) {
            CALENDAR_CHANNEL -> R.drawable.ic_tab_calendar to (CalendarJson.tint(data["tint"])?.color?.toArgb() ?: CALENDAR_COLOR)
            PARCELS_CHANNEL -> R.drawable.ic_parcel to PARCELS_COLOR
            else -> R.drawable.ic_tab_nuo to COLOR
        }
        val open = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            data.forEach { (k, v) -> putExtra(k, v) }
        }
        // Each push its own tap: the request code tells them apart.
        val tap = PendingIntent.getActivity(
            context, "$channel-$id".hashCode(), open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, channel)
            .setSmallIcon(icon)
            .setColor(color)
            .apply {
                if (calendar) {
                    setCategory(NotificationCompat.CATEGORY_REMINDER)
                    // From Android 16's redesign on, the app's own icon takes the place of a notification's,
                    // colour and all. Android 17 lets one keep its own; before it, this does nothing.
                    addExtras(Bundle().apply { putBoolean(Notification.EXTRA_PREFER_SMALL_ICON, true) })
                }
            }
            .setContentTitle(title)
            .apply { if (!body.isNullOrBlank()) setContentText(body).setStyle(NotificationCompat.BigTextStyle().bigText(body)) }
            .setContentIntent(tap)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
    }
}
