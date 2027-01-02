package com.saschl.cameragps.notification

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import androidx.core.app.NotificationCompat
import com.saschl.cameragps.MainActivity
import com.saschl.cameragps.R

internal object NotificationsHelper {

    const val NOTIFICATION_CHANNEL_ID = "general_notification_channel"

    // The old low-importance channel remains the quiet foreground waiting state.
    // Android cannot raise an existing channel's importance, so transmission
    // alerts need their own channel, including for existing installations.
    const val TRANSMISSION_NOTIFICATION_CHANNEL = "transmission_notification_channel_v2"
    const val DISCONNECT_NOTIFICATION_CHANNEL = "disconnect_notification_channel_v2"

    private const val LEGACY_TRANSMISSION_CHANNEL = "transmission_notification_channel"
    private const val LEGACY_DISCONNECT_CHANNEL = "disconnect_notification_channel"

    fun createNotificationChannel(context: Context) {
        val notificationManager =
            context.getSystemService(Service.NOTIFICATION_SERVICE) as NotificationManager

        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            context.getString(R.string.app_standby_title),
            NotificationManager.IMPORTANCE_LOW
        )
        channel.setSound(null, null)
        channel.enableVibration(false)

        val soundUri = NotificationSoundPlayer.soundUri(context)
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val transmissionChannel = NotificationChannel(
            TRANSMISSION_NOTIFICATION_CHANNEL,
            context.getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_HIGH
        )
        transmissionChannel.setSound(soundUri, audioAttributes)

        val disconnectChannel = NotificationChannel(
            DISCONNECT_NOTIFICATION_CHANNEL,
            context.getString(R.string.disconnect_notification_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT
        )
        disconnectChannel.setSound(soundUri, audioAttributes)

        // Channel sounds are immutable after creation, so existing installs need new IDs.
        notificationManager.deleteNotificationChannel(LEGACY_TRANSMISSION_CHANNEL)
        notificationManager.deleteNotificationChannel(LEGACY_DISCONNECT_CHANNEL)
        notificationManager.createNotificationChannel(channel)
        notificationManager.createNotificationChannel(transmissionChannel)
        notificationManager.createNotificationChannel(disconnectChannel)
    }

    fun showNotification(context: Context, notificationId: Int, notification: Notification) {
        val notificationManager =
            context.getSystemService(Service.NOTIFICATION_SERVICE) as NotificationManager

        notificationManager.notify(notificationId, notification)
    }

    fun buildWaitingNotification(
        context: Context,
        channelId: String = NOTIFICATION_CHANNEL_ID,
    ): Notification = buildNotification(
        context,
        context.getString(R.string.app_standby_title),
        context.getString(R.string.app_standby_content),
        channelId,
    )

    fun buildNotification(
        context: Context,
        activeCameras: Int,
        channelId: String = TRANSMISSION_NOTIFICATION_CHANNEL,
        silent: Boolean = false,
    ): Notification {
        return NotificationCompat.Builder(context, channelId)
            .setOngoing(true)
            .setSilent(silent)
            .setContentTitle(
                context.getString(
                    R.string.foreground_service_notification,
                    activeCameras
                )
            )
            .setContentText(
                context.getString(
                    R.string.foreground_service_notification,
                    activeCameras
                )
            )
            .setSmallIcon(R.drawable.ic_gps_fixed)
            .setContentIntent(Intent(context, MainActivity::class.java).let { notificationIntent ->
                PendingIntent.getActivity(
                    context,
                    0,
                    notificationIntent,
                    PendingIntent.FLAG_IMMUTABLE
                )
            })
            .build()
    }

    fun buildNotification(
        context: Context,
        title: String,
        content: String,
        channelId: String = DISCONNECT_NOTIFICATION_CHANNEL
    ): Notification {
        return NotificationCompat.Builder(context, channelId)
            .setOngoing(true)
            .setContentTitle(title)
            .setContentText(content)
            .setSmallIcon(R.drawable.ic_gps_fixed)
            .setContentIntent(Intent(context, MainActivity::class.java).let { notificationIntent ->
                PendingIntent.getActivity(
                    context,
                    0,
                    notificationIntent,
                    PendingIntent.FLAG_IMMUTABLE
                )
            })
            .build()
    }
}
