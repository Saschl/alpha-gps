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

interface SelfTimerControls {
    /** Selects the delay before the next capture; 0 turns it off. */
    fun selectSelfTimer(identifier: String, seconds: Int)

    /** Cancels a countdown that has not reached the shutter yet. */
    fun stopSelfTimer(identifier: String)
}

/** One countdown; the caller shoots only when [countDown] reports it ran to the end. */
class SelfTimerDelay(
    val seconds: Int,
    private val publish: (Int) -> Unit,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    init {
        require(seconds in selfTimerDurationSeconds)
    }

    private val stopped = CompletableDeferred<Unit>()
    val stopRequested: Boolean get() = stopped.isCompleted

    fun stop() {
        stopped.complete(Unit)
    }

    /** Publishes the whole seconds left and false when the countdown was cancelled early. */
    suspend fun countDown(): Boolean = coroutineScope {
        val started = timeSource.markNow()
        val ticker = launch {
            while (true) {
                val remaining = (seconds.seconds - started.elapsedNow()).inWholeMilliseconds
                publish(((remaining + 999) / 1000).toInt().coerceAtLeast(0))
                delay(200.milliseconds)
            }
        }
        try {
            withTimeoutOrNull(seconds.seconds) { stopped.await() } == null
        } finally {
            ticker.cancel()
            publish(0)
        }
    }
}
