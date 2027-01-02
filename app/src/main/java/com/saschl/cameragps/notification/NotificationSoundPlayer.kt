package com.saschl.cameragps.notification

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import com.saschl.cameragps.R
import timber.log.Timber
import androidx.core.net.toUri

internal class NotificationSoundPlayer(context: Context) {
    private val appContext = context.applicationContext
    private val activePlayers = mutableSetOf<MediaPlayer>()

    fun play(): Boolean {
        val player = MediaPlayer()
        activePlayers += player
        return try {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            player.setDataSource(appContext, soundUri(appContext))
            player.setOnCompletionListener { release(it) }
            player.setOnErrorListener { failed, _, _ ->
                release(failed)
                true
            }
            player.prepare()
            player.start()
            true
        } catch (error: Exception) {
            Timber.w(error, "Failed to play notification sound")
            release(player)
            false
        }
    }

    fun release() {
        activePlayers.toList().forEach(::release)
    }

    private fun release(player: MediaPlayer) {
        if (!activePlayers.remove(player)) return
        player.setOnCompletionListener(null)
        player.setOnErrorListener(null)
        runCatching { player.release() }.onFailure { error ->
            Timber.w(error, "Failed to release notification sound player")
        }
    }

    companion object {
        fun soundUri(context: Context): Uri =
            "android.resource://${context.packageName}/${R.raw.notification_beep}".toUri()
    }
}
