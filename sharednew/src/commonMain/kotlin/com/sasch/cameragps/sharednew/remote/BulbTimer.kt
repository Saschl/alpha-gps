package com.sasch.cameragps.sharednew.remote

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal val bulbDurationSeconds = 1..3600

enum class BulbPhase { Idle, Starting, Exposing, Stopping, Processing, Finished, Uncertain, Failed }

data class BulbTimerState(
    val phase: BulbPhase = BulbPhase.Idle,
    val remainingSeconds: Int = 0,
) {
    val active: Boolean
        get() = phase in setOf(
            BulbPhase.Starting,
            BulbPhase.Exposing,
            BulbPhase.Stopping,
            BulbPhase.Processing
        )
    val canStop: Boolean get() = phase == BulbPhase.Starting || phase == BulbPhase.Exposing
}

interface BulbTimerControls {
    fun startBulbTimer(identifier: String, seconds: Int): Boolean
    fun stopBulbTimer(identifier: String)
}

/** One exposure's deadline and early-stop signal; the transport owns its job and cleanup. */
class BulbExposure(
    val seconds: Int,
    private val publish: (BulbTimerState) -> Unit,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    init {
        require(seconds in bulbDurationSeconds)
    }

    private val stop = CompletableDeferred<Unit>()

    /** Actual exposure time, excluding any initial camera delay. */
    var elapsed: Duration = Duration.ZERO
        private set
    internal var initialDelayElapsed: Duration = Duration.ZERO
        private set
    val stopRequested: Boolean get() = stop.isCompleted
    fun stop() {
        stop.complete(Unit)
    }

    fun phase(phase: BulbPhase) {
        publish(BulbTimerState(phase))
    }

    suspend fun hold(initialDelay: Duration = Duration.ZERO) = coroutineScope {
        require(initialDelay.isFinite() && initialDelay >= Duration.ZERO)
        val started = timeSource.markNow()
        if (initialDelay > Duration.ZERO) phase(BulbPhase.Starting)
        val ticker = launch {
            while (true) {
                val exposingFor = started.elapsedNow() - initialDelay
                if (exposingFor >= Duration.ZERO) {
                    val remaining = (seconds.seconds - exposingFor).inWholeMilliseconds
                    publish(
                        BulbTimerState(
                            BulbPhase.Exposing,
                            ((remaining + 999) / 1000).toInt().coerceAtLeast(0)
                        )
                    )
                }
                delay(200.milliseconds)
            }
        }
        try {
            withTimeoutOrNull(initialDelay + seconds.seconds) { stop.await() }
        } finally {
            val held = started.elapsedNow()
            initialDelayElapsed = if (held < initialDelay) held else initialDelay
            elapsed = if (held > initialDelay) held - initialDelay else Duration.ZERO
            ticker.cancel()
            phase(BulbPhase.Stopping)
        }
    }
}
