package com.alayshoo.nuo.push

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.alayshoo.nuo.MainActivity
import com.alayshoo.nuo.R
import com.google.firebase.messaging.FirebaseMessaging
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Notifications Nuo sends, pushed through Firebase Cloud Messaging so they
 * arrive with the app closed (see the server's `push`). The app registers
 * this phone's FCM token with the server each time it opens; with the app
 * closed Android shows a push itself, in [CHANNEL], and with it open
 * [NuoMessagingService] shows it.
 */
object Push {
    /** Also the manifest's default channel for pushes Android shows itself. */
    const val CHANNEL = "nuo"

    /** The channel Nuo's notifications arrive in; made once, harmless again. */
    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.push_channel), NotificationManager.IMPORTANCE_HIGH).apply {
                description = context.getString(R.string.push_channel_description)
            },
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

    /** Shows a notification while the app is open (with it closed, Android does). */
    fun show(context: Context, id: Long, title: String, body: String?, conversationId: String?) {
        if (!allowed(context)) return
        ensureChannel(context)
        val open = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("notification_id", id.toString())
            conversationId?.let { putExtra("conversation_id", it) }
        }
        val tap = PendingIntent.getActivity(
            context, id.toInt(), open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_tab_nuo)
            .setContentTitle(title)
            .apply { if (!body.isNullOrBlank()) setContentText(body).setStyle(NotificationCompat.BigTextStyle().bigText(body)) }
            .setContentIntent(tap)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        try {
            // The same tag as the server's, so a retried push replaces this rather than doubling it.
            NotificationManagerCompat.from(context).notify("nuo-$id", 0, notification)
        } catch (e: SecurityException) {
            // Permission taken away since the check: nothing to show.
        }
    }
}
