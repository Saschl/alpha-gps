package com.saschl.cameragps.service

import android.content.Context
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.SystemClock
import androidx.core.net.toUri
import com.saschl.cameragps.notification.NotificationSoundPlayer
import com.saschl.cameragps.utils.PreferencesManager
import timber.log.Timber

enum class TransmissionSoundEvent {
    LOCATION_ACQUIRED,
    LOCATION_INVALID,
    CAMERA_CONNECTED,
    CAMERA_DISCONNECTED,
}

enum class TransmissionSoundMode {
    DEFAULT,
    SILENT,
    CUSTOM,
}

internal class EventSoundPlayer(
    private val context: Context,
) {
    private val notificationSoundPlayer = NotificationSoundPlayer(context)
    private val lastPlayedAtMs = mutableMapOf<TransmissionSoundEvent, Long>()
    private var activeRingtone: Ringtone? = null

    fun play(event: TransmissionSoundEvent) {
        if (!PreferencesManager.isTransmissionEventSoundsEnabled(context)) return
        if (!PreferencesManager.isTransmissionEventEnabled(context, event)) return

        val now = SystemClock.elapsedRealtime()
        val lastPlayed = lastPlayedAtMs[event] ?: 0L
        if (now - lastPlayed < cooldownMs(event)) return

        val started = when (PreferencesManager.getTransmissionEventSoundMode(context, event)) {
            TransmissionSoundMode.SILENT -> false
            TransmissionSoundMode.CUSTOM -> playCustomSound(event) || notificationSoundPlayer.play()
            TransmissionSoundMode.DEFAULT -> notificationSoundPlayer.play()
        }

        if (started) {
            lastPlayedAtMs[event] = now
        }
    }

    fun release() {
        activeRingtone?.stop()
        activeRingtone = null
        notificationSoundPlayer.release()
    }

    private fun playCustomSound(event: TransmissionSoundEvent): Boolean {
        val uriString =
            PreferencesManager.getTransmissionEventSoundUri(context, event) ?: return false
        val uri = runCatching { uriString.toUri() }.getOrNull() ?: return false

        return runCatching {
            activeRingtone?.stop()
            val ringtone = RingtoneManager.getRingtone(context, uri) ?: return false
            ringtone.audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            ringtone.play()
            activeRingtone = ringtone
            true
        }.onFailure { error ->
            Timber.w(error, "Failed to play custom ringtone for event $event")
        }.getOrDefault(false)
    }

    private fun cooldownMs(event: TransmissionSoundEvent): Long = when (event) {
        TransmissionSoundEvent.LOCATION_ACQUIRED -> 1_500L
        TransmissionSoundEvent.LOCATION_INVALID -> 30_000L
        TransmissionSoundEvent.CAMERA_CONNECTED -> 1_500L
        TransmissionSoundEvent.CAMERA_DISCONNECTED -> 3_000L
    }
}
