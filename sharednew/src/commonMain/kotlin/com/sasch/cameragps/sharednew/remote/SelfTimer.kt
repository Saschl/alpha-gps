package com.sasch.cameragps.sharednew.remote

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Delays the camera cannot offer are counted down here instead. */
internal val selfTimerDurationSeconds = 1..600

/** Beep offsets from the countdown start, with double-time beeps during the final two seconds. */
internal fun selfTimerBeepOffsetsMs(seconds: Int): List<Long> {
    require(seconds in selfTimerDurationSeconds)
    val durationMs = seconds * 1_000L
    val acceleratedStartMs = (durationMs - 2_000L).coerceAtLeast(0L)
    return buildList {
        var offsetMs = 0L
        while (offsetMs < acceleratedStartMs) {
            add(offsetMs)
            offsetMs += 1_000L
        }
        offsetMs = acceleratedStartMs
        while (offsetMs < durationMs) {
            add(offsetMs)
            offsetMs += 500L
        }
    }
}

interface SelfTimerControls {
    /** Selects the delay before the next capture; 0 turns it off. */
    fun selectSelfTimer(identifier: String, seconds: Int)

    /** Cancels a countdown that has not reached the shutter yet. */
    fun stopSelfTimer(identifier: String)
}

internal interface SelfTimerSoundPlayer {
    fun isEnabled(): Boolean
    fun play()
}

/** One countdown; the caller shoots only when [countDown] reports it ran to the end. */
class SelfTimerDelay(
    val seconds: Int,
    private val publish: (Int) -> Unit,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val onTick: (() -> Unit)? = null,
) {
    init {
        require(seconds in selfTimerDurationSeconds)
    }

    private val beepOffsetsMs = selfTimerBeepOffsetsMs(seconds)
    private val durationMs = seconds * 1_000L
    private val stopped = CompletableDeferred<Unit>()
    val stopRequested: Boolean get() = stopped.isCompleted

    fun stop() {
        stopped.complete(Unit)
    }

    /** Publishes the whole seconds left and false when the countdown was cancelled early. */
    suspend fun countDown(): Boolean = coroutineScope {
        val started = timeSource.markNow()
        val soundTicker = onTick?.let { tick ->
            launch {
                for ([index, offsetMs] in beepOffsetsMs.withIndex()) {
                    val nextOffsetMs = beepOffsetsMs.getOrElse(index + 1) { durationMs }
                    val elapsed = started.elapsedNow()
                    if (elapsed < offsetMs.milliseconds) delay(offsetMs.milliseconds - elapsed)
                    // Skip beeps whose entire interval was missed instead of playing a catch-up burst.
                    if (started.elapsedNow() < nextOffsetMs.milliseconds) tick()
                }
            }
        }
        val ticker = launch {
            while (true) {
                val pollStarted = timeSource.markNow()
                val remaining = (seconds.seconds - started.elapsedNow()).inWholeMilliseconds
                val secondsLeft = ((remaining + 999) / 1000).toInt().coerceAtLeast(0)
                publish(secondsLeft)
                val pollingTook = pollStarted.elapsedNow()
                delay((200.milliseconds - pollingTook).coerceAtLeast(0.milliseconds))
            }
        }
        try {
            withTimeoutOrNull(seconds.seconds) { stopped.await() } == null
        } finally {
            ticker.cancel()
            soundTicker?.cancel()
            publish(0)
        }
    }
}
