package com.sasch.cameragps.sharednew.remote.wifi

import com.diamondedge.logging.logging
import com.sasch.cameragps.sharednew.IosNotificationSound
import com.sasch.cameragps.sharednew.remote.SelfTimerSoundPlayer
import kotlinx.cinterop.ExperimentalForeignApi
import platform.AVFAudio.AVAudioPlayer
import platform.AVFAudio.AVAudioPlayerDelegateProtocol
import platform.Foundation.NSError
import platform.darwin.NSObject

internal class IosSelfTimerSoundPlayer(
    private val enabled: () -> Boolean,
) : SelfTimerSoundPlayer {
    private val log = logging("SelfTimerSound")
    private val activePlayers = mutableSetOf<AVAudioPlayer>()
    private val delegate = object : NSObject(), AVAudioPlayerDelegateProtocol {
        override fun audioPlayerDidFinishPlaying(player: AVAudioPlayer, successfully: Boolean) {
            release(player)
        }

        override fun audioPlayerDecodeErrorDidOccur(player: AVAudioPlayer, error: NSError?) {
            log.w { "Could not decode the self-timer beep: ${error?.localizedDescription}" }
            release(player)
        }
    }

    override fun isEnabled(): Boolean = enabled()

    @OptIn(ExperimentalForeignApi::class)
    override fun play() {
        val url = IosNotificationSound.url ?: run {
            log.w { "Could not find the bundled notification sound" }
            return
        }
        val player = runCatching {
            AVAudioPlayer(contentsOfURL = url, error = null)
        }.onFailure { error ->
            log.w(error) { "Could not create the self-timer beep" }
        }.getOrNull() ?: return
        player.delegate = delegate
        activePlayers += player
        if (!player.prepareToPlay() || !player.play()) release(player)
    }

    private fun release(player: AVAudioPlayer) {
        player.delegate = null
        activePlayers.remove(player)
    }
}
