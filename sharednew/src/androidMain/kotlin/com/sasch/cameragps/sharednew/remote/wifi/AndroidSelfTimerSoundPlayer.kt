package com.sasch.cameragps.sharednew.remote.wifi

import com.sasch.cameragps.sharednew.remote.SelfTimerSoundPlayer

internal class AndroidSelfTimerSoundPlayer(
    private val enabled: () -> Boolean,
    private val playSound: () -> Unit,
) : SelfTimerSoundPlayer {
    override fun isEnabled(): Boolean = enabled()

    override fun play() = playSound()
}
